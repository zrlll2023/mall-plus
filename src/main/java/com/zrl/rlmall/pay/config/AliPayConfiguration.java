package com.zrl.rlmall.pay.config;

import com.alipay.easysdk.factory.Factory;
import com.alipay.easysdk.kernel.Config;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

/**
 * 支付宝 EasySDK 初始化配置类。
 * <p>
 * 仅在 {@code rlmall.pay.ali.enabled=true} 时生效，向全局 {@link Factory} 注册网关与密钥配置。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "rlmall.pay.ali", name = "enabled", havingValue = "true")
public class AliPayConfiguration {

    private final AliPayProperties properties;

    /**
     * 在 Bean 初始化阶段将配置文件参数装配至支付宝 EasySDK {@link Factory}。
     */
    @PostConstruct
    public void initAliPayFactory() {
        // 1. 组装支付宝 EasySDK Config 对象
        Config config = new Config();
        config.protocol = properties.getProtocol();
        config.gatewayHost = properties.getGatewayHost();
        config.signType = properties.getSignType();
        config.appId = properties.getAppId();
        config.merchantPrivateKey = properties.getMerchantPrivateKey();
        config.alipayPublicKey = properties.getAlipayPublicKey();
        config.notifyUrl = properties.getNotifyUrl();

        // 2. 注册全局配置并打印脱敏启动日志
        Factory.setOptions(config);
        log.info("支付宝 EasySDK 初始化完成，gatewayHost={}，appId={}",
                properties.getGatewayHost(), properties.getAppId());
    }
}
