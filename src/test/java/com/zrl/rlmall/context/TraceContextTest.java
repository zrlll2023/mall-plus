package com.zrl.rlmall.context;

import com.zrl.rlmall.config.RequestIdFilter;
import com.zrl.rlmall.dto.UserDTO;
import com.zrl.rlmall.utils.ContextTaskDecorator;
import com.zrl.rlmall.utils.UserHolder;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 链路追踪过滤器与跨线程上下文透传装饰器单元测试。
 * <p>
 * 纯本地单测，不依赖 MySQL 或 Redis，覆盖：
 * 1. {@link RequestIdFilter} 自动生成/透传/回写与异常兜底清理；
 * 2. {@link ContextTaskDecorator} 在 {@link ThreadPoolTaskExecutor} 中的 MDC 与 UserHolder 透传及线程复用防串扰。
 */
class TraceContextTest {

    private final RequestIdFilter requestIdFilter = new RequestIdFilter();

    /**
     * 每个用例结束后兜底清理主线程上下文，避免测试之间相互污染。
     */
    @AfterEach
    void tearDown() {
        MDC.clear();
        UserHolder.removeUser();
    }

    /**
     * 验证未携带 requestId 请求头时，过滤器自动生成 32 位 UUID、写入 MDC、回写响应头并在结束后清空 MDC。
     */
    @Test
    @DisplayName("RequestIdFilter：无请求头时自动生成并回写响应头，结束后清空 MDC")
    void shouldGenerateAndCleanRequestIdWhenHeaderMissing() throws Exception {
        // 1. 构造无 requestId 请求头的模拟请求
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/shop/1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInsideChain = new AtomicReference<>();

        FilterChain chain = (req, res) -> mdcInsideChain.set(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));

        // 2. 执行过滤器
        requestIdFilter.doFilter(request, response, chain);

        // 3. 校验链路内 MDC 与响应头一致，且请求结束后已清空
        String responseRequestId = response.getHeader(RequestIdFilter.REQUEST_ID_HEADER);
        assertNotNull(responseRequestId);
        assertEquals(32, responseRequestId.length());
        assertEquals(responseRequestId, mdcInsideChain.get());
        assertNull(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
    }

    /**
     * 验证上游传入 requestId 请求头时，过滤器原样透传至 MDC 与响应头并在结束后清空 MDC。
     */
    @Test
    @DisplayName("RequestIdFilter：携带请求头时原样透传并回写，结束后清空 MDC")
    void shouldPropagateExistingRequestIdHeader() throws Exception {
        // 1. 构造携带自定义 requestId 的模拟请求
        String incomingId = "trace-upstream-20261221-001";
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/voucher/list/1");
        request.addHeader(RequestIdFilter.REQUEST_ID_HEADER, incomingId);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInsideChain = new AtomicReference<>();

        FilterChain chain = (req, res) -> mdcInsideChain.set(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));

        // 2. 执行过滤器
        requestIdFilter.doFilter(request, response, chain);

        // 3. 校验透传值与响应头一致且结束后 MDC 已清空
        assertEquals(incomingId, mdcInsideChain.get());
        assertEquals(incomingId, response.getHeader(RequestIdFilter.REQUEST_ID_HEADER));
        assertNull(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
    }

