package com.zrl.rlmall.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * Redisson 客户端配置。
 * <p>
 * 复用 Spring Boot {@link RedisProperties}（{@code spring.data.redis.*}）动态读取主机、端口、逻辑库与认证信息，
 * 同时兼容本地开发与 Docker Compose 容器内网环境变量注入，避免硬编码 {@code 127.0.0.1:6379}。
 */
@Configuration
public class RedisConfig {

    /**
     * 创建单节点 Redisson 客户端，并在 Spring 容器关闭时自动调用 {@code shutdown} 释放底层 Netty 线程与连接。
     *
     * @param redisProperties Spring Boot 自动装配的 Redis 连接属性
     * @return Redisson 客户端实例
     */
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisProperties redisProperties) {
        // 1. 根据是否开启 SSL 组装单节点连接地址
        boolean sslEnabled = redisProperties.getSsl() != null && redisProperties.getSsl().isEnabled();
        String scheme = sslEnabled ? "rediss://" : "redis://";
        String address = scheme + redisProperties.getHost() + ":" + redisProperties.getPort();

        // 2. 配置单节点地址、逻辑库编号及可选的用户名/密码认证
        Config config = new Config();
        SingleServerConfig singleServer = config.useSingleServer()
                .setAddress(address)
                .setDatabase(redisProperties.getDatabase());
        if (StringUtils.hasText(redisProperties.getUsername())) {
            singleServer.setUsername(redisProperties.getUsername());
        }
        if (StringUtils.hasText(redisProperties.getPassword())) {
            singleServer.setPassword(redisProperties.getPassword());
        }

        // 3. 创建并返回 RedissonClient 实例
        return Redisson.create(config);
    }
}
