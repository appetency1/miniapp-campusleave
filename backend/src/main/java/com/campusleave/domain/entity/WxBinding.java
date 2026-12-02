package com.campusleave.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 微信身份绑定表实体（V1.3__wx_binding.sql）。
 *
 * <p>1:1 关系：一个 {@code user_id} 只能有一行，一个 {@code openid} 只能有一行
 * （数据库双向唯一索引保证，Service 层先查一次只是为了给友好提示）。
 *
 * <p>为什么独立成表而不是给 {@link User} 加列：user 被 8 个业务外键指向，
 * 加列会波及全部业务；而且教师/管理员永远没有这一行，放 user 表会全是 NULL。
 */
@Data
@TableName("wx_binding")
public class WxBinding {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;              // 对应 user.id（只允许 STUDENT）
    private String openid;            // 微信 openid（同一小程序内唯一）
    private String unionid;           // 同主体多应用时可用，可为空
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
