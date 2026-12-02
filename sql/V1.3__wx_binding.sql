-- =============================================================
-- V1.3 微信身份绑定（2026-12）
--
-- 背景：学生端增加微信授权登录。微信 openid 与校园账号（user）是 1:1 关系：
--   · 一个微信只能绑一个学号  → uk_wx_openid
--   · 一个学号只能绑一个微信  → uk_wx_user
-- 因此「换微信」不能自助，需要走 wx_unbind_request（登录页可提交申诉，
-- 管理员端审核通过后才会改绑）。
--
-- 为什么单独建表，不给 user 加 openid 列：
--   user 被 8 个业务外键指向（申请书/日志/通知/核验…），加列会波及全部业务与全部
--   历史数据迁移；而绑定关系只有学生端需要，教师/管理员永远没有这一行。
--
-- 执行方式：可直接重复执行（IF NOT EXISTS + 唯一索引名幂等）。
-- =============================================================

-- -------------------------------------------------------------
-- 13. wx_binding 微信绑定关系表
-- -------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `wx_binding` (
    `id`         BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`    BIGINT      NOT NULL                COMMENT '对应 user.id（只允许 STUDENT）',
    `openid`     VARCHAR(64) NOT NULL                COMMENT '微信 openid（同一小程序内唯一）',
    `unionid`    VARCHAR(64) DEFAULT NULL            COMMENT '微信 unionid（同主体多应用时可用，可能为空）',
    `created_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '绑定时间',
    `updated_at` DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    -- 双向唯一：这两个索引就是「一微信一账号」的数据库级保证，
    -- 并发绑定同一学号/同一微信时由数据库拦下（Service 层还会先查一次给友好提示）
    UNIQUE KEY `uk_wx_user`   (`user_id`),
    UNIQUE KEY `uk_wx_openid` (`openid`),
    CONSTRAINT `fk_wx_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
        ON DELETE RESTRICT ON UPDATE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='微信身份绑定表';

-- -------------------------------------------------------------
-- 14. wx_unbind_request 微信解绑申诉表
--
-- 学生换微信后无法用旧微信登录，也无法自助解绑（否则等于任何人拿到学号密码就能
-- 抢绑），因此在登录页提交申诉 → 管理员端审核 → 通过后由管理员改绑。
-- -------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `wx_unbind_request` (
    `id`             BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`        BIGINT       NOT NULL                COMMENT '被解绑的学号 user.id',
    `new_openid`     VARCHAR(64)  NOT NULL                COMMENT '申诉人当前微信 openid（通过后直接绑这个）',
    `reason`         VARCHAR(200) DEFAULT NULL            COMMENT '申诉说明（学生填写）',
    `status`         VARCHAR(20)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING / APPROVED / REJECTED',
    `reviewer_id`    BIGINT       DEFAULT NULL            COMMENT '审核人 user.id',
    `review_note`    VARCHAR(200) DEFAULT NULL            COMMENT '审核意见',
    `created_at`     DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '提交时间',
    `reviewed_at`    DATETIME     DEFAULT NULL            COMMENT '审核时间',
    -- 生成列：只有 PENDING 才占位，保证同一学号同时只能有一条待审申诉。
    -- 与 leave_extension.pending_app_id 同一手法（02 §8）。
    `pending_user_id` BIGINT GENERATED ALWAYS AS (IF(`status` = 'PENDING', `user_id`, NULL)) STORED COMMENT 'PENDING 唯一控制列',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_appeal_pending` (`pending_user_id`),
    KEY `idx_appeal_user_status` (`user_id`, `status`),
    KEY `idx_appeal_status_created` (`status`, `created_at`),
    CONSTRAINT `ck_appeal_status` CHECK (`status` IN ('PENDING','APPROVED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='微信解绑申诉表';

-- 注意：user_id 的外键**故意不加**。
-- 本表有 STORED 生成列依赖 user_id 且带唯一索引，MySQL 9.x 在建外键时会报 1215
-- （与 leave_extension.application_id 同一个已知问题，见 V1.0__schema.sql 末尾注释）。
-- 引用完整性由 Service 层保证：申诉只由「已绑定学生」发起，且解绑时不删 user。
