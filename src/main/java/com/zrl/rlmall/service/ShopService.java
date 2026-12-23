package com.zrl.rlmall.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.Shop;

public interface ShopService extends IService<Shop> {
    Result queryById(Long id);

    Result update(Shop shop);

    /**
     * 将指定商铺预热写入逻辑过期缓存。
     *
     * @param id            商铺 ID
     * @param expireSeconds 逻辑过期秒数
     */
    void saveShopToRedis(Long id, Long expireSeconds);
}
