package com.zrl.rlmall.pay.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 支付宝 EasySDK 配置属性，通过 {@code rlmall.pay.ali.*} 注入。
 * <p>
 * 默认关闭（{@code enabled = false}），私钥与公钥均通过外部环境变量注入，禁止硬编码。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rlmall.pay.ali")
public class AliPayProperties {

    /** 是否启用支付宝支付通道 */
    private boolean enabled = false;

    /** 通信协议，默认 https */
    private String protocol = "https";

    /** 支付宝开放平台网关（沙箱默认 openapi-sandbox.dl.alipaydev.com） */
    private String gatewayHost = "openapi-sandbox.dl.alipaydev.com";

    /** 签名类型，默认 RSA2 */
    private String signType = "RSA2";

    /** 支付宝应用 AppId */
    private String appId;

    /** 应用私钥（PKCS8 格式） */
    private String merchantPrivateKey;

    /** 支付宝公钥 */
    private String alipayPublicKey;

    /** 支付异步回调公网地址（如 https://your-domain/notify/aliPay） */
    private String notifyUrl;
}
