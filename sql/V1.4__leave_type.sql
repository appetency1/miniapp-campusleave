-- =============================================================
-- V1.4 请假类型统一管理（2026-12）
--
-- 背景：任务书要求「管理员能统一管理请假类型」。此前请假类型写死为
--   SICK / PERSONAL / OTHER，前端下拉与后端校验都是硬编码，管理端改不了。
--
-- 改动：
--   1. 新建 leave_type 表（编码 code 写入 leave_application.leave_type，
--      名称 name 展示用；status 控制学生端可选性，停用不删历史）。
--   2. 预置三条内置类型（SICK / PERSONAL / OTHER），与旧数据完全兼容。
--   3. 删除 leave_application 上的 ck_leave_type CHECK 约束 ——
--      类型集合由表驱动，固定 CHECK 会把新建类型拦在数据库层。
--      合法性改由服务层校验（提交申请时：类型存在且 ACTIVE）。
--
-- 执行方式：可重复执行（IF NOT EXISTS / INSERT IGNORE / 约束存在才 DROP）。
-- =============================================================

-- -------------------------------------------------------------
-- 15. leave_type 请假类型字典表
-- -------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `leave_type` (
    `id`         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `code`       VARCHAR(20) NOT NULL                COMMENT '类型编码，写入 leave_application.leave_type',
    `name`       VARCHAR(20) NOT NULL                COMMENT '显示名称（如 病假）',
    `sort_no`    INT         NOT NULL DEFAULT 100    COMMENT '排序号，越小越靠前',
    `status`     VARCHAR(10) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 可选 / DISABLED 停用（历史仍显示名称）',
    `created_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_leave_type_code` (`code`),
    UNIQUE KEY `uk_leave_type_name` (`name`),
    CONSTRAINT `ck_leave_type_status` CHECK (`status` IN ('ACTIVE','DISABLED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='请假类型字典表';

-- 内置三条（与历史数据兼容）
INSERT IGNORE INTO `leave_type` (`code`, `name`, `sort_no`, `status`) VALUES
    ('SICK',     '病假', 10, 'ACTIVE'),
    ('PERSONAL', '事假', 20, 'ACTIVE'),
    ('OTHER',    '其他', 30, 'ACTIVE');

-- -------------------------------------------------------------
-- 16. 删掉 leave_application.ck_leave_type
--     类型集合改了表驱动，固定 CHECK 会拦住管理员新建的类型。
-- -------------------------------------------------------------
SET @has_ck := (
    SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
    WHERE CONSTRAINT_SCHEMA = DATABASE()
      AND TABLE_NAME = 'leave_application'
      AND CONSTRAINT_NAME = 'ck_leave_type'
      AND CONSTRAINT_TYPE = 'CHECK'
);
SET @ddl := IF(@has_ck > 0,
    'ALTER TABLE `leave_application` DROP CHECK `ck_leave_type`',
    'SELECT 1');
PREPARE s FROM @ddl;
EXECUTE s;
DEALLOCATE PREPARE s;
