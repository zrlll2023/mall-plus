package com.zrl.rlmall.lock;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

/**
 * Redisson 分布式锁类型工厂枚举。
 * 根据不同并发场景返回对应类型的 {@link RLock} 实例。
 */
public enum LockType {

    /**
     * 默认可重入互斥锁（非公平锁）。
     */
    DEFAULT {
        @Override
        public RLock getLock(RedissonClient redissonClient, String name) {
            return redissonClient.getLock(name);
        }
    },

    /**
     * 公平锁，按请求先后顺序排队获取锁，避免线程饥饿。
     */
    FAIR_LOCK {
        @Override
        public RLock getLock(RedissonClient redissonClient, String name) {
            return redissonClient.getFairLock(name);
        }
    },

    /**
     * 读写锁中的读锁，支持多线程并发读，与写锁互斥。
     */
    READ_LOCK {
        @Override
        public RLock getLock(RedissonClient redissonClient, String name) {
            return redissonClient.getReadWriteLock(name).readLock();
        }
    },

    /**
     * 读写锁中的写锁，与读锁及其他写锁均互斥。
     */
    WRITE_LOCK {
        @Override
        public RLock getLock(RedissonClient redissonClient, String name) {
            return redissonClient.getReadWriteLock(name).writeLock();
        }
    };

    /**
     * 按当前枚举策略从 Redisson 客户端获取对应的锁对象。
     *
     * @param redissonClient Redisson 客户端实例
     * @param name           解析后的分布式锁 Redis Key
     * @return 对应的 {@link RLock} 实例
     */
    public abstract RLock getLock(RedissonClient redissonClient, String name);
}
