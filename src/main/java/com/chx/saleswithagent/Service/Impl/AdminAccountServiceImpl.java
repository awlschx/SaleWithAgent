package com.chx.saleswithagent.Service.Impl;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.AdminRole;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.AdminUserCreateDTO;
import com.chx.saleswithagent.Entity.AdminUserEntity;
import com.chx.saleswithagent.Repository.AdminAccountRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Service.AdminAccountService;
import com.chx.saleswithagent.VO.AdminAccountVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 管理员账号管理：仅 SUPER_ADMIN 可调用（由接口 @RequireAdminPermission 控制）。
 * 约束：不能禁用自己；至少保留一个启用的超级管理员；密码统一 BCrypt 存储。
 */
@Service
@Slf4j
public class AdminAccountServiceImpl implements AdminAccountService {

    private static final int USERNAME_MIN = 3;
    private static final int USERNAME_MAX = 64;
    private static final int PASSWORD_MIN = 8;
    private static final int PASSWORD_MAX = 72;
    private static final int NICKNAME_MAX = 64;

    @Resource
    private AdminAccountRepository adminAccountRepository;
    @Resource
    private PasswordEncoder passwordEncoder;

    @Override
    public PageResult<AdminAccountVO> list(int page, int size, String keyword, String role, Integer status) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(50, Math.max(1, size));
        if (role != null && !role.isBlank() && !AdminRole.isValid(role.trim())) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员角色不合法");
        }
        if (status != null && status != 0 && status != 1) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员状态仅支持 0/1");
        }
        String safeRole = role == null || role.isBlank() ? null : role.trim();
        String safeKeyword = keyword == null ? null : keyword.trim();
        if (safeKeyword != null && safeKeyword.isEmpty()) {
            safeKeyword = null;
        }
        long total = adminAccountRepository.countAccounts(safeKeyword, safeRole, status);
        List<AdminAccountVO> items = new ArrayList<>();
        if (total > 0) {
            int offset = (safePage - 1) * safeSize;
            for (AdminUserEntity admin : adminAccountRepository.listAccounts(
                    safeKeyword, safeRole, status, offset, safeSize)) {
                items.add(toVO(admin));
            }
        }
        return PageResult.of(items, total, safePage, safeSize);
    }

    @Override
    @Transactional
    public AdminAccountVO create(AdminUserCreateDTO dto, Long operatorId) {
        if (dto == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "参数不能为空");
        }
        String username = requireText(dto.getUsername(), "管理员账号", USERNAME_MAX).trim();
        if (username.length() < USERNAME_MIN) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员账号长度不能少于 " + USERNAME_MIN);
        }
        String password = dto.getPassword() == null ? "" : dto.getPassword();
        validatePassword(password);
        String nickname = dto.getNickname() == null ? "" : dto.getNickname().trim();
        if (nickname.length() > NICKNAME_MAX) {
            throw new BizException(ErrorCode.COMMON_ERROR, "昵称不能超过 " + NICKNAME_MAX + " 字");
        }
        String role = requireText(dto.getRole(), "管理员角色", 32).trim();
        if (!AdminRole.isValid(role)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员角色不合法");
        }
        if (adminAccountRepository.findByUsername(username) != null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员账号已存在");
        }
        long id;
        try {
            id = adminAccountRepository.insertAccount(
                    username, passwordEncoder.encode(password), nickname.isEmpty() ? username : nickname, role, 1);
        } catch (DuplicateKeyException e) {
            // 并发创建同名账号时由唯一索引兜底，避免把数据库异常直接暴露给前端
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员账号已存在");
        }
        log.info("创建管理员账号 adminId={} username={} role={} operatorId={}",
                id, username, role, operatorId);
        return toVO(adminAccountRepository.findById(id));
    }

    @Override
    @Transactional
    public AdminAccountVO updateStatus(long adminId, Integer status, Long operatorId) {
        if (status == null || (status != 0 && status != 1)) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员状态仅支持 0/1");
        }
        AdminUserEntity target = adminAccountRepository.findById(adminId);
        if (target == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员账号不存在");
        }
        if (status == 0) {
            if (operatorId != null && operatorId == adminId) {
                throw new BizException(ErrorCode.COMMON_ERROR, "不能禁用当前登录的管理员账号");
            }
            if (AdminRole.SUPER_ADMIN.name().equals(target.getRoleCode())
                    && adminAccountRepository.countActiveSuperAdmins() <= 1) {
                throw new BizException(ErrorCode.COMMON_ERROR, "至少保留一个启用的超级管理员");
            }
        }
        adminAccountRepository.updateStatus(adminId, status);
        log.info("更新管理员状态 adminId={} status={} operatorId={}", adminId, status, operatorId);
        return toVO(adminAccountRepository.findById(adminId));
    }

    @Override
    @Transactional
    public AdminAccountVO resetPassword(long adminId, String newPassword, Long operatorId) {
        AdminUserEntity target = adminAccountRepository.findById(adminId);
        if (target == null) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员账号不存在");
        }
        String password = newPassword == null ? "" : newPassword;
        validatePassword(password);
        adminAccountRepository.updatePasswordHash(adminId, passwordEncoder.encode(password));
        log.info("重置管理员密码 adminId={} operatorId={}", adminId, operatorId);
        return toVO(target);
    }

    private String requireText(String value, String fieldName, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "不能为空");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new BizException(ErrorCode.COMMON_ERROR, fieldName + "长度不能超过 " + maxLength);
        }
        return trimmed;
    }

    private void validatePassword(String password) {
        if (password == null || password.length() < PASSWORD_MIN) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员密码长度不能少于 " + PASSWORD_MIN + " 位");
        }
        if (password.length() > PASSWORD_MAX) {
            throw new BizException(ErrorCode.COMMON_ERROR, "管理员密码长度不能超过 " + PASSWORD_MAX + " 位");
        }
    }

    private AdminAccountVO toVO(AdminUserEntity e) {
        AdminAccountVO vo = new AdminAccountVO();
        vo.setId(e.getId());
        vo.setUsername(e.getUsername());
        vo.setNickname(e.getNickname());
        vo.setRole(e.getRoleCode());
        vo.setRoleName(roleLabel(e.getRoleCode()));
        vo.setStatus(e.getStatus());
        vo.setLastLoginAt(e.getLastLoginAt());
        vo.setCreatedAt(e.getCreatedAt());
        return vo;
    }

    private String roleLabel(String role) {
        if (role == null) {
            return "";
        }
        for (AdminRole r : AdminRole.values()) {
            if (r.name().equals(role)) {
                return r.getLabel();
            }
        }
        return role;
    }
}
