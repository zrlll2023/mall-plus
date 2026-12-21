package com.zrl.rlmall.base;

import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zrl.rlmall.config.JsonConfig;
import com.zrl.rlmall.config.MybatisConfig;
import com.zrl.rlmall.config.WebExceptionAdvice;
import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.exception.BadRequestException;
import com.zrl.rlmall.exception.BizException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 02 阶段基础工程改造单元测试（不依赖外部 MySQL / Redis）。
 */
class BaseEngineeringTest {

    /**
     * 构建应用了 JsonConfig 定制器的 ObjectMapper。
     */
    private ObjectMapper buildConfiguredObjectMapper() {
        Jackson2ObjectMapperBuilder builder = new Jackson2ObjectMapperBuilder();
        new JsonConfig().jackson2ObjectMapperBuilderCustomizer().customize(builder);
        return builder.build();
    }

    @Test
    @DisplayName("JsonConfig：Long 和 BigInteger 序列化为字符串，LocalDateTime 统一 GMT+8 格式")
    void jsonConfigShouldSerializeLongAsStringAndFormatLocalDateTime() throws Exception {
        ObjectMapper objectMapper = buildConfiguredObjectMapper();
        assertEquals(TimeZone.getTimeZone("GMT+8"), objectMapper.getSerializationConfig().getTimeZone());

        OrderSnapshot snapshot = new OrderSnapshot();
        snapshot.orderId = 1876543210987654321L;
        snapshot.bigNo = new BigInteger("123456789012345678901234567890");
        snapshot.createTime = LocalDateTime.of(2026, 12, 21, 21, 30, 45);

        String json = objectMapper.writeValueAsString(snapshot);
        assertTrue(json.contains("\"orderId\":\"1876543210987654321\""), "Long 应被引号包裹为字符串: " + json);
        assertTrue(json.contains("\"bigNo\":\"123456789012345678901234567890\""), "BigInteger 应被引号包裹为字符串: " + json);
        assertTrue(json.contains("\"createTime\":\"2026-12-21 21:30:45\""), "LocalDateTime 格式不符: " + json);

        OrderSnapshot restored = objectMapper.readValue(json, OrderSnapshot.class);
        assertEquals(snapshot.orderId, restored.orderId);
        assertEquals(snapshot.bigNo, restored.bigNo);
        assertEquals(snapshot.createTime, restored.createTime);
    }

    @Test
    @DisplayName("WebExceptionAdvice：分级拦截 BizException、BadRequestException、校验异常与未知异常")
    void webExceptionAdviceShouldHandleExceptionsByCategory() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TestAdviceController())
                .setControllerAdvice(new WebExceptionAdvice())
                .build();

        // 1. BizException 返回精准业务错误提示
        mockMvc.perform(get("/test/biz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value("库存不足"));

        // 2. BadRequestException 返回 400 语义错误码及精准提示
        BadRequestException badRequestException = new BadRequestException("券ID不能为空");
        assertEquals(400, badRequestException.getCode());
        mockMvc.perform(get("/test/bad-request"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value("券ID不能为空"));

        // 3. @Valid @RequestBody 参数校验异常拼接字段提示
        mockMvc.perform(post("/test/valid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value(org.hamcrest.Matchers.containsString("名称不能为空")))
                .andExpect(jsonPath("$.errorMsg").value(org.hamcrest.Matchers.containsString("金额不能为空")));

        // 4. 未知系统异常统一兜底返回 "服务器异常"，不泄露内部信息
        mockMvc.perform(get("/test/system"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value("服务器异常"));
    }

    @Test
    @DisplayName("WebExceptionAdvice：拦截缺少参数、类型不匹配、参数绑定与非法 JSON 请求体异常")
    void webExceptionAdviceShouldHandleMvcRequestParsingExceptions() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TestAdviceController())
                .setControllerAdvice(new WebExceptionAdvice())
                .build();

        // 1. MissingServletRequestParameterException：缺少必填参数 typeId
        mockMvc.perform(get("/test/param"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value("缺少请求参数: typeId"));

        // 2. MethodArgumentTypeMismatchException：数字参数传入非数字字符
        mockMvc.perform(get("/test/param").param("typeId", "abc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value("参数格式错误: typeId"));

        // 3. BindException：表单/Query 对象绑定校验失败
        mockMvc.perform(get("/test/bind"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value(org.hamcrest.Matchers.containsString("名称不能为空")))
                .andExpect(jsonPath("$.errorMsg").value(org.hamcrest.Matchers.containsString("金额不能为空")));

        // 4. HttpMessageNotReadableException：非法 JSON 请求体
        mockMvc.perform(post("/test/valid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":\"not-a-number\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorMsg").value("请求体格式错误"));
    }

    @Test
    @DisplayName("WebExceptionAdvice：ConstraintViolationException 正确去重并拼接提示")
    void webExceptionAdviceShouldHandleConstraintViolationException() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        SamplePayload payload = new SamplePayload();
        Set<ConstraintViolation<SamplePayload>> violations = validator.validate(payload);

        Result result = new WebExceptionAdvice()
                .handleConstraintViolationException(new ConstraintViolationException(violations));

        assertFalse(result.getSuccess());
        assertNotNull(result.getErrorMsg());
        assertTrue(result.getErrorMsg().contains("名称不能为空"));
        assertTrue(result.getErrorMsg().contains("金额不能为空"));
    }

    @Test
    @DisplayName("MybatisConfig：PaginationInnerInterceptor 单页上限配置为 200")
    void mybatisConfigShouldCapPaginationMaxLimitAt200() {
        MybatisPlusInterceptor interceptor = new MybatisConfig().mybatisPlusInterceptor();
        PaginationInnerInterceptor pagination = interceptor.getInterceptors().stream()
                .filter(PaginationInnerInterceptor.class::isInstance)
                .map(PaginationInnerInterceptor.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("未注册 PaginationInnerInterceptor"));

        assertEquals(200L, pagination.getMaxLimit());
    }

    static class OrderSnapshot {
        public Long orderId;
        public BigInteger bigNo;
        public LocalDateTime createTime;
    }

    static class SamplePayload {
        @NotBlank(message = "名称不能为空")
        public String name;
        @NotNull(message = "金额不能为空")
        public Integer amount;
    }

    @RestController
    @RequestMapping("/test")
    static class TestAdviceController {

        @GetMapping("/biz")
        public Result bizError() {
            throw new BizException("库存不足");
        }

        @GetMapping("/bad-request")
        public Result badRequest() {
            throw new BadRequestException("券ID不能为空");
        }

        @PostMapping("/valid")
        public Result validBody(@Valid @RequestBody SamplePayload payload) {
            return Result.ok(payload);
        }

        @GetMapping("/param")
        public Result requiredParam(@RequestParam("typeId") Long typeId) {
            return Result.ok(typeId);
        }

        @GetMapping("/bind")
        public Result bindQuery(@Valid SamplePayload payload) {
            return Result.ok(payload);
        }

        @GetMapping("/system")
        public Result systemError() {
            throw new RuntimeException("SQL syntax error near secret_table");
        }
    }
}
