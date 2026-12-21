package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Entity.AdminUserEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/** 独立管理员账号查询。管理员表 admin_user 与用户表 users 隔离。 */
@Repository
public class AdminAccountRepository {

    private final JdbcTemplate jdbc;

    public AdminAccountRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public AdminUserEntity findByUsername(String username) {
        List<AdminUserEntity> list = jdbc.query(
                "SELECT id, username, password_hash, nickname, role_code, status, last_login_at, created_at " +
                        "FROM admin_user WHERE username = ?",
                (rs, i) -> map(rs), username);
        return list.isEmpty() ? null : list.get(0);
    }

    public AdminUserEntity findById(long id) {
        List<AdminUserEntity> list = jdbc.query(
                "SELECT id, username, password_hash, nickname, role_code, status, last_login_at, created_at " +
                        "FROM admin_user WHERE id = ?",
                (rs, i) -> map(rs), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public int updateLastLogin(long id) {
        return jdbc.update("UPDATE admin_user SET last_login_at = NOW() WHERE id = ?", id);
    }

    private AdminUserEntity map(ResultSet rs) throws SQLException {
        AdminUserEntity e = new AdminUserEntity();
        e.setId(rs.getLong("id"));
        e.setUsername(rs.getString("username"));
        e.setPasswordHash(rs.getString("password_hash"));
        e.setNickname(rs.getString("nickname"));
        e.setRoleCode(rs.getString("role_code"));
        e.setStatus(rs.getInt("status"));
        Timestamp lastLogin = rs.getTimestamp("last_login_at");
        e.setLastLoginAt(lastLogin == null ? null : lastLogin.toLocalDateTime());
        Timestamp created = rs.getTimestamp("created_at");
        e.setCreatedAt(created == null ? null : created.toLocalDateTime());
        return e;
    }
}
