package com.zrl.rlmall.pay.channel;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.zrl.rlmall.exception.BizException;
import com.zrl.rlmall.pay.config.WxPayProperties;
import com.zrl.rlmall.pay.dto.PayOrderStatusVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.util.EntityUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 微信支付 APIv3 Native 扫码策略实现。
 * <p>
 * 仅在 {@code rlmall.pay.wx.enabled=true} 时注册为 Bean（名称 {@code wxPay}），
 * 复用 {@link com.zrl.rlmall.pay.config.WxPayConfiguration} 装配的自动签名与验签客户端。
 */
@Slf4j
@Service("wxPay")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "rlmall.pay.wx", name = "enabled", havingValue = "true")
public class WxPayService implements IPayService {

    private static final String NATIVE_PREPAY_URL = "https://api.mch.weixin.qq.com/v3/pay/transactions/native";
    private static final String QUERY_ORDER_URL = "https://api.mch.weixin.qq.com/v3/pay/transactions/out-trade-no/%s?mchid=%s";
    private static final String REFUND_URL = "https://api.mch.weixin.qq.com/v3/refund/domestic/refunds";
    private static final String QUERY_REFUND_URL = "https://api.mch.weixin.qq.com/v3/refund/domestic/refunds/%s";

    private final CloseableHttpClient wxPayHttpClient;
    private final WxPayProperties wxPayProperties;

    /**
     * 调用微信支付 APIv3 Native 预下单接口获取 {@code code_url} 二维码链接。
     *
     * @param title      商品描述
     * @param payOrderNo 商户支付单号
     * @param amount     支付金额（分）
     * @return 微信支付扫码链接
     */
    @Override
    public String createPrepayOrder(String title, String payOrderNo, Long amount) {
        // 1. 组装微信 APIv3 Native 预下单 JSON 请求体
        Map<String, Object> body = new HashMap<>();
        body.put("appid", wxPayProperties.getAppId());
        body.put("mchid", wxPayProperties.getMchId());
        body.put("description", title);
        body.put("out_trade_no", payOrderNo);
        body.put("notify_url", wxPayProperties.getNotifyUrl());
        Map<String, Object> amountMap = new HashMap<>();
        amountMap.put("total", amount);
        amountMap.put("currency", "CNY");
        body.put("amount", amountMap);

        // 2. 发起 HTTP POST 请求并校验响应
        String respBody = executePost(NATIVE_PREPAY_URL, JSONUtil.toJsonStr(body));
        JSONObject json = JSONUtil.parseObj(respBody);
        String codeUrl = json.getStr("code_url");
        if (StrUtil.isBlank(codeUrl)) {
            log.error("微信预下单未返回 code_url，payOrderNo={}，resp={}", payOrderNo, respBody);
            throw new BizException("微信预下单失败：" + json.getStr("message"));
        }
        return codeUrl;
    }

    /**
     * 主动查询微信支付订单最新交易状态。
     *
     * @param payOrderNo 商户支付单号
     * @return 统一支付状态结果
     */
    @Override
    public PayOrderStatusVO queryPayOrderStatus(String payOrderNo) {
        // 1. 按商户订单号调用微信查单接口
        String url = String.format(QUERY_ORDER_URL, payOrderNo, wxPayProperties.getMchId());
        String respBody = executeGet(url);
        JSONObject json = JSONUtil.parseObj(respBody);

        // 2. 解析 trade_state 与实付金额（分）
        String tradeState = json.getStr("trade_state");
        boolean paid = "SUCCESS".equals(tradeState);
        boolean closed = "CLOSED".equals(tradeState);
        JSONObject amountObj = json.getJSONObject("amount");
        Long totalFen = amountObj == null ? null : amountObj.getLong("total");

        // 3. 封装统一查单结果
        return PayOrderStatusVO.builder()
                .paid(paid)
                .closed(closed)
                .payOrderNo(payOrderNo)
                .tradeState(tradeState)
                .amount(totalFen)
                .paySuccessTime(paid ? LocalDateTime.now() : null)
                .msg(json.getStr("trade_state_desc"))
                .build();
    }

    /**
     * 发起微信支付 APIv3 异步退款申请（预留能力）。
     */
    @Override
    public boolean refundOrder(String payOrderNo, String refundOrderNo, Long refundAmount, Long totalAmount) {
        Map<String, Object> body = new HashMap<>();
        body.put("out_trade_no", payOrderNo);
        body.put("out_refund_no", refundOrderNo);
        Map<String, Object> amountMap = new HashMap<>();
        amountMap.put("refund", refundAmount);
        amountMap.put("total", totalAmount);
        amountMap.put("currency", "CNY");
        body.put("amount", amountMap);

        String respBody = executePost(REFUND_URL, JSONUtil.toJsonStr(body));
        String status = JSONUtil.parseObj(respBody).getStr("status");
        return "SUCCESS".equals(status) || "PROCESSING".equals(status);
    }

    /**
     * 查询微信支付 APIv3 退款单状态（预留能力）。
     */
    @Override
    public String queryRefundStatus(String payOrderNo, String refundOrderNo) {
        String respBody = executeGet(String.format(QUERY_REFUND_URL, refundOrderNo));
        return JSONUtil.parseObj(respBody).getStr("status");
    }

    private String executePost(String url, String jsonBody) {
        HttpPost post = new HttpPost(url);
        post.addHeader("Accept", "application/json");
        post.addHeader("Content-type", "application/json; charset=utf-8");
        post.setEntity(new StringEntity(jsonBody, StandardCharsets.UTF_8));
        try (CloseableHttpResponse response = wxPayHttpClient.execute(post)) {
            int statusCode = response.getStatusLine().getStatusCode();
            String respBody = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            if (statusCode < 200 || statusCode >= 300) {
                log.error("微信支付 POST 请求失败，url={}，status={}，body={}", url, statusCode, respBody);
                throw new BizException("微信支付请求失败，HTTP状态码：" + statusCode);
            }
            return respBody;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("微信支付 POST 请求异常，url={}", url, e);
            throw new BizException("调用微信支付服务异常", e);
        }
    }

    private String executeGet(String url) {
        HttpGet get = new HttpGet(url);
        get.addHeader("Accept", "application/json");
        try (CloseableHttpResponse response = wxPayHttpClient.execute(get)) {
            int statusCode = response.getStatusLine().getStatusCode();
            String respBody = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            if (statusCode < 200 || statusCode >= 300) {
                log.error("微信支付 GET 请求失败，url={}，status={}，body={}", url, statusCode, respBody);
                throw new BizException("微信支付查询失败，HTTP状态码：" + statusCode);
            }
            return respBody;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.error("微信支付 GET 请求异常，url={}", url, e);
            throw new BizException("查询微信支付服务异常", e);
        }
    }
}
