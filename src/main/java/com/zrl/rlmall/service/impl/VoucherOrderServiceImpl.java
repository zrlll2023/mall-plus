package com.zrl.rlmall.service.impl;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.lock.Lock;
import com.zrl.rlmall.lock.LockStrategy;
import com.zrl.rlmall.mapper.VoucherOrderMapper;
import com.zrl.rlmall.mq.MqConstants;
import com.zrl.rlmall.mq.RabbitMqHelper;
import com.zrl.rlmall.mq.SeckillOrderMessage;
import com.zrl.rlmall.pay.entity.PayOrder;
import com.zrl.rlmall.pay.enums.PayOrderStatusEnum;
import com.zrl.rlmall.pay.mapper.PayOrderMapper;
import com.zrl.rlmall.service.SeckillVoucherService;
import com.zrl.rlmall.service.VoucherOrderService;
import com.zrl.rlmall.utils.RedisConstants;
import com.zrl.rlmall.utils.RedisIdWorker;
import com.zrl.rlmall.utils.UserHolder;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;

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

    @Autowired(required = false)
    private PayOrderMapper payOrderMapper;

    private static final int ORDER_STATUS_UNPAID = 1;
    private static final int ORDER_STATUS_PAID = 2;
    private static final int ORDER_STATUS_USED = 3;
    private static final int ORDER_STATUS_CANCELED = 4;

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
     * 反查 MySQL 确认指定订单（或同一用户的同券活跃订单）是否已成功落库。
     * <p>
     * 供错误队列消费者在回补 Redis 前执行二次确认，避免对已落库订单误回补库存；
     * 排除历史已取消（{@code status = 4}）订单，避免干扰取消后再次抢购时的反查语义。
     *
     * @param orderId   订单 ID
     * @param userId    用户 ID
     * @param voucherId 秒杀优惠券 ID
     * @return {@code true} 表示数据库中已存在对应有效订单，{@code false} 表示未落库
     */
    @Override
    public boolean existsOrder(Long orderId, Long userId, Long voucherId) {
        return query()
                .eq("id", orderId)
                .or(w -> w.eq("user_id", userId)
                        .eq("voucher_id", voucherId)
                        .ne("status", ORDER_STATUS_CANCELED))
                .count() > 0;
    }

    /**
     * 消费端异步落库秒杀订单并扣减 MySQL 库存。
     * <p>
     * 使用声明式 {@link Lock} 按“用户 + 优惠券”维度互斥（避免同用户并发抢不同券互相阻塞），
     * 抢锁超时后抛出异常交由 RabbitMQ 本地重试（杜绝 {@code SKIP_FAST} 静默 ACK 丢单）；
     * 依靠数据库主键与活跃态唯一联合索引 {@code uk_user_voucher_active} 兜底防重，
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
        // 1. 先插入订单（依靠主键 id + 活跃态唯一联合索引 uk_user_voucher_active 兜底防重与消费幂等）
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

    /**
     * 系统超时自动取消未支付订单（无 {@code UserHolder} 依赖），并执行双库存回补。
     * <p>
     * 通过数据库乐观锁 CAS（{@code WHERE id = ? AND status = 1}）确保与并发支付严格互斥；
     * 仅当关单成功时才回补 MySQL 秒杀库存，并通过事务提交后钩子回补 Redis 库存与已购集合，
     * 防止 MySQL 事务回滚导致 Redis 多加库存。
     *
     * @param orderId   订单 ID
     * @param voucherId 秒杀优惠券 ID
     * @param userId    下单用户 ID
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancelTimeoutOrder(Long orderId, Long voucherId, Long userId) {
        // 1. 状态机 CAS：仅当原状态为 1（未支付）才允许更新为 4（已取消）
        boolean closed = lambdaUpdate()
                .set(VoucherOrder::getStatus, ORDER_STATUS_CANCELED)
                .set(VoucherOrder::getUpdateTime, LocalDateTime.now())
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getStatus, ORDER_STATUS_UNPAID)
                .update();
        if (!closed) {
            log.info("订单状态已变更，跳过超时关单，orderId={}", orderId);
            return;
        }

        // 2. 回补 MySQL 秒杀库存，并联动 CAS 关闭关联支付单（0/1 -> 2），防止超时后迟到回调导致双表状态分裂
        seckillVoucherService.update()
                .setSql("stock = stock + 1")
                .eq("voucher_id", voucherId)
                .update();
        if (payOrderMapper != null) {
            payOrderMapper.update(null, new LambdaUpdateWrapper<PayOrder>()
                    .set(PayOrder::getStatus, PayOrderStatusEnum.TRADE_CLOSED.getValue())
                    .set(PayOrder::getUpdateTime, LocalDateTime.now())
                    .eq(PayOrder::getBizOrderNo, orderId)
                    .in(PayOrder::getStatus, Arrays.asList(
                            PayOrderStatusEnum.NOT_COMMIT.getValue(),
                            PayOrderStatusEnum.WAIT_BUYER_PAY.getValue())));
        }

        // 3. 在 MySQL 事务提交后再执行 Redis 幂等回补，避免事务回滚引发 Redis 虚增库存
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    rollbackRedisSeckill(voucherId, userId);
                }
            });
        } else {
            rollbackRedisSeckill(voucherId, userId);
        }
        log.info("订单超时关单成功并已登记回补双库存，orderId={}，voucherId={}，userId={}",
                orderId, voucherId, userId);
    }

    /**
     * 模拟支付当前用户的未支付订单（CAS：1 -> 2）。
     *
     * @param orderId 订单 ID
     * @param payType 支付方式（1：余额支付；2：支付宝；3：微信）
     * @return 支付结果
     */
    @Override
    public Result payOrder(Long orderId, Integer payType) {
        // 1. 校验支付方式合法性（1：余额支付；2：支付宝；3：微信）
        if (payType == null || payType < 1 || payType > 3) {
            return Result.fail("不支持的支付方式");
        }

        // 2. 执行数据库乐观锁 CAS：仅允许订单本人将未支付（1）订单推进至已支付（2）
        Long userId = UserHolder.getUser().getId();
        LocalDateTime now = LocalDateTime.now();
        boolean paid = lambdaUpdate()
                .set(VoucherOrder::getStatus, ORDER_STATUS_PAID)
                .set(VoucherOrder::getPayType, payType)
                .set(VoucherOrder::getPayTime, now)
                .set(VoucherOrder::getUpdateTime, now)
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getUserId, userId)
                .eq(VoucherOrder::getStatus, ORDER_STATUS_UNPAID)
                .update();
        if (paid) {
            return Result.ok();
        }

        // 3. CAS 未命中时查询订单现状，返回精准业务提示
        VoucherOrder order = lambdaQuery()
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getUserId, userId)
                .one();
        if (order == null) {
            return Result.fail("订单不存在");
        }
        if (Objects.equals(order.getStatus(), ORDER_STATUS_PAID)) {
            return Result.fail("订单已支付，请勿重复支付");
        }
        if (Objects.equals(order.getStatus(), ORDER_STATUS_CANCELED)) {
            return Result.fail("订单已超时取消，无法支付");
        }
        return Result.fail("当前订单状态不允许支付");
    }

    /**
     * 系统级订单支付入账（无 {@code UserHolder} 依赖，CAS：1 -> 2）。
     * <p>
     * 供第三方支付异步回调（{@code /notify/**}）与延迟队列主动查单兜底调用，
     * 依靠数据库乐观锁 {@code WHERE id = ? AND status = 1} 保证与并发超时关单严格互斥。
     *
     * @param orderId 业务订单 ID
     * @param payType 支付方式（1：余额/模拟；2：支付宝；3：微信）
     * @param payTime 支付成功时间（为空时取当前时间）
     * @return {@code true} 表示本次 CAS 入账成功，{@code false} 表示订单已非未支付态
     */
    @Override
    public boolean markOrderPaid(Long orderId, Integer payType, LocalDateTime payTime) {
        LocalDateTime effectivePayTime = payTime == null ? LocalDateTime.now() : payTime;
        return lambdaUpdate()
                .set(VoucherOrder::getStatus, ORDER_STATUS_PAID)
                .set(VoucherOrder::getPayType, payType)
                .set(VoucherOrder::getPayTime, effectivePayTime)
                .set(VoucherOrder::getUpdateTime, LocalDateTime.now())
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getStatus, ORDER_STATUS_UNPAID)
                .update();
    }

    /**
     * 核销当前用户已支付的代金券订单（CAS：2 -> 3）。
     *
     * @param orderId 订单 ID
     * @return 核销结果
     */
    @Override
    public Result useVoucherOrder(Long orderId) {
        // 1. 执行数据库乐观锁 CAS：仅允许订单本人将已支付（2）订单推进至已核销（3）
        Long userId = UserHolder.getUser().getId();
        LocalDateTime now = LocalDateTime.now();
        boolean used = lambdaUpdate()
                .set(VoucherOrder::getStatus, ORDER_STATUS_USED)
                .set(VoucherOrder::getUseTime, now)
                .set(VoucherOrder::getUpdateTime, now)
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getUserId, userId)
                .eq(VoucherOrder::getStatus, ORDER_STATUS_PAID)
                .update();
        if (used) {
            return Result.ok();
        }

        // 2. CAS 未命中时查询订单现状，返回精准业务提示
        VoucherOrder order = lambdaQuery()
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getUserId, userId)
                .one();
        if (order == null) {
            return Result.fail("订单不存在");
        }
        if (Objects.equals(order.getStatus(), ORDER_STATUS_UNPAID)) {
            return Result.fail("订单尚未支付，无法核销");
        }
        if (Objects.equals(order.getStatus(), ORDER_STATUS_USED)) {
            return Result.fail("代金券已核销，请勿重复核销");
        }
        if (Objects.equals(order.getStatus(), ORDER_STATUS_CANCELED)) {
            return Result.fail("订单已取消，无法核销");
        }
        return Result.fail("当前订单状态不允许核销");
    }

    /**
     * 查询当前登录用户的指定订单详情。
     *
     * @param orderId 订单 ID
     * @return 订单详情结果
     */
    @Override
    public Result queryOrderById(Long orderId) {
        // 1. 按订单 ID 与当前用户 ID 查询，防止越权访问他人订单
        Long userId = UserHolder.getUser().getId();
        VoucherOrder order = lambdaQuery()
                .eq(VoucherOrder::getId, orderId)
                .eq(VoucherOrder::getUserId, userId)
                .one();
        if (order == null) {
            return Result.fail("订单不存在");
        }
        return Result.ok(order);
    }
}
