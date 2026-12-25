package com.zrl.rlmall.lock;

import cn.hutool.core.util.StrUtil;
import com.zrl.rlmall.exception.BizException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.Ordered;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.TypedValue;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 声明式 Redisson 分布式锁 AOP 切面。
 * <p>
 * 实现 {@link Ordered} 并返回 {@code 0}，确保加锁切面始终在 Spring {@code @Transactional}
 * 事务切面（默认最低优先级）外层执行，保证“加锁 → 开事务 → 业务 → 提交事务 → 解锁”的严格顺序。
 */
@Slf4j
@Aspect
@Component
@RequiredArgsConstructor
public class LockAspect implements Ordered {

    private final RedissonClient redissonClient;

    private static final Pattern SPEL_PATTERN = Pattern.compile("#\\{([^}]*)\\}");
    private static final ParameterNameDiscoverer NAME_DISCOVERER = new DefaultParameterNameDiscoverer();
    private static final ExpressionParser PARSER = new SpelExpressionParser();

    /**
     * 环绕拦截所有标注 {@link Lock} 注解的方法，完成动态锁名解析、抢锁、业务放行与安全释放。
     *
     * @param pjp        连接点上下文
     * @param properties 方法上声明的 {@link Lock} 注解属性
     * @return 目标方法返回值；若采用跳过策略且抢锁失败，引用类型返回 {@code null}，基本类型返回对应默认零值
     * @throws Throwable 目标方法或抢锁策略抛出的异常
     */
    @Around("@annotation(properties)")
    public Object handleLock(ProceedingJoinPoint pjp, Lock properties) throws Throwable {
        // 1. 防死锁前置校验：关闭自动解锁的限流模式必须显式指定正数租期，禁止走 WatchDog 无限续期
        if (!properties.autoUnlock() && properties.leaseTime() <= 0) {
            throw new BizException("autoUnlock=false 防重限流模式下必须显式指定 leaseTime > 0");
        }

        // 2. 解析 SpEL 动态锁名（禁止占位符求值为空）
        String lockName = parseLockName(properties.name(), pjp);

        // 3. 防重限流模式（autoUnlock = false）：使用不可重入的 Redis SETNX + EXPIRE，
        //    彻底杜绝同线程复用（如 Tomcat 线程池）触发 Redisson RLock 可重入穿透；
        //    若目标方法执行异常失败，主动删除限流标记，允许用户立即重试
        if (!properties.autoUnlock()) {
            return handleRateLimitLock(pjp, properties, lockName);
        }

        // 4. 常规互斥锁模式：按指定锁类型获取 Redisson 锁实例并按策略抢锁
        RLock rLock = properties.lockType().getLock(redissonClient, lockName);
        boolean success = properties.lockStrategy().tryLock(rLock, properties);
        if (!success) {
            return defaultReturnValue(pjp);
        }

        // 5. 放行目标方法执行，并在 finally 中兜底释放锁，避免解锁异常覆盖业务主异常
        try {
            return pjp.proceed();
        } finally {
            unlockSafely(rLock, properties, lockName);
        }
    }

    /**
     * 执行不可重入的防重限流逻辑（{@code autoUnlock = false}）。
     * <p>
     * 基于 Redisson {@link RBucket#setIfAbsent(Object, Duration)}（底层 Redis {@code SET key 1 NX PX}）实现，
     * 即使同一工作线程在租期内重复进入也会被严格拦截；当业务或下游调用抛出异常时主动清理标记，
     * 避免首次失败未生效却误拦用户后续立即重试。
     *
     * @param pjp        连接点上下文
     * @param properties 锁注解配置
     * @param lockName   解析后的 Redis 键名
     * @return 目标方法返回值或跳过策略默认零值
     * @throws Throwable 目标方法抛出的异常
     */
    private Object handleRateLimitLock(ProceedingJoinPoint pjp, Lock properties, String lockName) throws Throwable {
        RBucket<String> bucket = redissonClient.getBucket(lockName);
        Duration ttl = Duration.ofMillis(properties.timeUnit().toMillis(properties.leaseTime()));
        boolean acquired = bucket.setIfAbsent("1", ttl);
        if (!acquired) {
            if (properties.lockStrategy() == LockStrategy.FAIL_FAST
                    || properties.lockStrategy() == LockStrategy.FAIL_AFTER_RETRY_TIMEOUT) {
                throw new BizException(properties.failMsg());
            }
            return defaultReturnValue(pjp);
        }
        try {
            return pjp.proceed();
        } catch (Throwable ex) {
            try {
                bucket.delete();
            } catch (Exception delEx) {
                log.error("释放防重限流标记异常，lockName={}", lockName, delEx);
            }
            throw ex;
        }
    }

