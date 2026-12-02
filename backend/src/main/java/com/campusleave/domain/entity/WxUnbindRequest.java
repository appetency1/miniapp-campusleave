package com.campusleave.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 微信解绑申诉表实体（V1.3__wx_binding.sql）。
 *
 * <p><b>字段 pendingUserId 故意不映射</b>：数据库里它是 STORED 生成列
 * （只有 status=PENDING 时才等于 user_id，用来做「同一学号只能有一条待审申诉」的唯一索引）。
 * MyBatis-Plus 若把它当普通字段写入会直接报错，与 leave_extension.pending_app_id 同一处理。
 *
 * <p>为什么需要申诉而不是让学生自助解绑：学生换微信后进不来，但如果允许「学号+密码
 * 就能解绑」，等于任何拿到密码的人都能把别人的微信踢掉。所以解绑必须留痕、必须人工审核。
 */
@Data
@TableName("wx_unbind_request")
public class WxUnbindRequest {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;          // 被解绑的学号 user.id
    private String newOpenid;     // 申诉人当前微信 openid（通过后直接绑这个）
    private String reason;        // 学生填写的申诉说明
    private String status;        // PENDING / APPROVED / REJECTED
    private Long reviewerId;      // 审核人 user.id
    private String reviewNote;    // 审核意见
    private LocalDateTime createdAt;
    private LocalDateTime reviewedAt;
}
