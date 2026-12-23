-- =============================================================
-- V1.5 消息软删除（2026-12）
--
-- 背景：学生端消息页支持右滑删除。
--   逾期 / 开始提醒在每次进首页时按 dedup_key 重发（01 §36），物理删行会"删了又回来"，
--   所以给 notification 加 deleted 标记：学生侧列表 / 未读数 / 全部已读都过滤 deleted=0，
--   去重键仍占位，重发时走唯一键冲突分支只刷文案、不复活。
--
-- 改动：
--   1. notification 新增 deleted 列（默认 0）。
--   2. 新增收件箱复合索引 (receiver_id, deleted, is_read, created_at)，覆盖列表与未读数查询。
--
-- 执行方式：一次性（ADD COLUMN 非幂等，重复执行会报 Duplicate column）。
-- =============================================================

ALTER TABLE `notification`
    ADD COLUMN `deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '是否已删除：0 否 / 1 是（学生侧隐藏）' AFTER `read_at`,
    ADD KEY `idx_notification_inbox` (`receiver_id`, `deleted`, `is_read`, `created_at`);
