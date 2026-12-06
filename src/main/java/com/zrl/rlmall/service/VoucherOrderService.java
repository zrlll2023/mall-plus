package com.zrl.rlmall.service;

import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.VoucherOrder;
import com.baomidou.mybatisplus.spring.service.IService;

public interface VoucherOrderService extends IService<VoucherOrder> {

    Result seckillVoucher(Long voucherId);

    void createVoucherOrder(VoucherOrder voucherOrder);

    // 生产者失败回调 DLT 消费者回滚 Redis
    void rollbackRedisSeckill(Long voucherId, Long userId);

    // DLT 消费者回滚前反查 MySQL
    boolean existsOrder(Long orderId, Long userId, Long voucherId);
}
