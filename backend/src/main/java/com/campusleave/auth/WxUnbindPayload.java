package com.campusleave.auth;

import lombok.Data;

/**
 * 主动解绑请求（03_API §3.6）。
 *
 * <p>只允许"当前登录的学生本人"解绑自己的微信。必须再输一次密码：
 * 只凭 token 就能解绑的话，token 泄露（截图、抓包、共用电脑）等于微信被陌生人踢下线。
 */
@Data
public class WxUnbindPayload {
    private String password;
}
