package com.zrl.rlmall.pay;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.zrl.rlmall.dto.OrderDelayQueryDTO;
import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.entity.Voucher;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.exception.BizException;
import com.zrl.rlmall.mq.OrderDelayCloseConsumer;
import com.zrl.rlmall.mq.RabbitMqHelper;
import com.zrl.rlmall.pay.channel.IPayService;
import com.zrl.rlmall.pay.channel.MockPayService;
import com.zrl.rlmall.pay.controller.NotifyController;
import com.zrl.rlmall.pay.dto.PayOrderStatusVO;
import com.zrl.rlmall.pay.entity.PayOrder;
import com.zrl.rlmall.pay.enums.PayOrderStatusEnum;
import com.zrl.rlmall.pay.service.PayOrderService;
import com.zrl.rlmall.pay.service.impl.PayOrderServiceImpl;
import com.zrl.rlmall.service.VoucherOrderService;
import com.zrl.rlmall.service.VoucherService;
import com.zrl.rlmall.utils.RedisIdWorker;
import com.zrl.rlmall.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 07 阶段单元测试：覆盖支付策略路由、预下单幂等复用与渠道切换、
 * 异步回调金额核对与双表 CAS 入账，以及 06 阶段延迟队列主动查单兜底闭环。
 */
class PayGatewayTest {

    private IPayService aliPayChannel;
    private IPayService wxPayChannel;
    private VoucherOrderService voucherOrderService;
    private VoucherService voucherService;
    private RedisIdWorker redisIdWorker;
    private PayOrderServiceImpl payOrderService;

