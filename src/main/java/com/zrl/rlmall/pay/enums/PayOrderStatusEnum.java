package com.zrl.rlmall.pay.enums;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 支付单状态枚举，对应 {@code tb_pay_order.status}。
 */
@Getter
@AllArgsConstructor
public enum PayOrderStatusEnum {

    /** 0：支付单已创建但尚未提交至第三方 */
    NOT_COMMIT(0, "未提交"),

    /** 1：已获取第三方扫码链接，等待用户付款 */
    WAIT_BUYER_PAY(1, "待支付"),

    /** 2：支付已关闭/超时取消 */
    TRADE_CLOSED(2, "已关闭"),

    /** 3：第三方确认付款成功 */
    TRADE_SUCCESS(3, "已支付");

    /** 状态编码 */
    private final int value;

    /** 状态描述 */
    private final String desc;
}
