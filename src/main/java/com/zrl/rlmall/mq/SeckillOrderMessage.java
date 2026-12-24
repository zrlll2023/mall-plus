package com.zrl.rlmall.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 秒杀异步下单 RabbitMQ 消息载体。
 * <p>
 * 仅携带落库与错误反查/回补所需的最小字段，并提供无参构造方法以兼容 Jackson 反序列化。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillOrderMessage {

    /** 全局唯一订单 ID（由 RedisIdWorker 生成） */
    private Long orderId;

    /** 下单用户 ID */
    private Long userId;

    /** 秒杀优惠券 ID */
    private Long voucherId;
}
