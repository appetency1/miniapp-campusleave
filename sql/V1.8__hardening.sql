-- =============================================================
-- V1.8 加固与补缺（2026-12）
--
-- 1. uploaded_file：上传文件归属登记。提交申请材料 / 人工核验佐证时校验
--    「文件是本人上传的」，详情签名只对库内合法路径生效（以前材料 fileUrl
--    可填任意 /files/ 路径，借用或猜测他人文件）。
-- 2. daily_application_seq：按自然日的申请编号计数器。并发提交时用
--    LAST_INSERT_ID(next_val+1) 原子取号，替代「count(*) + 重试 i」的撞号写法。
-- 3. idempotency_record.request_hash：幂等键绑定请求体 SHA-256，
--    同键不同内容返回 40901，而不是静默回放首次结果。
-- 4. 回填历史材料与核验佐证到 uploaded_file（演示数据与已有上传）。
--
-- 执行方式：可重复执行（IF NOT EXISTS），但 ALTER ADD COLUMN 非幂等，只跑一次。
-- =============================================================

CREATE TABLE IF NOT EXISTS `uploaded_file` (
    `id`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`    BIGINT       NOT NULL                COMMENT '上传人 user.id',
    `file_url`   VARCHAR(255) NOT NULL                COMMENT '相对 URL（/files/yyyy/MM/uuid.ext）',
    `created_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '上传时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_uploaded_file_owner_url` (`user_id`, `file_url`),
    KEY `idx_uploaded_file_url` (`file_url`),
    CONSTRAINT `fk_uploaded_file_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`) ON DELETE RESTRICT ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='上传文件归属登记（材料/佐证校验用）';

CREATE TABLE IF NOT EXISTS `daily_application_seq` (
    `seq_date` DATE NOT NULL COMMENT '自然日',
    `next_val` INT  NOT NULL COMMENT '当日已发出的最大序号',
    PRIMARY KEY (`seq_date`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='按日申请编号计数器';

ALTER TABLE `idempotency_record`
    ADD COLUMN `request_hash` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '请求体 SHA-256（同键不同内容判冲突）' AFTER `idem_key`;

-- 历史数据回填（同一文件被多个演示学生引用时按各自 uploaded_by 各记一条）
INSERT IGNORE INTO `uploaded_file` (`user_id`, `file_url`, `created_at`)
SELECT `uploaded_by`, `file_url`, `created_at` FROM `leave_material`
 WHERE `file_url` LIKE '/files/%' AND `uploaded_by` IS NOT NULL;

INSERT IGNORE INTO `uploaded_file` (`user_id`, `file_url`, `created_at`)
SELECT `operator_id`, `evidence_url`, `created_at` FROM `leave_checkin_log`
 WHERE `evidence_url` LIKE '/files/%' AND `operator_id` IS NOT NULL;
