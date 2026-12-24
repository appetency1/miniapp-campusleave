-- =============================================================
-- V1.9 流程闭环补缺（2026-12）
--
-- #10 事后补假：is_retroactive，批准后直接 COMPLETED。
-- #14 长假分级：admin_override 标记（>7 天提交被拦，管理员代录/特批时置 1）。
-- #17 审批人快照：student_class_id + approver_teacher_id；转班后旧待办仍认原辅导员。
-- #9  超时出口：日志动作增加 AUTO_EXPIRE（PENDING 过期由系统自动关闭为 WITHDRAWN）。
-- #17 纠错：日志动作增加 REVOKE_APPROVE / ADMIN_APPROVE / ADMIN_REJECT / ADMIN_REOPEN / ADMIN_CLOSE。
-- 请假类型改名保留历史：leave_type_name 提交时快照。
--
-- 执行方式：一次性（ADD COLUMN / DROP CHECK 均非幂等）。
-- =============================================================

ALTER TABLE `leave_application`
    ADD COLUMN `student_class_id`     BIGINT      DEFAULT NULL COMMENT '提交时的班级快照 class_info.id' AFTER `student_id`,
    ADD COLUMN `leave_type_name`      VARCHAR(50) DEFAULT NULL COMMENT '提交时的请假类型名称快照（类型改名后历史仍显示旧名）' AFTER `leave_type`,
    ADD COLUMN `is_retroactive`       TINYINT     NOT NULL DEFAULT 0 COMMENT '事后补假：批准后直接 COMPLETED，不写逾期' AFTER `leave_type_name`,
    ADD COLUMN `admin_override`       TINYINT     NOT NULL DEFAULT 0 COMMENT '管理员代录/特批（超 7 天长假）' AFTER `is_retroactive`,
    ADD COLUMN `approver_teacher_id`  BIGINT      DEFAULT NULL COMMENT '审批辅导员 user.id 快照；NULL = 管理员待办池' AFTER `approved_by_user_id`;

ALTER TABLE `leave_approval_log`
    DROP CHECK `ck_log_action`,
    ADD CONSTRAINT `ck_log_action` CHECK (`action` IN (
        'SUBMIT','APPROVE','REJECT','WITHDRAW','CANCEL','COMPLETE','MANUAL_REVIEW',
        'EXTENSION_SUBMIT','EXTENSION_APPROVE','EXTENSION_REJECT','EXTENSION_WITHDRAW','AUTO_WITHDRAW_EXTENSION',
        'AUTO_EXPIRE','REVOKE_APPROVE','ADMIN_APPROVE','ADMIN_REJECT','ADMIN_REOPEN','ADMIN_CLOSE'
    ));
