package com.zrl.rlmall.pay.config;

import com.wechat.pay.contrib.apache.httpclient.WechatPayHttpClientBuilder;
import com.wechat.pay.contrib.apache.httpclient.auth.PrivateKeySigner;
import com.wechat.pay.contrib.apache.httpclient.auth.Verifier;
import com.wechat.pay.contrib.apache.httpclient.auth.WechatPay2Credentials;
import com.wechat.pay.contrib.apache.httpclient.auth.WechatPay2Validator;
import com.wechat.pay.contrib.apache.httpclient.cert.CertificatesManager;
import com.wechat.pay.contrib.apache.httpclient.notification.NotificationHandler;
import com.wechat.pay.contrib.apache.httpclient.util.PemUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.impl.client.CloseableHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;

/**
 * 微信支付 APIv3 客户端与平台证书自动轮换配置类。
 * <p>
 * 仅在 {@code rlmall.pay.wx.enabled=true} 时初始化 {@link CertificatesManager}、
 * 验签器 {@link Verifier}、请求客户端 {@link CloseableHttpClient} 与回调处理器 {@link NotificationHandler}。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "rlmall.pay.wx", name = "enabled", havingValue = "true")
public class WxPayConfiguration {

    private final WxPayProperties properties;

    /**
     * 初始化微信支付 APIv3 平台证书管理器并获取验签器（支持证书自动定时更新）。
     *
     * @return 微信支付平台验签器
     * @throws Exception 证书加载或拉取失败时抛出
     */
    @Bean
    public Verifier wxPayVerifier() throws Exception {
        // 1. 解析商户 API 私钥
        PrivateKey merchantPrivateKey = PemUtil.loadPrivateKey(
                new ByteArrayInputStream(properties.getPrivateKey().getBytes(StandardCharsets.UTF_8))
        );

        // 2. 注册商户凭证至 CertificatesManager，启用平台证书自动轮换
        CertificatesManager certificatesManager = CertificatesManager.getInstance();
        certificatesManager.putMerchant(
                properties.getMchId(),
                new WechatPay2Credentials(
                        properties.getMchId(),
                        new PrivateKeySigner(properties.getMchSerialNo(), merchantPrivateKey)
                ),
                properties.getApiV3Key().getBytes(StandardCharsets.UTF_8)
        );

        // 3. 获取验签器
        log.info("微信支付 APIv3 平台证书管理器初始化完成，mchId={}", properties.getMchId());
        return certificatesManager.getVerifier(properties.getMchId());
    }

    /**
     * 构造带自动签名与响应验签能力的微信支付 {@link CloseableHttpClient}。
     *
     * @param wxPayVerifier 平台证书验签器
     * @return 微信支付专用 HttpClient
     */
    @Bean
    public CloseableHttpClient wxPayHttpClient(Verifier wxPayVerifier) {
        PrivateKey merchantPrivateKey = PemUtil.loadPrivateKey(
                new ByteArrayInputStream(properties.getPrivateKey().getBytes(StandardCharsets.UTF_8))
        );
        return WechatPayHttpClientBuilder.create()
                .withMerchant(properties.getMchId(), properties.getMchSerialNo(), merchantPrivateKey)
                .withValidator(new WechatPay2Validator(wxPayVerifier))
                .build();
    }

    /**
     * 构造微信支付 APIv3 异步回调验签解密处理器。
     *
     * @param wxPayVerifier 平台证书验签器
     * @return 回调通知处理器
     */
    @Bean
    public NotificationHandler wxPayNotificationHandler(Verifier wxPayVerifier) {
        return new NotificationHandler(
                wxPayVerifier,
                properties.getApiV3Key().getBytes(StandardCharsets.UTF_8)
        );
    }
}
