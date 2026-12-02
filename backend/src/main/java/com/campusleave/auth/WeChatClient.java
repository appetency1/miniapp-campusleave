package com.campusleave.auth;

import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;

/**
 * 微信小程序服务端接口封装（只做一件事：code → openid）。
 *
 * <p><b>为什么必须服务端调用</b>：appSecret 只能存在服务端，前端拿不到；
 * 且前端传来的 openid 一律不可信（可伪造），只有微信官方接口返回的才算数。
 *
 * <p>接口：{@code GET https://api.weixin.qq.com/sns/jscode2session}
 * <ul>
 *   <li>入参 appid / secret / js_code（前端 wx.login 拿到的临时凭证）/ grant_type=authorization_code</li>
 *   <li>出参 openid / session_key / unionid，失败时 errcode + errmsg</li>
 * </ul>
 * 官方文档：小程序开发文档「服务端能力 → 登录凭证校验（auth.code2Session）」，
 * 以微信官方最新文档为准。
 *
 * <p><b>为什么用 JDK 自带 HttpClient</b>：项目不引 HTTP 客户端依赖（现有 DSH/前端都零依赖），
 * java.net.http 是 JDK 17 内置的，功能足够且不会多打包一个库。
 *
 * <p><b>session_key 不落地</b>：本项目不解析加密数据（不取手机号、不取用户信息），
 * session_key 只在下发瞬间存在内存里，不写库、不返回前端，避免多一个泄露面。
 *
 * <p><b>开发态 mock</b>：{@code campus-leave.wechat.mock-openid} 非空时跳过真实调用，
 * 用固定 openid 模拟一个微信身份（详见 {@link #code2Session}）。该开关**只允许出现在
 * application-dev.yml**，检测到 prod profile 时启动直接失败。
 */
@Slf4j
@Component
public class WeChatClient {

    private static final String CODE2SESSION = "https://api.weixin.qq.com/sns/jscode2session";

    private final String appId;
    private final String secret;
    /** 开发态 mock 开关；为空表示走真实接口 */
    private final String mockOpenid;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 连接 3s / 请求 5s：微信接口正常在 100ms 级，超时说明网络有问题，不能让用户干等 */
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public WeChatClient(@Value("${campus-leave.wechat.appid:}") String appId,
                        @Value("${campus-leave.wechat.secret:}") String secret,
                        @Value("${campus-leave.wechat.mock-openid:}") String mockOpenid,
                        Environment env) {
        this.appId = appId == null ? "" : appId.trim();
        this.secret = secret == null ? "" : secret.trim();
        this.mockOpenid = mockOpenid == null ? "" : mockOpenid.trim();

        // 防线：mock 绝不能跟着打包上线。宁可启动失败，也不要线上出现"谁都能登录"。
        if (!this.mockOpenid.isEmpty()
                && Arrays.asList(env.getActiveProfiles()).contains("prod")) {
            throw new IllegalStateException(
                    "检测到 prod profile 但 campus-leave.wechat.mock-openid 非空："
                            + "mock 微信登录会导致任何人可登录，生产环境必须清空该项");
        }
        if (!this.mockOpenid.isEmpty()) {
            log.warn("微信登录处于 MOCK 模式（openid 固定为 {}{}），仅限本地开发与探针使用",
                    this.mockOpenid, mockOpenidKeySuffixHint());
        }
    }

    private String mockOpenidKeySuffixHint() {
        return ":<mockKey>";
    }

    /** mock 模式是否启用（供前端决定是否显示"开发调试登录"入口） */
    public boolean isMockEnabled() {
        return !this.mockOpenid.isEmpty();
    }

    /**
     * 用 wx.login 的临时凭证换 openid。
     *
     * @param code    前端 wx.login 返回的 code（5 分钟有效、只能用一次）
     * @param mockKey 仅 mock 模式使用：同一个 mockKey 视为同一个微信。为空时用 default
     * @return 微信身份（openid 必有不空，unionid 可能为空）
     */
    public WxSession code2Session(String code, String mockKey) {
        if (!mockOpenid.isEmpty()) {
            String key = (mockKey == null || mockKey.isBlank()) ? "default" : mockKey.trim();
            return new WxSession(mockOpenid + ":" + key, null);
        }

        if (appId.isEmpty() || secret.isEmpty()) {
            // 配置缺失属于部署问题，不该报"用户名密码错"
            throw new BizException(ErrorCode.WX_NOT_CONFIGURED);
        }
        if (code == null || code.isBlank()) {
            throw new BizException(ErrorCode.BAD_PARAM, "缺少微信登录凭证 code");
        }

        String url = CODE2SESSION
                + "?appid=" + enc(appId)
                + "&secret=" + enc(secret)
                + "&js_code=" + enc(code)
                + "&grant_type=authorization_code";

        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();

        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode node = objectMapper.readTree(res.body());

            int errcode = node.path("errcode").asInt(0);
            if (errcode != 0) {
                // 常见：40029 code 无效、40163 code 已被使用、45011 频率限制、-1 系统繁忙
                log.warn("code2Session 失败 errcode={} errmsg={}", errcode, node.path("errmsg").asText());
                throw new BizException(ErrorCode.WX_API_FAILED,
                        "微信登录失败（" + errcode + "），请退出小程序后重试");
            }
            String openid = node.path("openid").asText("");
            if (openid.isEmpty()) {
                throw new BizException(ErrorCode.WX_API_FAILED, "微信未返回 openid");
            }
            String unionid = node.path("unionid").asText("");
            return new WxSession(openid, unionid.isEmpty() ? null : unionid);
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.warn("code2Session 调用异常: {}", e.toString());
            throw new BizException(ErrorCode.WX_API_FAILED, "微信服务暂时不可用，请稍后重试");
        }
    }

    private static String enc(String v) {
        return URLEncoder.encode(v, StandardCharsets.UTF_8);
    }

    /**
     * 微信身份。
     *
     * @param openid  同一小程序内唯一
     * @param unionid 同主体多应用时才有，可能为 null（本项目只存不用）
     */
    public record WxSession(String openid, String unionid) {
    }
}
