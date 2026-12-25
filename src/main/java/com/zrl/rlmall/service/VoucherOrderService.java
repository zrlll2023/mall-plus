package com.zrl.rlmall.service;

import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.VoucherOrder;
import com.baomidou.mybatisplus.spring.service.IService;

public interface VoucherOrderService extends IService<VoucherOrder> {

    Result seckillVoucher(Long voucherId);

    void createVoucherOrder(VoucherOrder voucherOrder);

    // 生产者失败回调 DLT 消费者回滚 Redis
    void rollbackRedisSeckill(Long voucherId, Long userId);

    // DLT 消费者回滚前反查 MySQL
    boolean existsOrder(Long orderId, Long userId, Long voucherId);

    /**
     * 系统超时自动取消未支付订单（无 UserHolder 依赖），CAS 关单成功后回补 MySQL 与 Redis 库存。
     *
     * @param orderId   订单 ID
     * @param voucherId 秒杀优惠券 ID
     * @param userId    下单用户 ID
     */
    void cancelTimeoutOrder(Long orderId, Long voucherId, Long userId);

    /**
     * 模拟支付本人未支付订单（CAS：1 -> 2）。
     *
     * @param orderId 订单 ID
     * @param payType 支付方式（1：余额支付；2：支付宝；3：微信）
     * @return 支付结果
     */
    Result payOrder(Long orderId, Integer payType);

    /**
     * 系统级订单支付入账（无 UserHolder 依赖，CAS：1 -> 2）。
     * <p>
     * 供第三方支付异步回调与延迟队列主动查单兜底调用，仅当原状态为未支付（1）时推进为已支付（2）。
     *
     * @param orderId 业务订单 ID
     * @param payType 支付方式（1：余额/模拟；2：支付宝；3：微信）
     * @param payTime 支付成功时间（为空时默认当前时间）
     * @return {@code true} 表示本次 CAS 更新成功，{@code false} 表示订单状态已变更
     */
    boolean markOrderPaid(Long orderId, Integer payType, java.time.LocalDateTime payTime);

    /**
     * 核销本人已支付的代金券订单（CAS：2 -> 3）。
     *
     * @param orderId 订单 ID
     * @return 核销结果
     */
    Result useVoucherOrder(Long orderId);

    /**
     * 查询当前登录用户的指定订单详情。
     *
     * @param orderId 订单 ID
     * @return 订单详情结果
     */
    Result queryOrderById(Long orderId);
}
