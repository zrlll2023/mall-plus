package com.zrl.rlmall.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.Follow;
import com.zrl.rlmall.mapper.FollowMapper;
import com.zrl.rlmall.service.FollowService;
import com.zrl.rlmall.utils.UserHolder;
import org.springframework.stereotype.Service;

/**
 * 用户关注业务服务实现。
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements FollowService {

    /**
     * 关注或取消关注目标用户。
     *
     * @param followUserId 目标用户 ID
     * @param isFollow     {@code true} 关注，{@code false} 取关
     * @return 操作结果
     */
    @Override
    public Result follow(Long followUserId, Boolean isFollow) {
        Long userId = UserHolder.getUser().getId();
        // 1. 关注分支：不存在记录时写入 tb_follow
        if (Boolean.TRUE.equals(isFollow)) {
            Long count = query()
                    .eq("user_id", userId)
                    .eq("follow_user_id", followUserId)
                    .count();
            if (count == null || count == 0L) {
                Follow follow = new Follow();
                follow.setUserId(userId);
                follow.setFollowUserId(followUserId);
                save(follow);
            }
            return Result.ok();
        }
        // 2. 取关分支：按 user_id + follow_user_id 删除关注记录
        remove(new QueryWrapper<Follow>()
                .eq("user_id", userId)
                .eq("follow_user_id", followUserId));
        return Result.ok();
    }

    /**
     * 判断当前登录用户是否已关注目标用户。
     *
     * @param followUserId 目标用户 ID
     * @return 包含布尔值的响应结果
     */
    @Override
    public Result isFollow(Long followUserId) {
        Long userId = UserHolder.getUser().getId();
        Long count = query()
                .eq("user_id", userId)
                .eq("follow_user_id", followUserId)
                .count();
        return Result.ok(count != null && count > 0L);
    }
}
