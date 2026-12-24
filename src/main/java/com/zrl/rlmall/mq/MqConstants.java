package com.zrl.rlmall.mq;

/**
 * RabbitMQ 交换机、队列与路由键常量统一定义。
 * <p>
 * 集中收口当前 05 阶段（秒杀削峰与错误恢复）以及后续 06 阶段（订单延迟关单）的命名约定，
 * 避免交换机与路由键字符串散落在业务代码中硬编码。
 */
public interface MqConstants {

    /**
     * 交换机名称常量。
     */
    interface Exchange {
        /** 秒杀业务主题交换机 */
        String SECKILL_EXCHANGE = "seckill.topic";

        /** 订单阶梯延迟交换机（配合 rabbitmq_delayed_message_exchange 插件，供 06 阶段复用） */
        String ORDER_DELAY_EXCHANGE = "rlmall.delay.topic";

        /** 消费重试耗尽后的错误恢复直连交换机 */
        String ERROR_EXCHANGE = "error.direct";
    }

    /**
     * 队列名称常量。
     */
    interface Queue {
        /** 秒杀异步下单队列 */
        String SECKILL_ORDER_QUEUE = "seckill.order.queue";

        /** 订单超时阶梯延迟巡检队列 */
        String ORDER_DELAY_QUEUE = "rlmall.delay.order.query";

        /** 消费失败统一错误恢复队列 */
        String ERROR_QUEUE = "error.rlmall.queue";
    }

    /**
     * 路由键名称常量。
     */
    interface Key {
        /** 秒杀下单路由键 */
        String SECKILL_ORDER_KEY = "seckill.order";

        /** 订单超时延迟巡检路由键（供 06 阶段复用） */
        String ORDER_DELAY_KEY = "delay.order.query";

        /** 错误恢复队列路由键 */
        String ERROR_KEY = "error.rlmall";
    }
}
