package com.zrl.rlmall.pay.channel;

import com.zrl.rlmall.pay.dto.PayOrderStatusVO;

/**
 * 统一支付策略接口。
 * <p>
 * 各支付渠道实现类通过 {@code @Service("<channelCode>")} 注册为 Spring Bean，
 * 由 {@code Map<String, IPayService>} 自动完成零 {@code if-else} 策略路由。
 */
public interface IPayService {

    /**
     * 向第三方支付渠道发起扫码预下单，获取二维码链接。
     *
     * @param title      订单标题
     * @param payOrderNo 商户支付单号（全局唯一）
     * @param amount     支付金额，单位：分
     * @return 第三方扫码支付链接（{@code qrCodeUrl}）
     */
    String createPrepayOrder(String title, String payOrderNo, Long amount);

    /**
     * 向第三方支付渠道主动查询支付单最新状态。
     *
     * @param payOrderNo 商户支付单号
     * @return 统一封装的支付状态结果
     */
    PayOrderStatusVO queryPayOrderStatus(String payOrderNo);

    /**
     * 向第三方支付渠道发起退款申请（预留能力，供后续退款链路扩展）。
     *
     * @param payOrderNo    原商户支付单号
     * @param refundOrderNo 商户退款单号
     * @param refundAmount  本次退款金额，单位：分
     * @param totalAmount   原订单总金额，单位：分
     * @return {@code true} 表示退款受理或退款成功
     */
    boolean refundOrder(String payOrderNo, String refundOrderNo, Long refundAmount, Long totalAmount);

    /**
     * 向第三方支付渠道查询指定退款单的处理状态（预留能力）。
     *
     * @param payOrderNo    原商户支付单号
     * @param refundOrderNo 商户退款单号
     * @return 退款状态描述
     */
    String queryRefundStatus(String payOrderNo, String refundOrderNo);
}
