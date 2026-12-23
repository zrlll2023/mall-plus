package com.zrl.rlmall.service;

import com.baomidou.mybatisplus.spring.service.IService;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.entity.Blog;

/**
 * 探店笔记业务服务接口。
 */
public interface BlogService extends IService<Blog> {

    /**
     * 发布探店笔记，并在落库后异步推送至所有粉丝的 Redis Feed 收件箱。
     *
     * @param blog 待发布笔记内容
     * @return 新增笔记 ID
     */
    Result saveBlog(Blog blog);

    /**
     * 滚动分页查询当前用户关注作者发布的探店笔记（读取 Redis ZSet 收件箱）。
     *
     * @param max    上次查询的最小时间戳（首次查询传当前毫秒时间戳）
     * @param offset 同时间戳偏移量（首次查询传 0）
     * @return 滚动分页结果 {@link com.zrl.rlmall.dto.ScrollResult}
     */
    Result queryBlogOfFollow(Long max, Integer offset);
}
