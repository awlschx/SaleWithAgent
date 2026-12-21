-- 独立管理员账号（幂等迁移）
-- 默认开发管理员：admin / admin123456
-- 生产环境必须登录后或通过运维脚本更换密码，并建议移除默认账号。
-- 密码使用 Spring Security BCryptPasswordEncoder 生成，格式 $2a$10$...。

CREATE TABLE IF NOT EXISTS admin_user (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    username      VARCHAR(64)  NOT NULL COMMENT '管理员登录账号',
    password_hash VARCHAR(255) NOT NULL COMMENT 'BCrypt 密码哈希',
    nickname      VARCHAR(64)  DEFAULT NULL COMMENT '显示名称',
    role_code     VARCHAR(32)  NOT NULL DEFAULT 'SUPER_ADMIN' COMMENT '角色编码（当前仅保留，权限细分后续实现）',
    status        TINYINT      NOT NULL DEFAULT 1 COMMENT '1=启用，0=禁用',
    last_login_at DATETIME(3)  DEFAULT NULL,
    created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_admin_username (username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='管理员账号';

INSERT INTO admin_user (username, password_hash, nickname, role_code, status)
SELECT 'admin',
       '$2a$10$Y6AOmtMec631sOaFUSPm5.L5/OL2b97nTU5DGhebUEeAVl6QSPKES',
       '系统管理员',
       'SUPER_ADMIN',
       1
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM admin_user WHERE username = 'admin');

SELECT 'ADMIN_ACCOUNT_SCHEMA_OK' AS result;
