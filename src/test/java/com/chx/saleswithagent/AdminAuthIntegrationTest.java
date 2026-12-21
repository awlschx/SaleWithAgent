package com.chx.saleswithagent;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.DTO.AdminLoginDTO;
import com.chx.saleswithagent.DTO.LoginDTO;
import com.chx.saleswithagent.Security.JwtTokenService;
import com.chx.saleswithagent.Service.AdminAuthService;
import com.chx.saleswithagent.Service.LoginService;
import com.chx.saleswithagent.VO.AdminLoginVO;
import com.chx.saleswithagent.VO.UserVO;
import io.jsonwebtoken.Claims;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 独立管理员认证与角色 token 隔离测试（真实本地 MySQL，测试回滚）。
 * 需要先执行 docs/sql/admin_account.sql；默认开发管理员 admin / admin123456。
 */
@SpringBootTest
@Transactional
class AdminAuthIntegrationTest {

    @Resource
    private AdminAuthService adminAuthService;
    @Resource
    private JwtTokenService jwtTokenService;
    @Resource
    private PasswordEncoder passwordEncoder;
    @Resource
    private LoginService loginService;
    @Resource
    private JdbcTemplate jdbc;

    @Test
    void seededAdminCanLoginAndReceivesAdminToken() {
        AdminLoginDTO dto = new AdminLoginDTO();
        dto.setUsername("admin");
        dto.setPassword("admin123456");
        AdminLoginVO login = adminAuthService.login(dto);
        assertNotNull(login.getToken());
        assertEquals("admin", login.getUsername());
        assertEquals("SUPER_ADMIN", login.getRole());
        assertNotNull(login.getId());

        Claims claims = jwtTokenService.parseClaims(login.getToken());
        assertTrue(jwtTokenService.isAdminToken(claims));
        assertFalse(jwtTokenService.isUserToken(claims));
        assertEquals(JwtTokenService.TOKEN_TYPE_ADMIN, claims.get(JwtTokenService.CLAIM_TYPE));
        assertEquals(String.valueOf(login.getId()), claims.getSubject());

        AdminLoginVO current = adminAuthService.currentAdmin(login.getId());
        assertEquals("admin", current.getUsername());
        assertEquals("SUPER_ADMIN", current.getRole());

        String hash = jdbc.queryForObject(
                "SELECT password_hash FROM admin_user WHERE username = 'admin'", String.class);
        assertNotNull(hash);
        assertTrue(hash.startsWith("$2"));
    }

    @Test
    void wrongAdminPasswordIsRejectedWithGenericMessage() {
        AdminLoginDTO wrong = new AdminLoginDTO();
        wrong.setUsername("admin");
        wrong.setPassword("wrong-password");
        BizException ex = assertThrows(BizException.class, () -> adminAuthService.login(wrong));
        assertEquals("管理员账号或密码错误", ex.getMessage());

        AdminLoginDTO missing = new AdminLoginDTO();
        missing.setUsername("no-such-admin");
        missing.setPassword("whatever");
        BizException ex2 = assertThrows(BizException.class, () -> adminAuthService.login(missing));
        assertEquals("管理员账号或密码错误", ex2.getMessage());
    }

    @Test
    void userLoginMustVerifyPasswordAndUsesUserToken() {
        String phone = "199" + String.format("%08d", System.nanoTime() % 100000000L);
        String hash = passwordEncoder.encode("userpass123");
        jdbc.update("INSERT INTO users (phone, password, nickname) VALUES (?, ?, ?)",
                phone, hash, "登录测试用户");

        LoginDTO wrong = new LoginDTO();
        wrong.setPhone(phone);
        wrong.setPassword("wrong-pass");
        assertThrows(BizException.class, () -> loginService.login(wrong));

        LoginDTO right = new LoginDTO();
        right.setPhone(phone);
        right.setPassword("userpass123");
        UserVO user = loginService.login(right);
        assertNotNull(user.getToken());
        Claims claims = jwtTokenService.parseClaims(user.getToken());
        assertFalse(jwtTokenService.isAdminToken(claims));
        assertTrue(jwtTokenService.isUserToken(claims));
        assertEquals(JwtTokenService.TOKEN_TYPE_USER, claims.get(JwtTokenService.CLAIM_TYPE));
    }
}
