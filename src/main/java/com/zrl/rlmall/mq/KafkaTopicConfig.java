package com.zrl.rlmall.mq;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * 显式声明 Topic 与分区数
 */

@Configuration
public class KafkaTopicConfig {

    public static final String SECKILL_ORDER_TOPIC = "seckill.order";
    public static final String SECKILL_ORDER_DLT_TOPIC = "seckill.order.dlt";

    @Bean
    public NewTopic seckillOrderTopic() {
        return TopicBuilder.name(SECKILL_ORDER_TOPIC)
                .partitions(3)  // 开启 3 个分区
                .replicas(1)    // 对齐 docker-compose.yml 单节点 KRaft 环境
                .build();
    }

    @Bean // 注册死信主题 Bean，同样由 KafkaAdmin 启动时自动创建（供 03 篇失败兜底使用）
    public NewTopic seckillOrderDltTopic() {
        return TopicBuilder.name(SECKILL_ORDER_DLT_TOPIC)
                .partitions(1)
                .replicas(1)
                .build();
    }
}
