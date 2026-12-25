package com.zrl.rlmall.order;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.UpdateChainWrapper;
import com.zrl.rlmall.dto.OrderDelayQueryDTO;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.entity.SeckillVoucher;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.mq.MqConstants;
import com.zrl.rlmall.mq.OrderDelayCloseConsumer;
import com.zrl.rlmall.mq.OrderDelayProperties;
import com.zrl.rlmall.mq.RabbitMqHelper;
import com.zrl.rlmall.mq.SeckillOrderConsumer;
import com.zrl.rlmall.mq.SeckillOrderMessage;
import com.zrl.rlmall.pay.service.PayOrderService;
import com.zrl.rlmall.service.SeckillVoucherService;
import com.zrl.rlmall.service.VoucherOrderService;
import com.zrl.rlmall.service.impl.VoucherOrderServiceImpl;
import com.zrl.rlmall.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 06 阶段单元测试：覆盖 7 级阶梯延迟队列、消费端早停/重投/关单分支、
 * 事务提交后回补 Redis 以及订单支付/核销/查询 CAS 状态机。
 */
class OrderDelayCloseTest {

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void shouldSumDefaultSevenLevelDelaysToThirtyMinutes() {
        OrderDelayProperties properties = new OrderDelayProperties();
        OrderDelayQueryDTO dto = OrderDelayQueryDTO.init(1001L, properties.getDelayMillis());

        long totalMs = 0L;
        int steps = 0;
        while (dto.hasNextDelay()) {
            totalMs += dto.removeFirst();
            steps++;
        }

        assertEquals(7, steps);
        assertEquals(1_800_000L, totalMs);
        // 验证 DTO 弹出不会污染原始配置列表
        assertEquals(7, properties.getDelayMillis().size());
    }

    @Test
    void shouldSendFirstDelayMessageAfterSeckillOrderSaved() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        OrderDelayProperties properties = new OrderDelayProperties();
        properties.setDelayMillis(List.of(2000L, 3000L));

        SeckillOrderConsumer consumer = new SeckillOrderConsumer(voucherOrderService, rabbitMqHelper, properties);
        consumer.onSeckillOrder(new SeckillOrderMessage(2001L, 10L, 5L));

