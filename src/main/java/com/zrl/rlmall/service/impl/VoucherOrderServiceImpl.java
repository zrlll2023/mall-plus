package com.zrl.rlmall.service.impl;

import cn.hutool.json.JSONUtil;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.mapper.VoucherOrderMapper;
import com.zrl.rlmall.mq.KafkaTopicConfig;
import com.zrl.rlmall.mq.SeckillOrderMessage;
import com.zrl.rlmall.service.SeckillVoucherService;
import com.zrl.rlmall.service.VoucherOrderService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.utils.RedisIdWorker;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import com.zrl.rlmall.utils.UserHolder;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements VoucherOrderService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private SeckillVoucherService seckillVoucherService;

    @Resource
    private RedisIdWorker redisIdWorker;

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    @Resource
    private KafkaTemplate<String, String> kafkaTemplate;

    @Override
    public Result seckillVoucher(Long voucherId) {
        // 获取用户
        Long userId = UserHolder.getUser().getId();
        // 1.执行lua脚本
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString()
        );
        // 2.判断结果是为0
        int r = result == null ? 1 : result.intValue(); // 比 result.intValue() 多了一层防 NPE
        if (r != 0) {
            // 2.1.不为0，代表没有购买资格
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }
        // 3. 前置生成全局唯一订单 ID 并组装极简消息
        long orderId = redisIdWorker.nextId("order");
        SeckillOrderMessage message = new SeckillOrderMessage(orderId, userId, voucherId);
        String payload = JSONUtil.toJsonStr(message);
        // 4. 异步投递至 Kafka Topic
        kafkaTemplate.send(KafkaTopicConfig.SECKILL_ORDER_TOPIC, userId.toString(), payload)
                .whenComplete((sendResult, ex) -> {
                    if (ex != null) {
                        log.error("秒杀订单投递 Kafka 失败，触发 Redis 回滚，orderId={}, userId={}, voucherId={}",
                                orderId, userId, voucherId, ex);
                        // todo rollbackRedisSeckill(voucherId, userId);
                    }
                });
        // 5.返回下单id
        return Result.ok(orderId);
    }

    // 子线程
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void createVoucherOrder(VoucherOrder voucherOrder) {
        // 5.判断用户是否下过单
        Long userId = voucherOrder.getUserId();
        // 5.1.查询订单
        long count = query().eq("user_id", userId).eq("voucher_id", voucherOrder.getVoucherId()).count();
        // 5.2.判断是否存在
        if (count > 0) {
            log.error("已经购买过了，不能再次购买");
            return;
        }
        // 6.扣减库存
        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId()) // .eq("stock", voucher.getStock()) // 乐观锁
                .gt("stock", 0) // 优化乐观锁, where id = ? and stock > 0
                .update();
        if (!success) {
            log.error("库存不足");
            return;
        }
        // 7.创建订单
        save(voucherOrder);
    }
}
