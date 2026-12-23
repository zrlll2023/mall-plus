package com.zrl.rlmall.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.Shop;
import com.zrl.rlmall.mapper.ShopMapper;
import com.zrl.rlmall.service.ShopService;
import com.zrl.rlmall.utils.CacheClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.TimeUnit;

import static com.zrl.rlmall.utils.RedisConstants.*;

/**
 * 商铺业务服务实现。
 * <p>
 * 商铺详情查询统一委托给 {@link CacheClient#queryWithLogicalExpire}，淘汰旧版裸 Redis 锁与递归休眠重试。
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements ShopService {

    private final StringRedisTemplate stringRedisTemplate;
    private final CacheClient cacheClient;

    public ShopServiceImpl(StringRedisTemplate stringRedisTemplate, CacheClient cacheClient) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.cacheClient = cacheClient;
    }

    /**
     * 根据商铺 ID 查询详情（逻辑过期异步重建 + 冷数据 Redisson 互斥回源）。
     *
     * @param id 商铺 ID
     * @return 商铺详情或不存在提示
     */
    @Override
    public Result queryById(Long id) {
        Shop shop = cacheClient.queryWithLogicalExpire(
                CACHE_SHOP_KEY,
                LOCK_SHOP_ID_KEY,
                id,
                Shop.class,
                this::getById,
                CACHE_SHOP_ID_TTL,
                TimeUnit.MINUTES
        );
        if (shop == null) {
            return Result.fail("店铺不存在");
        }
        return Result.ok(shop);
    }

    /**
     * 更新商铺信息并删除对应缓存，下次查询时自动回源重建。
     *
     * @param shop 待更新商铺实体
     * @return 更新结果
     */
    @Transactional(rollbackFor = Exception.class)
    @Override
    public Result update(Shop shop) {
        if (shop.getId() == null) {
            return Result.fail("店铺id不能为空");
        }
        // 1. 更新数据库
        updateById(shop);
        // 2. 删除缓存，触发后续查询自动重建
        stringRedisTemplate.delete(CACHE_SHOP_KEY + shop.getId());
        return Result.ok();
    }

    /**
     * 将商铺数据以逻辑过期格式预热写入 Redis（供热点预热与压测验证使用）。
     *
     * @param id            商铺 ID
     * @param expireSeconds 逻辑过期秒数
     */
    @Override
    public void saveShopToRedis(Long id, Long expireSeconds) {
        Shop shop = getById(id);
        if (shop != null) {
            cacheClient.setWithLogicalExpire(CACHE_SHOP_KEY + id, shop, expireSeconds, TimeUnit.SECONDS);
        }
    }
}
