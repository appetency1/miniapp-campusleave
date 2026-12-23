package com.campusleave.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 请假类型字典表实体（V1.4__leave_type.sql）。
 *
 * <p>{@code code} 写入 {@code leave_application.leave_type}，{@code name} 用于展示；
 * 改 {@code name} 不影响历史申请，停用（DISABLED）后学生端不再可选，但历史记录照常显示名称。
 */
@Data
@TableName("leave_type")
public class LeaveType {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String code;              // 类型编码（SICK / PERSONAL / OTHER / LT01 …）
    private String name;              // 显示名称
    private Integer sortNo;
    private String status;            // ACTIVE / DISABLED
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
