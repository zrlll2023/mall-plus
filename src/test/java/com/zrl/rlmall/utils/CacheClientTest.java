package com.zrl.rlmall.utils;

import cn.hutool.json.JSONUtil;
import com.zrl.rlmall.config.ThreadPoolConfig;
import com.zrl.rlmall.entity.Shop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.MDC;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static com.zrl.rlmall.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.zrl.rlmall.utils.RedisConstants.LOCK_SHOP_ID_KEY;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * {@link CacheClient} 单元测试：验证逻辑过期并发异步重建、同线程 Redisson 加解锁、
 * 跨线程 MDC 透传、冷数据回源防穿透与 JSON 非二次转义。
 */
class CacheClientTest {

    private Map<String, String> redisStore;
    private Map<String, ReentrantLock> lockStore;
    private ThreadPoolTaskExecutor cacheRebuildExecutor;
    private CacheClient cacheClient;

    @BeforeEach
    void setUp() {
        redisStore = new ConcurrentHashMap<>();
        lockStore = new ConcurrentHashMap<>();

        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString());
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));

        // 使用真实 ReentrantLock 严格模拟 Redisson RLock 的同线程校验语义
        RedissonClient redissonClient = mock(RedissonClient.class);
        when(redissonClient.getLock(anyString())).thenAnswer(inv -> {
            String lockKey = inv.getArgument(0);
            ReentrantLock jdkLock = lockStore.computeIfAbsent(lockKey, k -> new ReentrantLock());
            RLock rLock = mock(RLock.class);
            when(rLock.tryLock()).thenAnswer(i -> jdkLock.tryLock());
            when(rLock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(i -> {
                long waitTime = i.getArgument(0);
                TimeUnit unit = i.getArgument(2);
                return jdkLock.tryLock(waitTime, unit);
            });
            when(rLock.isHeldByCurrentThread()).thenAnswer(i -> jdkLock.isHeldByCurrentThread());
            doAnswer(i -> {
                jdkLock.unlock();
                return null;
            }).when(rLock).unlock();
            return rLock;
        });

        cacheRebuildExecutor = new ThreadPoolConfig().cacheRebuildExecutor();
        cacheClient = new CacheClient(stringRedisTemplate, redissonClient, cacheRebuildExecutor);
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
        UserHolder.removeUser();
        cacheRebuildExecutor.shutdown();
    }

    @Test
    void setWithLogicalExpire_shouldStoreNestedJsonWithoutDoubleEscaping() {
        Shop shop = new Shop();
        shop.setId(1L);
        shop.setName("103茶餐厅");

        cacheClient.setWithLogicalExpire(CACHE_SHOP_KEY + 1L, shop, 30, TimeUnit.SECONDS);

        String rawJson = redisStore.get(CACHE_SHOP_KEY + 1L);
        assertNotNull(rawJson);
        // 确认 data 是嵌套对象而非被转义的字符串
        assertTrue(rawJson.contains("\"data\":{"));
        assertFalse(rawJson.contains("\\\"name\\\""));
    }

    @Test
    void queryWithLogicalExpire_shouldReturnCachedDataWithoutDbQueryWhenNotExpired() {
        Shop shop = new Shop();
        shop.setId(1L);
        shop.setName("未过期商铺");
        cacheClient.setWithLogicalExpire(CACHE_SHOP_KEY + 1L, shop, 60, TimeUnit.SECONDS);

        AtomicInteger dbCalls = new AtomicInteger(0);
        Shop result = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 1L, Shop.class,
                id -> {
                    dbCalls.incrementAndGet();
                    return shop;
                },
                30, TimeUnit.MINUTES);

        assertNotNull(result);
        assertEquals("未过期商铺", result.getName());
        assertEquals(0, dbCalls.get());
    }

    @Test
    void queryWithLogicalExpire_shouldReturnOldValueImmediatelyAndRebuildOnceUnder100Concurrency() throws Exception {
        // 1. 预置一条已逻辑过期的商铺缓存
        Shop oldShop = new Shop();
        oldShop.setId(1L);
        oldShop.setName("旧商铺名");
        RedisData expiredData = new RedisData();
        expiredData.setData(oldShop);
        expiredData.setExpireTime(LocalDateTime.now().minusSeconds(5));
        redisStore.put(CACHE_SHOP_KEY + 1L, JSONUtil.toJsonStr(expiredData));

        AtomicInteger dbCalls = new AtomicInteger(0);
        AtomicReference<String> rebuildThreadName = new AtomicReference<>();
        AtomicReference<String> rebuildRequestId = new AtomicReference<>();
        CountDownLatch rebuildDoneLatch = new CountDownLatch(1);

        int concurrency = 100;
        ExecutorService callers = Executors.newFixedThreadPool(16);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Shop>> futures = new ArrayList<>(concurrency);

        // 2. 100 并发请求同时查询已逻辑过期的商铺
        for (int i = 0; i < concurrency; i++) {
            futures.add(callers.submit(() -> {
                MDC.put("requestId", "req-cache-100");
                try {
                    startGate.await();
                    return cacheClient.queryWithLogicalExpire(
                            CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 1L, Shop.class,
                            id -> {
                                dbCalls.incrementAndGet();
                                rebuildThreadName.set(Thread.currentThread().getName());
                                rebuildRequestId.set(MDC.get("requestId"));
                                try {
                                    Thread.sleep(100);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                Shop fresh = new Shop();
                                fresh.setId(id);
                                fresh.setName("新商铺名");
                                rebuildDoneLatch.countDown();
                                return fresh;
                            },
                            30, TimeUnit.MINUTES);
                } finally {
                    MDC.clear();
                }
            }));
        }

        long startMs = System.currentTimeMillis();
        startGate.countDown();
        for (Future<Shop> future : futures) {
            Shop shop = future.get(3, TimeUnit.SECONDS);
            assertNotNull(shop);
            assertEquals("旧商铺名", shop.getName());
        }
        long elapsedMs = System.currentTimeMillis() - startMs;
        callers.shutdownNow();

        // 3. 等待后台异步重建完成并校验：仅 1 次回源、运行在 cache-rebuild-* 线程且透传 requestId
        assertTrue(rebuildDoneLatch.await(3, TimeUnit.SECONDS));
        // 留出极短时间让 setWithLogicalExpire 与 finally 完成
        Thread.sleep(50);

        assertEquals(1, dbCalls.get(), "高并发下应仅触发 1 次 DB 重建");
        assertNotNull(rebuildThreadName.get());
        assertTrue(rebuildThreadName.get().startsWith("cache-rebuild-"));
        assertEquals("req-cache-100", rebuildRequestId.get());
        assertTrue(elapsedMs < 1000, "主线程应零阻塞返回旧值");

        // 4. 验证后续查询已命中最新重建后的缓存
        Shop latest = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 1L, Shop.class,
                id -> {
                    fail("缓存已刷新，不应再查 DB");
                    return null;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(latest);
        assertEquals("新商铺名", latest.getName());
    }

    @Test
    void queryWithLogicalExpire_shouldLoadColdDataAndCacheNullPlaceholder() {
        // 1. 冷数据存在：首次回源 DB 并以逻辑过期格式回写，第二次直接命中缓存
        AtomicInteger existDbCalls = new AtomicInteger(0);
        Shop loaded = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 2L, Shop.class,
                id -> {
                    existDbCalls.incrementAndGet();
                    Shop s = new Shop();
                    s.setId(id);
                    s.setName("冷启动商铺");
                    return s;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(loaded);
        assertEquals("冷启动商铺", loaded.getName());
        assertEquals(1, existDbCalls.get());

        Shop secondRead = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 2L, Shop.class,
                id -> {
                    existDbCalls.incrementAndGet();
                    return null;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(secondRead);
        assertEquals("冷启动商铺", secondRead.getName());
        assertEquals(1, existDbCalls.get());

        // 2. 冷数据不存在：首次写空值占位，第二次直接返回 null 不穿透 DB
        AtomicInteger missDbCalls = new AtomicInteger(0);
        Shop missing1 = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 999L, Shop.class,
                id -> {
                    missDbCalls.incrementAndGet();
                    return null;
                },
                30, TimeUnit.MINUTES);
        Shop missing2 = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 999L, Shop.class,
                id -> {
                    missDbCalls.incrementAndGet();
                    return null;
                },
                30, TimeUnit.MINUTES);
        assertNull(missing1);
        assertNull(missing2);
        assertEquals(1, missDbCalls.get());
    }

    @Test
    void queryWithLogicalExpire_shouldReleaseRebuildingKeyWhenExecutorRejects() throws Exception {
        // 1. 预置一条已逻辑过期的商铺缓存，并构造首次提交抛异常、第二次正常执行的线程池桩
        Shop oldShop = new Shop();
        oldShop.setId(3L);
        oldShop.setName("旧商铺-拒绝测试");
        RedisData expiredData = new RedisData();
        expiredData.setData(oldShop);
        expiredData.setExpireTime(LocalDateTime.now().minusSeconds(5));
        redisStore.put(CACHE_SHOP_KEY + 3L, JSONUtil.toJsonStr(expiredData));

        ThreadPoolTaskExecutor flakyExecutor = spy(cacheRebuildExecutor);
        doThrow(new RejectedExecutionException("模拟线程池关闭拒绝"))
                .doCallRealMethod()
                .when(flakyExecutor).execute(any(Runnable.class));

        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> redisStore.get(inv.getArgument(0)));
        doAnswer(inv -> {
            redisStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString());

        RedissonClient redissonClient = mock(RedissonClient.class);
        when(redissonClient.getLock(anyString())).thenAnswer(inv -> {
            ReentrantLock jdkLock = lockStore.computeIfAbsent(inv.getArgument(0), k -> new ReentrantLock());
            RLock rLock = mock(RLock.class);
            when(rLock.tryLock()).thenAnswer(i -> jdkLock.tryLock());
            when(rLock.isHeldByCurrentThread()).thenAnswer(i -> jdkLock.isHeldByCurrentThread());
            doAnswer(i -> {
                jdkLock.unlock();
                return null;
            }).when(rLock).unlock();
            return rLock;
        });

        CacheClient clientWithFlakyPool = new CacheClient(stringRedisTemplate, redissonClient, flakyExecutor);

        // 2. 首次查询：线程池提交失败，主线程仍应安全返回旧值且清理 rebuildingKeys
        AtomicInteger dbCalls = new AtomicInteger(0);
        CountDownLatch rebuildLatch = new CountDownLatch(1);
        Shop first = clientWithFlakyPool.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 3L, Shop.class,
                id -> {
                    dbCalls.incrementAndGet();
                    Shop fresh = new Shop();
                    fresh.setId(id);
                    fresh.setName("恢复后新商铺");
                    rebuildLatch.countDown();
                    return fresh;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(first);
        assertEquals("旧商铺-拒绝测试", first.getName());
        assertEquals(0, dbCalls.get());

        // 3. 第二次查询：由于去重标记已被清理，应重新提交并成功完成异步重建
        Shop second = clientWithFlakyPool.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 3L, Shop.class,
                id -> {
                    dbCalls.incrementAndGet();
                    Shop fresh = new Shop();
                    fresh.setId(id);
                    fresh.setName("恢复后新商铺");
                    rebuildLatch.countDown();
                    return fresh;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(second);
        assertEquals("旧商铺-拒绝测试", second.getName());
        assertTrue(rebuildLatch.await(3, TimeUnit.SECONDS));
        Thread.sleep(50);
        assertEquals(1, dbCalls.get());

        Shop third = clientWithFlakyPool.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 3L, Shop.class,
                id -> null,
                30, TimeUnit.MINUTES);
        assertNotNull(third);
        assertEquals("恢复后新商铺", third.getName());
    }

    @Test
    void queryWithLogicalExpire_shouldFallbackAndUpgradeLegacyPlainJson() throws Exception {
        // 1. 模拟 Redis 中遗留的旧格式纯 Shop JSON（无 expireTime / data 外层包装）
        Shop legacyShop = new Shop();
        legacyShop.setId(4L);
        legacyShop.setName("旧格式遗留商铺");
        redisStore.put(CACHE_SHOP_KEY + 4L, JSONUtil.toJsonStr(legacyShop));

        CountDownLatch upgradeLatch = new CountDownLatch(1);
        // 2. 首次查询应直接兼容返回旧商铺（不误报 null），并在后台异步升级为 RedisData 格式
        Shop first = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 4L, Shop.class,
                id -> {
                    Shop upgraded = new Shop();
                    upgraded.setId(id);
                    upgraded.setName("升级后新商铺");
                    upgradeLatch.countDown();
                    return upgraded;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(first);
        assertEquals("旧格式遗留商铺", first.getName());

        // 3. 等待异步升级完成后，Redis 存储结构应变为 RedisData 且后续查询命中新值
        assertTrue(upgradeLatch.await(3, TimeUnit.SECONDS));
        Thread.sleep(50);
        String upgradedRaw = redisStore.get(CACHE_SHOP_KEY + 4L);
        assertTrue(upgradedRaw.contains("\"expireTime\""));
        assertTrue(upgradedRaw.contains("\"data\":{"));

        Shop afterUpgrade = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY, LOCK_SHOP_ID_KEY, 4L, Shop.class,
                id -> {
                    fail("已升级为未过期的 RedisData，不应再回源 DB");
                    return null;
                },
                30, TimeUnit.MINUTES);
        assertNotNull(afterUpgrade);
        assertEquals("升级后新商铺", afterUpgrade.getName());
    }
}
