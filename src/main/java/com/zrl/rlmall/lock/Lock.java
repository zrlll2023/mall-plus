package com.zrl.rlmall.lock;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;

/**
 * 声明式 Redisson 分布式锁注解。
 * <p>
 * 标注在由 Spring 代理管理的 {@code public} 方法上，配合 {@link LockAspect} 实现：
 * <ul>
 *     <li>SpEL 动态锁名解析（支持方法参数、嵌套属性及 {@code T(...)} 静态方法调用）</li>
 *     <li>切面优先级 {@code Ordered = 0}，确保位于 {@code @Transactional} 外层（先提交事务再解锁）</li>
 *     <li>支持 {@code autoUnlock = false} 搭配固定 {@code leaseTime > 0} 作为接口防重限流锁</li>
 * </ul>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Lock {

    /**
     * 分布式锁的 Redis Key，支持使用 {@code #{...}} 嵌入 SpEL 表达式。
     * 例如：{@code "lock:order:#{voucherOrder.userId}"} 或
     * {@code "lock:voucher:user:#{T(com.zrl.rlmall.utils.UserHolder).getUser().id}"}。
     */
    String name();

    /**
     * 抢锁最大等待时间，默认 1 秒（仅对带重试超时的策略生效）。
     */
    long waitTime() default 1;

    /**
     * 锁自动释放时间（租期），默认 -1 表示启用 Redisson 30 秒 WatchDog 自动续期。
     * 当 {@link #autoUnlock()} 为 {@code false} 时必须显式指定大于 0 的值。
     */
    long leaseTime() default -1;

    /**
     * {@link #waitTime()} 与 {@link #leaseTime()} 的时间单位，默认秒。
     */
    TimeUnit timeUnit() default TimeUnit.SECONDS;

    /**
     * 锁类型，默认可重入互斥锁。
     */
    LockType lockType() default LockType.DEFAULT;

    /**
     * 抢锁与失败处理策略，默认等待超时后抛出业务异常。
     */
    LockStrategy lockStrategy() default LockStrategy.FAIL_AFTER_RETRY_TIMEOUT;

    /**
     * 方法执行结束后是否自动释放锁，默认 {@code true}。
     * 设为 {@code false} 且指定 {@code leaseTime > 0} 时，锁在到期前不会被释放，可用于防重限流。
     */
    boolean autoUnlock() default true;

    /**
     * 抢锁失败且策略为 {@code FAIL_*} 时抛出的 {@link com.zrl.rlmall.exception.BizException} 提示文案。
     */
    String failMsg() default "请求太频繁，请稍后再试";
}
