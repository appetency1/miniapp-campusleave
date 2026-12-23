-- =============================================================
-- V1.5 幂等请求记录（2026-12）
--
-- 背景：03_API §1.6 约定「创建申请 / 续假」带请求头 Idempotency-Key，
--   服务端 10 分钟内同键返回首次结果。小程序提交申请时已经发送该头，
--   但后端此前没有消费 —— 重复提交实际只靠「时间重叠 40903」挡住。
--
-- 设计：只缓存成功响应（code=0 的 data JSON），键 = (user_id, scope, idem_key)。
--   · 10 分钟有效期，按 created_at 判断；顺手清理 24 小时前的旧记录。
--   · 不同学生可以复用同一个 key（唯一索引含 user_id）。
--   · 同一请求并发打到两个线程时，后到的那个仍会被状态守卫/时间重叠挡住，
--     不会产生两条申请 —— 幂等缓存解决的是「网络重试」而不是「并发」。
--
-- 执行方式：可重复执行（IF NOT EXISTS）。
-- =============================================================

CREATE TABLE IF NOT EXISTS `idempotency_record` (
    `id`            BIGINT      NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`       BIGINT      NOT NULL                COMMENT '发起请求的用户 user.id',
    `scope`         VARCHAR(40) NOT NULL                COMMENT '动作：SUBMIT_APPLICATION / APPLY_EXTENSION',
    `idem_key`      VARCHAR(64) NOT NULL                COMMENT '请求头 Idempotency-Key',
    `response_json` TEXT        NOT NULL                COMMENT '首次成功响应的 data（JSON）',
    `created_at`    DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次响应时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_idem` (`user_id`, `scope`, `idem_key`),
    KEY `idx_idem_created` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='幂等请求记录（短生命周期缓存，不加外键）';
