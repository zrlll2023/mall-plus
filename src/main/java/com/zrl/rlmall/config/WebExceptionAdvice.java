package com.zrl.rlmall.config;

import com.zrl.rlmall.dto.Result;
import com.zrl.rlmall.exception.BizException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

/**
 * 全局异常拦截器：按异常类型分级记录日志，并统一返回 Result 结构。
 */
@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

    /**
     * 处理可预期的业务异常：记录 warn 级别日志并透传业务提示。
     *
     * @param e 业务异常
     * @return 统一失败响应
     */
    @ExceptionHandler(BizException.class)
    public Result handleBizException(BizException e) {
        log.warn("业务异常 [code={}]: {}", e.getCode(), e.getMessage());
        return Result.fail(e.getMessage());
    }

    /**
     * 处理 @RequestBody 配合 @Valid 触发的参数校验异常。
     *
     * @param e 方法参数校验异常
     * @return 拼接字段校验消息后的失败响应
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result handleMethodArgumentNotValidException(MethodArgumentNotValidException e) {
        // 1. 聚合所有字段校验失败文案
        String msg = e.getBindingResult().getAllErrors().stream()
                .map(ObjectError::getDefaultMessage)
                .collect(Collectors.joining("；"));
        // 2. 记录 warn 日志并返回前端可读提示
        log.warn("参数校验异常: {}", msg);
        return Result.fail(msg);
    }

    /**
     * 处理 @RequestParam / @PathVariable 配合 @Validated 触发的约束校验异常。
     *
     * @param e 约束校验异常
     * @return 去重拼接约束提示后的失败响应
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result handleConstraintViolationException(ConstraintViolationException e) {
        // 1. 提取并去重约束校验失败提示
        String msg = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .distinct()
                .collect(Collectors.joining("；"));
        // 2. 记录 warn 日志并返回前端可读提示
        log.warn("约束校验异常: {}", msg);
        return Result.fail(msg);
    }

    /**
     * 处理表单/Query 对象参数绑定与校验异常（非 @RequestBody 场景）。
     *
     * @param e 参数绑定异常
     * @return 拼接绑定校验提示后的失败响应
     */
    @ExceptionHandler(BindException.class)
    public Result handleBindException(BindException e) {
        // 1. 聚合字段绑定或校验错误消息
        String msg = e.getBindingResult().getAllErrors().stream()
                .map(ObjectError::getDefaultMessage)
                .collect(Collectors.joining("；"));
        // 2. 记录 warn 日志并返回前端可读提示
        log.warn("参数绑定异常: {}", msg);
        return Result.fail(msg);
    }

    /**
     * 处理缺失必填 @RequestParam 参数异常。
     *
     * @param e 缺少请求参数异常
     * @return 提示缺失参数名的失败响应
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result handleMissingServletRequestParameterException(MissingServletRequestParameterException e) {
        String msg = "缺少请求参数: " + e.getParameterName();
        log.warn("{}", msg);
        return Result.fail(msg);
    }

    /**
     * 处理 @RequestParam / @PathVariable 参数类型不匹配异常（如数字字段传入字母）。
     *
     * @param e 参数类型不匹配异常
     * @return 提示格式错误参数名的失败响应
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result handleMethodArgumentTypeMismatchException(MethodArgumentTypeMismatchException e) {
        String msg = "参数格式错误: " + e.getName();
        log.warn("{} (传入值={})", msg, e.getValue());
        return Result.fail(msg);
    }

    /**
     * 处理请求体缺失或 JSON 解析失败异常（避免暴露 Jackson 内部类与字段细节）。
     *
     * @param e HTTP 消息不可读异常
     * @return 统一请求体格式错误响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result handleHttpMessageNotReadableException(HttpMessageNotReadableException e) {
        log.warn("请求体解析失败: {}", e.getMessage());
        return Result.fail("请求体格式错误");
    }

    /**
     * 兜底处理未预期的系统异常：记录完整错误栈，避免向前端泄露内部 SQL 或堆栈细节。
     *
     * @param e 未知系统异常
     * @return 统一兜底失败响应
     */
    @ExceptionHandler(Exception.class)
    public Result handleException(Exception e) {
        log.error("系统异常", e);
        return Result.fail("服务器异常");
    }
}
