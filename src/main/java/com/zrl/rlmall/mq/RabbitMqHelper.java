package com.zrl.rlmall.mq;

import cn.hutool.core.lang.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Duration;

/**
 * RabbitMQ 消息发送统一工具类。
 * <p>
 * 封装普通主题消息与延迟消息发送入口，统一附加 {@link CorrelationData} 与链路追踪消息头，
 * 屏蔽底层 {@link RabbitTemplate} 样板调用。
 */
@Slf4j
public class RabbitMqHelper {

    private final RabbitTemplate rabbitTemplate;
    private final MessagePostProcessor basicIdProcessor = new BasicIdMessageProcessor();

    /**
     * 构造 RabbitMQ 发送助手。
     *
     * @param rabbitTemplate Spring AMQP 模板对象
     */
    public RabbitMqHelper(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 发送普通消息到指定交换机与路由键，并自动透传当前线程 {@code requestId}。
     *
     * @param exchange   目标交换机名称
     * @param routingKey 路由键
     * @param msg        消息体对象（将由 Jackson2JsonMessageConverter 序列化为 JSON）
     * @param <T>        消息体类型
     */
    public <T> void send(String exchange, String routingKey, T msg) {
        // 1. 为每条消息生成唯一 CorrelationData 标识，便于日志追踪与后续扩展 Confirm 确认
        CorrelationData correlationData = new CorrelationData(UUID.randomUUID().toString(true));
        log.debug("发送 RabbitMQ 消息，exchange={}，routingKey={}，correlationId={}，msg={}",
                exchange, routingKey, correlationData.getId(), msg);
        // 2. 经 BasicIdMessageProcessor 写入 requestId 头后投递到 Broker
        rabbitTemplate.convertAndSend(exchange, routingKey, msg, basicIdProcessor, correlationData);
    }

    /**
     * 发送延迟消息到延迟交换机，自动透传 {@code requestId} 并写入 {@code x-delay} 延迟头。
     *
     * @param exchange   延迟交换机名称（需开启 delayed 属性）
     * @param routingKey 路由键
     * @param msg        消息体对象
     * @param delay      延迟投递时长
     * @param <T>        消息体类型
     */
    public <T> void sendDelayMessage(String exchange, String routingKey, T msg, Duration delay) {
        // 1. 生成唯一 CorrelationData 标识
        CorrelationData correlationData = new CorrelationData(UUID.randomUUID().toString(true));
        log.debug("发送 RabbitMQ 延迟消息，exchange={}，routingKey={}，delayMs={}，correlationId={}，msg={}",
                exchange, routingKey, delay.toMillis(), correlationData.getId(), msg);
        // 2. 经 DelayedMessageProcessor 写入 requestId 与 x-delay 后投递
        rabbitTemplate.convertAndSend(
                exchange,
                routingKey,
                msg,
                new DelayedMessageProcessor(delay),
                correlationData
        );
    }
}
