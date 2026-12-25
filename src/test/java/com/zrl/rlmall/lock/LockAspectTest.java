package com.zrl.rlmall.lock;

import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.exception.BizException;
import com.zrl.rlmall.utils.RedisConstants;
import com.zrl.rlmall.utils.UserHolder;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.core.Ordered;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 声明式 Redisson {@link Lock} 分布式锁 AOP 单元测试。
 * 基于真实 Spring AOP 代理与内存锁桩验证切面顺序、SpEL 解析、防重限流与多种抢锁策略，不依赖外部 Redis/MySQL。
 */
class LockAspectTest {

    private AnnotationConfigApplicationContext context;
    private LockTestService testService;
    private List<String> events;
    private List<String> acquiredLockNames;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        context = new AnnotationConfigApplicationContext(TestConfig.class);
        testService = context.getBean(LockTestService.class);
        events = context.getBean("events", List.class);
        acquiredLockNames = context.getBean("acquiredLockNames", List.class);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
        if (context != null) {
            context.close();
        }
    }

    @Test
    @DisplayName("@Lock(Ordered=0) 与低优先级事务切面叠加时：双线程互斥且严格按 加锁->开事务->业务->提交事务->解锁 执行")
    void testLockOrderBeforeTransactionAndMutualExclusion() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. 线程 1 先抢锁并停留在事务内部
            Future<String> f1 = pool.submit(() -> testService.txOrder(1001L, entered, release));
            assertTrue(entered.await(2, TimeUnit.SECONDS), "线程 1 应成功进入业务方法");

            // 2. 线程 2 并发请求同一 id，应立即被 FAIL_FAST 拦截并抛出自定义 failMsg
            BizException ex = assertThrows(BizException.class,
                    () -> testService.txOrder(1001L, new CountDownLatch(1), new CountDownLatch(0)));
            assertEquals("订单正在处理中", ex.getMessage());

            // 3. 放行线程 1，验证事务提交早于锁释放
            release.countDown();
            assertEquals("ok-1001", f1.get(2, TimeUnit.SECONDS));
            assertEquals(
                    List.of("lock:test:lock:1001", "txBegin", "business", "txCommit", "unlock:test:lock:1001"),
                    events
            );
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("autoUnlock=false 防重限流模式：TTL 内第 2 次拦截，TTL 到期后可重新发起")
    void testAutoUnlockFalseRateLimit() throws Exception {
        // 1. 首次调用成功，且不触发 unlock
        assertEquals("applied-2001", testService.rateLimitedApply(2001L));
        assertTrue(events.stream().noneMatch(e -> e.startsWith("unlock:")),
                "autoUnlock=false 模式下不应主动释放锁");

        // 2. 200ms TTL 内连续点击第 2 次，应立刻被拦截
        BizException ex = assertThrows(BizException.class, () -> testService.rateLimitedApply(2001L));
        assertEquals("请求太频繁，请稍后再试", ex.getMessage());

        // 3. 等待 TTL 过期后再次发起，应重新成功
        Thread.sleep(260);
        assertEquals("applied-2001", testService.rateLimitedApply(2001L));
    }

    @Test
    @DisplayName("加固4：autoUnlock=false 防重模式下业务抛异常时立即释放标记，允许用户立刻重试")
    void testAutoUnlockFalseReleasesOnExceptionForImmediateRetry() {
        // 1. 第 1 次业务失败抛异常
        assertThrows(BizException.class, () -> testService.rateLimitedFailOnce(2002L, true));
        // 2. 无需等待 200ms TTL，立即重试成功
        assertEquals("recovered-2002", testService.rateLimitedFailOnce(2002L, false));
    }

    @Test
    @DisplayName("autoUnlock=false 且未设置 leaseTime > 0 时前置校验直接抛出 BizException 防死锁")
    void testAutoUnlockFalseWithoutLeaseTimeThrows() {
        BizException ex = assertThrows(BizException.class, () -> testService.invalidAutoUnlock(3001L));
        assertTrue(ex.getMessage().contains("leaseTime > 0"));
    }

    @Test
    @DisplayName("SpEL 静态表达式可准确解析 UserHolder 当前登录用户 ID")
    void testSpelStaticUserHolder() {
        UserDTO user = new UserDTO();
        user.setId(9527L);
        user.setNickName("tester");
        UserHolder.saveUser(user);

        assertEquals("user-ok", testService.currentUserAction());
        assertEquals(List.of("lock:voucher:user:9527"), acquiredLockNames);
    }

    @Test
    @DisplayName("SpEL 嵌套对象属性解析与 SKIP_FAST 抢锁失败静默返回 null")
    void testNestedSpelAndSkipFast() throws Exception {
        VoucherOrder order = new VoucherOrder();
        order.setUserId(888L);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> testService.nestedObjectAction(order, entered, release));
            assertTrue(entered.await(2, TimeUnit.SECONDS));

            // 同一用户并发触发 SKIP_FAST，应静默返回 null
            assertNull(testService.nestedObjectAction(order, new CountDownLatch(1), new CountDownLatch(0)));

            release.countDown();
            assertEquals("order-888", f1.get(2, TimeUnit.SECONDS));
            assertEquals(List.of(RedisConstants.LOCK_ORDER_KEY + "888"), acquiredLockNames);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("SKIP_AFTER_RETRY_TIMEOUT 策略在等待期内等锁释放后可成功进入")
    void testSkipAfterRetryTimeoutWaitsAndAcquires() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 线程 1 先持锁 100ms 后释放
            Future<String> f1 = pool.submit(() -> testService.retryTimeoutAction(5001L, entered, release));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            pool.submit(() -> {
                try {
                    Thread.sleep(80);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    release.countDown();
                }
            });

            // 线程 2 等待超时为 400ms，应在线程 1 释放后抢锁成功
            String res2 = testService.retryTimeoutAction(5001L, new CountDownLatch(1), new CountDownLatch(0));
            assertEquals("retry-5001", f1.get(2, TimeUnit.SECONDS));
            assertEquals("retry-5001", res2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("加固1：SpEL 动态键求值为 null 或空白串时拒绝加锁并抛出 BizException")
    void testNullOrBlankSpelKeyRejected() {
        BizException exNull = assertThrows(BizException.class, () -> testService.rateLimitedApply(null));
        assertTrue(exNull.getMessage().contains("orderId"));

        BizException exBlank = assertThrows(BizException.class, () -> testService.blankKeyAction("   "));
        assertTrue(exBlank.getMessage().contains("bizKey"));

        assertTrue(acquiredLockNames.isEmpty(), "锁键参数为空时不应触发 Redisson 抢锁");
    }

    @Test
    @DisplayName("加固2：finally 解锁抛出 Redis 异常时只记录日志，不覆盖业务方法抛出的主异常")
    void testUnlockExceptionDoesNotSwallowBusinessException() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> testService.failBusinessAndFailUnlock("broken-lock"));
        assertEquals("MySQL 库存不足", ex.getMessage());
    }

    @Test
    @DisplayName("加固3：SKIP_FAST 遇到基本类型 boolean/int 返回值抢锁失败时返回零值，不抛拆箱 NPE")
    void testPrimitiveReturnTypeSkipFastReturnsDefaultZeroValue() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> f1 = pool.submit(() -> testService.primitiveBooleanAction(7001L, entered, release));
            assertTrue(entered.await(2, TimeUnit.SECONDS));

            // 线程 2 抢锁失败：boolean 返回 false，int 返回 0，不触发拆箱 NullPointerException
            assertFalse(testService.primitiveBooleanAction(7001L, new CountDownLatch(1), new CountDownLatch(0)));
            assertEquals(0, testService.primitiveIntAction(7001L));

            release.countDown();
            assertTrue(f1.get(2, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 模拟 Spring {@code @Transactional}（默认 LOWEST_PRECEDENCE）的标记注解。
     */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @interface MockTx {
    }

    /**
     * 模拟 Spring 事务切面，优先级设为 {@link Ordered#LOWEST_PRECEDENCE}。
     */
    @Aspect
    static class MockTxAspect implements Ordered {
        private final List<String> events;

        MockTxAspect(List<String> events) {
            this.events = events;
        }

        @Around("@annotation(com.zrl.rlmall.lock.LockAspectTest.MockTx)")
        public Object aroundTx(ProceedingJoinPoint pjp) throws Throwable {
            events.add("txBegin");
            Object result = pjp.proceed();
            events.add("txCommit");
            return result;
        }

        @Override
        public int getOrder() {
            return Ordered.LOWEST_PRECEDENCE;
        }
    }

    /**
     * 被 Spring AOP 代理的测试业务 Bean。
     */
    static class LockTestService {
        private final List<String> events;

        LockTestService(List<String> events) {
            this.events = events;
        }

        @Lock(name = "test:lock:#{id}", lockStrategy = LockStrategy.FAIL_FAST, failMsg = "订单正在处理中")
        @MockTx
        public String txOrder(Long id, CountDownLatch entered, CountDownLatch release) throws InterruptedException {
            events.add("business");
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return "ok-" + id;
        }

        @Lock(name = "lock:pay:apply:#{orderId}", leaseTime = 200, timeUnit = TimeUnit.MILLISECONDS,
                autoUnlock = false, lockStrategy = LockStrategy.FAIL_FAST)
        public String rateLimitedApply(Long orderId) {
            return "applied-" + orderId;
        }

        @Lock(name = "lock:pay:retry:#{orderId}", leaseTime = 200, timeUnit = TimeUnit.MILLISECONDS,
                autoUnlock = false, lockStrategy = LockStrategy.FAIL_FAST)
        public String rateLimitedFailOnce(Long orderId, boolean shouldFail) {
            if (shouldFail) {
                throw new BizException("渠道暂不可用");
            }
            return "recovered-" + orderId;
        }

        @Lock(name = "lock:invalid:#{orderId}", autoUnlock = false)
        public String invalidAutoUnlock(Long orderId) {
            return "never-" + orderId;
        }

        @Lock(name = "lock:voucher:user:#{T(com.zrl.rlmall.utils.UserHolder).getUser().id}",
                lockStrategy = LockStrategy.SKIP_FAST)
        public String currentUserAction() {
            return "user-ok";
        }

        @Lock(name = RedisConstants.LOCK_ORDER_KEY + "#{voucherOrder.userId}",
                lockStrategy = LockStrategy.SKIP_FAST)
        public String nestedObjectAction(VoucherOrder voucherOrder, CountDownLatch entered, CountDownLatch release)
                throws InterruptedException {
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return "order-" + voucherOrder.getUserId();
        }

        @Lock(name = "lock:retry:#{id}", waitTime = 400, timeUnit = TimeUnit.MILLISECONDS,
                lockStrategy = LockStrategy.SKIP_AFTER_RETRY_TIMEOUT)
        public String retryTimeoutAction(Long id, CountDownLatch entered, CountDownLatch release)
                throws InterruptedException {
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return "retry-" + id;
        }

        @Lock(name = "lock:blank:#{bizKey}", lockStrategy = LockStrategy.FAIL_FAST)
        public String blankKeyAction(String bizKey) {
            return bizKey;
        }

        @Lock(name = "lock:unlock-fail:#{key}", lockStrategy = LockStrategy.FAIL_FAST)
        public void failBusinessAndFailUnlock(String key) {
            throw new IllegalStateException("MySQL 库存不足");
        }

        @Lock(name = "lock:primitive:#{id}", lockStrategy = LockStrategy.SKIP_FAST)
        public boolean primitiveBooleanAction(Long id, CountDownLatch entered, CountDownLatch release)
                throws InterruptedException {
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return true;
        }

        @Lock(name = "lock:primitive:#{id}", lockStrategy = LockStrategy.SKIP_FAST)
        public int primitiveIntAction(Long id) {
            return 42;
        }
    }

    @Configuration
    @EnableAspectJAutoProxy
    static class TestConfig {

        @Bean("events")
        List<String> events() {
            return new CopyOnWriteArrayList<>();
        }

        @Bean("acquiredLockNames")
        List<String> acquiredLockNames() {
            return new CopyOnWriteArrayList<>();
        }

        @Bean
        RedissonClient redissonClient(List<String> events, List<String> acquiredLockNames) {
            Map<String, RLock> lockPool = new ConcurrentHashMap<>();
            Map<String, RBucket<Object>> bucketPool = new ConcurrentHashMap<>();
            RedissonClient client = Mockito.mock(RedissonClient.class);
            when(client.getLock(anyString())).thenAnswer(inv -> {
                String name = inv.getArgument(0);
                return lockPool.computeIfAbsent(name, key -> createInMemoryLock(key, events, acquiredLockNames));
            });
            when(client.getBucket(anyString())).thenAnswer(inv -> {
                String name = inv.getArgument(0);
                return bucketPool.computeIfAbsent(name, key -> createInMemoryBucket(key, events, acquiredLockNames));
            });
            return client;
        }

        /**
         * 构造支持不可重入 setIfAbsent + TTL + delete 的内存 RBucket 桩，用于测试防重限流模式。
         */
        @SuppressWarnings("unchecked")
        private static RBucket<Object> createInMemoryBucket(String name, List<String> events, List<String> acquiredLockNames) {
            RBucket<Object> bucket = Mockito.mock(RBucket.class);
            AtomicReference<Long> expireAtMillis = new AtomicReference<>(0L);

            when(bucket.setIfAbsent(any(), any(Duration.class))).thenAnswer(inv -> {
                Duration ttl = inv.getArgument(1);
                synchronized (bucket) {
                    long now = System.currentTimeMillis();
                    if (now < expireAtMillis.get()) {
                        return false;
                    }
                    expireAtMillis.set(now + ttl.toMillis());
                    events.add("ratelimit:" + name);
                    acquiredLockNames.add(name);
                    return true;
                }
            });

            when(bucket.delete()).thenAnswer(inv -> {
                synchronized (bucket) {
                    expireAtMillis.set(0L);
                    events.add("ratelimit-del:" + name);
                    return true;
                }
            });
            return bucket;
        }

        @Bean
        LockAspect lockAspect(RedissonClient redissonClient) {
            return new LockAspect(redissonClient);
        }

        @Bean
        MockTxAspect mockTxAspect(List<String> events) {
            return new MockTxAspect(events);
        }

        @Bean
        LockTestService lockTestService(List<String> events) {
            return new LockTestService(events);
        }

        /**
         * 构造支持租期过期、等待超时与当前线程持有判断的内存 RLock 桩，用于离线并发测试。
         */
        private static RLock createInMemoryLock(String name, List<String> events, List<String> acquiredLockNames) {
            RLock lock = Mockito.mock(RLock.class);
            AtomicReference<Thread> owner = new AtomicReference<>();
            AtomicReference<Long> expireAtMillis = new AtomicReference<>(Long.MAX_VALUE);

            try {
                when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(inv -> {
                    long waitTime = inv.getArgument(0);
                    long leaseTime = inv.getArgument(1);
                    TimeUnit unit = inv.getArgument(2);
                    long deadline = System.currentTimeMillis() + Math.max(0, unit.toMillis(waitTime));

                    while (true) {
                        synchronized (lock) {
                            // 若已有锁已过租期，自动视为过期释放
                            if (owner.get() != null && System.currentTimeMillis() >= expireAtMillis.get()) {
                                owner.set(null);
                                expireAtMillis.set(Long.MAX_VALUE);
                            }
                            if (owner.get() == null) {
                                owner.set(Thread.currentThread());
                                long leaseMs = leaseTime > 0 ? unit.toMillis(leaseTime) : 30_000L;
                                expireAtMillis.set(System.currentTimeMillis() + leaseMs);
                                events.add("lock:" + name);
                                acquiredLockNames.add(name);
                                return true;
                            }
                        }
                        if (System.currentTimeMillis() >= deadline) {
                            return false;
                        }
                        Thread.sleep(10);
                    }
                });
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            when(lock.isHeldByCurrentThread()).thenAnswer(inv -> {
                synchronized (lock) {
                    return owner.get() == Thread.currentThread()
                            && System.currentTimeMillis() < expireAtMillis.get();
                }
            });

            Mockito.doAnswer(inv -> {
                if (name.startsWith("lock:unlock-fail:")) {
                    throw new RuntimeException("Redis connection reset");
                }
                synchronized (lock) {
                    if (owner.get() == Thread.currentThread()) {
                        owner.set(null);
                        expireAtMillis.set(Long.MAX_VALUE);
                        events.add("unlock:" + name);
                    }
                }
                return null;
            }).when(lock).unlock();

            return lock;
        }
    }
}
