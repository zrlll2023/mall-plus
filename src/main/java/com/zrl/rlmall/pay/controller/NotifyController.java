package com.zrl.rlmall.pay.controller;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.alipay.easysdk.factory.Factory;
import com.wechat.pay.contrib.apache.httpclient.notification.Notification;
import com.wechat.pay.contrib.apache.httpclient.notification.NotificationHandler;
import com.wechat.pay.contrib.apache.httpclient.notification.NotificationRequest;
import com.zrl.rlmall.pay.channel.MockPayService;
import com.zrl.rlmall.pay.enums.PayChannelEnum;
import com.zrl.rlmall.pay.service.PayOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 第三方支付异步回调（Webhook）统一入口控制器。
 * <p>
 * 路径 {@code /notify/**} 已在 {@link com.zrl.rlmall.config.MvcConfig} 中放行无需登录态，
 * 严禁将返回值包装为 {@link com.zrl.rlmall.dto.Result}，必须严格遵循各支付平台要求的原始应答格式。
 */
@Slf4j
@Tag(name = "支付异步回调")
@RestController
@RequestMapping("/notify")
public class NotifyController {

    private static final String ALIPAY_SUCCESS_RESP = "success";
    private static final String ALIPAY_FAIL_RESP = "failure";

    private final PayOrderService payOrderService;
    private final ObjectProvider<NotificationHandler> wxNotificationHandlerProvider;
    private final ObjectProvider<MockPayService> mockPayServiceProvider;

    public NotifyController(
            PayOrderService payOrderService,
            ObjectProvider<NotificationHandler> wxNotificationHandlerProvider,
            ObjectProvider<MockPayService> mockPayServiceProvider) {
        this.payOrderService = payOrderService;
        this.wxNotificationHandlerProvider = wxNotificationHandlerProvider;
        this.mockPayServiceProvider = mockPayServiceProvider;
    }

    /**
     * 接收支付宝异步回调通知。
     * <p>
     * 按序执行：参数提取 → 交易状态校验 → EasySDK RSA2 验签 → 金额转换（元转分）→ CAS 双表入账，
     * 成功后直接返回纯字符串 {@code "success"}，避免支付宝判定失败而持续重试 24 小时。
     *
     * @param request HTTP 请求对象
     * @return 支付宝规范应答字符串（{@code "success"} 或 {@code "failure"}）
     */
    @Operation(summary = "支付宝异步支付回调")
    @PostMapping("/aliPay")
    public String handleAliPayNotify(HttpServletRequest request) {
        // 1. 提取表单回调参数
        Map<String, String> params = extractRequestParams(request);
        String outTradeNo = params.get("out_trade_no");
        String tradeStatus = params.get("trade_status");
        String totalAmountYuan = params.get("total_amount");
        log.info("收到支付宝异步回调，outTradeNo={}，tradeStatus={}，totalAmount={}",
                outTradeNo, tradeStatus, totalAmountYuan);

        // 2. 校验交易状态：非支付成功态直接应答 success 停止重试
        if (!"TRADE_SUCCESS".equals(tradeStatus) && !"TRADE_FINISHED".equals(tradeStatus)) {
            return ALIPAY_SUCCESS_RESP;
        }

        try {
            // 3. 调用支付宝 EasySDK 执行 RSA2 验签，防伪造请求
            boolean signVerified = Factory.Payment.Common().verifyNotify(params);
            if (!signVerified) {
                log.warn("支付宝异步回调验签失败，outTradeNo={}", outTradeNo);
                return ALIPAY_FAIL_RESP;
            }

            // 4. 将回调金额（元）转为整型分并执行双表 CAS 入账
            Long amountFen = StrUtil.isBlank(totalAmountYuan) ? null
                    : new BigDecimal(totalAmountYuan).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValue();
            payOrderService.handlePaySuccess(
                    outTradeNo, amountFen, PayChannelEnum.ALI_PAY.getCode(), LocalDateTime.now());

            // 5. 返回纯文本 "success"
            return ALIPAY_SUCCESS_RESP;
        } catch (Exception e) {
            log.error("处理支付宝异步回调异常，outTradeNo={}", outTradeNo, e);
            return ALIPAY_FAIL_RESP;
        }
    }

    /**
     * 接收微信支付 APIv3 异步回调通知。
     * <p>
     * 使用 {@link NotificationHandler} 完成平台证书验签与 AEAD_AES_256_GCM 报文解密，
     * 校验 {@code trade_state == "SUCCESS"} 与实付金额后执行双表 CAS 入账。
     *
     * @param serial    微信平台证书序列号请求头
     * @param nonce     随机串请求头
     * @param timestamp 时间戳请求头
     * @param signature 签名请求头
     * @param body      原始 JSON 报文体
     * @param response  HTTP 响应对象
     * @return 微信 APIv3 规范 JSON 应答
     */
    @Operation(summary = "微信支付 APIv3 异步回调")
    @PostMapping("/wxPay")
    public Map<String, String> handleWxPayNotify(
            @RequestHeader(value = "Wechatpay-Serial", required = false) String serial,
            @RequestHeader(value = "Wechatpay-Nonce", required = false) String nonce,
            @RequestHeader(value = "Wechatpay-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "Wechatpay-Signature", required = false) String signature,
            @RequestBody String body,
            HttpServletResponse response) {
        // 1. 校验微信支付回调处理器是否已启用
        NotificationHandler handler = wxNotificationHandlerProvider.getIfAvailable();
        if (handler == null) {
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return Map.of("code", "FAIL", "message", "微信支付通道未启用");
        }

        try {
            // 2. 构造验签解密请求并解析加密报文
            NotificationRequest notificationRequest = new NotificationRequest.Builder()
                    .withSerialNumber(serial)
                    .withNonce(nonce)
                    .withTimestamp(timestamp)
                    .withSignature(signature)
                    .withBody(body)
                    .build();
            Notification notification = handler.parse(notificationRequest);
            JSONObject resource = JSONUtil.parseObj(notification.getDecryptData());

            // 3. 校验交易成功态并核对实付金额（分）后执行 CAS 入账
            String tradeState = resource.getStr("trade_state");
            if ("SUCCESS".equals(tradeState)) {
                String outTradeNo = resource.getStr("out_trade_no");
                JSONObject amountObj = resource.getJSONObject("amount");
                Long totalFen = amountObj == null ? null : amountObj.getLong("total");
                payOrderService.handlePaySuccess(
                        outTradeNo, totalFen, PayChannelEnum.WX_PAY.getCode(), LocalDateTime.now());
            }
            return Map.of("code", "SUCCESS", "message", "成功");
        } catch (Exception e) {
            log.error("处理微信支付 APIv3 异步回调异常", e);
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            return Map.of("code", "FAIL", "message", "回调处理失败");
        }
    }

    /**
     * 本地/测试环境专用的模拟支付异步回调入口。
     * <p>
     * 仅当 {@code rlmall.pay.mock.enabled=true} 时生效，用于在无内网穿透环境下模拟三方回调入账。
     *
     * @param payOrderNo 商户支付单号
     * @param amount     实付金额（分）
     * @return {@code "success"} 或 {@code "failure"}
     */
    @Operation(summary = "模拟支付异步回调（仅 dev/test 开关启用）")
    @PostMapping("/mockPay")
    public String handleMockPayNotify(
            @RequestParam("payOrderNo") String payOrderNo,
            @RequestParam("amount") Long amount) {
        // 1. 校验模拟支付通道是否已启用
        MockPayService mockPayService = mockPayServiceProvider.getIfAvailable();
        if (mockPayService == null) {
            log.warn("模拟支付通道未启用，拒绝模拟回调，payOrderNo={}", payOrderNo);
            return ALIPAY_FAIL_RESP;
        }

        // 2. 同步更新模拟通道内存状态并执行真实双表 CAS 入账
        mockPayService.markMockPaid(payOrderNo, amount);
        payOrderService.handlePaySuccess(
                payOrderNo, amount, PayChannelEnum.MOCK_PAY.getCode(), LocalDateTime.now());
        return ALIPAY_SUCCESS_RESP;
    }

    private Map<String, String> extractRequestParams(HttpServletRequest request) {
        Map<String, String> params = new HashMap<>();
        request.getParameterMap().forEach((key, values) -> {
            if (values != null && values.length > 0) {
                params.put(key, String.join(",", values));
            }
        });
        return params;
    }
}
