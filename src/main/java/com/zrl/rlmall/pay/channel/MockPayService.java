package com.zrl.rlmall.pay.channel;

import com.zrl.rlmall.pay.dto.PayOrderStatusVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地开发与测试环境专用的模拟支付通道（Bean 名称 {@code mockPay}）。
 * <p>
 * 仅在 {@code rlmall.pay.mock.enabled=true} 时启用，用于在无支付宝沙箱密钥或无公网内网穿透时，
 * 零外部依赖地端到端验证“预下单 → 3 秒防重 → 回调入账 / 延迟队列主动查单兜底”全链路。
 */
@Slf4j
@Service("mockPay")
@ConditionalOnProperty(prefix = "rlmall.pay.mock", name = "enabled", havingValue = "true")
public class MockPayService implements IPayService {

    /** 内存中维护的模拟第三方支付单状态表（key = payOrderNo） */
    private final Map<String, PayOrderStatusVO> mockOrderStore = new ConcurrentHashMap<>();

    /**
     * 生成模拟扫码链接并在内存中初始化为待支付状态。
     *
     * @param title      订单标题
     * @param payOrderNo 商户支付单号
     * @param amount     支付金额（分）
     * @return 模拟扫码支付链接
     */
    @Override
    public String createPrepayOrder(String title, String payOrderNo, Long amount) {
        // 1. 记录模拟支付单为待支付态
        mockOrderStore.put(payOrderNo, PayOrderStatusVO.builder()
                .paid(false)
                .closed(false)
                .payOrderNo(payOrderNo)
                .tradeState("WAIT_BUYER_PAY")
                .amount(amount)
                .msg("等待模拟付款")
                .build());
        // 2. 返回模拟扫码链接
        String qrCodeUrl = "mock://pay.rlmall.local/qr/" + payOrderNo;
        log.info("MockPay 预下单成功，payOrderNo={}，amount={}，qrCodeUrl={}", payOrderNo, amount, qrCodeUrl);
        return qrCodeUrl;
    }

    /**
     * 查询模拟支付单的当前状态。
     *
     * @param payOrderNo 商户支付单号
     * @return 统一支付状态结果
     */
    @Override
    public PayOrderStatusVO queryPayOrderStatus(String payOrderNo) {
        return mockOrderStore.getOrDefault(payOrderNo, PayOrderStatusVO.builder()
                .paid(false)
                .closed(false)
                .payOrderNo(payOrderNo)
                .tradeState("NOT_FOUND")
                .msg("模拟支付单不存在")
                .build());
    }

    /**
     * 模拟退款受理成功。
     */
    @Override
    public boolean refundOrder(String payOrderNo, String refundOrderNo, Long refundAmount, Long totalAmount) {
        log.info("MockPay 退款成功，payOrderNo={}，refundOrderNo={}，refundAmount={}",
                payOrderNo, refundOrderNo, refundAmount);
        return true;
    }

    /**
     * 模拟查询退款状态。
     */
    @Override
    public String queryRefundStatus(String payOrderNo, String refundOrderNo) {
        return "REFUND_SUCCESS";
    }

    /**
     * 将指定模拟支付单标记为“第三方已付款”（用于本地模拟回调丢包后测试延迟队列主动查单兜底）。
     *
     * @param payOrderNo 商户支付单号
     * @param amount     实付金额（分）
     */
    public void markMockPaid(String payOrderNo, Long amount) {
        mockOrderStore.put(payOrderNo, PayOrderStatusVO.builder()
                .paid(true)
                .closed(false)
                .payOrderNo(payOrderNo)
                .tradeState("TRADE_SUCCESS")
                .amount(amount)
                .paySuccessTime(LocalDateTime.now())
                .msg("模拟付款成功")
                .build());
        log.info("MockPay 已将支付单标记为已付款，payOrderNo={}，amount={}", payOrderNo, amount);
    }
}
