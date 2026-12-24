package com.zrl.rlmall.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.zrl.rlmall.config.RequestIdFilter;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.exception.BizException;
import com.zrl.rlmall.lock.Lock;
import com.zrl.rlmall.lock.LockAspect;
import com.zrl.rlmall.lock.LockStrategy;
import com.zrl.rlmall.service.VoucherOrderService;
import com.zrl.rlmall.service.impl.VoucherOrderServiceImpl;
import com.zrl.rlmall.utils.RedisConstants;
import com.zrl.rlmall.utils.RedisIdWorker;
import com.zrl.rlmall.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 05 阶段：秒杀削峰与 RabbitMQ 升级单元测试。
 * <p>
 * 覆盖链路追踪消息头透传、延迟消息头注入、JSON 序列化兼容性、秒杀生产端发送与失败回补、
 * 消费端落库与重复键幂等、错误恢复队列反查防误回补等核心场景。
 */
class SeckillRabbitMqTest {

    @AfterEach
    void tearDown() {
        MDC.clear();
        UserHolder.removeUser();
    }

    @Test
    @DisplayName("BasicIdMessageProcessor 应透传当前线程 MDC 中的 requestId，缺失时自动生成 32 位 UUID")
    void basicIdMessageProcessor_shouldPropagateOrGenerateRequestId() {
        BasicIdMessageProcessor processor = new BasicIdMessageProcessor();

        // 1. 当前线程存在 requestId 时，应原样写入消息头
        MDC.put(RequestIdFilter.REQUEST_ID_HEADER, "req-seckill-001");
        Message msgWithTrace = new Message("{}".getBytes(StandardCharsets.UTF_8), new MessageProperties());
        processor.postProcessMessage(msgWithTrace);
        assertEquals("req-seckill-001", msgWithTrace.getMessageProperties().getHeader(RequestIdFilter.REQUEST_ID_HEADER));

        // 2. 当前线程无 requestId 时，应生成 32 位无横杠 UUID
        MDC.clear();
        Message msgWithoutTrace = new Message("{}".getBytes(StandardCharsets.UTF_8), new MessageProperties());
        processor.postProcessMessage(msgWithoutTrace);
        String generated = msgWithoutTrace.getMessageProperties().getHeader(RequestIdFilter.REQUEST_ID_HEADER);
        assertNotNull(generated);
        assertTrue(generated.matches("^[a-f0-9]{32}$"), "自动生成的 requestId 应为 32 位无横杠 UUID");
    }

    @Test
    @DisplayName("DelayedMessageProcessor 应同时写入 requestId 与 x-delay 毫秒头")
    void delayedMessageProcessor_shouldSetRequestIdAndDelayHeader() {
        MDC.put(RequestIdFilter.REQUEST_ID_HEADER, "req-delay-002");
        DelayedMessageProcessor processor = new DelayedMessageProcessor(Duration.ofSeconds(15));
        Message message = new Message("{}".getBytes(StandardCharsets.UTF_8), new MessageProperties());

        processor.postProcessMessage(message);

        assertEquals("req-delay-002", message.getMessageProperties().getHeader(RequestIdFilter.REQUEST_ID_HEADER));
        assertEquals(15000L, (Long) message.getMessageProperties().getHeader("x-delay"));
    }

    @Test
    @DisplayName("RabbitMqHelper 发送普通消息与延迟消息应携带 CorrelationData 与对应后置处理器")
    void rabbitMqHelper_shouldSendNormalAndDelayMessages() {
        RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);
        RabbitMqHelper helper = new RabbitMqHelper(rabbitTemplate);
        SeckillOrderMessage payload = new SeckillOrderMessage(10001L, 88L, 10L);

        // 1. 普通消息发送
        helper.send(MqConstants.Exchange.SECKILL_EXCHANGE, MqConstants.Key.SECKILL_ORDER_KEY, payload);
        ArgumentCaptor<MessagePostProcessor> processorCaptor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        ArgumentCaptor<CorrelationData> correlationCaptor = ArgumentCaptor.forClass(CorrelationData.class);
        verify(rabbitTemplate).convertAndSend(
                eq(MqConstants.Exchange.SECKILL_EXCHANGE),
                eq(MqConstants.Key.SECKILL_ORDER_KEY),
                eq(payload),
                processorCaptor.capture(),
                correlationCaptor.capture()
        );
        assertInstanceOf(BasicIdMessageProcessor.class, processorCaptor.getValue());
        assertNotNull(correlationCaptor.getValue().getId());

