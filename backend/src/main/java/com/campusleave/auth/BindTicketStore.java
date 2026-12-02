package com.campusleave.auth;

import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.security.JwtUtil;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 绑定票据登记处（保证「一次性」）。
 *
 * <p><b>为什么要单独记一笔</b>：JWT 是无状态的，签名对就能反复用。
 * 需求要求「绑定票据 5 分钟、一次性使用」，纯 JWT 做不到"用掉即失效"，
 * 因此在服务端留一份 jti 白名单：签发时登记，绑定成功时 {@code remove} 掉。
 * {@code ConcurrentHashMap.remove} 的返回值天然保证并发下只有一个人能取到票据，
 * 第二个人（或同一个人重放）拿到 null → 40905。
 *
 * <p><b>为什么放内存不落库</b>：单机部署，票据生命周期只有 5 分钟，
 * 重启丢失的后果仅是「学生再点一次微信登录」，代价远小于多一张表 + 定时清理任务。
 * 与 {@link com.campusleave.security.LoginAttemptService} 同一取舍。
 *
 * <p>清理策略：惰性清理 —— 每次签发/消费时顺手扫一遍过期项，不起定时器。
 */
@Component
public class BindTicketStore {

    private static final Duration TTL = Duration.ofSeconds(JwtUtil.BIND_TICKET_TTL_SECONDS);

    /** jti → 签发时间 */
    private final Map<String, Instant> issued = new ConcurrentHashMap<>();

    /** 登记一张新票据（由 wx-login 在返回 bindTicket 前调用） */
    public void issue(String jti) {
        purge();
        issued.put(jti, Instant.now());
    }

    /**
     * 消费票据：取得到才算有效，取不到说明过期 / 已用过 / 伪造。
     *
     * @throws BizException 40905 绑定凭证已失效
     */
    public void consume(String jti) {
        purge();
        if (jti == null || issued.remove(jti) == null) {
            throw new BizException(ErrorCode.WX_TICKET_INVALID);
        }
    }

    /** 只校验不消费：申诉场景允许学生在票据有效期内重试（没通过就是没绑定成功，不需要烧票据） */
    public void verify(String jti) {
        purge();
        if (jti == null || !issued.containsKey(jti)) {
            throw new BizException(ErrorCode.WX_TICKET_INVALID);
        }
    }

    private void purge() {
        Instant now = Instant.now();
        issued.entrySet().removeIf(e -> Duration.between(e.getValue(), now).compareTo(TTL) > 0);
    }
}
