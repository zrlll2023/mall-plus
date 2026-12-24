package com.zrl.rlmall.mq;

import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.StrUtil;
import com.zrl.rlmall.config.RequestIdFilter;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;

/**
 * RabbitMQ 发送前链路追踪消息处理器。
 * <p>
 * 负责在消息发往 Broker 前从当前线程 {@link MDC} 提取 {@code requestId} 并写入 AMQP 消息头；
 * 若当前线程不存在 {@code requestId}（例如无 HTTP 入口触发的任务），则自动生成 32 位无横杠 UUID 兜底。
 */
public class BasicIdMessageProcessor implements MessagePostProcessor {

    /**
     * 向待发送的 AMQP 消息头注入全链路追踪 {@code requestId}。
     *
     * @param message 待发送的原始 AMQP 消息
     * @return 注入 {@code requestId} 消息头后的消息对象
     * @throws AmqpException AMQP 处理异常
     */
    @Override
    public Message postProcessMessage(Message message) throws AmqpException {
        // 1. 优先复用当前线程 MDC 中的 requestId；缺失时生成新的 32 位无横杠 UUID
        String requestId = MDC.get(RequestIdFilter.REQUEST_ID_HEADER);
        if (StrUtil.isBlank(requestId)) {
            requestId = UUID.randomUUID().toString(true);
        }
        // 2. 写入 AMQP 消息头，供消费端 afterReceivePostProcessors 恢复 MDC 上下文
        message.getMessageProperties().setHeader(RequestIdFilter.REQUEST_ID_HEADER, requestId);
        return message;
    }
}
