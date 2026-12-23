package com.zrl.rlmall.service;

import com.baomidou.mybatisplus.extension.conditions.query.QueryChainWrapper;
import com.zrl.rlmall.config.ThreadPoolConfig;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.dto.ScrollResult;
import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.entity.Blog;
import com.zrl.rlmall.entity.Follow;
import com.zrl.rlmall.entity.User;
import com.zrl.rlmall.service.impl.BlogServiceImpl;
import com.zrl.rlmall.service.impl.FollowServiceImpl;
import com.zrl.rlmall.utils.UserHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.zrl.rlmall.utils.RedisConstants.FEED_KEY;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 探店笔记异步推箱与关注收件箱滚动分页单元测试。
 */
class BlogFeedPushTest {

    private ThreadPoolTaskExecutor feedPushExecutor;
    private StringRedisTemplate stringRedisTemplate;
    private ZSetOperations<String, String> zSetOps;
    private FollowService followService;
    private UserService userService;
    private BlogServiceImpl blogService;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        feedPushExecutor = new ThreadPoolConfig().feedPushExecutor();
        stringRedisTemplate = mock(StringRedisTemplate.class);
        zSetOps = mock(ZSetOperations.class);
        when(stringRedisTemplate.opsForZSet()).thenReturn(zSetOps);

