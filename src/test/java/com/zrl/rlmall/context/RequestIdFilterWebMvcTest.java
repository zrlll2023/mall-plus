package com.zrl.rlmall.context;

import com.zrl.rlmall.config.MvcConfig;
import com.zrl.rlmall.config.RequestIdFilter;
import com.zrl.rlmall.controller.UserLoginController;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.service.UserInfoService;
import com.zrl.rlmall.service.UserService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Spring Web MVC 容器级集成测试。
 * <p>
 * 真实启动 Spring MVC 容器并挂载 {@link RequestIdFilter} 与 {@link MvcConfig}（含双拦截器），
 * 在无需本地 Redis / MySQL 的情况下验证完整 HTTP 过滤链、拦截优先级与响应头回写行为。
 */
@WebMvcTest(controllers = UserLoginController.class)
@ContextConfiguration(classes = RequestIdFilterWebMvcTest.TestWebConfig.class)
class RequestIdFilterWebMvcTest {

    /**
     * 独立 Web 测试配置，隔离主启动类的 {@code @MapperScan}，仅装配本测试所需的控制器、过滤器与拦截器。
     */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    @Import({UserLoginController.class, RequestIdFilter.class, MvcConfig.class})
    static class TestWebConfig {
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private StringRedisTemplate stringRedisTemplate;

    @MockitoBean
    private UserService userService;

    @MockitoBean
    private UserInfoService userInfoService;

    /**
     * 验证白名单接口（/user/code）在不携带 requestId 时自动生成 32 位 UUID 并回写响应头。
     */
    @Test
    @DisplayName("Web容器链路：白名单接口无 requestId 时自动生成 32 位 UUID 并回写响应头")
    void shouldAutoGenerateRequestIdOnWhitelistedEndpoint() throws Exception {
        when(userService.sendCode(eq("13800138000"), any())).thenReturn(Result.ok());

        mockMvc.perform(post("/user/code").param("phone", "13800138000"))
                .andExpect(status().isOk())
                .andExpect(header().string(RequestIdFilter.REQUEST_ID_HEADER, matchesPattern("^[a-f0-9]{32}$")))
                .andExpect(jsonPath("$.success").value(true));
    }

    /**
     * 验证携带合法自定义 requestId 时，Spring 容器内过滤器原样透传并回写响应头。
     */
    @Test
    @DisplayName("Web容器链路：携带合法 requestId 时原样透传回写")
    void shouldPropagateValidRequestIdInWebContainer() throws Exception {
        when(userService.sendCode(eq("13800138000"), any())).thenReturn(Result.ok());

        mockMvc.perform(post("/user/code")
                        .param("phone", "13800138000")
                        .header(RequestIdFilter.REQUEST_ID_HEADER, "web-trace-20261221"))
                .andExpect(status().isOk())
                .andExpect(header().string(RequestIdFilter.REQUEST_ID_HEADER, "web-trace-20261221"));
    }

    /**
     * 验证携带非法 requestId 时，Spring 容器内过滤器自动降级生成合法 32 位 UUID。
     */
    @Test
    @DisplayName("Web容器链路：携带非法 requestId 时降级生成新 UUID")
    void shouldFallbackWhenRequestIdIsInvalidInWebContainer() throws Exception {
        when(userService.sendCode(eq("13800138000"), any())).thenReturn(Result.ok());

        MvcResult result = mockMvc.perform(post("/user/code")
                        .param("phone", "13800138000")
                        .header(RequestIdFilter.REQUEST_ID_HEADER, "bad space!"))
                .andExpect(status().isOk())
                .andReturn();

        String returned = result.getResponse().getHeader(RequestIdFilter.REQUEST_ID_HEADER);
        assertNotNull(returned);
        assertNotEquals("bad space!", returned);
        assertEquals(32, returned.length());
    }

    /**
     * 验证未登录访问受保护接口（/user/me）时，LoginInterceptor 返回 401，
     * 且因 RequestIdFilter 优先级更高，响应头依然携带 requestId。
     */
    @Test
    @DisplayName("Web容器链路：未登录被 401 拦截时响应头仍带 requestId（验证最高优先级）")
    void shouldAttachRequestIdEvenWhenBlockedByLoginInterceptor() throws Exception {
        mockMvc.perform(get("/user/me")
                        .header(RequestIdFilter.REQUEST_ID_HEADER, "auth-block-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(RequestIdFilter.REQUEST_ID_HEADER, "auth-block-401"));
    }
}
