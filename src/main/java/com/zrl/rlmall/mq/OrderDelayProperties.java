package com.zrl.rlmall.mq;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 订单阶梯延迟关单配置属性。
 * <p>
 * 默认提供 7 级累计 30 分钟（1800 秒）的延迟巡检间隔，
 * 可通过 {@code rlmall.order.delay-millis} 在配置文件或测试中灵活覆盖，无需修改源码。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rlmall.order")
public class OrderDelayProperties {

    /**
     * 阶梯延迟巡检毫秒间隔列表。
     * 默认：3s + 5s + 15s + 30s + 60s + 120s + 1567s = 1800s（30 分钟）。
     */
    private List<Long> delayMillis = new ArrayList<>(
            List.of(3000L, 5000L, 15000L, 30000L, 60000L, 120000L, 1567000L)
    );
}
