package com.zrl.rlmall.config;

import cn.hutool.core.lang.UUID;
import cn.hutool.core.util.StrUtil;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * 全链路请求追踪过滤器。
 * <p>
 * 以最高优先级拦截每次 HTTP 请求：从请求头读取并校验 {@code requestId}（缺失或非法时自动生成），
 * 写入 SLF4J {@link MDC} 并回写到响应头，请求结束时统一清理 {@link MDC}，
 * 防止 Servlet 容器线程复用造成日志上下文污染。
 * 继承 {@link OncePerRequestFilter} 确保同一请求内部转发或错误转发（如 {@code /error}）时只执行一次。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdFilter extends OncePerRequestFilter {

    /**
     * 请求头、响应头与 MDC 中统一使用的链路追踪键名。
     */
    public static final String REQUEST_ID_HEADER = "requestId";

    /**
     * 合法 requestId 格式：1~64 位字母、数字、连字符或下划线，防止日志注入（Log Injection）与超长头污染。
     */
    private static final Pattern VALID_REQUEST_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,64}$");

    /**
     * 为单次 HTTP 请求注入链路追踪 ID，并在请求处理完成后清理 MDC。
     *
     * @param request     当前 HTTP 请求对象
     * @param response    当前 HTTP 响应对象
     * @param filterChain 过滤器链
     * @throws ServletException Servlet 处理异常
     * @throws IOException      IO 异常
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        // 1. 优先沿用上游传入的合法 requestId；缺失、空白或格式非法时降级生成 32 位无横杠 UUID
        String requestId = resolveRequestId(request.getHeader(REQUEST_ID_HEADER));

        // 2. 写入当前线程 MDC 并同步回写响应头，便于前端与日志双向排查
        MDC.put(REQUEST_ID_HEADER, requestId);
        response.setHeader(REQUEST_ID_HEADER, requestId);

        // 3. 放行后续过滤器与业务处理，无论成功或异常均在 finally 清空 MDC
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.clear();
        }
    }

    /**
     * 解析并校验外部传入的 {@code requestId}。
     *
     * @param headerValue 请求头中的原始 {@code requestId} 值
     * @return 校验通过的原值，或新生成的 32 位无横杠 UUID
     */
    private String resolveRequestId(String headerValue) {
        if (StrUtil.isBlank(headerValue)) {
            return UUID.randomUUID().toString(true);
        }
        String trimmed = headerValue.trim();
        if (!VALID_REQUEST_ID_PATTERN.matcher(trimmed).matches()) {
            return UUID.randomUUID().toString(true);
        }
        return trimmed;
    }
}
