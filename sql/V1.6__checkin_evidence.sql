-- =============================================================
-- V1.6 人工核验佐证材料（2026-12）
--
-- 背景：学生定位失败后申请人工核验时，可以带一张返校佐证（如校门口照片）。
--   接口 03 §5.9 的 evidenceUrl 参数此前被静默丢弃，表里也没有列，
--   辅导员在核验页看不到任何证据。
--
-- 改动：
--   1. leave_checkin_log 新增 evidence_url 列（相对 URL，如 /files/2026/12/xxx.jpg）。
--      NULL 表示学生没上传。
--
-- 执行方式：一次性（ADD COLUMN 非幂等，重复执行会报 Duplicate column）。
-- =============================================================

ALTER TABLE `leave_checkin_log`
    ADD COLUMN `evidence_url` VARCHAR(500) DEFAULT NULL COMMENT '人工核验佐证材料（/files/ 相对 URL，可空）' AFTER `distance_m`;