        ArgumentCaptor<OrderDelayQueryDTO> dtoCaptor = ArgumentCaptor.forClass(OrderDelayQueryDTO.class);
        verify(rabbitMqHelper).sendDelayMessage(
                eq(MqConstants.Exchange.ORDER_DELAY_EXCHANGE),
                eq(MqConstants.Key.ORDER_DELAY_KEY),
                dtoCaptor.capture(),
                eq(Duration.ofMillis(2000L))
        );
        assertEquals(2001L, dtoCaptor.getValue().getOrderId());
        assertEquals(List.of(3000L), dtoCaptor.getValue().getDelayMillis());
    }

    @Test
    void shouldNotSendDelayMessageWhenDuplicateKeyIgnored() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        OrderDelayProperties properties = new OrderDelayProperties();
        doThrow(new DuplicateKeyException("duplicate")).when(voucherOrderService).createVoucherOrder(any());

        SeckillOrderConsumer consumer = new SeckillOrderConsumer(voucherOrderService, rabbitMqHelper, properties);
        consumer.onSeckillOrder(new SeckillOrderMessage(2002L, 10L, 5L));

        verify(rabbitMqHelper, never()).sendDelayMessage(any(), any(), any(), any());
    }

    @Test
    void shouldStopWhenOrderAlreadyPaidOrMissing() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        PayOrderService payOrderService = mock(PayOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        OrderDelayCloseConsumer consumer = new OrderDelayCloseConsumer(voucherOrderService, payOrderService, rabbitMqHelper);

        // 1. 订单已支付
        VoucherOrder paidOrder = new VoucherOrder().setId(3001L).setStatus(2).setUserId(10L).setVoucherId(5L);
        when(voucherOrderService.getById(3001L)).thenReturn(paidOrder);
        consumer.onOrderDelayCheck(OrderDelayQueryDTO.init(3001L, List.of(5000L)));

        // 2. 订单不存在
        when(voucherOrderService.getById(3002L)).thenReturn(null);
        consumer.onOrderDelayCheck(OrderDelayQueryDTO.init(3002L, List.of(5000L)));

        verify(rabbitMqHelper, never()).sendDelayMessage(any(), any(), any(), any());
        verify(voucherOrderService, never()).cancelTimeoutOrder(any(), any(), any());
    }

    @Test
    void shouldRequeueNextDelayAndReturnWithoutCancelingWhenDelaysRemain() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        PayOrderService payOrderService = mock(PayOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        OrderDelayCloseConsumer consumer = new OrderDelayCloseConsumer(voucherOrderService, payOrderService, rabbitMqHelper);

        VoucherOrder unpaidOrder = new VoucherOrder().setId(3003L).setStatus(1).setUserId(10L).setVoucherId(5L);
        when(voucherOrderService.getById(3003L)).thenReturn(unpaidOrder);

        OrderDelayQueryDTO dto = OrderDelayQueryDTO.init(3003L, List.of(5000L, 15000L));
        consumer.onOrderDelayCheck(dto);

        verify(rabbitMqHelper).sendDelayMessage(
                eq(MqConstants.Exchange.ORDER_DELAY_EXCHANGE),
                eq(MqConstants.Key.ORDER_DELAY_KEY),
                eq(dto),
                eq(Duration.ofMillis(5000L))
        );
        assertEquals(List.of(15000L), dto.getDelayMillis());
        // 关键回归验证：必须立即 return，绝不能穿透调用 cancelTimeoutOrder
        verify(voucherOrderService, never()).cancelTimeoutOrder(any(), any(), any());
    }

    @Test
    void shouldCancelTimeoutOrderWhenDelaysExhausted() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        PayOrderService payOrderService = mock(PayOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        OrderDelayCloseConsumer consumer = new OrderDelayCloseConsumer(voucherOrderService, payOrderService, rabbitMqHelper);

        VoucherOrder unpaidOrder = new VoucherOrder().setId(3004L).setStatus(1).setUserId(10L).setVoucherId(5L);
        when(voucherOrderService.getById(3004L)).thenReturn(unpaidOrder);

        consumer.onOrderDelayCheck(OrderDelayQueryDTO.init(3004L, List.of()));

        verify(rabbitMqHelper, never()).sendDelayMessage(any(), any(), any(), any());
        verify(voucherOrderService).cancelTimeoutOrder(3004L, 5L, 10L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldRollbackRedisAfterTransactionCommitWhenCancelCasSucceeds() {
        VoucherOrderServiceImpl service = spy(new VoucherOrderServiceImpl());
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        SeckillVoucherService seckillVoucherService = mock(SeckillVoucherService.class);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);

        LambdaUpdateChainWrapper<VoucherOrder> orderUpdate = mock(LambdaUpdateChainWrapper.class);
        when(orderUpdate.set(any(), any())).thenReturn(orderUpdate);
        when(orderUpdate.eq(any(), any())).thenReturn(orderUpdate);
        when(orderUpdate.update()).thenReturn(true);
        doReturn(orderUpdate).when(service).lambdaUpdate();

        UpdateChainWrapper<SeckillVoucher> stockUpdate = mock(UpdateChainWrapper.class);
        when(stockUpdate.setSql("stock = stock + 1")).thenReturn(stockUpdate);
        when(stockUpdate.eq("voucher_id", 5L)).thenReturn(stockUpdate);
        when(stockUpdate.update()).thenReturn(true);
        when(seckillVoucherService.update()).thenReturn(stockUpdate);

        // 模拟 Spring 事务同步激活
        TransactionSynchronizationManager.initSynchronization();
        service.cancelTimeoutOrder(4001L, 5L, 10L);

        // 事务提交前：MySQL 库存已回补，但 Redis 尚未执行回滚脚本
        verify(stockUpdate).update();
        verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), any(), any());

        // 模拟事务提交后回调
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }
        verify(redisTemplate).execute(any(RedisScript.class), anyList(), eq("5"), eq("10"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSkipStockRollbackWhenCancelCasFails() {
        VoucherOrderServiceImpl service = spy(new VoucherOrderServiceImpl());
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        SeckillVoucherService seckillVoucherService = mock(SeckillVoucherService.class);
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);

        LambdaUpdateChainWrapper<VoucherOrder> orderUpdate = mock(LambdaUpdateChainWrapper.class);
        when(orderUpdate.set(any(), any())).thenReturn(orderUpdate);
        when(orderUpdate.eq(any(), any())).thenReturn(orderUpdate);
        when(orderUpdate.update()).thenReturn(false);
        doReturn(orderUpdate).when(service).lambdaUpdate();

        service.cancelTimeoutOrder(4002L, 5L, 10L);

        verify(seckillVoucherService, never()).update();
        verify(redisTemplate, never()).execute(any(RedisScript.class), anyList(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldGuardPayAndUseWithCasAndReturnPreciseErrors() {
        UserDTO user = new UserDTO();
        user.setId(10L);
        UserHolder.saveUser(user);

        VoucherOrderServiceImpl service = spy(new VoucherOrderServiceImpl());

        // 1. 非法支付方式直接拦截
        Result badPayType = service.payOrder(5001L, 9);
        assertFalse(badPayType.getSuccess());

        // 2. payOrder CAS 成功
        LambdaUpdateChainWrapper<VoucherOrder> payUpdateOk = mock(LambdaUpdateChainWrapper.class);
        when(payUpdateOk.set(any(), any())).thenReturn(payUpdateOk);
        when(payUpdateOk.eq(any(), any())).thenReturn(payUpdateOk);
        when(payUpdateOk.update()).thenReturn(true);
        doReturn(payUpdateOk).when(service).lambdaUpdate();
        assertTrue(service.payOrder(5001L, 1).getSuccess());

        // 3. payOrder CAS 失败且订单已取消
        LambdaUpdateChainWrapper<VoucherOrder> payUpdateFail = mock(LambdaUpdateChainWrapper.class);
        when(payUpdateFail.set(any(), any())).thenReturn(payUpdateFail);
        when(payUpdateFail.eq(any(), any())).thenReturn(payUpdateFail);
        when(payUpdateFail.update()).thenReturn(false);
        doReturn(payUpdateFail).when(service).lambdaUpdate();

        LambdaQueryChainWrapper<VoucherOrder> canceledQuery = mock(LambdaQueryChainWrapper.class);
        when(canceledQuery.eq(any(), any())).thenReturn(canceledQuery);
        when(canceledQuery.one()).thenReturn(new VoucherOrder().setId(5002L).setUserId(10L).setStatus(4));
        doReturn(canceledQuery).when(service).lambdaQuery();

        Result canceledPay = service.payOrder(5002L, 1);
        assertFalse(canceledPay.getSuccess());
        assertEquals("订单已超时取消，无法支付", canceledPay.getErrorMsg());

        // 4. useVoucherOrder CAS 失败且订单未支付
        LambdaQueryChainWrapper<VoucherOrder> unpaidQuery = mock(LambdaQueryChainWrapper.class);
        when(unpaidQuery.eq(any(), any())).thenReturn(unpaidQuery);
        when(unpaidQuery.one()).thenReturn(new VoucherOrder().setId(5003L).setUserId(10L).setStatus(1));
        doReturn(unpaidQuery).when(service).lambdaQuery();

        Result unpaidUse = service.useVoucherOrder(5003L);
        assertFalse(unpaidUse.getSuccess());
        assertEquals("订单尚未支付，无法核销", unpaidUse.getErrorMsg());

        // 5. queryOrderById 查到本人订单
        Result found = service.queryOrderById(5003L);
        assertTrue(found.getSuccess());
    }
}
