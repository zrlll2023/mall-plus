package com.zrl.rlmall.pay.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.experimental.Accessors;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 统一支付流水实体，对应数据库表 {@code tb_pay_order}。
 * <p>
 * 与业务订单表 {@code tb_voucher_order} 解耦，用于记录支付渠道、第三方商户单号、
 * 扫码二维码链接以及支付状态流转，支持未支付前切换渠道与异步回调对账。
 */
@Data
@EqualsAndHashCode(callSuper = false)
@Accessors(chain = true)
@TableName("tb_pay_order")
public class PayOrder implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 主键 ID
     */
    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    /**
     * 业务订单号（关联 {@code tb_voucher_order.id}，唯一）
     */
    private Long bizOrderNo;

    /**
     * 支付单号（发给第三方的唯一商户单号 {@code out_trade_no}）
     */
    private String payOrderNo;

    /**
     * 支付用户 ID
     */
    private Long bizUserId;

    /**
     * 支付渠道编码：{@code aliPay} / {@code wxPay} / {@code mockPay}
     */
    private String payChannelCode;

    /**
     * 支付金额，单位：分
     */
    private Long amount;

    /**
     * 第三方扫码支付二维码链接
     */
    private String qrCodeUrl;

    /**
     * 支付状态：0-未提交，1-待支付，2-已关闭，3-已支付
     */
    private Integer status;

    /**
     * 支付超时截止时间
     */
    private LocalDateTime payOverTime;

    /**
     * 支付成功时间
     */
    private LocalDateTime paySuccessTime;

    /**
     * 创建时间
     */
    private LocalDateTime createTime;

    /**
     * 更新时间
     */
    private LocalDateTime updateTime;
}
