package com.zrl.rlmall.controller;

import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.service.FollowService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

/**
 * 用户关注接口。
 */
@Tag(name = "用户关注")
@RestController
@RequestMapping("/follow")
public class FollowController {

    private final FollowService followService;

    public FollowController(FollowService followService) {
        this.followService = followService;
    }

    /**
     * 关注或取消关注指定用户。
     *
     * @param followUserId 目标用户 ID
     * @param isFollow     {@code true} 关注，{@code false} 取关
     * @return 操作结果
     */
    @Operation(summary = "关注或取消关注用户")
    @PutMapping("/{id}/{isFollow}")
    public Result follow(@PathVariable("id") Long followUserId, @PathVariable("isFollow") Boolean isFollow) {
        return followService.follow(followUserId, isFollow);
    }

    /**
     * 查询当前用户是否已关注指定用户。
     *
     * @param followUserId 目标用户 ID
     * @return 是否已关注
     */
    @Operation(summary = "查询是否关注该用户")
    @GetMapping("/or/not/{id}")
    public Result isFollow(@PathVariable("id") Long followUserId) {
        return followService.isFollow(followUserId);
    }
}
