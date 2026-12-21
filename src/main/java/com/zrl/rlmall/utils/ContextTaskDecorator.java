package com.zrl.rlmall.utils;

import com.zrl.rlmall.dto.UserDTO;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import java.util.Map;

/**
 * 跨线程上下文透传装饰器。
 * <p>
 * 挂载到 Spring {@code ThreadPoolTaskExecutor} 后，在父线程提交任务时捕获
 * {@link MDC} 与 {@link UserHolder} 快照，并在子线程执行前自动还原、执行后强制清理，
 * 实现日志链路追踪与登录态透传对业务代码零侵入，同时防止线程池复用产生身份串扰。
 */
public class ContextTaskDecorator implements TaskDecorator {

    /**
     * 装饰原始异步任务，在父线程抓取上下文快照并在子线程执行周期内完成还原与清理。
     *
     * @param runnable 待提交至线程池执行的原始任务
     * @return 包装了上下文透传与清理逻辑的任务
     */
    @Override
    public Runnable decorate(Runnable runnable) {
        // 1. 在父线程提交任务瞬间抓取 MDC 与当前登录用户快照
        Map<String, String> mdcContext = MDC.getCopyOfContextMap();
        UserDTO currentUser = UserHolder.getUser();

        return () -> {
            // 2. 备份当前执行线程原有的上下文（兼容 CallerRunsPolicy 回退到父线程同步执行的场景）
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            UserDTO previousUser = UserHolder.getUser();

            // 3. 切换为父线程快照执行任务，并在 finally 中精确还原为执行前的上下文
            try {
                restoreMdc(mdcContext);
                restoreUser(currentUser);
                runnable.run();
            } finally {
                restoreMdc(previousMdc);
                restoreUser(previousUser);
            }
        };
    }

    /**
     * 将当前线程的 MDC 恢复为指定快照；快照为空时清空 MDC。
     *
     * @param mdcContext 目标 MDC 快照，允许为 {@code null}
     */
    private void restoreMdc(Map<String, String> mdcContext) {
        if (mdcContext != null) {
            MDC.setContextMap(mdcContext);
        } else {
            MDC.clear();
        }
    }

    /**
     * 将当前线程的 {@link UserHolder} 恢复为指定用户；用户为空时移除登录态。
     *
     * @param user 目标登录用户，允许为 {@code null}
     */
    private void restoreUser(UserDTO user) {
        if (user != null) {
            UserHolder.saveUser(user);
        } else {
            UserHolder.removeUser();
        }
    }
}
