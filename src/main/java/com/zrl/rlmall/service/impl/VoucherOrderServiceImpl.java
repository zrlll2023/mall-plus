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

    private static final DefaultRedisScript<Long> SECKILL_ROLLBACK_SCRIPT;
    static {
        SECKILL_ROLLBACK_SCRIPT = new DefaultRedisScript<>();
        SECKILL_ROLLBACK_SCRIPT.setLocation(new ClassPathResource("seckill_rollback.lua"));
        SECKILL_ROLLBACK_SCRIPT.setResultType(Long.class);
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
                        rollbackRedisSeckill(voucherId, userId);
                    }
                });
        // 5.返回下单id
        return Result.ok(orderId);
    }

    /**
     * 供 Kafka 生产者失败回调与 DLT 消费者调用，幂等回补 Redis 库存与已购集合
     * @param voucherId
     * @param userId
     */
    @Override // 实现 VoucherOrderService 接口中新增的回滚方法
    public void rollbackRedisSeckill(Long voucherId, Long userId) {
        Long rolledBack = stringRedisTemplate.execute(
                SECKILL_ROLLBACK_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(), userId.toString()
        );
        log.info("执行 Redis 秒杀回滚脚本完成，voucherId={}, userId={}, rolledBack={}",
                voucherId, userId, rolledBack);
    }

    /**
     * 供 DLT 消费者在回补 Redis 前反查 MySQL，确认该订单确实未落库
     * @param orderId
     * @param userId
     * @param voucherId
     * @return
     */
    @Override // 实现 VoucherOrderService 接口中新增的反查方法
    public boolean existsOrder(Long orderId, Long userId, Long voucherId) {
        return query()
                .eq("id", orderId)
                .or(w -> w.eq("user_id", userId).eq("voucher_id", voucherId))
                .count() > 0;
    }

    // 子线程
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void createVoucherOrder(VoucherOrder voucherOrder) {
        // 1.先插入订单（依靠主键 id + 唯一联合索引 uk_user_voucher 兜底防重与消费幂等）
        // 若触发重复键冲突，Spring DataAccess 会将其翻译为 DuplicateKeyException 抛给外层消费者做幂等 ACK
        save(voucherOrder);
        // 2. MySQL 乐观锁扣减库存（where voucher_id = ? and stock > 0）
        //   防极端情况下 Redis 与 MySQL 数据漂移导致数据库出现负库存，守住财务底线
        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherOrder.getVoucherId())
                .gt("stock", 0)
                .update();

        if (!success) {
            throw new IllegalStateException("MySQL 库存不足，事务回滚，voucherId=" + voucherOrder.getVoucherId());
        }
    }
}
