package com.zrl.rlmall.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.LinkedList;
import java.util.List;

/**
 * 订单阶梯延迟巡检消息 DTO。
 * <p>
 * 携带订单主键与剩余延迟间隔队列，在 RabbitMQ 延迟交换机与消费端之间逐级弹出并重投，
 * 直至订单状态变更（已支付/已取消）或全部阶梯耗尽触发超时关单。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OrderDelayQueryDTO implements Serializable {

    private static final long serialVersionUID = 1L;

    /**
     * 待巡检的秒杀订单 ID
     */
    private Long orderId;

    /**
     * 剩余阶梯延迟间隔队列（单位：毫秒）
     */
    private LinkedList<Long> delayMillis;

    /**
     * 基于配置的阶梯间隔列表初始化延迟巡检消息对象。
     *
     * @param orderId          订单 ID
     * @param configuredDelays 配置的阶梯延迟毫秒列表
     * @return 初始化后的延迟巡检 DTO（持有独立可变队列副本）
     */
    public static OrderDelayQueryDTO init(Long orderId, List<Long> configuredDelays) {
        LinkedList<Long> queue = configuredDelays == null
                ? new LinkedList<>()
                : new LinkedList<>(configuredDelays);
        return new OrderDelayQueryDTO(orderId, queue);
    }

    /**
     * 判断是否仍有下一级待执行的延迟间隔。
     *
     * @return {@code true} 表示队列非空，仍需继续阶梯重投
     */
    public boolean hasNextDelay() {
        return delayMillis != null && !delayMillis.isEmpty();
    }

    /**
     * 弹出并返回队首的下一级延迟毫秒数。
     *
     * @return 下一级延迟时长（毫秒）
     */
    public Long removeFirst() {
        return delayMillis.removeFirst();
    }
}
