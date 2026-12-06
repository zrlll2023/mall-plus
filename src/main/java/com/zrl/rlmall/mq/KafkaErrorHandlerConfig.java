package com.zrl.rlmall.mq;

import cn.hutool.json.JSONException;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Slf4j
@Configuration
public class KafkaErrorHandlerConfig {

    /**
     *   把“重试策略”和“死信路由”从业务消费代码里彻底解耦，消费者只管专心写落库逻辑。
     */
    @Bean
    public CommonErrorHandler kafkaCommonErrorHandler(KafkaTemplate<String, String> kafkaTemplate) {

        // 1. 定义死信路由规则：将重试耗尽的消息转发到 seckill.order.dlt
        // 【参数为什么这么配】
        //   Spring 默认命名是 原Topic + ".DLT"（大写），但你规划的 Topic 名是小写 "seckill.order.dlt"
        //   且分区数为 1；因此显式返回 new TopicPartition(SECKILL_ORDER_DLT_TOPIC, 0) 最稳妥！
        // 【不这么写踩什么坑】
        //   如果原 Topic 有 3 个分区而 DLT 只有 1 个分区，使用默认策略会按原分区号（如 partition=2）投递到 DLT，
        //   导致因为 DLT 不存在 2 号分区而投递失败！指定分区 0（或让 DLT 分区数 >= 主 Topic）可彻底避开此坑。
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> {
                    log.error("消息重试耗尽，路由至死信主题 DLT！originTopic={}, partition={}, offset={}, key={}",
                            record.topic(), record.partition(), record.offset(), record.key(), ex);
                    return new TopicPartition(KafkaTopicConfig.SECKILL_ORDER_DLT_TOPIC, 0);
                }
        );

        // 2. 配置退避策略：每次间隔 1000ms，最多额外重试 3 次（即首次消费 + 3 次重试 = 共尝试 4 次）
        // 【参数为什么这么配】
        //   总等待时间仅 3 秒，既能扛过短暂的 MySQL 锁等待或网络抖动，又远低于默认 5 分钟的 max.poll.interval.ms，
        //   不会导致消费者心跳掉线触发整组 Rebalance。
        FixedBackOff backOff = new FixedBackOff(1000L, 3L);

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);

        // 3. 声明“重试毫无意义”的不可重试异常：一旦抛出，直接跳过 3 次重试，立刻进 DLT
        // 【不这么写踩什么坑】遇到脏 JSON 消息白白卡住分区线程 3 秒钟。
        errorHandler.addNotRetryableExceptions(
                JSONException.class,
                IllegalArgumentException.class
        );

        // 4. 关键开关：当消息被成功送入 DLT 后，是否提交原消息的 Offset
        // 【默认就是 true，这里写出来方便理解】
        //   确认 DLT 投递成功后，主分区 Offset 会被推进，防止主消费者下次又重复捞出同一条毒丸。
        errorHandler.setCommitRecovered(true);

        return errorHandler;
    }
}