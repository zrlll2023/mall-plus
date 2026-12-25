package com.zrl.rlmall.pay.controller;

import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.pay.dto.PayApplyDTO;
import com.zrl.rlmall.pay.entity.PayOrder;
import com.zrl.rlmall.pay.service.PayOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 统一支付网关控制器。
 * <p>
 * 面向已登录用户提供多渠道扫码预下单与支付状态查询接口。
 */
@Tag(name = "统一支付网关")
@RestController
@RequestMapping("/pay")
@RequiredArgsConstructor
public class PayController {

    private final PayOrderService payOrderService;

    /**
     * 发起统一支付预下单并获取第三方扫码支付链接。
     *
     * @param dto 预下单参数（业务订单 ID + 支付渠道编码）
     * @return 第三方扫码二维码链接
     */
    @Operation(summary = "发起支付预下单获取扫码链接")
    @PostMapping("/order")
    public Result applyPayOrder(@Valid @RequestBody PayApplyDTO dto) {
        String qrCodeUrl = payOrderService.applyPayOrder(dto.getOrderId(), dto.getPayChannelCode());
        return Result.ok(qrCodeUrl);
    }

    /**
     * 查询当前用户指定业务订单的支付单状态（待支付时会主动向三方同步一次）。
     *
     * @param orderId 业务订单 ID
     * @return 最新支付单信息
     */
    @Operation(summary = "查询订单支付状态并主动同步")
    @GetMapping("/order/{orderId}")
    public Result queryPayOrder(@PathVariable("orderId") Long orderId) {
        PayOrder payOrder = payOrderService.queryMyPayOrder(orderId);
        return Result.ok(payOrder);
    }
}
