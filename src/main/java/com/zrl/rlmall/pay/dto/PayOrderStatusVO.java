package com.zrl.rlmall.pay.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 统一支付状态查询结果模型，屏蔽支付宝、微信与模拟通道的原始状态字段差异。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PayOrderStatusVO {

    /** 是否已确认支付成功 */
    private boolean paid;

    /** 是否已关闭 */
    private boolean closed;

    /** 第三方商户支付单号 */
    private String payOrderNo;

    /** 第三方原始交易状态码（如 TRADE_SUCCESS / SUCCESS / WAIT_BUYER_PAY） */
    private String tradeState;

    /** 第三方确认的实付金额（单位：分） */
    private Long amount;

    /** 支付成功时间 */
    private LocalDateTime paySuccessTime;

    /** 补充说明信息 */
    private String msg;
}
