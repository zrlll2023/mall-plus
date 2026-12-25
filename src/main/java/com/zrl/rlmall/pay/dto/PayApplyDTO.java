package com.zrl.rlmall.pay.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 发起统一支付预下单请求参数。
 */
@Data
@Schema(description = "统一支付预下单请求")
public class PayApplyDTO {

    /**
     * 业务订单号（{@code tb_voucher_order.id}）
     */
    @NotNull(message = "订单ID不能为空")
    @Schema(description = "业务订单ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long orderId;

    /**
     * 支付渠道编码：{@code aliPay} / {@code wxPay} / {@code mockPay}
     */
    @NotBlank(message = "支付渠道不能为空")
    @Schema(description = "支付渠道编码：aliPay / wxPay / mockPay", requiredMode = Schema.RequiredMode.REQUIRED)
    private String payChannelCode;
}
