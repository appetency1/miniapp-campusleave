package com.campusleave.auth;

import lombok.Data;

/**
 * 微信登录请求（03_API §3.4）。
 *
 * <p>{@code code} 是 {@code wx.login()} 返回的临时凭证（5 分钟有效、只能用一次）。
 * <b>前端绝不能传 openid</b> —— openid 只能由服务端拿 code 去微信换。
 *
 * <p>{@code mockKey} 只在开发态（配置了 mock-openid）生效：同一个 mockKey 视为同一个微信，
 * 用来在本地/探针里模拟"多个不同微信"。生产环境该字段被忽略。
 */
@Data
public class WxLoginRequest {
    private String code;
    private String mockKey;
}
