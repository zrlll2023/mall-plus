package com.zrl.rlmall.mq;

import com.zrl.rlmall.dto.OrderDelayQueryDTO;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.service.VoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.ExchangeTypes;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 秒杀下单 RabbitMQ 消费者。
 * <p>
 * 监听 {@code seckill.order.queue} 执行异步落库与 MySQL 库存扣减：
 * 落库成功后立即投递首级阶梯延迟巡检消息用于 30 分钟超时关单；
 * 遇到 {@link DuplicateKeyException} 时按幂等重复消费直接跳过 ACK；
 * 其他异常向外抛出，交由 Spring AMQP 本地重试 3 次，耗尽后转发至 {@code error.rlmall.queue}。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillOrderConsumer {

    private final VoucherOrderService voucherOrderService;
    private final RabbitMqHelper rabbitMqHelper;
    private final OrderDelayProperties orderDelayProperties;

    /**
     * 消费秒杀下单消息并调用业务服务落库，成功后投递首条阶梯延迟关单消息。
     *
     * @param message 秒杀下单消息体
     */
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(name = MqConstants.Queue.SECKILL_ORDER_QUEUE, durable = "true"),
            exchange = @Exchange(
                    name = MqConstants.Exchange.SECKILL_EXCHANGE,
                    type = ExchangeTypes.TOPIC,
                    durable = "true"
            ),
            key = MqConstants.Key.SECKILL_ORDER_KEY
    ))
    public void onSeckillOrder(SeckillOrderMessage message) {
        // 1. 组装秒杀订单实体
        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(message.getOrderId());
        voucherOrder.setUserId(message.getUserId());
        voucherOrder.setVoucherId(message.getVoucherId());

        // 2. 通过 Spring 代理调用 createVoucherOrder，触发 @Lock -> @Transactional 完整切面链路
        try {
            voucherOrderService.createVoucherOrder(voucherOrder);
            log.info("秒杀订单消费落库成功，orderId={}，userId={}，voucherId={}",
                    message.getOrderId(), message.getUserId(), message.getVoucherId());
        } catch (DuplicateKeyException e) {
            // 3. 命中主键或 uk_user_voucher_active 唯一约束说明该单已落库，幂等吞掉直接 ACK，不触发无效重试
            log.warn("秒杀订单重复消费，幂等忽略，orderId={}，userId={}，voucherId={}",
                    message.getOrderId(), message.getUserId(), message.getVoucherId());
            return;
        }

        // 4. 订单落库成功后，初始化阶梯延迟队列并投递首级延迟巡检消息
        OrderDelayQueryDTO delayDto = OrderDelayQueryDTO.init(
                message.getOrderId(),
                orderDelayProperties.getDelayMillis()
        );
        if (delayDto.hasNextDelay()) {
            long firstDelay = delayDto.removeFirst();
            rabbitMqHelper.sendDelayMessage(
                    MqConstants.Exchange.ORDER_DELAY_EXCHANGE,
                    MqConstants.Key.ORDER_DELAY_KEY,
                    delayDto,
                    Duration.ofMillis(firstDelay)
            );
            log.info("已投递订单首级延迟巡检消息，orderId={}，firstDelayMs={}，remainingSteps={}",
                    message.getOrderId(), firstDelay, delayDto.getDelayMillis().size());
        }
    }
}
