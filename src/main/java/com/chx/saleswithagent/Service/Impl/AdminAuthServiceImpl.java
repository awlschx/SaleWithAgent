package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AdminLoginDTO;
import com.chx.saleswithagent.Entity.AdminUserEntity;
import com.chx.saleswithagent.Repository.AdminAccountRepository;
import com.chx.saleswithagent.Security.JwtTokenService;
import com.chx.saleswithagent.Service.AdminAuthService;
import com.chx.saleswithagent.VO.AdminLoginVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 管理员独立登录：
 * - 查询 admin_user，不触碰 users 表；
 * - BCrypt 校验密码，账号不存在/禁用/密码错误统一返回“用户名或密码错误”；
 * - 签发带 typ=ADMIN 的 JWT，用户接口拦截器会拒绝管理员 token，管理接口拦截器只接受管理员 token。
 */
@Service
@Slf4j
public class AdminAuthServiceImpl implements AdminAuthService {

    private static final int USERNAME_MAX_LENGTH = 64;
    private static final int PASSWORD_MAX_LENGTH = 128;
    private static final String LOGIN_FAILED = "管理员账号或密码错误";

    @Resource
    private AdminAccountRepository adminAccountRepository;

    @Resource
    private PasswordEncoder passwordEncoder;

    @Resource
    private JwtTokenService jwtTokenService;

    @Override
    public AdminLoginVO login(AdminLoginDTO dto) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员登录参数不能为空");
        }
        String username = dto.getUsername() == null ? "" : dto.getUsername().trim();
        String password = dto.getPassword() == null ? "" : dto.getPassword();
        if (username.isEmpty() || password.isEmpty()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "请输入管理员账号和密码");
        }
        if (username.length() > USERNAME_MAX_LENGTH || password.length() > PASSWORD_MAX_LENGTH) {
            throw new BizException(ErrorCode.COMMON_ERROR, LOGIN_FAILED);
        }

        AdminUserEntity admin = adminAccountRepository.findByUsername(username);
        boolean passwordMatched = false;
        if (admin != null && admin.getStatus() != null && admin.getStatus() == 1
                && admin.getPasswordHash() != null) {
            try {
                passwordMatched = passwordEncoder.matches(password, admin.getPasswordHash());
            } catch (IllegalArgumentException ignored) {
                // 超长/异常密码按校验失败处理，不把底层异常暴露给登录接口
                passwordMatched = false;
            }
        }
        if (!passwordMatched) {
            log.warn("管理员登录失败 username={}", username);
            throw new BizException(ErrorCode.COMMON_ERROR, LOGIN_FAILED);
        }

        String token = jwtTokenService.generateAdminToken(admin.getId(), admin.getRoleCode());
        adminAccountRepository.updateLastLogin(admin.getId());
        AdminLoginVO vo = new AdminLoginVO();
        vo.setToken(token);
        vo.setId(admin.getId());
        vo.setUsername(admin.getUsername());
        vo.setNickname(admin.getNickname());
        vo.setRole(admin.getRoleCode());
        log.info("管理员登录成功 adminId={} username={} role={}",
                admin.getId(), admin.getUsername(), admin.getRoleCode());
        return vo;
    }

    @Override
    public AdminLoginVO currentAdmin(long adminId) {
        AdminUserEntity admin = adminAccountRepository.findById(adminId);
        if (admin == null || admin.getStatus() == null || admin.getStatus() != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员账号不存在或已禁用");
        }
        AdminLoginVO vo = new AdminLoginVO();
        vo.setId(admin.getId());
        vo.setUsername(admin.getUsername());
        vo.setNickname(admin.getNickname());
        vo.setRole(admin.getRoleCode());
        return vo;
    }

    @Override
    public void logout(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        jwtTokenService.blacklist(token.trim());
    }
}
