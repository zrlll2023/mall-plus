package com.zrl.rlmall.mq;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 极简消息载体
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SeckillOrderMessage {

    private Long orderId;
    private Long userId;
    private Long voucherId;
}
