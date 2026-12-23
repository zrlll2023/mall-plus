package com.zrl.rlmall.config;

import com.zrl.rlmall.utils.ContextTaskDecorator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 业务隔离异步 IO 线程池配置。
 * <p>
 * 将热点缓存重建与探店笔记粉丝推箱拆分至独立线程池，防止不同异步任务互相争抢线程与队列；
 * 所有线程池统一挂载 {@link ContextTaskDecorator}，保证 {@code MDC(requestId)} 与 {@code UserHolder} 跨线程透传。
 */
@Configuration
public class ThreadPoolConfig {

    /**
     * 热点缓存异步重建专用线程池。
     * <p>
     * 线程数控制在 4~8，配合较短队列（200）与 {@code CallerRunsPolicy}，避免缓存重建任务无限堆积拖垮内存。
     *
     * @return 缓存重建线程池实例
     */
    @Bean("cacheRebuildExecutor")
    public ThreadPoolTaskExecutor cacheRebuildExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("cache-rebuild-");
        executor.setTaskDecorator(new ContextTaskDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    /**
     * 探店笔记粉丝收件箱异步推箱线程池。
     * <p>
     * 面向写扩散场景提供更高并发度（8~16）与较大缓冲队列（10000），避免同步循环写 Redis 阻塞发布接口。
     *
     * @return 关注推箱线程池实例
     */
    @Bean("feedPushExecutor")
    public ThreadPoolTaskExecutor feedPushExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(10000);
        executor.setThreadNamePrefix("feed-push-");
        executor.setTaskDecorator(new ContextTaskDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.initialize();
        return executor;
    }
}