    /**
     * 验证下游链路抛出异常时，过滤器 finally 依然能够清空 MDC，防止线程复用污染。
     */
    @Test
    @DisplayName("RequestIdFilter：下游抛出异常时依然清空 MDC")
    void shouldCleanMdcEvenWhenFilterChainThrows() {
        // 1. 构造下游抛异常的过滤器链
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/voucher-order/seckill/1");
        request.addHeader(RequestIdFilter.REQUEST_ID_HEADER, "trace-error-case");
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain failingChain = (req, res) -> {
            assertEquals("trace-error-case", MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
            throw new IllegalStateException("simulated downstream failure");
        };

        // 2. 验证异常正常向上抛出，但 MDC 已被清空
        assertThrows(IllegalStateException.class, () -> requestIdFilter.doFilter(request, response, failingChain));
        assertNull(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
    }

    /**
     * 验证 ContextTaskDecorator 能将父线程的 MDC 与 UserHolder 完整透传至异步子线程。
     */
    @Test
    @DisplayName("ContextTaskDecorator：异步子线程可读取父线程 MDC 与 UserHolder")
    void shouldPropagateMdcAndUserToWorkerThread() throws Exception {
        ThreadPoolTaskExecutor executor = buildSingleThreadExecutor();
        try {
            // 1. 在父线程准备 MDC 与登录用户上下文
            String expectedReqId = "trace-async-8888";
            UserDTO expectedUser = createUser(1001L, "Alice");
            MDC.put(RequestIdFilter.REQUEST_ID_HEADER, expectedReqId);
            UserHolder.saveUser(expectedUser);

            // 2. 提交异步任务并在子线程内读取上下文
            Future<String[]> future = executor.submit(() -> {
                String workerReqId = MDC.get(RequestIdFilter.REQUEST_ID_HEADER);
                UserDTO workerUser = UserHolder.getUser();
                return new String[]{
                        workerReqId,
                        workerUser == null ? null : String.valueOf(workerUser.getId()),
                        workerUser == null ? null : workerUser.getNickName()
                };
            });

            // 3. 校验子线程拿到的上下文与父线程一致
            String[] result = future.get(3, TimeUnit.SECONDS);
            assertEquals(expectedReqId, result[0]);
            assertEquals("1001", result[1]);
            assertEquals("Alice", result[2]);
        } finally {
            executor.shutdown();
        }
    }

    /**
     * 验证单核心线程复用场景下，连续提交用户 A、用户 B 与匿名任务时无任何上下文残留或身份串扰。
     */
    @Test
    @DisplayName("ContextTaskDecorator：线程池复用同一线程时不同用户间无串扰与残留")
    void shouldIsolateContextAcrossReusedPoolThread() throws Exception {
        ThreadPoolTaskExecutor executor = buildSingleThreadExecutor();
        try {
            // 1. 提交用户 A 的异步任务
            MDC.put(RequestIdFilter.REQUEST_ID_HEADER, "req-user-a");
            UserHolder.saveUser(createUser(2001L, "UserA"));
            Future<String> futureA = executor.submit(() ->
                    MDC.get(RequestIdFilter.REQUEST_ID_HEADER) + ":" + UserHolder.getUser().getId());
            assertEquals("req-user-a:2001", futureA.get(3, TimeUnit.SECONDS));

            // 2. 切换为用户 B 并复用到同一核心线程执行
            MDC.put(RequestIdFilter.REQUEST_ID_HEADER, "req-user-b");
            UserHolder.saveUser(createUser(2002L, "UserB"));
            Future<String> futureB = executor.submit(() ->
                    MDC.get(RequestIdFilter.REQUEST_ID_HEADER) + ":" + UserHolder.getUser().getId());
            assertEquals("req-user-b:2002", futureB.get(3, TimeUnit.SECONDS));

            // 3. 清空父线程上下文后提交匿名任务，验证子线程内 MDC 与 UserHolder 均为 null（无上一用户残留）
            MDC.clear();
            UserHolder.removeUser();
            Future<Boolean> futureAnonymous = executor.submit(() ->
                    MDC.get(RequestIdFilter.REQUEST_ID_HEADER) == null && UserHolder.getUser() == null);
            assertTrue(futureAnonymous.get(3, TimeUnit.SECONDS));
        } finally {
            executor.shutdown();
        }
    }

    /**
     * 验证触发 CallerRunsPolicy（回退至调用者/父线程同步执行）时，
     * 装饰器执行完毕后不会误清空父线程原有的 MDC 与 UserHolder 上下文。
     */
    @Test
    @DisplayName("ContextTaskDecorator：CallerRunsPolicy 在父线程同步执行后保留父线程上下文")
    void shouldPreserveParentContextUnderCallerRunsExecution() {
        // 1. 在父线程准备原始 MDC 与登录用户
        String parentReqId = "req-parent-caller-runs";
        UserDTO parentUser = createUser(3001L, "ParentUser");
        MDC.put(RequestIdFilter.REQUEST_ID_HEADER, parentReqId);
        UserHolder.saveUser(parentUser);

        // 2. 装饰任务并直接在当前父线程同步执行（等价于 CallerRunsPolicy 降级）
        ContextTaskDecorator decorator = new ContextTaskDecorator();
        AtomicReference<String> insideReqId = new AtomicReference<>();
        AtomicReference<Long> insideUserId = new AtomicReference<>();
        Runnable decorated = decorator.decorate(() -> {
            insideReqId.set(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
            insideUserId.set(UserHolder.getUser().getId());
        });
        decorated.run();

        // 3. 校验任务内读到父线程上下文，且执行完毕后父线程上下文完好无损
        assertEquals(parentReqId, insideReqId.get());
        assertEquals(3001L, insideUserId.get());
        assertEquals(parentReqId, MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
        assertNotNull(UserHolder.getUser());
        assertEquals(3001L, UserHolder.getUser().getId());
    }

    /**
     * 验证外部传入含换行符或超长的非法 requestId 时，过滤器自动降级生成合法 32 位 UUID，防止日志注入。
     */
    @Test
    @DisplayName("RequestIdFilter：外部非法或超长 requestId 自动降级重新生成")
    void shouldFallbackToUuidWhenIncomingRequestIdIsInvalid() throws Exception {
        // 1. 构造含换行符（日志注入）与超长（>64 位）的两个非法请求
        String[] invalidIds = {
                "evil-id\n2026-12-21 INFO FakeLog - injected",
                "a".repeat(80),
                "bad space id!"
        };

        for (String invalidId : invalidIds) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/shop/1");
            request.addHeader(RequestIdFilter.REQUEST_ID_HEADER, invalidId);
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicReference<String> mdcInsideChain = new AtomicReference<>();

            requestIdFilter.doFilter(request, response,
                    (req, res) -> mdcInsideChain.set(MDC.get(RequestIdFilter.REQUEST_ID_HEADER)));

            // 2. 验证已降级为全新的 32 位无横杠 UUID 且请求结束后已清空
            String actual = response.getHeader(RequestIdFilter.REQUEST_ID_HEADER);
            assertNotNull(actual);
            assertNotEquals(invalidId, actual);
            assertEquals(32, actual.length());
            assertEquals(actual, mdcInsideChain.get());
            assertNull(MDC.get(RequestIdFilter.REQUEST_ID_HEADER));
        }
    }

    /**
     * 构建挂载了 {@link ContextTaskDecorator} 的单核心线程执行器，便于稳定复现线程复用。
     *
     * @return 已初始化的 {@link ThreadPoolTaskExecutor}
     */
    private ThreadPoolTaskExecutor buildSingleThreadExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("trace-test-");
        executor.setTaskDecorator(new ContextTaskDecorator());
        executor.initialize();
        return executor;
    }

    /**
     * 构造测试用 {@link UserDTO}。
     *
     * @param id       用户 ID
     * @param nickName 用户昵称
     * @return 用户对象
     */
    private UserDTO createUser(Long id, String nickName) {
        UserDTO user = new UserDTO();
        user.setId(id);
        user.setNickName(nickName);
        user.setIcon("/imgs/default.png");
        return user;
    }
}
