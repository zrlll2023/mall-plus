package com.zrl.rlmall.mq;

import com.zrl.rlmall.service.VoucherOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * 秒杀订单错误恢复队列消费者。
 * <p>
 * 监听本地重试耗尽后由 {@code RepublishMessageRecoverer} 转发至 {@code error.rlmall.queue} 的失败消息：
 * 回补 Redis 前必须先调用 {@link VoucherOrderService#existsOrder} 反查 MySQL，
 * 仅在确认数据库未落单时才执行幂等回补脚本，避免对已落库订单误回补引发超卖。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillOrderErrorConsumer {

    private final VoucherOrderService voucherOrderService;

    /**
     * 消费进入错误恢复队列的秒杀下单失败消息，按 MySQL 反查结果决定是否回补 Redis。
     *
     * @param message 消费失败的秒杀下单消息体
     */
    @RabbitListener(queues = MqConstants.Queue.ERROR_QUEUE)
    public void onSeckillOrderError(SeckillOrderMessage message) {
        Long orderId = message.getOrderId();
        Long userId = message.getUserId();
        Long voucherId = message.getVoucherId();

        // 1. 回补前反查 MySQL，确认该订单（或同用户同券订单）是否已经实际落库
        boolean exists = voucherOrderService.existsOrder(orderId, userId, voucherId);
        if (exists) {
            // 2. 数据库已有记录，仅输出告警日志，绝不误回补 Redis 库存与一人一单资格
            log.error("错误队列反查发现订单已落库，跳过 Redis 回补（请人工核查原异常），orderId={}，userId={}，voucherId={}",
                    orderId, userId, voucherId);
            return;
        }

        // 3. 确认 MySQL 未落库，执行 seckill_rollback.lua 幂等回补 Redis 库存与已购集合，防止少卖
        log.warn("错误队列反查确认订单未落库，开始回补 Redis 库存与已购集合，orderId={}，userId={}，voucherId={}",
                orderId, userId, voucherId);
        voucherOrderService.rollbackRedisSeckill(voucherId, userId);
    }
}
