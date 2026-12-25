package com.zrl.rlmall.pay.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.entity.Voucher;
import com.zrl.rlmall.entity.VoucherOrder;
import com.zrl.rlmall.exception.BizException;
import com.zrl.rlmall.lock.Lock;
import com.zrl.rlmall.lock.LockStrategy;
import com.zrl.rlmall.pay.channel.IPayService;
import com.zrl.rlmall.pay.dto.PayOrderStatusVO;
import com.zrl.rlmall.pay.entity.PayOrder;
import com.zrl.rlmall.pay.enums.PayChannelEnum;
import com.zrl.rlmall.pay.enums.PayOrderStatusEnum;
import com.zrl.rlmall.pay.mapper.PayOrderMapper;
import com.zrl.rlmall.pay.service.PayOrderService;
import com.zrl.rlmall.service.VoucherOrderService;
import com.zrl.rlmall.service.VoucherService;
import com.zrl.rlmall.utils.RedisConstants;
import com.zrl.rlmall.utils.RedisIdWorker;
import com.zrl.rlmall.utils.UserHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/**
 * 统一支付流水与策略路由服务实现类。
 * <p>
 * 基于 Spring 自动装配的 {@code Map<String, IPayService>} 实现零 {@code if-else} 多渠道分发，
 * 负责预下单 3 秒防重、同渠道二维码幂等复用、换渠道重置、回调金额校验与双表 CAS 入账，
 * 以及供延迟队列调用的第三方主动查单兜底同步。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayOrderServiceImpl extends ServiceImpl<PayOrderMapper, PayOrder> implements PayOrderService {

    /** 业务订单未支付状态码（对应 tb_voucher_order.status = 1） */
    private static final int BIZ_ORDER_STATUS_UNPAID = 1;

    /** 支付单默认超时分钟数（与 06 阶段 30 分钟阶梯延迟关单保持一致） */
    private static final long PAY_TIMEOUT_MINUTES = 30L;

    /** Spring 自动将 @Service("aliPay") / @Service("wxPay") / @Service("mockPay") 注入 Map */
    private final Map<String, IPayService> payServiceChannels;
    private final VoucherOrderService voucherOrderService;
    private final VoucherService voucherService;
    private final RedisIdWorker redisIdWorker;

    /** 延迟注入自身代理，避免内部调用 handlePaySuccess 绕过 @Transactional 代理 */
    @Lazy
    @Autowired(required = false)
    private PayOrderService selfProxy;

    /**
     * 发起统一支付预下单并返回第三方扫码支付链接。
     * <p>
     * 使用声明式 {@link Lock}（{@code leaseTime = 3, autoUnlock = false, FAIL_FAST}）拦截 3 秒内同订单重复点击；
     * 同一业务订单在同渠道已有二维码时直接复用，更换支付渠道时清空旧二维码并复用 {@code payOrderNo}。
     *
     * @param orderId        业务订单 ID
     * @param payChannelCode 支付渠道编码
     * @return 第三方扫码支付链接
     */
    @Override
    @Lock(
            name = RedisConstants.LOCK_PAY_APPLY_KEY + "#{orderId}",
            leaseTime = 3,
            autoUnlock = false,
            lockStrategy = LockStrategy.FAIL_FAST
    )
    public String applyPayOrder(Long orderId, String payChannelCode) {
        // 1. 策略路由：校验支付渠道是否已注册启用
        IPayService channel = payServiceChannels.get(payChannelCode);
        if (channel == null) {
            throw new BizException("不支持或未启用的支付渠道: " + payChannelCode);
        }

        // 2. 校验业务订单归属、状态并读取代金券实付金额（分）
        Long userId = UserHolder.getUser().getId();
        VoucherOrder bizOrder = voucherOrderService.getById(orderId);
        if (bizOrder == null || !Objects.equals(bizOrder.getUserId(), userId)) {
            throw new BizException("订单不存在");
        }
        if (!Objects.equals(bizOrder.getStatus(), BIZ_ORDER_STATUS_UNPAID)) {
            throw new BizException("当前订单状态不允许发起支付");
        }
        Voucher voucher = voucherService.getById(bizOrder.getVoucherId());
        if (voucher == null || voucher.getPayValue() == null || voucher.getPayValue() <= 0) {
            throw new BizException("关联代金券金额异常，无法发起支付");
        }

        // 3. 幂等校验（已支付/已关闭拦截；同渠道已有二维码直接复用；换渠道清空旧二维码并复用 payOrderNo）
        PayOrder payOrder = checkIdempotent(bizOrder, voucher.getPayValue(), payChannelCode);
        if (StrUtil.isNotBlank(payOrder.getQrCodeUrl())) {
            log.info("复用同渠道已有支付二维码，bizOrderNo={}，payOrderNo={}，channel={}",
                    orderId, payOrder.getPayOrderNo(), payChannelCode);
            return payOrder.getQrCodeUrl();
        }

        // 4. 调用具体支付渠道生成扫码支付链接
        String title = StrUtil.blankToDefault(voucher.getTitle(), "RLmall代金券订单");
        String qrCodeUrl = channel.createPrepayOrder(title, payOrder.getPayOrderNo(), payOrder.getAmount());

        // 5. 更新支付单为“待支付”状态并保存二维码链接
        lambdaUpdate()
                .set(PayOrder::getQrCodeUrl, qrCodeUrl)
                .set(PayOrder::getStatus, PayOrderStatusEnum.WAIT_BUYER_PAY.getValue())
                .set(PayOrder::getUpdateTime, LocalDateTime.now())
                .eq(PayOrder::getId, payOrder.getId())
                .update();
        return qrCodeUrl;
    }

    /**
     * 处理第三方支付成功通知，在同一个本地事务内完成金额防篡改校验与双表 CAS 入账。
     *
     * @param payOrderNo     商户支付单号
     * @param paidAmountFen  第三方返回的实付金额（分）
     * @param channelCode    支付渠道编码
     * @param paySuccessTime 支付成功时间
     * @return {@code true} 表示支付单已成功入账（含幂等重入）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean handlePaySuccess(String payOrderNo, Long paidAmountFen, String channelCode, LocalDateTime paySuccessTime) {
        // 1. 按商户支付单号查询支付流水
        PayOrder payOrder = lambdaQuery()
                .eq(PayOrder::getPayOrderNo, payOrderNo)
                .one();
        if (payOrder == null) {
            log.warn("支付回调未找到对应支付单，payOrderNo={}", payOrderNo);
            throw new BizException("支付单不存在: " + payOrderNo);
        }

        // 2. 幂等与终态边界拦截：已支付直接幂等返回；若支付单已超时关闭却收到付款成功回调，输出资损告警并阻止误改状态
        if (Objects.equals(payOrder.getStatus(), PayOrderStatusEnum.TRADE_SUCCESS.getValue())) {
            log.info("支付单已完成入账，幂等忽略重复通知，payOrderNo={}，bizOrderNo={}",
                    payOrderNo, payOrder.getBizOrderNo());
            return true;
        }
        if (Objects.equals(payOrder.getStatus(), PayOrderStatusEnum.TRADE_CLOSED.getValue())) {
            log.error("【资损告警】支付单已超时关闭但收到支付成功通知，需人工核销或触发原路退款，payOrderNo={}，bizOrderNo={}，paidAmountFen={}",
                    payOrderNo, payOrder.getBizOrderNo(), paidAmountFen);
            return true;
        }

        // 3. 严格比对回调金额与本地应付金额（分），防止金额篡改
        if (paidAmountFen != null && !Objects.equals(payOrder.getAmount(), paidAmountFen)) {
            log.error("支付金额核对失败，拒绝入账，payOrderNo={}，expectedFen={}，actualFen={}",
                    payOrderNo, payOrder.getAmount(), paidAmountFen);
            throw new BizException("支付金额与订单应付金额不一致");
        }

        // 4. CAS 更新支付单状态（0/1 -> 3 已支付）
        LocalDateTime effectiveSuccessTime = paySuccessTime == null ? LocalDateTime.now() : paySuccessTime;
        boolean payUpdated = lambdaUpdate()
                .set(PayOrder::getStatus, PayOrderStatusEnum.TRADE_SUCCESS.getValue())
                .set(PayOrder::getPaySuccessTime, effectiveSuccessTime)
                .set(PayOrder::getUpdateTime, LocalDateTime.now())
                .eq(PayOrder::getId, payOrder.getId())
                .in(PayOrder::getStatus, Arrays.asList(
                        PayOrderStatusEnum.NOT_COMMIT.getValue(),
                        PayOrderStatusEnum.WAIT_BUYER_PAY.getValue()))
                .update();
        if (!payUpdated) {
            log.info("支付单状态已发生并发变更，跳过本次入账，payOrderNo={}", payOrderNo);
            return false;
        }

        // 5. 同事务内 CAS 推进业务订单状态（1 未支付 -> 2 已支付）；若业务单已被并发关单，打印 ERROR 级资损告警
        String effectiveChannel = StrUtil.blankToDefault(channelCode, payOrder.getPayChannelCode());
        PayChannelEnum channelEnum = PayChannelEnum.of(effectiveChannel);
        Integer payType = channelEnum == null ? PayChannelEnum.MOCK_PAY.getPayType() : channelEnum.getPayType();
        boolean orderUpdated = voucherOrderService.markOrderPaid(
                payOrder.getBizOrderNo(), payType, effectiveSuccessTime);
        if (!orderUpdated) {
            log.error("【资损告警】支付单已入账但业务订单状态推进失败（可能已并发超时关单），需核查退款，payOrderNo={}，bizOrderNo={}",
                    payOrderNo, payOrder.getBizOrderNo());
        } else {
            log.info("支付成功入账完成，payOrderNo={}，bizOrderNo={}，channel={}，orderUpdated=true",
                    payOrderNo, payOrder.getBizOrderNo(), effectiveChannel);
        }
        return true;
    }

    /**
     * 主动查询第三方渠道的支付状态并在已支付时同步入账（无 {@code UserHolder} 依赖）。
     *
     * @param bizOrderNo 业务订单 ID
     * @return {@code true} 表示确认已支付，{@code false} 表示未支付或无有效支付单
     */
    @Override
    public boolean queryAndSyncPayResult(Long bizOrderNo) {
        // 1. 查询业务订单关联的支付单，未发起过支付则直接返回 false
        PayOrder payOrder = lambdaQuery()
                .eq(PayOrder::getBizOrderNo, bizOrderNo)
                .one();
        if (payOrder == null) {
            return false;
        }

        // 2. 若支付单本地已成功，兜底确保业务订单状态一致并返回 true
        if (Objects.equals(payOrder.getStatus(), PayOrderStatusEnum.TRADE_SUCCESS.getValue())) {
            PayChannelEnum channelEnum = PayChannelEnum.of(payOrder.getPayChannelCode());
            Integer payType = channelEnum == null ? PayChannelEnum.MOCK_PAY.getPayType() : channelEnum.getPayType();
            voucherOrderService.markOrderPaid(bizOrderNo, payType, payOrder.getPaySuccessTime());
            return true;
        }

        // 3. 路由到对应支付渠道主动查单
        IPayService channel = payServiceChannels.get(payOrder.getPayChannelCode());
        if (channel == null) {
            log.warn("主动查单跳过：渠道未启用，bizOrderNo={}，channel={}",
                    bizOrderNo, payOrder.getPayChannelCode());
            return false;
        }
        PayOrderStatusVO statusVO = channel.queryPayOrderStatus(payOrder.getPayOrderNo());
        if (statusVO == null || !statusVO.isPaid()) {
            return false;
        }

        // 4. 三方确认已支付，通过代理调用事务方法同步推进双表状态
        PayOrderService target = selfProxy != null ? selfProxy : this;
        return target.handlePaySuccess(
                payOrder.getPayOrderNo(),
                statusVO.getAmount(),
                payOrder.getPayChannelCode(),
                statusVO.getPaySuccessTime()
        );
    }

    /**
     * 查询当前登录用户指定业务订单的最新支付单状态（待支付时会主动向三方同步一次）。
     *
     * @param bizOrderNo 业务订单 ID
     * @return 最新支付单实体
     */
    @Override
    public PayOrder queryMyPayOrder(Long bizOrderNo) {
        // 1. 校验支付单存在且归属当前登录用户
        Long userId = UserHolder.getUser().getId();
        PayOrder payOrder = lambdaQuery()
                .eq(PayOrder::getBizOrderNo, bizOrderNo)
                .eq(PayOrder::getBizUserId, userId)
                .one();
        if (payOrder == null) {
            throw new BizException("支付单不存在");
        }

        // 2. 若尚未支付成功，触发一次主动查单同步后返回最新数据
        if (!Objects.equals(payOrder.getStatus(), PayOrderStatusEnum.TRADE_SUCCESS.getValue())) {
            queryAndSyncPayResult(bizOrderNo);
            return getById(payOrder.getId());
        }
        return payOrder;
    }

    /**
     * 预下单幂等与渠道切换核心校验。
     * <p>
     * 规则：未建单则新建；已支付或已关闭则拒绝；换渠道则清空旧二维码并复用 {@code payOrderNo}；
     * 同渠道且已有二维码则直接原样返回供上层复用。
     *
     * @param bizOrder       业务订单
     * @param amountFen      实付金额（分）
     * @param payChannelCode 目标支付渠道编码
     * @return 校验或新建后的支付单实体
     */
    private PayOrder checkIdempotent(VoucherOrder bizOrder, Long amountFen, String payChannelCode) {
        // 1. 按业务订单号查已有支付单
        PayOrder exist = lambdaQuery()
                .eq(PayOrder::getBizOrderNo, bizOrder.getId())
                .one();

        // 2. 尚未创建支付单：生成唯一 payOrderNo 并落库
        if (exist == null) {
            LocalDateTime now = LocalDateTime.now();
            PayOrder created = new PayOrder()
                    .setBizOrderNo(bizOrder.getId())
                    .setPayOrderNo(String.valueOf(redisIdWorker.nextId("pay")))
                    .setBizUserId(bizOrder.getUserId())
                    .setPayChannelCode(payChannelCode)
                    .setAmount(amountFen)
                    .setStatus(PayOrderStatusEnum.NOT_COMMIT.getValue())
                    .setPayOverTime(now.plusMinutes(PAY_TIMEOUT_MINUTES))
                    .setCreateTime(now)
                    .setUpdateTime(now);
            save(created);
            return created;
        }

        // 3. 已支付、已关闭或已超过支付截止时间：拒绝再次发起预下单或复用失效二维码
        if (Objects.equals(exist.getStatus(), PayOrderStatusEnum.TRADE_SUCCESS.getValue())) {
            throw new BizException("订单已支付，请勿重复支付");
        }
        if (Objects.equals(exist.getStatus(), PayOrderStatusEnum.TRADE_CLOSED.getValue())) {
            throw new BizException("支付单已关闭，无法继续支付");
        }
        if (exist.getPayOverTime() != null && exist.getPayOverTime().isBefore(LocalDateTime.now())) {
            throw new BizException("支付已超时，请重新下单");
        }

        // 4. 更换支付渠道：清空旧二维码并更新渠道编码，复用原 payOrderNo
        if (!Objects.equals(exist.getPayChannelCode(), payChannelCode)) {
            lambdaUpdate()
                    .set(PayOrder::getPayChannelCode, payChannelCode)
                    .set(PayOrder::getQrCodeUrl, null)
                    .set(PayOrder::getStatus, PayOrderStatusEnum.NOT_COMMIT.getValue())
                    .set(PayOrder::getUpdateTime, LocalDateTime.now())
                    .eq(PayOrder::getId, exist.getId())
                    .update();
            exist.setPayChannelCode(payChannelCode);
            exist.setQrCodeUrl(null);
            exist.setStatus(PayOrderStatusEnum.NOT_COMMIT.getValue());
        }
        return exist;
    }
}
