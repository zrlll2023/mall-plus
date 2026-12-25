package com.zrl.rlmall.pay.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

import java.util.Arrays;

/**
 * 支付渠道编码枚举，负责在支付网关渠道编码与业务订单 {@code pay_type} 之间做双向映射。
 */
@Getter
@AllArgsConstructor
public enum PayChannelEnum {

    /** 支付宝当面付（沙箱/生产） */
    ALI_PAY("aliPay", 2, "支付宝"),

    /** 微信支付 APIv3 Native 扫码 */
    WX_PAY("wxPay", 3, "微信支付"),

    /** 本地/测试环境模拟支付通道 */
    MOCK_PAY("mockPay", 1, "模拟支付");

    /** 渠道编码（与 Spring Bean 名称保持一致，用于 Map 策略路由） */
    private final String code;

    /** 对应 {@code tb_voucher_order.pay_type} 枚举值 */
    private final Integer payType;

    /** 渠道中文描述 */
    private final String desc;

    /**
     * 按渠道编码查找枚举定义。
     *
     * @param code 渠道编码
     * @return 匹配到的枚举；未匹配时返回 {@code null}
     */
    public static PayChannelEnum of(String code) {
        if (code == null) {
            return null;
        }
        return Arrays.stream(values())
                .filter(e -> e.code.equals(code))
                .findFirst()
                .orElse(null);
    }
}
