package com.campusleave.auth;

import lombok.Data;

/**
 * 解绑申诉请求（03_API §3.7）。
 *
 * <p>场景：学生换了微信号，新微信 wx-login 得到 UNBOUND，但学号已经绑在旧微信上，
 * 直接绑定会被 40907 拦住。此时在登录页提交申诉，管理员审核通过后由后台改绑。
 *
 * <p>为什么申诉也要学号+密码：服务端必须确认"发起申诉的人知道这个学号的密码"，
 * 否则任何拿到学号的人都能把别人的微信挤掉。密码只用于校验，**不签发任何令牌**。
 */
@Data
public class WxAppealRequest {
    private String bindTicket;   // 新微信的绑定票据（证明"我是这个微信"）
    private String studentNo;
    private String password;
    private String reason;       // 给学生和审核人看的说明，可空
}
