package com.zrl.rlmall.mq;

import cn.hutool.json.JSONUtil;
import com.zrl.rlmall.service.VoucherOrderService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

/**
 * 【这个类在干嘛】
 *   专门守在“隔离病房” seckill.order.dlt 门口，接收所有主链路重试 3 次依然失败的订单消息：
 *   1. 打印高优先级告警日志（含原 Topic、原异常原因，方便排查）；
 *   2. 反查 MySQL 确认该订单确实未落库；
 *   3. 若未落库，则执行 Redis 回滚 Lua 脚本释放库存与已购标记，防止“少卖”。
 */
@Slf4j
@Component
public class SeckillOrderDltConsumer {

    @Resource // 用于 existsOrder() 反查库与 rollbackRedisSeckill() 回滚 Redis
    private VoucherOrderService voucherOrderService;

    /**
     * 【关键避坑：为什么 DLT 消费者一定要独立 groupId，且内部必须兜底 catch + ACK】
     *   因为上面我们配的是全局 CommonErrorHandler，如果 DLT 消费者自己再把异常往外抛，
     *   全局 ErrorHandler 又会把它重新路由回 seckill.order.dlt，形成【死信套死信的无限死循环】！
     *   因此 DLT 消费者内部必须做好异常兜底并最终 ACK，同时记录告警等待人工/离线脚本介入。
     */
    @KafkaListener(
            topics = KafkaTopicConfig.SECKILL_ORDER_DLT_TOPIC,
            groupId = "rlmall-seckill-order-dlt-group",
            concurrency = "1"
    )
    public void onDltMessage(
            ConsumerRecord<String, String> record,
            Acknowledgment ack,
            // 【这注解在干嘛】直接读取 DeadLetterPublishingRecoverer 自动塞进 Header 的原始失败原因
            @Header(name = KafkaHeaders.DLT_EXCEPTION_MESSAGE, required = false) String exceptionMsg,
            @Header(name = KafkaHeaders.DLT_ORIGINAL_OFFSET, required = false) Long originOffset
    ) {
        try {
            log.error("【DLT 告警】捕获秒杀死信订单！originOffset={}, error={}, payload={}",
                    originOffset, exceptionMsg, record.value());

            SeckillOrderMessage msg = JSONUtil.toBean(record.value(), SeckillOrderMessage.class);
            if (msg == null || msg.getOrderId() == null || msg.getVoucherId() == null || msg.getUserId() == null) {
                log.error("【DLT 告警】消息格式损坏，无法自动回滚，请人工核查 payload={}", record.value());
                return;
            }

            // 【核心防误回滚检查】先反查 MySQL 确认订单真的没落库！
            // 【为什么必须先查库】防止一种极端情况：数据库其实早就提交成功了，但 ACK 之前网络闪断或后续代码抛异常导致进了 DLT；
            //   如果盲目回补 Redis，就会把卖出去的库存又加回去，引发超卖！
            boolean existsInDb = voucherOrderService.existsOrder(msg.getOrderId(), msg.getUserId(), msg.getVoucherId());
            if (existsInDb) {
                log.warn("【DLT 处理】反查 MySQL 发现订单已落库，跳过 Redis 回滚，orderId={}", msg.getOrderId());
                return;
            }

            // 确认未落库 -> 执行 Redis 回滚脚本（INCRBY stock +1 且 SREM order userId）
            voucherOrderService.rollbackRedisSeckill(msg.getVoucherId(), msg.getUserId());
            log.warn("【DLT 补偿完成】已回补 Redis 库存并清理用户已购标记，orderId={}, userId={}, voucherId={}",
                    msg.getOrderId(), msg.getUserId(), msg.getVoucherId());
        } catch (Exception ex) {
            // 兜底捕获，绝不让 DLT 消费者把异常抛回全局 ErrorHandler 形成死信死循环
            log.error("【DLT 严重异常】死信补偿执行失败，需人工介入排查！payload={}", record.value(), ex);
        } finally {
            // 无论补偿成功还是记录了严重人工告警，均签收 DLT 位移，避免卡死死信队列
            ack.acknowledge();
        }
    }
}