package com.campusleave.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 幂等请求记录（V1.5__idempotency.sql）。
 *
 * <p>只存成功响应的 data（JSON），键 = (user_id, scope, idem_key)，10 分钟内有效。
 * 短生命周期缓存，不加外键；过期记录由 {@code IdempotencyService} 顺手清理。
 */
@Data
@TableName("idempotency_record")
public class IdempotencyRecord {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String scope;         // SUBMIT_APPLICATION / APPLY_EXTENSION
    private String idemKey;       // 请求头 Idempotency-Key
    private String requestHash;   // 请求体 SHA-256（同键不同内容判冲突，V1.8）
    private String responseJson;  // 首次成功响应的 data
    private LocalDateTime createdAt;
}