        // 2. 延迟消息发送
        helper.sendDelayMessage(
                MqConstants.Exchange.ORDER_DELAY_EXCHANGE,
                MqConstants.Key.ORDER_DELAY_KEY,
                payload,
                Duration.ofMillis(3000)
        );
        ArgumentCaptor<MessagePostProcessor> delayProcessorCaptor = ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(rabbitTemplate).convertAndSend(
                eq(MqConstants.Exchange.ORDER_DELAY_EXCHANGE),
                eq(MqConstants.Key.ORDER_DELAY_KEY),
                eq(payload),
                delayProcessorCaptor.capture(),
                any(CorrelationData.class)
        );
        assertInstanceOf(DelayedMessageProcessor.class, delayProcessorCaptor.getValue());
        Message testMsg = new Message("{}".getBytes(StandardCharsets.UTF_8), new MessageProperties());
        delayProcessorCaptor.getValue().postProcessMessage(testMsg);
        assertEquals(3000L, (Long) testMsg.getMessageProperties().getHeader("x-delay"));
    }

    @Test
    @DisplayName("Jackson2JsonMessageConverter 兼容 Long 转 String 全局配置并自动生成 messageId")
    void messageConverter_shouldRoundTripSeckillOrderMessageWithLongToStringSerializer() {
        ObjectMapper objectMapper = new ObjectMapper();
        SimpleModule longToStringModule = new SimpleModule();
        longToStringModule.addSerializer(Long.class, ToStringSerializer.instance);
        objectMapper.registerModule(longToStringModule);

        RabbitMqConfig config = new RabbitMqConfig();
        MessageConverter converter = config.messageConverter(objectMapper);

        SeckillOrderMessage source = new SeckillOrderMessage(900719925474099312L, 1001L, 20L);
        Message amqpMessage = converter.toMessage(source, new MessageProperties());
        assertNotNull(amqpMessage.getMessageProperties().getMessageId(), "应自动生成 messageId");

        Object deserialized = converter.fromMessage(amqpMessage);
        assertInstanceOf(SeckillOrderMessage.class, deserialized);
        assertEquals(source, deserialized);
    }

    @Test
    @DisplayName("seckillVoucher 预扣通过且 MQ 投递成功时直接返回 orderId 且不触发回补")
    @SuppressWarnings("unchecked")
    void seckillVoucher_shouldSendMqAndReturnOrderId() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisIdWorker redisIdWorker = mock(RedisIdWorker.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);

        VoucherOrderServiceImpl service = new VoucherOrderServiceImpl();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "redisIdWorker", redisIdWorker);
        ReflectionTestUtils.setField(service, "rabbitMqHelper", rabbitMqHelper);

        UserDTO user = new UserDTO();
        user.setId(42L);
        UserHolder.saveUser(user);

        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.emptyList()), eq("10"), eq("42")))
                .thenReturn(0L);
        when(redisIdWorker.nextId("order")).thenReturn(50001L);

        Result result = service.seckillVoucher(10L);

        assertTrue(result.getSuccess());
        assertEquals(50001L, result.getData());
        verify(rabbitMqHelper, times(1)).send(
                eq(MqConstants.Exchange.SECKILL_EXCHANGE),
                eq(MqConstants.Key.SECKILL_ORDER_KEY),
                eq(new SeckillOrderMessage(50001L, 42L, 10L))
        );
        // 仅执行 1 次 seckill.lua，不应执行回补脚本
        verify(redisTemplate, times(1)).execute(any(RedisScript.class), eq(Collections.emptyList()), eq("10"), eq("42"));
    }

    @Test
    @DisplayName("seckillVoucher 投递 MQ 抛异常时立即执行 Redis 回补脚本并返回友好提示")
    @SuppressWarnings("unchecked")
    void seckillVoucher_shouldRollbackRedisAndReturnFailWhenMqSendThrows() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisIdWorker redisIdWorker = mock(RedisIdWorker.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);

        VoucherOrderServiceImpl service = new VoucherOrderServiceImpl();
        ReflectionTestUtils.setField(service, "stringRedisTemplate", redisTemplate);
        ReflectionTestUtils.setField(service, "redisIdWorker", redisIdWorker);
        ReflectionTestUtils.setField(service, "rabbitMqHelper", rabbitMqHelper);

        UserDTO user = new UserDTO();
        user.setId(43L);
        UserHolder.saveUser(user);

        // 第 1 次为 seckill.lua（返回 0 预扣成功），第 2 次为 seckill_rollback.lua（返回 1 回补成功）
        when(redisTemplate.execute(any(RedisScript.class), eq(Collections.emptyList()), eq("11"), eq("43")))
                .thenReturn(0L, 1L);
        when(redisIdWorker.nextId("order")).thenReturn(50002L);
        doThrow(new AmqpConnectException(new RuntimeException("broker down")))
                .when(rabbitMqHelper)
                .send(anyString(), anyString(), any());

        Result result = service.seckillVoucher(11L);

        assertFalse(result.getSuccess());
        assertEquals("下单繁忙，请稍后再试", result.getErrorMsg());
        verify(redisTemplate, times(2)).execute(any(RedisScript.class), eq(Collections.emptyList()), eq("11"), eq("43"));
    }

    @Test
    @DisplayName("SeckillOrderConsumer 正常落库、遇重复键幂等跳过、遇其他异常向外抛出触发重试")
    void seckillOrderConsumer_shouldHandleNormalDuplicateAndRetryableErrors() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
        SeckillOrderConsumer consumer = new SeckillOrderConsumer(
                voucherOrderService, rabbitMqHelper, new OrderDelayProperties());
        SeckillOrderMessage message = new SeckillOrderMessage(60001L, 7L, 12L);

        // 1. 正常消费
        consumer.onSeckillOrder(message);
        ArgumentCaptor<VoucherOrder> orderCaptor = ArgumentCaptor.forClass(VoucherOrder.class);
        verify(voucherOrderService).createVoucherOrder(orderCaptor.capture());
        assertEquals(60001L, orderCaptor.getValue().getId());
        assertEquals(7L, orderCaptor.getValue().getUserId());
        assertEquals(12L, orderCaptor.getValue().getVoucherId());

        // 2. DuplicateKeyException 应被幂等吞掉不向外抛出
        doThrow(new DuplicateKeyException("Duplicate entry for uk_user_voucher"))
                .when(voucherOrderService).createVoucherOrder(any(VoucherOrder.class));
        assertDoesNotThrow(() -> consumer.onSeckillOrder(message));

        // 3. 其他运行时异常应向外抛出以触发 Spring AMQP 本地重试
        doThrow(new IllegalStateException("DB lock wait timeout"))
                .when(voucherOrderService).createVoucherOrder(any(VoucherOrder.class));
        assertThrows(IllegalStateException.class, () -> consumer.onSeckillOrder(message));
    }

    @Test
    @DisplayName("SeckillOrderErrorConsumer 反查未落库时触发 Redis 回补，已落库时绝不误回补")
    void seckillOrderErrorConsumer_shouldRollbackOnlyWhenOrderNotExists() {
        VoucherOrderService voucherOrderService = mock(VoucherOrderService.class);
        SeckillOrderErrorConsumer errorConsumer = new SeckillOrderErrorConsumer(voucherOrderService);
        SeckillOrderMessage msgNotExists = new SeckillOrderMessage(70001L, 9L, 15L);
        SeckillOrderMessage msgExists = new SeckillOrderMessage(70002L, 10L, 15L);

        when(voucherOrderService.existsOrder(70001L, 9L, 15L)).thenReturn(false);
        when(voucherOrderService.existsOrder(70002L, 10L, 15L)).thenReturn(true);

        // 1. 反查未落库 -> 必须执行回补
        errorConsumer.onSeckillOrderError(msgNotExists);
        verify(voucherOrderService, times(1)).rollbackRedisSeckill(15L, 9L);

        // 2. 反查已落库 -> 绝不回补
        errorConsumer.onSeckillOrderError(msgExists);
        verify(voucherOrderService, never()).rollbackRedisSeckill(15L, 10L);
    }

    @Test
    @DisplayName("回归验证(问题1)：createVoucherOrder 锁键细化至 userId:voucherId，同券抢锁超时抛出 BizException 拒绝静默 ACK")
    void createVoucherOrder_lockGranularityAndFailStrategyRegression() throws Exception {
        // 1. 核对生产类注解配置：锁键包含 userId 与 voucherId，策略为 FAIL_AFTER_RETRY_TIMEOUT
        Method method = VoucherOrderServiceImpl.class.getMethod("createVoucherOrder", VoucherOrder.class);
        Lock lockAnnotation = method.getAnnotation(Lock.class);
        assertNotNull(lockAnnotation);
        assertEquals(RedisConstants.LOCK_ORDER_KEY + "#{voucherOrder.userId}:#{voucherOrder.voucherId}", lockAnnotation.name());
        assertEquals(LockStrategy.FAIL_AFTER_RETRY_TIMEOUT, lockAnnotation.lockStrategy());

        // 2. 通过真实 LockAspect 代理执行：模拟同用户抢券 A(101) 与券 B(202) 互相独立，同券抢锁失败抛出 BizException
        RedissonClient redissonClient = mock(RedissonClient.class);
        RLock lockVoucherA = mock(RLock.class);
        RLock lockVoucherB = mock(RLock.class);
        when(redissonClient.getLock("lock:order:8888:101")).thenReturn(lockVoucherA);
        when(redissonClient.getLock("lock:order:8888:202")).thenReturn(lockVoucherB);
        // 券 A(101) 已被占用至超时，券 B(202) 空闲可获取
        when(lockVoucherA.tryLock(1L, -1L, TimeUnit.SECONDS)).thenReturn(false);
        when(lockVoucherB.tryLock(1L, -1L, TimeUnit.SECONDS)).thenReturn(true);
        when(lockVoucherB.isHeldByCurrentThread()).thenReturn(true);

        // 把真实 LockAspect 挂到代理上，拦截业务落库避免依赖真实 DB
        VoucherOrderServiceImpl stubTarget = new VoucherOrderServiceImpl() {
            @Override
            @Lock(
                    name = RedisConstants.LOCK_ORDER_KEY + "#{voucherOrder.userId}:#{voucherOrder.voucherId}",
                    lockStrategy = LockStrategy.FAIL_AFTER_RETRY_TIMEOUT,
                    failMsg = "订单处理并发冲突，等待重试"
            )
            public void createVoucherOrder(VoucherOrder voucherOrder) {
                // 仅验证切面是否放行
            }
        };
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(stubTarget);
        proxyFactory.addAspect(new LockAspect(redissonClient));
        VoucherOrderService proxy = proxyFactory.getProxy();
        SeckillOrderConsumer consumer = new SeckillOrderConsumer(
                proxy, mock(RabbitMqHelper.class), new OrderDelayProperties());

        // 场景 A：同用户券 A 持锁时，消费券 B(202) 走独立锁键 lock:order:8888:202，正常放行并解锁
        assertDoesNotThrow(() -> consumer.onSeckillOrder(new SeckillOrderMessage(9001L, 8888L, 202L)));
        verify(redissonClient).getLock("lock:order:8888:202");
        verify(lockVoucherB).unlock();

        // 场景 B：同用户同券 A(101) 抢锁超时时，消费端必须抛出 BizException 触发 MQ 重试，绝不静默 ACK
        BizException ex = assertThrows(BizException.class,
                () -> consumer.onSeckillOrder(new SeckillOrderMessage(9002L, 8888L, 101L)));
        assertEquals("订单处理并发冲突，等待重试", ex.getMessage());
        verify(redissonClient).getLock("lock:order:8888:101");
    }
}
