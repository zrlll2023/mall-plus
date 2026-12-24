package com.zrl.rlmall.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.lock.Lock;
import com.zrl.rlmall.lock.LockStrategy;
import com.zrl.rlmall.mapper.VoucherOrderMapper;
import com.zrl.rlmall.mq.MqConstants;
import com.zrl.rlmall.mq.RabbitMqHelper;
import com.zrl.rlmall.mq.SeckillOrderMessage;
import com.zrl.rlmall.service.SeckillVoucherService;
import com.zrl.rlmall.service.VoucherOrderService;
import com.zrl.rlmall.utils.RedisConstants;
import com.zrl.rlmall.utils.RedisIdWorker;
import com.zrl.rlmall.utils.UserHolder;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;

/**
 * 秒杀优惠券订单服务实现类。
 * <p>
 * 采用“Redis Lua 原子预扣库存 + RabbitMQ 异步削峰落库 + 投递/消费异常幂等回补 Redis”架构，
 * 替代早期的 JVM 内存阻塞队列，兼顾高并发削峰与故障自愈能力。
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements VoucherOrderService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private SeckillVoucherService seckillVoucherService;

    @Resource
    private RedisIdWorker redisIdWorker;

    @Resource
    private RabbitMqHelper rabbitMqHelper;

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private static final DefaultRedisScript<Long> SECKILL_ROLLBACK_SCRIPT;
    static {
        SECKILL_ROLLBACK_SCRIPT = new DefaultRedisScript<>();
        SECKILL_ROLLBACK_SCRIPT.setLocation(new ClassPathResource("seckill_rollback.lua"));
        SECKILL_ROLLBACK_SCRIPT.setResultType(Long.class);
    }

    /**
     * 发起秒杀优惠券下单请求。
     * <p>
     * 在 Redis 侧通过 {@code seckill.lua} 原子校验库存与一人一单资格并预扣库存，
     * 通过后发送异步下单消息至 RabbitMQ 立即返回订单号；若 MQ 投递异常则立即幂等回补 Redis，
     * 并返回友好降级提示。
     *
     * @param voucherId 秒杀优惠券 ID
     * @return 下单结果（成功时返回全局唯一订单号）
     */
    @Override
    public Result seckillVoucher(Long voucherId) {
        // 1. 获取当前登录用户并执行 seckill.lua 原子校验库存、一人一单与预扣 Redis 库存
        Long userId = UserHolder.getUser().getId();
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString()
        );

        // 2. 校验 Lua 返回结果：0 表示有购买资格，1 表示库存不足，2 表示重复下单
        int r = result == null ? 1 : result.intValue();
        if (r != 0) {
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }

        // 3. 生成全局唯一订单 ID 并封装秒杀异步下单消息
        long orderId = redisIdWorker.nextId("order");
        SeckillOrderMessage message = new SeckillOrderMessage(orderId, userId, voucherId);

        // 4. 发送消息至 RabbitMQ；若投递异常立即回补 Redis 库存与已购集合，并返回友好失败提示
        try {
            rabbitMqHelper.send(
                    MqConstants.Exchange.SECKILL_EXCHANGE,
                    MqConstants.Key.SECKILL_ORDER_KEY,
                    message
            );
        } catch (Exception e) {
            log.error("发送秒杀下单消息失败，立即回补 Redis，orderId={}，userId={}，voucherId={}",
                    orderId, userId, voucherId, e);
            rollbackRedisSeckill(voucherId, userId);
            return Result.fail("下单繁忙，请稍后再试");
        }

        // 5. 投递成功，直接向前端返回订单 ID，由 RabbitMQ 消费者异步落库
        return Result.ok(orderId);
    }

    /**
     * 幂等回补 Redis 秒杀库存与一人一单已购集合。
     * <p>
     * 底层脚本先执行 {@code SREM} 移除已购记录，仅当移除成功时才将库存 {@code +1}，
     * 防止重复补偿导致库存凭空增加引发超卖。
     *
     * @param voucherId 秒杀优惠券 ID
     * @param userId    用户 ID
     */
    @Override
    public void rollbackRedisSeckill(Long voucherId, Long userId) {
        Long rolledBack = stringRedisTemplate.execute(
                SECKILL_ROLLBACK_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString()
        );
        log.info("执行 Redis 秒杀回滚脚本完成，voucherId={}，userId={}，rolledBack={}",
                voucherId, userId, rolledBack);
    }

    /**
     * 反查 MySQL 确认指定订单（或同一用户的同券订单）是否已成功落库。
     * <p>
     * 供错误队列消费者在回补 Redis 前执行二次确认，避免对已落库订单误回补库存。
     *
     * @param orderId   订单 ID
     * @param userId    用户 ID
     * @param voucherId 秒杀优惠券 ID
     * @return {@code true} 表示数据库中已存在对应订单，{@code false} 表示未落库
     */
    @Override
    public boolean existsOrder(Long orderId, Long userId, Long voucherId) {
        return query()
                .eq("id", orderId)
                .or(w -> w.eq("user_id", userId).eq("voucher_id", voucherId))
                .count() > 0;
    }

    /**
     * 消费端异步落库秒杀订单并扣减 MySQL 库存。
     * <p>
     * 使用声明式 {@link Lock} 按“用户 + 优惠券”维度互斥（避免同用户并发抢不同券互相阻塞），
     * 抢锁超时后抛出异常交由 RabbitMQ 本地重试（杜绝 {@code SKIP_FAST} 静默 ACK 丢单）；
     * 依靠数据库主键与唯一联合索引 {@code uk_user_voucher} 兜底防重，
     * 同时采用 {@code stock > 0} 乐观锁 CAS 守住 MySQL 不超卖底线。
     *
     * @param voucherOrder 待创建的秒杀订单
     */
    @Override
    @Lock(
            name = RedisConstants.LOCK_ORDER_KEY + "#{voucherOrder.userId}:#{voucherOrder.voucherId}",
            lockStrategy = LockStrategy.FAIL_AFTER_RETRY_TIMEOUT,
            failMsg = "订单处理并发冲突，等待重试"
    )
    @Transactional(rollbackFor = Exception.class)
    public void createVoucherOrder(VoucherOrder voucherOrder) {
        // 1. 先插入订单（依靠主键 id + 唯一联合索引 uk_user_voucher 兜底防重与消费幂等）
        // 若触发重复键冲突，Spring DataAccess 会将其翻译为 DuplicateKeyException 抛给外层消费者做幂等 ACK
        save(voucherOrder);

        // 2. MySQL 乐观锁扣减库存（where voucher_id = ? and stock > 0）
        // 防极端情况下 Redis 与 MySQL 数据漂移导致数据库出现负库存，守住财务底线
        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId())
                .gt("stock", 0)
                .update();

        if (!success) {
            throw new IllegalStateException("MySQL 库存不足，事务回滚，voucherId=" + voucherOrder.getVoucherId());
        }
    }
}
