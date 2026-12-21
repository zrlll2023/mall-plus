package com.zrl.rlmall.exception;

import lombok.Getter;

/**
 * 业务异常基类，用于区分可预期的业务校验失败与系统未知故障。
 */
@Getter
public class BizException extends RuntimeException {

    private final int code;

    /**
     * 构造默认错误码（500）的业务异常。
     *
     * @param message 面向调用方的业务错误提示
     */
    public BizException(String message) {
        super(message);
        this.code = 500;
    }

    /**
     * 构造默认错误码（500）且保留原始异常栈的业务异常。
     *
     * @param message 面向调用方的业务错误提示
     * @param cause   原始异常原因
     */
    public BizException(String message, Throwable cause) {
        super(message, cause);
        this.code = 500;
    }

    /**
     * 构造指定错误码的业务异常。
     *
     * @param code    业务错误码
     * @param message 面向调用方的业务错误提示
     */
    public BizException(int code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * 构造指定错误码且保留原始异常栈的业务异常。
     *
     * @param code    业务错误码
     * @param message 面向调用方的业务错误提示
     * @param cause   原始异常原因
     */
    public BizException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
