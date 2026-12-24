package com.campusleave.auth;

import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.common.Result;
import com.campusleave.security.CurrentUser;
import com.campusleave.security.LoginAttemptService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final LoginAttemptService loginAttempts;

    /**
     * 登录（账号密码）。
     *
     * <p>加了同源失败限流（10 次 / 5 分钟 → 40105），挡脚本撞库。
     * 只把「凭据错误」计入失败 —— 参数格式错（40001）不该累加，
     * 否则前端表单抖动几次就把老师锁在门外。
     *
     * <p>学生端 UI 已改为微信登录，这条通道保留给：教师/管理员、管理员重置密码后的应急，
     * 以及 66 项接口探针（它们全靠这里拿学生 token）。
     */
    @PostMapping("/login")
    public Result<Map<String, Object>> login(@Valid @RequestBody LoginRequest req, HttpServletRequest http) {
        String ip = clientIp(http);
        loginAttempts.check(ip);
        try {
            Map<String, Object> data = authService.login(req);
            loginAttempts.success(ip);
            return Result.ok(data);
        } catch (BizException e) {
            if (e.getErrorCode() == ErrorCode.BAD_CREDENTIALS) {
                loginAttempts.fail(ip);
            }
            throw e;
        }
    }

    /**
     * 微信登录（03_API §3.4）。
     *
     * <p>入参只有 code（前端 wx.login 的临时凭证）——传 openid 一律忽略，服务端只认
     * code2session 的返回值。出参两种正常状态：
     * <ul>
     *   <li>{@code state=BOUND}：token + user，直接进首页</li>
     *   <li>{@code state=UNBOUND}：bindTicket，进入绑定表单</li>
     * </ul>
     */
    @PostMapping("/wx-login")
    public Result<Map<String, Object>> wxLogin(@RequestBody WxLoginRequest req) {
        return Result.ok(authService.wxLogin(req.getCode(), req.getMockKey()));
    }

    /** 首次绑定学号（03_API §3.5）：票据 + 学号 + 密码 → 建绑定并下发 token */
    @PostMapping("/wx-bind")
    public Result<Map<String, Object>> wxBind(@RequestBody WxBindRequest req) {
        return Result.ok(authService.wxBind(req));
    }

    /** 主动解绑微信（03_API §3.6）：需登录态 + 再输一次密码 */
    @PostMapping("/wx-unbind")
    public Result<Void> wxUnbind(@RequestBody WxUnbindPayload req) {
        authService.wxUnbind(CurrentUser.require(), req.getPassword());
        return Result.ok();
    }

    /** 换微信申诉（03_API §3.7）：登录页提交，学号密码只验身份，不签发令牌 */
    @PostMapping("/wx-appeal")
    public Result<Void> wxAppeal(@RequestBody WxAppealRequest req) {
        authService.submitWxAppeal(req);
        return Result.ok();
    }

    @GetMapping("/me")
    public Result<Map<String, Object>> me() {
        return Result.ok(authService.me(CurrentUser.require()));
    }

    @PostMapping("/logout")
    public Result<Void> logout() {
        // 有登录态就升级令牌版本，让旧 token 立即作废（V1.7）；没带/带坏 token 也返回成功，
        // 客户端本来就会清本地 token —— 退出接口不该因"已经失效了"而报错。
        try {
            authService.logout(CurrentUser.requireUserId());
        } catch (BizException ignored) {
            // 未登录：无须处理
        }
        return Result.ok();
    }

    /** 修改自己的密码（03 §3.3） */
    @PutMapping("/password")
    public Result<Void> changePassword(@Valid @RequestBody ChangePasswordRequest req) {
        authService.changePassword(CurrentUser.require(), req.getOldPassword(), req.getNewPassword());
        return Result.ok();
    }

    /**
     * 是否信任反代写入的 X-Forwarded-For（默认 false）。
     *
     * <p>直连部署时客户端可以自己带任意 XFF 头，信任它等于让每次登录都换一个"新 IP"，
     * 10 次/5 分钟的失败限流形同虚设。只有确实部署在 Nginx 等可信反代后面才开启
     * （campus-leave.security.trust-proxy=true），且反代要覆盖而不是追加该头。
     */
    @org.springframework.beans.factory.annotation.Value("${campus-leave.security.trust-proxy:false}")
    private boolean trustProxy;

    /** 取真实客户端 IP：直连用 remoteAddr；仅信任反代时才取 X-Forwarded-For 首段 */
    private String clientIp(HttpServletRequest req) {
        if (trustProxy) {
            String xff = req.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int i = xff.indexOf(',');
                return (i > 0 ? xff.substring(0, i) : xff).trim();
            }
        }
        return req.getRemoteAddr();
    }
}
