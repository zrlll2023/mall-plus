package com.zrl.rlmall.exception;

/**
 * 请求参数或业务前置条件不合法异常，默认业务错误码为 400。
 */
public class BadRequestException extends BizException {

    private static final int DEFAULT_CODE = 400;

    /**
     * 构造默认错误码（400）的请求异常。
     *
     * @param message 面向调用方的参数或请求错误提示
     */
    public BadRequestException(String message) {
        super(DEFAULT_CODE, message);
    }

    /**
     * 构造指定错误码的请求异常。
     *
     * @param code    业务错误码
     * @param message 面向调用方的参数或请求错误提示
     */
    public BadRequestException(int code, String message) {
        super(code, message);
    }

    /**
     * 构造指定错误码且保留原始异常栈的请求异常。
     *
     * @param code    业务错误码
     * @param message 面向调用方的参数或请求错误提示
     * @param cause   原始异常原因
     */
    public BadRequestException(int code, String message, Throwable cause) {
        super(code, message, cause);
    }
}
