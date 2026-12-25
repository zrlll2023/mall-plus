package com.zrl.rlmall.mq;

import com.zrl.rlmall.dto.OrderDelayQueryDTO;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.pay.service.PayOrderService;
import com.zrl.rlmall.service.VoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.ExchangeTypes;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;

/**
 * 订单 30 分钟阶梯延迟关单 RabbitMQ 消费者。
 * <p>
 * 监听延迟交换机 {@code rlmall.delay.topic} 路由到期的巡检消息：
 * 订单已支付或已关闭则立即早停；仍为未支付且存在剩余阶梯时弹出下一级延迟重新投递并立即返回；
 * 全部阶梯耗尽仍未支付时调用无 {@code UserHolder} 依赖的 CAS 关单方法释放 MySQL 与 Redis 库存。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderDelayCloseConsumer {

    /** 订单未支付状态码 */
    private static final int ORDER_STATUS_UNPAID = 1;

    private final VoucherOrderService voucherOrderService;
    private final PayOrderService payOrderService;
    private final RabbitMqHelper rabbitMqHelper;

    /**
     * 消费到期延迟巡检消息，按订单最新状态决定早停、继续阶梯重投或执行超时关单。
     *
     * @param dto 订单延迟巡检消息体
     */
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(name = MqConstants.Queue.ORDER_DELAY_QUEUE, durable = "true"),
            exchange = @Exchange(
                    name = MqConstants.Exchange.ORDER_DELAY_EXCHANGE,
                    type = ExchangeTypes.TOPIC,
                    delayed = "true",
                    durable = "true"
            ),
            key = MqConstants.Key.ORDER_DELAY_KEY
    ))
    public void onOrderDelayCheck(OrderDelayQueryDTO dto) {
        // 1. 查询订单最新状态，不存在或已非“未支付”状态则直接早停
        VoucherOrder order = voucherOrderService.getById(dto.getOrderId());
        if (order == null || !Objects.equals(order.getStatus(), ORDER_STATUS_UNPAID)) {
            log.info("订单不存在或状态已非未支付，停止延迟巡检，orderId={}，status={}",
                    dto.getOrderId(), order == null ? null : order.getStatus());
            return;
        }

        // 2. 主动调用第三方支付查单接口兜底：若已支付则同步入账并立即早停，防止回调丢失导致误关单
        if (payOrderService.queryAndSyncPayResult(order.getId())) {
            log.info("延迟巡检主动查单命中已支付，已补齐订单状态并停止巡检，orderId={}", order.getId());
            return;
        }

        // 3. 若仍有剩余阶梯延迟，弹出下一级间隔重新投递并立即 return（防止穿透到关单逻辑）
        if (dto.hasNextDelay()) {
            long nextDelay = dto.removeFirst();
            rabbitMqHelper.sendDelayMessage(
                    MqConstants.Exchange.ORDER_DELAY_EXCHANGE,
                    MqConstants.Key.ORDER_DELAY_KEY,
                    dto,
                    Duration.ofMillis(nextDelay)
            );
            log.info("订单仍未支付，投递下一级延迟巡检，orderId={}，nextDelayMs={}，remainingSteps={}",
                    order.getId(), nextDelay, dto.getDelayMillis().size());
            return;
        }

        // 3. 全部阶梯耗时已满仍未支付，执行系统超时关单与双库存回补
        log.info("订单超时未支付，触发系统自动关单，orderId={}，voucherId={}，userId={}",
                order.getId(), order.getVoucherId(), order.getUserId());
        voucherOrderService.cancelTimeoutOrder(order.getId(), order.getVoucherId(), order.getUserId());
    }
}
