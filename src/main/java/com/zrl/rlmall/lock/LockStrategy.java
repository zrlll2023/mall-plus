package com.zrl.rlmall.lock;

import com.zrl.rlmall.exception.BizException;
import org.redisson.api.RLock;

/**
 * Redisson 分布式锁抢锁与失败处理策略枚举。
 */
public enum LockStrategy {

    /**
     * 快速跳过：非阻塞尝试一次抢锁，失败后静默返回 false（切面直接返回 null）。
     */
    SKIP_FAST {
        @Override
        public boolean tryLock(RLock lock, Lock properties) throws InterruptedException {
            return lock.tryLock(0, properties.leaseTime(), properties.timeUnit());
        }
    },

    /**
     * 快速失败：非阻塞尝试一次抢锁，失败后立即抛出 {@link BizException}。
     */
    FAIL_FAST {
        @Override
        public boolean tryLock(RLock lock, Lock properties) throws InterruptedException {
            boolean isLock = lock.tryLock(0, properties.leaseTime(), properties.timeUnit());
            if (!isLock) {
                throw new BizException(properties.failMsg());
            }
            return true;
        }
    },

    /**
     * 持续阻塞重试：一直阻塞等待直到成功拿到锁（无等待超时限制，需谨慎使用）。
     */
    KEEP_RETRY {
        @Override
        public boolean tryLock(RLock lock, Lock properties) {
            lock.lock(properties.leaseTime(), properties.timeUnit());
            return true;
        }
    },

    /**
     * 重试超时后跳过：在 waitTime 时间内持续尝试抢锁，超时仍未拿到则静默返回 false。
     */
    SKIP_AFTER_RETRY_TIMEOUT {
        @Override
        public boolean tryLock(RLock lock, Lock properties) throws InterruptedException {
            return lock.tryLock(properties.waitTime(), properties.leaseTime(), properties.timeUnit());
        }
    },

    /**
     * 重试超时后失败：在 waitTime 时间内持续尝试抢锁，超时仍未拿到则抛出 {@link BizException}。
     */
    FAIL_AFTER_RETRY_TIMEOUT {
        @Override
        public boolean tryLock(RLock lock, Lock properties) throws InterruptedException {
            boolean isLock = lock.tryLock(properties.waitTime(), properties.leaseTime(), properties.timeUnit());
            if (!isLock) {
                throw new BizException(properties.failMsg());
            }
            return true;
        }
    };

    /**
     * 按当前策略尝试获取分布式锁。
     *
     * @param lock       Redisson 锁实例
     * @param properties 方法上的 {@link Lock} 注解配置
     * @return 是否成功获取到锁；失败策略会直接抛出 {@link BizException}
     * @throws InterruptedException 等待抢锁过程中线程被中断时抛出
     */
    public abstract boolean tryLock(RLock lock, Lock properties) throws InterruptedException;
}