    @BeforeEach
    void setUp() {
        aliPayChannel = mock(IPayService.class);
        wxPayChannel = mock(IPayService.class);
        voucherOrderService = mock(VoucherOrderService.class);
        voucherService = mock(VoucherService.class);
        redisIdWorker = mock(RedisIdWorker.class);

        payOrderService = spy(new PayOrderServiceImpl(
                Map.of("aliPay", aliPayChannel, "wxPay", wxPayChannel),
                voucherOrderService,
                voucherService,
                redisIdWorker
        ));

        UserDTO user = new UserDTO();
        user.setId(100L);
        UserHolder.saveUser(user);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void shouldRejectUnsupportedChannelAndUnauthorizedOrder() {
        // 1. 未注册渠道直接抛出 BizException
        BizException ex1 = assertThrows(BizException.class,
                () -> payOrderService.applyPayOrder(9001L, "unknownPay"));
        assertTrue(ex1.getMessage().contains("不支持或未启用的支付渠道"));

        // 2. 订单归属他人时拒绝预下单
        when(voucherOrderService.getById(9001L))
                .thenReturn(new VoucherOrder().setId(9001L).setUserId(999L).setStatus(1));
        BizException ex2 = assertThrows(BizException.class,
                () -> payOrderService.applyPayOrder(9001L, "aliPay"));
        assertEquals("订单不存在", ex2.getMessage());

        // 3. 已取消订单拒绝预下单
        when(voucherOrderService.getById(9002L))
                .thenReturn(new VoucherOrder().setId(9002L).setUserId(100L).setStatus(4));
        BizException ex3 = assertThrows(BizException.class,
                () -> payOrderService.applyPayOrder(9002L, "aliPay"));
        assertEquals("当前订单状态不允许发起支付", ex3.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldCreateReuseAndSwitchChannelIdempotently() {
        VoucherOrder bizOrder = new VoucherOrder().setId(9010L).setUserId(100L).setVoucherId(1L).setStatus(1);
        Voucher voucher = new Voucher().setId(1L).setTitle("50元代金券").setPayValue(4750L);
        when(voucherOrderService.getById(9010L)).thenReturn(bizOrder);
        when(voucherService.getById(1L)).thenReturn(voucher);
        when(redisIdWorker.nextId("pay")).thenReturn(88001L);

        // 1. 首次预下单：新建支付单并调用 aliPay 生成二维码
        LambdaQueryChainWrapper<PayOrder> emptyQuery = mock(LambdaQueryChainWrapper.class);
        when(emptyQuery.eq(any(), any())).thenReturn(emptyQuery);
        when(emptyQuery.one()).thenReturn(null);
        doReturn(emptyQuery).when(payOrderService).lambdaQuery();
        doReturn(true).when(payOrderService).save(any(PayOrder.class));

        LambdaUpdateChainWrapper<PayOrder> updateWrapper = mock(LambdaUpdateChainWrapper.class);
        when(updateWrapper.set(any(), any())).thenReturn(updateWrapper);
        when(updateWrapper.eq(any(), any())).thenReturn(updateWrapper);
        when(updateWrapper.update()).thenReturn(true);
        doReturn(updateWrapper).when(payOrderService).lambdaUpdate();

        when(aliPayChannel.createPrepayOrder("50元代金券", "88001", 4750L))
                .thenReturn("https://qr.alipay.com/test001");

        String qr1 = payOrderService.applyPayOrder(9010L, "aliPay");
        assertEquals("https://qr.alipay.com/test001", qr1);
        verify(aliPayChannel).createPrepayOrder("50元代金券", "88001", 4750L);

        // 2. 同渠道再次调用：直接复用缓存二维码，不重复请求三方网关
        PayOrder existingAli = new PayOrder()
                .setId(1L)
                .setBizOrderNo(9010L)
                .setPayOrderNo("88001")
                .setBizUserId(100L)
                .setPayChannelCode("aliPay")
                .setAmount(4750L)
                .setQrCodeUrl("https://qr.alipay.com/test001")
                .setStatus(PayOrderStatusEnum.WAIT_BUYER_PAY.getValue());
        LambdaQueryChainWrapper<PayOrder> existQuery = mock(LambdaQueryChainWrapper.class);
        when(existQuery.eq(any(), any())).thenReturn(existQuery);
        when(existQuery.one()).thenReturn(existingAli);
        doReturn(existQuery).when(payOrderService).lambdaQuery();

        String qr2 = payOrderService.applyPayOrder(9010L, "aliPay");
        assertEquals("https://qr.alipay.com/test001", qr2);
        verify(aliPayChannel).createPrepayOrder("50元代金券", "88001", 4750L);

        // 3. 切换为 wxPay：清空旧二维码、复用 payOrderNo 并调用 wxPay 生成新码
        when(wxPayChannel.createPrepayOrder("50元代金券", "88001", 4750L))
                .thenReturn("weixin://wxpay/bizpayurl?pr=test002");

        String qr3 = payOrderService.applyPayOrder(9010L, "wxPay");
        assertEquals("weixin://wxpay/bizpayurl?pr=test002", qr3);
        verify(wxPayChannel).createPrepayOrder("50元代金券", "88001", 4750L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldVerifyAmountAndUpdateBothTablesOnPaySuccess() {
        PayOrder waitingOrder = new PayOrder()
                .setId(2L)
                .setBizOrderNo(9020L)
                .setPayOrderNo("88002")
                .setPayChannelCode("aliPay")
                .setAmount(4750L)
                .setStatus(PayOrderStatusEnum.WAIT_BUYER_PAY.getValue());

        LambdaQueryChainWrapper<PayOrder> query = mock(LambdaQueryChainWrapper.class);
        when(query.eq(any(), any())).thenReturn(query);
        when(query.one()).thenReturn(waitingOrder);
        doReturn(query).when(payOrderService).lambdaQuery();

        // 1. 回调金额被篡改：必须拒绝入账
        BizException tamperEx = assertThrows(BizException.class,
                () -> payOrderService.handlePaySuccess("88002", 1L, "aliPay", LocalDateTime.now()));
        assertEquals("支付金额与订单应付金额不一致", tamperEx.getMessage());
        verify(voucherOrderService, never()).markOrderPaid(anyLong(), any(), any());

        // 2. 回调金额一致：CAS 推进 tb_pay_order(3) 并联动更新 tb_voucher_order(2, payType=2)
        LambdaUpdateChainWrapper<PayOrder> casUpdate = mock(LambdaUpdateChainWrapper.class);
        when(casUpdate.set(any(), any())).thenReturn(casUpdate);
        when(casUpdate.eq(any(), any())).thenReturn(casUpdate);
        when(casUpdate.in(any(), any(java.util.Collection.class))).thenReturn(casUpdate);
        when(casUpdate.update()).thenReturn(true);
        doReturn(casUpdate).when(payOrderService).lambdaUpdate();
        when(voucherOrderService.markOrderPaid(eq(9020L), eq(2), any())).thenReturn(true);

        boolean ok = payOrderService.handlePaySuccess("88002", 4750L, "aliPay", LocalDateTime.now());
        assertTrue(ok);
        verify(voucherOrderService).markOrderPaid(eq(9020L), eq(2), any());

        // 3. 重复回调幂等：支付单已是 TRADE_SUCCESS 时直接返回 true 且不再更新
        waitingOrder.setStatus(PayOrderStatusEnum.TRADE_SUCCESS.getValue());
        assertTrue(payOrderService.handlePaySuccess("88002", 4750L, "aliPay", LocalDateTime.now()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSyncPaidStatusAndStopDelayConsumerWhenCallbackLost() {
        // 1. 验证 PayOrderServiceImpl.queryAndSyncPayResult 主动查单命中已支付后自动调用 handlePaySuccess
        PayOrder payOrder = new PayOrder()
                .setId(3L)
                .setBizOrderNo(9030L)
                .setPayOrderNo("88003")
                .setPayChannelCode("aliPay")
                .setAmount(4750L)
                .setStatus(PayOrderStatusEnum.WAIT_BUYER_PAY.getValue());
        LambdaQueryChainWrapper<PayOrder> query = mock(LambdaQueryChainWrapper.class);
        when(query.eq(any(), any())).thenReturn(query);
        when(query.one()).thenReturn(payOrder);
        doReturn(query).when(payOrderService).lambdaQuery();

        LocalDateTime paidAt = LocalDateTime.now();
        when(aliPayChannel.queryPayOrderStatus("88003")).thenReturn(PayOrderStatusVO.builder()
                .paid(true)
                .payOrderNo("88003")
                .tradeState("TRADE_SUCCESS")
                .amount(4750L)
                .paySuccessTime(paidAt)
                .build());
        doReturn(true).when(payOrderService).handlePaySuccess("88003", 4750L, "aliPay", paidAt);

        assertTrue(payOrderService.queryAndSyncPayResult(9030L));
        verify(payOrderService).handlePaySuccess("88003", 4750L, "aliPay", paidAt);

        // 2. 验证 OrderDelayCloseConsumer 主动查单命中已支付后立即早停，绝不重投也绝不关单
        PayOrderService mockPayOrderService = mock(PayOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        OrderDelayCloseConsumer consumer = new OrderDelayCloseConsumer(
                voucherOrderService, mockPayOrderService, rabbitMqHelper);

        VoucherOrder unpaidOrder = new VoucherOrder().setId(9030L).setStatus(1).setUserId(100L).setVoucherId(1L);
        when(voucherOrderService.getById(9030L)).thenReturn(unpaidOrder);
        when(mockPayOrderService.queryAndSyncPayResult(9030L)).thenReturn(true);

        consumer.onOrderDelayCheck(OrderDelayQueryDTO.init(9030L, List.of()));

        verify(rabbitMqHelper, never()).sendDelayMessage(any(), any(), any(), any());
        verify(voucherOrderService, never()).cancelTimeoutOrder(any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldReturnPlainSuccessStringFromNotifyController() {
        PayOrderService mockPayOrderService = mock(PayOrderService.class);
        ObjectProvider<MockPayService> mockProvider = mock(ObjectProvider.class);
        MockPayService mockPayService = new MockPayService();
        when(mockProvider.getIfAvailable()).thenReturn(mockPayService);
        when(mockPayOrderService.handlePaySuccess(eq("88004"), eq(4750L), eq("mockPay"), any())).thenReturn(true);

        NotifyController notifyController = new NotifyController(
                mockPayOrderService, mock(ObjectProvider.class), mockProvider);

        // 1. Mock 回调返回纯字符串 "success"
        String mockResp = notifyController.handleMockPayNotify("88004", 4750L);
        assertEquals("success", mockResp);
        assertTrue(mockPayService.queryPayOrderStatus("88004").isPaid());

        // 2. 支付宝非成功状态回调直接返回纯字符串 "success"（不触发入账）
        MockHttpServletRequest aliReq = new MockHttpServletRequest();
        aliReq.setParameter("out_trade_no", "88005");
        aliReq.setParameter("trade_status", "WAIT_BUYER_PAY");
        String aliResp = notifyController.handleAliPayNotify(aliReq);
        assertEquals("success", aliResp);
        verify(mockPayOrderService, never()).handlePaySuccess(eq("88005"), any(), anyString(), any());
        assertFalse(mockPayService.queryPayOrderStatus("88005").isPaid());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRejectExpiredQrReuseAndIgnoreLateNotifyOnClosedPayOrder() {
        // 1. 验证加固3：支付单已超过 payOverTime 时拒绝复用旧二维码
        VoucherOrder bizOrder = new VoucherOrder().setId(9040L).setUserId(100L).setVoucherId(1L).setStatus(1);
        Voucher voucher = new Voucher().setId(1L).setTitle("50元代金券").setPayValue(4750L);
        when(voucherOrderService.getById(9040L)).thenReturn(bizOrder);
        when(voucherService.getById(1L)).thenReturn(voucher);

        PayOrder expiredPayOrder = new PayOrder()
                .setId(4L)
                .setBizOrderNo(9040L)
                .setPayOrderNo("88006")
                .setPayChannelCode("aliPay")
                .setAmount(4750L)
                .setQrCodeUrl("https://qr.alipay.com/expired")
                .setStatus(PayOrderStatusEnum.WAIT_BUYER_PAY.getValue())
                .setPayOverTime(LocalDateTime.now().minusMinutes(5));
        LambdaQueryChainWrapper<PayOrder> expiredQuery = mock(LambdaQueryChainWrapper.class);
        when(expiredQuery.eq(any(), any())).thenReturn(expiredQuery);
        when(expiredQuery.one()).thenReturn(expiredPayOrder);
        doReturn(expiredQuery).when(payOrderService).lambdaQuery();

        BizException expiredEx = assertThrows(BizException.class,
                () -> payOrderService.applyPayOrder(9040L, "aliPay"));
        assertEquals("支付已超时，请重新下单", expiredEx.getMessage());

        // 2. 验证加固1：支付单已关闭(status=2)时收到迟到回调，不更新状态、不调用 markOrderPaid，返回 true 阻止三方重试
        PayOrder closedPayOrder = new PayOrder()
                .setId(5L)
                .setBizOrderNo(9041L)
                .setPayOrderNo("88007")
                .setPayChannelCode("aliPay")
                .setAmount(4750L)
                .setStatus(PayOrderStatusEnum.TRADE_CLOSED.getValue());
        LambdaQueryChainWrapper<PayOrder> closedQuery = mock(LambdaQueryChainWrapper.class);
        when(closedQuery.eq(any(), any())).thenReturn(closedQuery);
        when(closedQuery.one()).thenReturn(closedPayOrder);
        doReturn(closedQuery).when(payOrderService).lambdaQuery();

        assertTrue(payOrderService.handlePaySuccess("88007", 4750L, "aliPay", LocalDateTime.now()));
        verify(voucherOrderService, never()).markOrderPaid(eq(9041L), any(), any());
    }
}
