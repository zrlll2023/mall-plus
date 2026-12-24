package com.zrl.rlmall.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zrl.rlmall.config.RequestIdFilter;
import org.slf4j.MDC;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.rabbit.retry.RepublishMessageRecoverer;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 全局核心配置。
 * <p>
 * 负责统一配置 JSON 消息序列化器、消费端 {@code requestId} MDC 上下文恢复、
 * 消费重试耗尽后的错误恢复交换机/队列（{@code error.direct} → {@code error.rlmall.queue}）
 * 以及 {@link RabbitMqHelper} 发送工具 Bean。
 */
@Configuration
public class RabbitMqConfig {

    /**
     * 配置全局 JSON 消息转换器，复用 Spring 定制的 {@link ObjectMapper}（含时间格式与 Long 转 String 规则）。
     *
     * @param objectMapper Spring 容器中的 Jackson ObjectMapper
     * @return 开启自动生成 messageId 的 JSON 消息转换器
     */
    @Bean
    public MessageConverter messageConverter(ObjectMapper objectMapper) {
        // 1. 复用全局 ObjectMapper，保证时间字段与长整型序列化行为一致
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter(objectMapper);
        // 2. 自动生成 messageId，便于问题排查与消息幂等识别
        converter.setCreateMessageIds(true);
        return converter;
    }

    /**
     * 定制 RabbitMQ 监听容器工厂，在保留 Spring Boot 默认重试与转换器配置的基础上，
     * 通过 {@code afterReceivePostProcessors} 将消息头中的 {@code requestId} 恢复至当前消费线程 MDC。
     *
     * @param configurer          Spring Boot 自动装配的容器工厂配置器（注入 prefetch、retry、MessageRecoverer 等）
     * @param connectionFactory   RabbitMQ 连接工厂
     * @param containerCustomizer 可选的容器自定义器
     * @return 具备链路追踪恢复能力的监听容器工厂
     */
    @Bean(name = "rabbitListenerContainerFactory")
    public SimpleRabbitListenerContainerFactory simpleRabbitListenerContainerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer,
            ConnectionFactory connectionFactory,
            ObjectProvider<ContainerCustomizer<SimpleMessageListenerContainer>> containerCustomizer) {
        // 1. 先复用 Spring Boot 自动配置，确保 application.yml 中的 prefetch、本地重试与 RepublishMessageRecoverer 生效
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        containerCustomizer.ifUnique(factory::setContainerCustomizer);

        // 2. 在消息反序列化并进入 @RabbitListener 前恢复 MDC(requestId)
        factory.setAfterReceivePostProcessors(message -> {
            Object requestId = message.getMessageProperties().getHeader(RequestIdFilter.REQUEST_ID_HEADER);
            if (requestId != null) {
                MDC.put(RequestIdFilter.REQUEST_ID_HEADER, requestId.toString());
            }
            return message;
        });
        return factory;
    }

    /**
     * 声明消费失败统一错误恢复直连交换机（持久化）。
     *
     * @return {@code error.direct} 交换机
     */
    @Bean
    public DirectExchange errorMessageExchange() {
        return new DirectExchange(MqConstants.Exchange.ERROR_EXCHANGE, true, false);
    }

    /**
     * 声明消费失败统一错误恢复队列（持久化）。
     *
     * @return {@code error.rlmall.queue} 队列
     */
    @Bean
    public Queue errorQueue() {
        return new Queue(MqConstants.Queue.ERROR_QUEUE, true);
    }

    /**
     * 将错误恢复队列绑定至错误直连交换机。
     *
     * @param errorQueue           错误恢复队列
     * @param errorMessageExchange 错误直连交换机
     * @return 绑定关系
     */
    @Bean
    public Binding errorBinding(Queue errorQueue, DirectExchange errorMessageExchange) {
        return BindingBuilder.bind(errorQueue)
                .to(errorMessageExchange)
                .with(MqConstants.Key.ERROR_KEY);
    }

    /**
     * 配置本地重试耗尽后的消息恢复策略：将失败消息连同异常栈头转发至 {@code error.direct / error.rlmall}。
     *
     * @param rabbitTemplate Spring AMQP 模板对象
     * @return RepublishMessageRecoverer 实例
     */
    @Bean
    public MessageRecoverer republishMessageRecoverer(RabbitTemplate rabbitTemplate) {
        return new RepublishMessageRecoverer(
                rabbitTemplate,
                MqConstants.Exchange.ERROR_EXCHANGE,
                MqConstants.Key.ERROR_KEY
        );
    }

    /**
     * 注册统一的 RabbitMQ 发送助手 Bean。
     *
     * @param rabbitTemplate Spring AMQP 模板对象
     * @return {@link RabbitMqHelper} 实例
     */
    @Bean
    public RabbitMqHelper rabbitMqHelper(RabbitTemplate rabbitTemplate) {
        return new RabbitMqHelper(rabbitTemplate);
    }
}
