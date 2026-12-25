package com.zrl.rlmall.pay.channel;

import cn.hutool.core.util.StrUtil;
import com.alipay.easysdk.factory.Factory;
import com.alipay.easysdk.kernel.util.ResponseChecker;
import com.alipay.easysdk.payment.common.models.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.easysdk.payment.common.models.AlipayTradeQueryResponse;
import com.alipay.easysdk.payment.common.models.AlipayTradeRefundResponse;
import com.alipay.easysdk.payment.facetoface.models.AlipayTradePrecreateResponse;
import com.zrl.rlmall.exception.BizException;
import com.zrl.rlmall.pay.dto.PayOrderStatusVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;

/**
 * 支付宝当面付策略实现（基于支付宝 EasySDK，支持沙箱与生产环境）。
 * <p>
 * 仅在 {@code rlmall.pay.ali.enabled=true} 时注册为 Bean（名称 {@code aliPay}）。
 */
@Slf4j
@Service("aliPay")
@ConditionalOnProperty(prefix = "rlmall.pay.ali", name = "enabled", havingValue = "true")
public class AliPayService implements IPayService {

    private static final String TRADE_SUCCESS = "TRADE_SUCCESS";
    private static final String TRADE_FINISHED = "TRADE_FINISHED";
    private static final String TRADE_CLOSED = "TRADE_CLOSED";

    /**
     * 调用支付宝当面付 {@code preCreate} 接口生成扫码支付二维码链接。
     *
     * @param title      订单标题
     * @param payOrderNo 商户支付单号
     * @param amount     支付金额（分）
     * @return 支付宝扫码链接
     */
    @Override
    public String createPrepayOrder(String title, String payOrderNo, Long amount) {
        // 1. 将分转换为元（两位小数字符串）
        String totalAmountYuan = fenToYuan(amount);
        try {
            // 2. 调用支付宝当面付预下单接口
            AlipayTradePrecreateResponse response = Factory.Payment.FaceToFace()
                    .preCreate(title, payOrderNo, totalAmountYuan);
            if (!ResponseChecker.success(response) || StrUtil.isBlank(response.getQrCode())) {
                log.error("支付宝预下单失败，payOrderNo={}，code={}，subMsg={}",
                        payOrderNo, response.getCode(), response.getSubMsg());
                throw new BizException("支付宝预下单失败：" + response.getSubMsg());
            }
            // 3. 返回扫码二维码链接
            return response.getQrCode();
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("调用支付宝预下单异常，payOrderNo={}", payOrderNo, e);
            throw new BizException("调用支付宝预下单异常，请稍后重试", e);
        }
    }

    /**
     * 主动调用支付宝交易查询接口，将支付宝原始状态映射为统一 {@link PayOrderStatusVO}。
     *
     * @param payOrderNo 商户支付单号
     * @return 统一支付状态结果
     */
    @Override
    public PayOrderStatusVO queryPayOrderStatus(String payOrderNo) {
        try {
            // 1. 调用支付宝统一收单交易查询接口
            AlipayTradeQueryResponse response = Factory.Payment.Common().query(payOrderNo);
            if (!ResponseChecker.success(response)) {
                return PayOrderStatusVO.builder()
                        .paid(false)
                        .closed(false)
                        .payOrderNo(payOrderNo)
                        .tradeState(response.getSubCode())
                        .msg(response.getSubMsg())
                        .build();
            }

            // 2. 解析交易状态与实付金额
            String tradeStatus = response.getTradeStatus();
            boolean paid = TRADE_SUCCESS.equals(tradeStatus) || TRADE_FINISHED.equals(tradeStatus);
            boolean closed = TRADE_CLOSED.equals(tradeStatus);
            Long amountFen = StrUtil.isBlank(response.getTotalAmount())
                    ? null : yuanToFen(response.getTotalAmount());

            // 3. 返回统一状态模型
            return PayOrderStatusVO.builder()
                    .paid(paid)
                    .closed(closed)
                    .payOrderNo(payOrderNo)
                    .tradeState(tradeStatus)
                    .amount(amountFen)
                    .paySuccessTime(paid ? LocalDateTime.now() : null)
                    .msg(response.getMsg())
                    .build();
        } catch (Exception e) {
            log.error("查询支付宝订单状态异常，payOrderNo={}", payOrderNo, e);
            throw new BizException("查询支付宝订单状态异常", e);
        }
    }

    /**
     * 调用支付宝同步退款接口（预留能力）。
     */
    @Override
    public boolean refundOrder(String payOrderNo, String refundOrderNo, Long refundAmount, Long totalAmount) {
        try {
            AlipayTradeRefundResponse response = Factory.Payment.Common()
                    .optional("out_request_no", refundOrderNo)
                    .refund(payOrderNo, fenToYuan(refundAmount));
            return ResponseChecker.success(response);
        } catch (Exception e) {
            log.error("支付宝退款异常，payOrderNo={}，refundOrderNo={}", payOrderNo, refundOrderNo, e);
            throw new BizException("支付宝退款异常", e);
        }
    }

    /**
     * 查询支付宝退款状态（预留能力）。
     */
    @Override
    public String queryRefundStatus(String payOrderNo, String refundOrderNo) {
        try {
            AlipayTradeFastpayRefundQueryResponse response = Factory.Payment.Common()
                    .queryRefund(payOrderNo, refundOrderNo);
            return ResponseChecker.success(response) ? response.getRefundStatus() : response.getSubMsg();
        } catch (Exception e) {
            log.error("查询支付宝退款状态异常，payOrderNo={}，refundOrderNo={}", payOrderNo, refundOrderNo, e);
            throw new BizException("查询支付宝退款状态异常", e);
        }
    }

    private String fenToYuan(Long amountFen) {
        return BigDecimal.valueOf(amountFen)
                .movePointLeft(2)
                .setScale(2, RoundingMode.HALF_UP)
                .toPlainString();
    }

    private Long yuanToFen(String amountYuan) {
        return new BigDecimal(amountYuan)
                .movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP)
                .longValue();
    }
}