        followService = mock(FollowService.class);
        userService = mock(UserService.class);
        blogService = spy(new BlogServiceImpl(followService, userService, stringRedisTemplate, feedPushExecutor));
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
        UserHolder.removeUser();
        feedPushExecutor.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void saveBlog_shouldReturnImmediatelyAndPushFeedAsyncWithMdcContext() throws Exception {
        // 1. 准备当前登录作者与链路 requestId
        UserDTO author = new UserDTO();
        author.setId(2L);
        author.setNickName("探店达人");
        UserHolder.saveUser(author);
        MDC.put("requestId", "req-feed-2026");

        Blog blog = new Blog();
        blog.setShopId(1L);
        blog.setTitle("杭州宝藏茶餐厅");
        doAnswer(inv -> {
            Blog target = inv.getArgument(0);
            target.setId(88L);
            return true;
        }).when(blogService).save(any(Blog.class));

        // 2. 模拟作者有 3 名粉丝，且查询粉丝略有延迟，验证主线程不被阻塞
        List<Follow> fans = List.of(
                new Follow().setUserId(101L).setFollowUserId(2L),
                new Follow().setUserId(102L).setFollowUserId(2L),
                new Follow().setUserId(103L).setFollowUserId(2L)
        );
        QueryChainWrapper<Follow> followQuery = mock(QueryChainWrapper.class);
        when(followService.query()).thenReturn(followQuery);
        when(followQuery.eq("follow_user_id", 2L)).thenReturn(followQuery);
        when(followQuery.list()).thenAnswer(inv -> {
            Thread.sleep(100);
            return fans;
        });

        CountDownLatch pushLatch = new CountDownLatch(3);
        List<String> pushedKeys = new CopyOnWriteArrayList<>();
        AtomicReference<String> workerThreadName = new AtomicReference<>();
        AtomicReference<String> workerRequestId = new AtomicReference<>();
        AtomicReference<Long> workerUserId = new AtomicReference<>();
        when(zSetOps.add(anyString(), eq("88"), anyDouble())).thenAnswer(inv -> {
            pushedKeys.add(inv.getArgument(0));
            workerThreadName.set(Thread.currentThread().getName());
            workerRequestId.set(MDC.get("requestId"));
            UserDTO ctxUser = UserHolder.getUser();
            if (ctxUser != null) {
                workerUserId.set(ctxUser.getId());
            }
            pushLatch.countDown();
            return true;
        });

        // 3. 调用 saveBlog，验证主线程立即返回笔记 ID
        long startMs = System.currentTimeMillis();
        Result result = blogService.saveBlog(blog);
        long costMs = System.currentTimeMillis() - startMs;

        assertTrue(result.getSuccess());
        assertEquals(88L, result.getData());
        assertTrue(costMs < 100, "发布接口应异步推箱并快速返回");

        // 4. 等待异步推箱完成并验证线程名、requestId、UserHolder 透传与粉丝收件箱写入
        assertTrue(pushLatch.await(3, TimeUnit.SECONDS));
        assertEquals(3, pushedKeys.size());
        assertTrue(pushedKeys.containsAll(List.of(FEED_KEY + 101L, FEED_KEY + 102L, FEED_KEY + 103L)));
        assertNotNull(workerThreadName.get());
        assertTrue(workerThreadName.get().startsWith("feed-push-"));
        assertEquals("req-feed-2026", workerRequestId.get());
        assertEquals(2L, workerUserId.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void queryBlogOfFollow_shouldParseScrollResultAndPopulateAuthor() {
        UserDTO fan = new UserDTO();
        fan.setId(101L);
        UserHolder.saveUser(fan);

        // 模拟 ZSet 返回 3 条记录，其中后两条时间戳相同（1000L）以验证 offset 计算
        Set<ZSetOperations.TypedTuple<String>> tuples = new LinkedHashSet<>();
        tuples.add(new DefaultTypedTuple<>("30", 2000.0));
        tuples.add(new DefaultTypedTuple<>("20", 1000.0));
        tuples.add(new DefaultTypedTuple<>("10", 1000.0));
        when(zSetOps.reverseRangeByScoreWithScores(eq(FEED_KEY + 101L), eq(0.0), eq(3000.0), eq(0L), anyLong()))
                .thenReturn(tuples);

        Blog b30 = new Blog().setId(30L).setUserId(2L).setTitle("笔记30");
        Blog b20 = new Blog().setId(20L).setUserId(2L).setTitle("笔记20");
        Blog b10 = new Blog().setId(10L).setUserId(2L).setTitle("笔记10");
        QueryChainWrapper<Blog> blogQuery = mock(QueryChainWrapper.class);
        doReturn(blogQuery).when(blogService).query();
        when(blogQuery.in(eq("id"), anyCollection())).thenReturn(blogQuery);
        when(blogQuery.last(anyString())).thenReturn(blogQuery);
        when(blogQuery.list()).thenReturn(List.of(b30, b20, b10));

        User author = new User();
        author.setId(2L);
        author.setNickName("小鱼同学");
        author.setIcon("/imgs/icon.png");
        when(userService.getById(2L)).thenReturn(author);

        Result result = blogService.queryBlogOfFollow(3000L, 0);

        assertTrue(result.getSuccess());
        ScrollResult scrollResult = (ScrollResult) result.getData();
        assertEquals(1000L, scrollResult.getMinTime());
        assertEquals(2, scrollResult.getOffset());
        assertEquals(3, scrollResult.getList().size());
        Blog first = (Blog) scrollResult.getList().get(0);
        assertEquals("小鱼同学", first.getName());
        assertEquals("/imgs/icon.png", first.getIcon());
    }

    @Test
    @SuppressWarnings("unchecked")
    void followService_shouldFollowCheckAndUnfollow() {
        UserDTO currentUser = new UserDTO();
        currentUser.setId(101L);
        UserHolder.saveUser(currentUser);

        FollowServiceImpl followServiceImpl = spy(new FollowServiceImpl());
        QueryChainWrapper<Follow> queryWrapper = mock(QueryChainWrapper.class);
        doReturn(queryWrapper).when(followServiceImpl).query();
        when(queryWrapper.eq(anyString(), any())).thenReturn(queryWrapper);
        when(queryWrapper.count()).thenReturn(0L, 1L);
        doReturn(true).when(followServiceImpl).save(any(Follow.class));
        doReturn(true).when(followServiceImpl).remove(any());

        Result followRes = followServiceImpl.follow(2L, true);
        assertTrue(followRes.getSuccess());
        verify(followServiceImpl, times(1)).save(any(Follow.class));

        Result isFollowRes = followServiceImpl.isFollow(2L);
        assertTrue(isFollowRes.getSuccess());
        assertEquals(Boolean.TRUE, isFollowRes.getData());

        Result unfollowRes = followServiceImpl.follow(2L, false);
        assertTrue(unfollowRes.getSuccess());
        verify(followServiceImpl, times(1)).remove(any());
    }
}