    /**
     * 安全释放分布式锁：仅当开启自动解锁且当前线程仍持有锁时释放，
     * 并将 Redis 通信等解锁异常收口为错误日志，避免覆盖业务方法抛出的主异常。
     *
     * @param rLock      当前持有的 Redisson 锁实例
     * @param properties 方法上的 {@link Lock} 注解配置
     * @param lockName   解析后的分布式锁 Key（用于日志定位）
     */
    private void unlockSafely(RLock rLock, Lock properties, String lockName) {
        if (!properties.autoUnlock()) {
            return;
        }
        try {
            if (rLock.isHeldByCurrentThread()) {
                rLock.unlock();
            }
        } catch (Exception e) {
            log.error("释放分布式锁异常，lockName={}", lockName, e);
        }
    }

    /**
     * 计算跳过策略抢锁失败时的安全返回值。
     * 引用类型及 {@code void} 返回 {@code null}；基本类型返回对应零值，防止代理拆箱抛出 {@link NullPointerException}。
     *
     * @param pjp 当前切点
     * @return 与目标方法返回类型兼容的默认返回值
     */
    private Object defaultReturnValue(ProceedingJoinPoint pjp) {
        Class<?> returnType = ((MethodSignature) pjp.getSignature()).getReturnType();
        if (!returnType.isPrimitive() || returnType == void.class) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == float.class) {
            return 0F;
        }
        if (returnType == double.class) {
            return 0D;
        }
        if (returnType == char.class) {
            return '\0';
        }
        return null;
    }

    /**
     * 解析锁名模板中的 {@code #{...}} SpEL 占位符。
     * 支持方法参数名、嵌套属性（如 {@code #{voucherOrder.userId}}）及静态调用（如 {@code #{T(...).get()}}）。
     * 若任一占位符求值为 {@code null} 或空白串，则拒绝加锁并抛出 {@link BizException}，防止误拼出 {@code ...:null} 共享锁。
     *
     * @param name 原始锁名模板
     * @param pjp  当前切点，用于提取目标方法及实参
     * @return 替换所有占位符后的最终锁名
     */
    private String parseLockName(String name, ProceedingJoinPoint pjp) {
        // 1. 不含占位符前缀时直接原样返回，避免不必要的 SpEL 上下文构建
        if (StrUtil.isBlank(name) || !name.contains("#")) {
            return name;
        }

        // 2. 基于目标方法签名与实参构造 SpEL 求值上下文
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        Method method = signature.getMethod();
        EvaluationContext context = new MethodBasedEvaluationContext(
                TypedValue.NULL, method, pjp.getArgs(), NAME_DISCOVERER);

        // 3. 逐个匹配 #{...} 占位符并校验求值结果非空后再替换
        Matcher matcher = SPEL_PATTERN.matcher(name);
        while (matcher.find()) {
            String placeholder = matcher.group();
            String expr = matcher.group(1);
            Expression expression = PARSER.parseExpression(expr.startsWith("T(") ? expr : "#" + expr);
            Object val = expression.getValue(context);
            if (val == null || StrUtil.isBlank(String.valueOf(val))) {
                throw new BizException("分布式锁键参数不能为空: " + expr);
            }
            name = name.replace(placeholder, String.valueOf(val));
        }
        return name;
    }

    /**
     * 指定最高常规优先级 0，确保分布式锁切面位于 {@code @Transactional} 事务切面外层。
     *
     * @return 切面执行顺序值 {@code 0}
     */
    @Override
    public int getOrder() {
        return 0;
    }
}
