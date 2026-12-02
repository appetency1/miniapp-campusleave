package com.campusleave.auth;

import lombok.Data;

/**
 * 首次绑定请求（03_API §3.5）。
 *
 * <p>{@code bindTicket} 必须原样回传 wx-login 发的票据 —— 它承载"这个请求来自哪个微信"，
 * 不能用前端自己填的 openid 代替。
 *
 * <p>绑定成功后票据即作废（一次性）；
 * 学号密码错误不烧票据，允许在同一张票据上重试（5 分钟内、受失败次数限流）。
 */
@Data
public class WxBindRequest {
    private String bindTicket;
    private String studentNo;
    private String password;
}
