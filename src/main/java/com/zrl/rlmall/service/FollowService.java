package com.zrl.rlmall.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.Follow;

/**
 * 用户关注业务服务接口。
 */
public interface FollowService extends IService<Follow> {

    /**
     * 关注或取消关注指定用户。
     *
     * @param followUserId 被关注目标用户 ID
     * @param isFollow     {@code true} 表示关注，{@code false} 表示取消关注
     * @return 操作结果
     */
    Result follow(Long followUserId, Boolean isFollow);

    /**
     * 查询当前登录用户是否已关注指定用户。
     *
     * @param followUserId 目标用户 ID
     * @return {@code true} 表示已关注，{@code false} 表示未关注
     */
    Result isFollow(Long followUserId);
}
