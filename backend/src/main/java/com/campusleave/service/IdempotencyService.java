package com.campusleave.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.campusleave.common.BizException;
import com.campusleave.common.ErrorCode;
import com.campusleave.domain.entity.IdempotencyRecord;
import com.campusleave.domain.mapper.IdempotencyRecordMapper;
import com.campusleave.security.CurrentUser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 幂等请求记录（03_API §1.6）。
 *
 * <p>「创建申请 / 续假」带请求头 {@code Idempotency-Key: <uuid>}，10 分钟内同键返回首次结果：
 * <ol>
 *   <li>{@link #replay}：命中未过期记录 → 直接把首次响应的 data 返回（不再执行业务，也不重算时间）；</li>
 *   <li>{@link #remember}：首次成功后把 data 存库（键 = user_id + scope + key）。</li>
 * </ol>
 *
 * <p><b>边界</b>：这里解决的是「客户端网络重试不知道上次成功没有」。
 * 同一个键并发打到两个线程时，后到的仍会撞上「时间重叠 40903 / 状态守卫」，
 * 不会产生两条数据 —— 并发正确性靠业务守卫，幂等缓存只避免重复请求拿到报错。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IdempotencyService {

    /** 同键有效期（契约：10 分钟） */
    public static final Duration TTL = Duration.ofMinutes(10);
    /** 记录保留 24 小时后顺手清理 */
    private static final Duration KEEP = Duration.ofHours(24);
    private static final int MAX_KEY_LEN = 64;

    private final IdempotencyRecordMapper mapper;
    private final ObjectMapper objectMapper;

    /** 请求体指纹：SHA-256 十六进制；序列化失败返回空串（按不带指纹处理） */
    public String hash(Object requestBody) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(objectMapper.writeValueAsString(requestBody).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            log.warn("幂等请求指纹计算失败: {}", e.getMessage());
            return "";
        }
    }

    /**
     * 命中未过期记录 → 返回首次响应的 data；没有/过期/校验失败 → null。
     *
     * <p>同一个 Key 但请求体指纹不同 → 40901（V1.8）：以前会静默回放首次结果，
     * 客户端换内容复用同一 Key 会以为第二次请求成功，实际什么都没发生。
     */
    public Map<String, Object> replay(String scope, String key, String requestHash) {
        if (!valid(key)) return null;
        IdempotencyRecord r;
        try {
            Long uid = CurrentUser.requireUserId();
            r = mapper.selectOne(
                    Wrappers.<IdempotencyRecord>lambdaQuery()
                            .eq(IdempotencyRecord::getUserId, uid)
                            .eq(IdempotencyRecord::getScope, scope)
                            .eq(IdempotencyRecord::getIdemKey, key)
                            .ge(IdempotencyRecord::getCreatedAt, LocalDateTime.now().minus(TTL))
                            .last("LIMIT 1"));
        } catch (Exception e) {
            // 幂等缓存是增强能力，读取失败不能阻断正常提交
            log.warn("幂等读取失败（按首次请求处理）: {}", e.getMessage());
            return null;
        }
        if (r == null || r.getResponseJson() == null || r.getResponseJson().isEmpty()) return null;
        if (r.getRequestHash() != null && !r.getRequestHash().isEmpty()
                && requestHash != null && !requestHash.isEmpty()
                && !r.getRequestHash().equals(requestHash)) {
            throw new BizException(ErrorCode.STATUS_CONFLICT, "同一 Idempotency-Key 对应了不同的请求内容，请更换后重试");
        }
        try {
            return objectMapper.readValue(r.getResponseJson(), new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("幂等回放解析失败（按首次请求处理）: {}", e.getMessage());
            return null;
        }
    }

    /** 记录首次成功响应的 data；同键重复写入则覆盖（例如失败后同键重试成功） */
    public void remember(String scope, String key, String requestHash, Map<String, Object> data) {
        if (!valid(key) || data == null) return;
        try {
            Long uid = CurrentUser.requireUserId();
            String json = objectMapper.writeValueAsString(data);
            LocalDateTime now = LocalDateTime.now();

            // 先清过期记录（顺手做，量极小）
            mapper.delete(Wrappers.<IdempotencyRecord>lambdaQuery()
                    .lt(IdempotencyRecord::getCreatedAt, now.minus(KEEP)));

            String hash = requestHash == null ? "" : requestHash;
            int updated = mapper.update(null, Wrappers.<IdempotencyRecord>lambdaUpdate()
                    .set(IdempotencyRecord::getResponseJson, json)
                    .set(IdempotencyRecord::getRequestHash, hash)
                    .set(IdempotencyRecord::getCreatedAt, now)
                    .eq(IdempotencyRecord::getUserId, uid)
                    .eq(IdempotencyRecord::getScope, scope)
                    .eq(IdempotencyRecord::getIdemKey, key));
            if (updated > 0) return;

            IdempotencyRecord r = new IdempotencyRecord();
            r.setUserId(uid);
            r.setScope(scope);
            r.setIdemKey(key);
            r.setRequestHash(requestHash == null ? "" : requestHash);
            r.setResponseJson(json);
            r.setCreatedAt(now);
            try {
                mapper.insert(r);
            } catch (DuplicateKeyException e) {
                // 并发下另一线程刚写入：直接覆盖为本次结果
                mapper.update(null, Wrappers.<IdempotencyRecord>lambdaUpdate()
                        .set(IdempotencyRecord::getResponseJson, json)
                        .set(IdempotencyRecord::getRequestHash, hash)
                        .set(IdempotencyRecord::getCreatedAt, now)
                        .eq(IdempotencyRecord::getUserId, uid)
                        .eq(IdempotencyRecord::getScope, scope)
                        .eq(IdempotencyRecord::getIdemKey, key));
            }
        } catch (Exception e) {
            // 记录失败不影响本次已经成功的业务响应
            log.warn("幂等记录写入失败: {}", e.getMessage());
        }
    }

    /** 只接受合理长度的可见 ASCII 键（UUID 等）；空/超长/带空白一律当成没带 */
    private boolean valid(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LEN) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c <= 0x20 || c > 0x7E) return false;
        }
        return true;
    }
}
