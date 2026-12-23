package com.zrl.rlmall.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.dto.ScrollResult;
import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.entity.Blog;
import com.zrl.rlmall.entity.Follow;
import com.zrl.rlmall.entity.User;
import com.zrl.rlmall.mapper.BlogMapper;
import com.zrl.rlmall.service.BlogService;
import com.zrl.rlmall.service.FollowService;
import com.zrl.rlmall.service.UserService;
import com.zrl.rlmall.utils.SystemConstants;
import com.zrl.rlmall.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static com.zrl.rlmall.utils.RedisConstants.FEED_KEY;

/**
 * 探店笔记业务服务实现。
 * <p>
 * 负责探店笔记发布落库后的粉丝 Feed 收件箱异步推箱（使用独立 {@code feedPushExecutor} 线程池解耦），
 * 以及基于 Redis ZSet 的关注收件箱滚动分页查询。
 */
@Slf4j
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements BlogService {

    private final FollowService followService;
    private final UserService userService;
    private final StringRedisTemplate stringRedisTemplate;
    private final ThreadPoolTaskExecutor feedPushExecutor;

    public BlogServiceImpl(
            FollowService followService,
            UserService userService,
            StringRedisTemplate stringRedisTemplate,
            @Qualifier("feedPushExecutor") ThreadPoolTaskExecutor feedPushExecutor) {
        this.followService = followService;
        this.userService = userService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.feedPushExecutor = feedPushExecutor;
    }

    /**
     * 发布探店笔记并异步推送至所有粉丝的 Redis ZSet 收件箱。
     *
     * @param blog 待发布笔记
     * @return 新增笔记 ID
     */
    @Override
    public Result saveBlog(Blog blog) {
        // 1. 绑定当前登录作者并落库探店笔记
        UserDTO user = UserHolder.getUser();
        blog.setUserId(user.getId());
        boolean saved = save(blog);
        if (!saved) {
            return Result.fail("新增笔记失败");
        }

        // 2. 提交独立 IO 线程池异步推箱，避免粉丝较多时阻塞发布接口响应
        Long blogId = blog.getId();
        Long authorId = user.getId();
        long publishTime = System.currentTimeMillis();
        feedPushExecutor.execute(() -> pushBlogToFans(blogId, authorId, publishTime));

        // 3. 主线程立即返回笔记 ID
        return Result.ok(blogId);
    }

    /**
     * 在 {@code feedPushExecutor} 异步线程中查询作者的全部粉丝并写入各自的 Redis 收件箱。
     *
     * @param blogId      笔记 ID
     * @param authorId    作者用户 ID
     * @param publishTime 发布毫秒时间戳（作为 ZSet score）
     */
    private void pushBlogToFans(Long blogId, Long authorId, long publishTime) {
        try {
            // 1. 查询关注当前作者的全部粉丝记录
            List<Follow> follows = followService.query()
                    .eq("follow_user_id", authorId)
                    .list();
            if (follows == null || follows.isEmpty()) {
                return;
            }
            // 2. 将笔记 ID 按发布时间戳写入每个粉丝的 ZSet 收件箱
            for (Follow follow : follows) {
                String feedKey = FEED_KEY + follow.getUserId();
                stringRedisTemplate.opsForZSet().add(feedKey, blogId.toString(), publishTime);
            }
            log.info("探店笔记异步推箱完成, blogId={}, authorId={}, fanCount={}", blogId, authorId, follows.size());
        } catch (Exception e) {
            log.error("探店笔记异步推箱失败, blogId={}, authorId={}", blogId, authorId, e);
        }
    }

    /**
     * 滚动分页查询当前用户关注收件箱中的探店笔记。
     *
     * @param max    最大时间戳边界
     * @param offset 同时间戳偏移量
     * @return {@link ScrollResult}（含笔记列表、下次查询最小时间戳与偏移量）
     */
    @Override
    public Result queryBlogOfFollow(Long max, Integer offset) {
        // 1. 从当前用户的 Redis ZSet 收件箱按 score 倒序滚动读取
        Long userId = UserHolder.getUser().getId();
        String key = FEED_KEY + userId;
        int safeOffset = (offset == null || offset < 0) ? 0 : offset;
        Set<ZSetOperations.TypedTuple<String>> typedTuples = stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(key, 0, max, safeOffset, SystemConstants.DEFAULT_PAGE_SIZE);
        if (typedTuples == null || typedTuples.isEmpty()) {
            ScrollResult emptyResult = new ScrollResult();
            emptyResult.setList(Collections.emptyList());
            emptyResult.setMinTime(max);
            emptyResult.setOffset(safeOffset);
            return Result.ok(emptyResult);
        }

        // 2. 解析有序笔记 ID 列表，并计算本次最小时间戳与下次分页偏移量
        List<Long> ids = new ArrayList<>(typedTuples.size());
        long minTime = 0L;
        int nextOffset = 1;
        for (ZSetOperations.TypedTuple<String> tuple : typedTuples) {
            if (tuple.getValue() == null || tuple.getScore() == null) {
                continue;
            }
            ids.add(Long.valueOf(tuple.getValue()));
            long time = tuple.getScore().longValue();
            if (time == minTime) {
                nextOffset++;
            } else {
                minTime = time;
                nextOffset = 1;
            }
        }
        if (minTime == max) {
            nextOffset += safeOffset;
        }

        // 3. 按 ZSet 返回顺序回查探店笔记并回填作者昵称与头像
        String idStr = StrUtil.join(",", ids);
        List<Blog> blogs = query()
                .in("id", ids)
                .last("ORDER BY FIELD(id," + idStr + ")")
                .list();
        for (Blog blog : blogs) {
            User author = userService.getById(blog.getUserId());
            if (author != null) {
                blog.setName(author.getNickName());
                blog.setIcon(author.getIcon());
            }
        }

        // 4. 封装滚动分页结果返回
        ScrollResult scrollResult = new ScrollResult();
        scrollResult.setList(blogs);
        scrollResult.setMinTime(minTime);
        scrollResult.setOffset(nextOffset);
        return Result.ok(scrollResult);
    }
}
