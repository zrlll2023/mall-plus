package com.zrl.rlmall.controller;


import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.service.VoucherOrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 优惠券订单控制器。
 * <p>
 * 提供秒杀下单、订单详情查询、模拟支付与代金券核销接口。
 */
@Tag(name = "优惠券订单")
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {

    @Resource
    private VoucherOrderService voucherOrderService;

    /**
     * 发起秒杀优惠券异步下单。
     *
     * @param voucherId 秒杀优惠券 ID
     * @return 全局唯一订单 ID
     */
    @Operation(summary = "秒杀优惠券并创建订单")
    @PostMapping("seckill/{id}")
    public Result seckillVoucher(@PathVariable("id") Long voucherId) {
        return voucherOrderService.seckillVoucher(voucherId);
    }

    /**
     * 查询当前登录用户的指定订单详情。
     *
     * @param orderId 订单 ID
     * @return 订单详情
     */
    @Operation(summary = "查询本人订单详情")
    @GetMapping("{id}")
    public Result queryOrderById(@PathVariable("id") Long orderId) {
        return voucherOrderService.queryOrderById(orderId);
    }

    /**
     * 模拟支付本人未支付的秒杀订单（CAS：1 -> 2）。
     *
     * @param orderId 订单 ID
     * @param payType 支付方式（1：余额支付；2：支付宝；3：微信），默认 1
     * @return 支付结果
     */
    @Operation(summary = "模拟支付订单（余额/测试快捷入口，真实支付请走 /pay/order）")
    @PostMapping("{id}/pay")
    public Result payOrder(
            @PathVariable("id") Long orderId,
            @RequestParam(value = "payType", defaultValue = "1") Integer payType) {
        return voucherOrderService.payOrder(orderId, payType);
    }

    /**
     * 核销本人已支付的代金券订单（CAS：2 -> 3）。
     *
     * @param orderId 订单 ID
     * @return 核销结果
     */
    @Operation(summary = "核销代金券订单")
    @PostMapping("{id}/use")
    public Result useVoucherOrder(@PathVariable("id") Long orderId) {
        return voucherOrderService.useVoucherOrder(orderId);
    }
}
