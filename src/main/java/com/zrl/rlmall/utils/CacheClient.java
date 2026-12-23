package com.zrl.rlmall.utils;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.zrl.rlmall.utils.RedisConstants.CACHE_NULL_TTL;

/**
 * Redis 通用缓存工具类。
 * <p>
 * 提供缓存穿透（空值占位）与热点 Key 逻辑过期异步重建能力：
 * 命中已逻辑过期数据时由主线程零阻塞返回旧值，并通过“同机内存去重 + 异步子线程 Redisson 分布式锁 + Double Check”
 * 保证加锁与解锁始终在同一线程内完成，同时兼容冷数据未命中时的互斥回源加载。
 */
@Slf4j
@Component
public class CacheClient {

    /**
     * 冷数据首次回源获取 Redisson 互斥锁的最大等待秒数。
     */
    private static final long COLD_LOAD_WAIT_SECONDS = 5L;

    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redissonClient;
    private final ThreadPoolTaskExecutor cacheRebuildExecutor;

    /**
     * 同机正在执行异步缓存重建的 Key 集合，用于主线程快速去重，避免高并发下向线程池重复提交重建任务。
     */
    private final Set<String> rebuildingKeys = ConcurrentHashMap.newKeySet();

    public CacheClient(
            StringRedisTemplate stringRedisTemplate,
            RedissonClient redissonClient,
            @Qualifier("cacheRebuildExecutor") ThreadPoolTaskExecutor cacheRebuildExecutor) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.redissonClient = redissonClient;
        this.cacheRebuildExecutor = cacheRebuildExecutor;
    }

    /**
     * 写入带物理 TTL 的普通缓存。
     *
     * @param key   Redis 键
     * @param value 缓存对象
     * @param time  过期时间数值
     * @param unit  过期时间单位
     */
    public void set(String key, Object value, long time, TimeUnit unit) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), time, unit);
    }

    /**
     * 写入带逻辑过期时间的缓存对象（物理永不过期，由业务字段 {@code expireTime} 判断是否需要异步刷新）。
     *
     * @param key   Redis 键
     * @param value 原始业务对象（直接作为嵌套 JSON 存储，避免二次转义）
     * @param time  逻辑过期时长
     * @param unit  时间单位
     */
    public void setWithLogicalExpire(String key, Object value, long time, TimeUnit unit) {
        RedisData redisData = new RedisData();
        redisData.setData(value);
        redisData.setExpireTime(LocalDateTime.now().plusSeconds(unit.toSeconds(time)));
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(redisData));
    }

    /**
     * 带空值缓存的查询方法（防缓存穿透）。
     *
     * @param keyPrefix  缓存键前缀
     * @param id         业务主键
     * @param type       目标对象类型
     * @param dbFallback 数据库回源函数
     * @param time       缓存 TTL 数值
     * @param unit       缓存 TTL 单位
     * @return 查询到的业务对象，不存在时返回 {@code null}
     */
    public <R, ID> R queryWithPassThrough(
            String keyPrefix, ID id, Class<R> type, Function<ID, R> dbFallback, long time, TimeUnit unit) {
        String key = keyPrefix + id;
        // 1. 查询 Redis 缓存
        String json = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isNotBlank(json)) {
            return JSONUtil.toBean(json, type);
        }
        if (json != null) {
            return null;
        }
        // 2. 缓存未命中时回源数据库，不存在则写入空值占位防穿透
        R r = dbFallback.apply(id);
        if (r == null) {
            stringRedisTemplate.opsForValue().set(key, " ", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return null;
        }
        this.set(key, r, time, unit);
        return r;
    }

    /**
     * 基于逻辑过期与异步线程池的防缓存击穿查询。
     * <p>
     * - 命中未过期：直接返回；
     * - 命中已逻辑过期：主线程零阻塞返回旧值，后台异步单线程回源重建；
     * - 缓存未命中（冷数据或更新删缓存后）：通过 Redisson 互斥锁同步回源并以逻辑过期格式回写。
     *
     * @param keyPrefix     缓存键前缀
     * @param lockKeyPrefix 分布式锁键前缀
     * @param id            业务主键
     * @param type          目标对象类型
     * @param dbFallback    数据库回源函数
     * @param time          逻辑过期时长
     * @param unit          时间单位
     * @return 查询到的业务对象，不存在时返回 {@code null}
     */
    public <R, ID> R queryWithLogicalExpire(
            String keyPrefix,
            String lockKeyPrefix,
            ID id,
            Class<R> type,
            Function<ID, R> dbFallback,
            long time,
            TimeUnit unit) {
        String key = keyPrefix + id;
        String lockKey = lockKeyPrefix + id;

        // 1. 读取 Redis 缓存：未命中走冷数据互斥回源，命中空值占位直接返回 null
        String json = stringRedisTemplate.opsForValue().get(key);
        if (json == null) {
            return loadColdDataWithMutex(key, lockKey, id, type, dbFallback, time, unit);
        }
        if (StrUtil.isBlank(json)) {
            return null;
        }

        // 2. 反序列化逻辑过期包装对象：若为历史旧格式纯业务 JSON，则平滑兼容返回并异步升级为 RedisData
        RedisData redisData = JSONUtil.toBean(json, RedisData.class);
        if (isLegacyPlainJson(redisData)) {
            R legacyData = JSONUtil.toBean(json, type);
            triggerAsyncRebuild(key, lockKey, id, dbFallback, time, unit);
            return legacyData;
        }
        R oldData = extractData(redisData, type);
        if (redisData.getExpireTime() != null && redisData.getExpireTime().isAfter(LocalDateTime.now())) {
            return oldData;
        }

        // 3. 已逻辑过期：同机内存去重后提交异步重建任务，主线程立即返回旧值实现零阻塞
        triggerAsyncRebuild(key, lockKey, id, dbFallback, time, unit);
        return oldData;
    }

    /**
     * 同机内存去重后提交异步缓存重建任务；若线程池提交异常则立即回滚去重标记，防止热点 Key 永久卡死。
     */
    private <R, ID> void triggerAsyncRebuild(
            String key, String lockKey, ID id, Function<ID, R> dbFallback, long time, TimeUnit unit) {
        if (rebuildingKeys.add(key)) {
            try {
                cacheRebuildExecutor.execute(() -> rebuildAsync(key, lockKey, id, dbFallback, time, unit));
            } catch (RuntimeException e) {
                rebuildingKeys.remove(key);
                log.warn("提交异步重建热点缓存任务失败, key={}", key, e);
            }
        }
    }

    /**
     * 判断反序列化结果是否来自升级前遗留的旧格式纯业务 JSON（外层无 {@code expireTime} 与 {@code data} 字段）。
     */
    private boolean isLegacyPlainJson(RedisData redisData) {
        return redisData != null && redisData.getExpireTime() == null && redisData.getData() == null;
    }

    /**
     * 在异步工作线程中执行缓存重建：抢占 Redisson 分布式锁（WatchDog 续期）、Double Check 并回写最新数据。
     * 加锁与解锁均在当前异步线程内完成，避免跨线程解锁异常。
     */
    private <R, ID> void rebuildAsync(
            String key, String lockKey, ID id, Function<ID, R> dbFallback, long time, TimeUnit unit) {
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            // 1. 非阻塞抢占分布式锁（默认启用 30s WatchDog），未抢到说明已有其他节点正在重建
            locked = lock.tryLock();
            if (!locked) {
                return;
            }
            // 2. Double Check：防止排队期间已被前一线程刷新
            String latestJson = stringRedisTemplate.opsForValue().get(key);
            if (StrUtil.isNotBlank(latestJson)) {
                RedisData latest = JSONUtil.toBean(latestJson, RedisData.class);
                if (latest.getExpireTime() != null && latest.getExpireTime().isAfter(LocalDateTime.now())) {
                    return;
                }
            }
            // 3. 回源数据库并刷新逻辑过期缓存（若记录已被删除则写入空值占位）
            R freshData = dbFallback.apply(id);
            if (freshData == null) {
                stringRedisTemplate.opsForValue().set(key, " ", CACHE_NULL_TTL, TimeUnit.MINUTES);
                return;
            }
            this.setWithLogicalExpire(key, freshData, time, unit);
        } catch (Exception e) {
            log.error("异步重建热点缓存失败, key={}", key, e);
        } finally {
            // 4. 同线程安全释放分布式锁，并移除同机去重标记
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
            rebuildingKeys.remove(key);
        }
    }

    /**
     * 冷数据或更新删缓存后首次未命中时的互斥回源加载。
     * 使用 Redisson 分布式锁替代裸锁，避免并发击穿数据库并杜绝误删他人锁。
     */
    private <R, ID> R loadColdDataWithMutex(
            String key, String lockKey, ID id, Class<R> type, Function<ID, R> dbFallback, long time, TimeUnit unit) {
        RLock lock = redissonClient.getLock(lockKey);
        boolean locked = false;
        try {
            // 1. 等待获取分布式锁，使用 WatchDog 自动续期
            locked = lock.tryLock(COLD_LOAD_WAIT_SECONDS, -1, TimeUnit.SECONDS);
            if (!locked) {
                return null;
            }
            // 2. Double Check：若等待期间已被其他线程回填缓存则直接返回
            String latestJson = stringRedisTemplate.opsForValue().get(key);
            if (latestJson != null) {
                if (StrUtil.isBlank(latestJson)) {
                    return null;
                }
                RedisData latest = JSONUtil.toBean(latestJson, RedisData.class);
                if (isLegacyPlainJson(latest)) {
                    return JSONUtil.toBean(latestJson, type);
                }
                return extractData(latest, type);
            }
            // 3. 回源数据库：不存在则写入空值防穿透，存在则以逻辑过期格式回写
            R freshData = dbFallback.apply(id);
            if (freshData == null) {
                stringRedisTemplate.opsForValue().set(key, " ", CACHE_NULL_TTL, TimeUnit.MINUTES);
                return null;
            }
            this.setWithLogicalExpire(key, freshData, time, unit);
            return freshData;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("获取缓存回源分布式锁被中断", e);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 从 {@link RedisData} 中提取目标业务对象。
     */
    private <R> R extractData(RedisData redisData, Class<R> type) {
        if (redisData == null || redisData.getData() == null) {
            return null;
        }
        Object rawData = redisData.getData();
        if (rawData instanceof JSONObject jsonObject) {
            return JSONUtil.toBean(jsonObject, type);
        }
        if (type.isInstance(rawData)) {
            return type.cast(rawData);
        }
        return JSONUtil.toBean(JSONUtil.toJsonStr(rawData), type);
    }
}
