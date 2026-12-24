-- =============================================================
-- V1.7 令牌版本号（2026-12）
--
-- 背景：JWT 7 天有效且无状态，改密 / 管理员重置密码 / 停用 / 退出登录之后，
--   旧 token 在剩下的 7 天里仍然可用（审计清单 P1）。
--
-- 设计：user.token_version 写进 JWT 的 tv claim；JwtAuthFilter 验签后查库比对，
--   不一致即 401。以下动作把 token_version +1，使该账号此前签发的全部 token 立即失效：
--     · 修改自己的密码（PUT /auth/password）
--     · 管理员重置密码（PUT /admin/users/{id}/password）
--     · 管理员停用账号（PUT /admin/users/{id}/status）
--     · 退出登录（POST /auth/logout）
--
-- 执行方式：一次性（ADD COLUMN 非幂等，重复执行会报 Duplicate column）。
-- =============================================================

ALTER TABLE `user`
    ADD COLUMN `token_version` INT NOT NULL DEFAULT 0 COMMENT '令牌版本：改密/重置/停用/退出时 +1，旧 JWT 立即失效' AFTER `status`;
