package com.campusleave.common;

import lombok.Getter;
import org.springframework.http.HttpStatus;

/**
 * 业务错误码。code 与 HTTP 状态码同时使用。
 *
 * <p>微信登录相关的码**刻意避开 401 段**（用 409 冲突而不是 401 未授权）：
 * 小程序端 {@code utils/request.js} 对 HTTP 401 一律「清登录态 + 跳登录页」，
 * 而绑定页本身就在登录页上——若绑错密码返回 401，用户填了半天的表单会被整页刷掉。
 * 409 只是「当前状态不允许」，前端可以把 message 原样显示在表单下方。
 */
@Getter
public enum ErrorCode {

    SUCCESS(0, HttpStatus.OK, "成功"),

    BAD_PARAM(40001, HttpStatus.BAD_REQUEST, "参数缺失或格式错误"),
    TIME_INVALID(40002, HttpStatus.BAD_REQUEST, "时间格式错误或结束时间不晚于开始时间"),

    UNAUTHORIZED(40101, HttpStatus.UNAUTHORIZED, "未登录或 token 无效"),
    TOKEN_EXPIRED(40102, HttpStatus.UNAUTHORIZED, "token 已过期"),
    ACCOUNT_DISABLED(40103, HttpStatus.UNAUTHORIZED, "账号已禁用"),
    BAD_CREDENTIALS(40104, HttpStatus.UNAUTHORIZED, "用户名或密码错误"),
    TOO_MANY_LOGIN_ATTEMPTS(40105, HttpStatus.TOO_MANY_REQUESTS, "登录失败次数过多，请 5 分钟后再试"),

    FORBIDDEN(40301, HttpStatus.FORBIDDEN, "越权访问"),

    NOT_FOUND(40401, HttpStatus.NOT_FOUND, "资源不存在"),

    STATUS_CONFLICT(40901, HttpStatus.CONFLICT, "状态冲突，请刷新后重试"),
    EXTENSION_EXISTS(40902, HttpStatus.CONFLICT, "已存在待审批续假"),
    TIME_OVERLAP(40903, HttpStatus.CONFLICT, "时间与已有有效申请重叠"),
    DUPLICATE_SUBMIT(40904, HttpStatus.CONFLICT, "重复提交"),
    /** 绑定票据过期/被用过/被篡改：让学生回登录页重新点一次微信登录 */
    WX_TICKET_INVALID(40905, HttpStatus.CONFLICT, "绑定凭证已失效，请重新进入小程序"),
    /** 同一个微信想绑第二个学号 */
    WX_ALREADY_BOUND(40906, HttpStatus.CONFLICT, "当前微信已绑定其他账号"),
    /** 同一个学号已经被别的微信绑走（换微信场景 → 走申诉） */
    WX_STUDENT_BOUND(40907, HttpStatus.CONFLICT, "该学号已绑定其他微信，请提交解绑申诉"),
    /** 同一学号同时只能有一条待审申诉（数据库 pending_user_id 唯一索引兜底） */
    WX_APPEAL_DUPLICATE(40908, HttpStatus.CONFLICT, "该学号已有待审核的解绑申诉，请等待处理"),

    ACTION_NOT_ALLOWED(42201, HttpStatus.UNPROCESSABLE_ENTITY, "当前状态不允许该操作"),
    LOCATION_OUT_OF_RANGE(42202, HttpStatus.UNPROCESSABLE_ENTITY, "定位距离超出允许范围"),
    CHECKIN_NOT_PROCESSABLE(42203, HttpStatus.UNPROCESSABLE_ENTITY, "核验记录不可处理"),
    NO_COUNSELOR(42204, HttpStatus.UNPROCESSABLE_ENTITY, "班级未配置辅导员"),

    /** 微信接口报错（code 无效/已被使用/系统繁忙） */
    WX_API_FAILED(50201, HttpStatus.BAD_GATEWAY, "微信服务暂时不可用，请稍后重试"),
    /** 服务端没配 WECHAT_APPID / WECHAT_SECRET */
    WX_NOT_CONFIGURED(50301, HttpStatus.SERVICE_UNAVAILABLE, "微信登录未配置，请联系管理员"),

    INTERNAL_ERROR(50000, HttpStatus.INTERNAL_SERVER_ERROR, "服务器内部错误");

    private final int code;
    private final HttpStatus httpStatus;
    private final String defaultMessage;

    ErrorCode(int code, HttpStatus httpStatus, String defaultMessage) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }
}
