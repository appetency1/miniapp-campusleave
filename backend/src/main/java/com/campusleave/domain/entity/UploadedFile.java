package com.campusleave.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 上传文件归属登记（V1.8）。
 *
 * <p>文件落盘后登记 (user_id, file_url)；提交申请材料、人工核验佐证时校验
 * 「该 URL 是当前登录人上传的」，避免引用/借用他人文件。
 */
@Data
@TableName("uploaded_file")
public class UploadedFile {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String fileUrl;
    private LocalDateTime createdAt;
}
