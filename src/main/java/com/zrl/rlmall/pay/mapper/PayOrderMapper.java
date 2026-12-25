package com.zrl.rlmall.pay.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.zrl.rlmall.pay.entity.PayOrder;
import org.apache.ibatis.annotations.Mapper;

/**
 * 支付流水表 {@code tb_pay_order} 数据访问接口。
 */
@Mapper
public interface PayOrderMapper extends BaseMapper<PayOrder> {
}
