package com.zrl.rlmall.mq;

import cn.hutool.json.JSONUtil;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.service.VoucherOrderService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class SeckillOrderConsumer {

    @Resource
    private VoucherOrderService voucherOrderService;

    /**
     * 向 Spring Kafka 注册消费者监听方法，订阅 seckill.order 主题
     *  - topics：订阅主订单 Topic；
     *  - groupId：消费组名称（也可省略直接继承 application.yml 中的 spring.kafka.consumer.group-id）。
     *  - ConsumerRecord<String, String>：拿到消息体之外，还能拿到 partition、offset、key 方便排障日志。
     *  - Acknowledgment ack：手动提交位移句柄（仅在 ack-mode=manual/manual_immediate 时可注入）
     * @param record
     * @param ack
     */
    @KafkaListener(
            topics = KafkaTopicConfig.SECKILL_ORDER_TOPIC,
            groupId = "${spring.kafka.consumer.group-id:rlmall-seckill-order-group}"
    )

    public void onSeckillOrder(ConsumerRecord<String, String> record, Acknowledgment ack) {
        SeckillOrderMessage msg = JSONUtil.toBean(record.value(), SeckillOrderMessage.class);
        if (msg == null || msg.getOrderId() == null || msg.getUserId() == null || msg.getVoucherId() == null) {
            // 命中 KafkaErrorHandlerConfig 的 NotRetryableExceptions，跳过无效重试直接路由至 DLT
            throw new IllegalArgumentException("秒杀订单消息字段缺失，payload=" + record.value());
        }

        // 显式构造落库实体，务必主动设置 status = 1（未支付），不把希望全寄托在表字段默认值上
        VoucherOrder order = new VoucherOrder();
        order.setId(msg.getOrderId());
        order.setUserId(msg.getUserId());
        order.setVoucherId(msg.getVoucherId());
        order.setStatus(1);

        try {
            voucherOrderService.createVoucherOrder(order);
            // 必须在数据库事务真正提交成功并返回后，才手动提交 Kafka Offset
            ack.acknowledge();
        } catch (DuplicateKeyException e) {
            // 唯一键冲突说明是 Rebalance/重投带来的已落库订单：幂等吞掉并直接 ACK，避免无限重试
            log.warn("检测到重复投递秒杀订单，幂等跳过并 ACK，orderId={}, partition={}, offset={}",
                    msg.getOrderId(), record.partition(), record.offset());
            ack.acknowledge();
        }
    }
}
