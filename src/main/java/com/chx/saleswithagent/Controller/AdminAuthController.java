package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AdminLoginDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminAuthService;
import com.chx.saleswithagent.VO.AdminLoginVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 管理员独立认证入口：
 * - POST /api/auth/admin/login：公开入口，签发管理员 JWT（typ=ADMIN）；
 * - GET  /api/admin/auth/me：管理员 JWT 鉴权后查询当前身份；
 * - POST /api/admin/auth/logout：管理员 JWT 鉴权后把 jti 写入 Redis 黑名单。
 * 普通用户 JWT 无法访问 /api/admin/**；管理员 JWT 也无法访问用户 /api/** 接口。
 */
@RestController
@Slf4j
public class AdminAuthController {

    @Resource
    private AdminAuthService adminAuthService;

    @PostMapping("/api/auth/admin/login")
    public Result<AdminLoginVO> login(@RequestBody AdminLoginDTO dto) {
        return Result.ok(adminAuthService.login(dto));
    }

    @GetMapping("/api/admin/auth/me")
    @RequireAdminPermission(AdminPermission.AUTHENTICATED)
    public Result<AdminLoginVO> me() {
        long adminId = UserContext.requireUserId();
        return Result.ok(adminAuthService.currentAdmin(adminId));
    }

    @PostMapping("/api/admin/auth/logout")
    @RequireAdminPermission(AdminPermission.AUTHENTICATED)
    public Result<Map<String, Boolean>> logout(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (authorization != null && authorization.startsWith("Bearer ")) {
            adminAuthService.logout(authorization.substring("Bearer ".length()));
        }
        return Result.ok(Map.of("ok", true));
    }
}
