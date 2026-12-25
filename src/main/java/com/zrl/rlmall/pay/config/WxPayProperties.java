package com.zrl.rlmall.pay.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 微信支付 APIv3 配置属性，通过 {@code rlmall.pay.wx.*} 注入。
 * <p>
 * 默认关闭（{@code enabled = false}），商户证书私钥与 APIv3 密钥均通过外部环境变量注入。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rlmall.pay.wx")
public class WxPayProperties {

    /** 是否启用微信支付通道 */
    private boolean enabled = false;

    /** 微信应用 AppId */
    private String appId;

    /** 微信支付商户号 */
    private String mchId;

    /** 商户 API 证书序列号 */
    private String mchSerialNo;

    /** 商户 APIv3 密钥（32 字节） */
    private String apiV3Key;

    /** 商户 API 私钥 PEM 内容 */
    private String privateKey;

    /** 微信支付异步回调公网地址（如 https://your-domain/notify/wxPay） */
    private String notifyUrl;
}
