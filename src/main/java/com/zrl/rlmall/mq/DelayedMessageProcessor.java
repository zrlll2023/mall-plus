package com.zrl.rlmall.mq;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;

import java.time.Duration;

/**
 * RabbitMQ 延迟消息发送前处理器。
 * <p>
 * 继承 {@link BasicIdMessageProcessor}，在透传 {@code requestId} 的同时写入 {@code x-delay} 消息头，
 * 供 {@code rabbitmq_delayed_message_exchange} 插件按毫秒延迟投递（为 06 阶段订单延迟关单预留）。
 */
public class DelayedMessageProcessor extends BasicIdMessageProcessor {

    /** 延迟投递毫秒数 */
    private final long delayMillis;

    /**
     * 构造延迟消息处理器。
     *
     * @param delay 延迟时长，必须非空
     */
    public DelayedMessageProcessor(Duration delay) {
        this.delayMillis = delay.toMillis();
    }

    /**
     * 依次注入 {@code requestId} 与 {@code x-delay} 延迟头。
     *
     * @param message 待发送的原始 AMQP 消息
     * @return 注入链路追踪与延迟头后的消息对象
     * @throws AmqpException AMQP 处理异常
     */
    @Override
    public Message postProcessMessage(Message message) throws AmqpException {
        // 1. 透传 requestId 链路追踪头
        super.postProcessMessage(message);
        // 2. 设置延迟插件识别的 x-delay 毫秒头
        message.getMessageProperties().setHeader("x-delay", delayMillis);
        return message;
    }
}
