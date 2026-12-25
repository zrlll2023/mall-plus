package com.zrl.rlmall.pay.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.zrl.rlmall.pay.entity.PayOrder;

import java.time.LocalDateTime;

/**
 * 统一支付流水与策略编排服务接口。
 */
public interface PayOrderService extends IService<PayOrder> {

    /**
     * 发起统一支付预下单并返回第三方扫码支付链接。
     * <p>
     * 内部通过声明式分布式锁实现 3 秒防重，并支持同渠道二维码复用与未支付前切换支付渠道。
     *
     * @param orderId        业务订单 ID（{@code tb_voucher_order.id}）
     * @param payChannelCode 支付渠道编码（{@code aliPay} / {@code wxPay} / {@code mockPay}）
     * @return 第三方扫码支付链接（{@code qrCodeUrl}）
     */
    String applyPayOrder(Long orderId, String payChannelCode);

    /**
     * 处理支付成功通知（金额核对 + 支付单与业务订单同事务两步 CAS 入账）。
     *
     * @param payOrderNo     商户支付单号
     * @param paidAmountFen  第三方确认的实付金额（分），非空时严格校验与本地支付单金额一致
     * @param channelCode    支付渠道编码
     * @param paySuccessTime 支付成功时间
     * @return {@code true} 表示支付单已成功入账或此前已完成幂等入账
     */
    boolean handlePaySuccess(String payOrderNo, Long paidAmountFen, String channelCode, LocalDateTime paySuccessTime);

    /**
     * 主动向第三方渠道查询指定业务订单的支付结果，若已支付则同步补齐支付单与业务订单状态。
     * <p>
     * 供 06 阶段阶梯延迟队列兜底查单与前端主动查单接口复用（无 {@code UserHolder} 依赖）。
     *
     * @param bizOrderNo 业务订单 ID
     * @return {@code true} 表示已确认支付成功，{@code false} 表示尚未支付或尚未生成支付单
     */
    boolean queryAndSyncPayResult(Long bizOrderNo);

    /**
     * 查询当前登录用户指定业务订单的最新支付单信息（若仍待支付会触发一次主动查单同步）。
     *
     * @param bizOrderNo 业务订单 ID
     * @return 最新支付单实体
     */
    PayOrder queryMyPayOrder(Long bizOrderNo);
}
