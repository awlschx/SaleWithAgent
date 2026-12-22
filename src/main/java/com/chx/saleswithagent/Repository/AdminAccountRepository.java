package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Entity.AdminUserEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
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

    public long countAccounts(String keyword, String role, Integer status) {
        List<Object> args = new ArrayList<>();
        String where = buildWhere(keyword, role, status, args);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM admin_user" + where, Long.class, args.toArray());
        return count == null ? 0 : count;
    }

    public List<AdminUserEntity> listAccounts(String keyword, String role, Integer status,
                                              int offset, int limit) {
        List<Object> args = new ArrayList<>();
        String where = buildWhere(keyword, role, status, args);
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));
        return jdbc.query(
                "SELECT id, username, password_hash, nickname, role_code, status, last_login_at, created_at " +
                        "FROM admin_user" + where + " ORDER BY id ASC LIMIT ? OFFSET ?",
                (rs, i) -> map(rs), args.toArray());
    }

    private String buildWhere(String keyword, String role, Integer status, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (status != null) {
            where.append(" AND status = ?");
            args.add(status);
        }
        if (role != null && !role.isBlank()) {
            where.append(" AND role_code = ?");
            args.add(role);
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (username LIKE ? OR nickname LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
        }
        return where.toString();
    }

    public long insertAccount(String username, String passwordHash, String nickname,
                              String roleCode, int status) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO admin_user (username, password_hash, nickname, role_code, status) " +
                            "VALUES (?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, username);
            ps.setString(2, passwordHash);
            ps.setString(3, nickname);
            ps.setString(4, roleCode);
            ps.setInt(5, status);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("admin_user 主键生成失败");
        }
        return key.longValue();
    }

    public int updateStatus(long id, int status) {
        return jdbc.update("UPDATE admin_user SET status = ? WHERE id = ?", status, id);
    }

    public int updatePasswordHash(long id, String passwordHash) {
        return jdbc.update("UPDATE admin_user SET password_hash = ? WHERE id = ?", passwordHash, id);
    }

    public long countActiveSuperAdmins() {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM admin_user WHERE role_code = 'SUPER_ADMIN' AND status = 1",
                Long.class);
        return count == null ? 0 : count;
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
