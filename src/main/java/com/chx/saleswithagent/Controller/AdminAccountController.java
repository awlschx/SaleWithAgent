package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AdminUserCreateDTO;
import com.chx.saleswithagent.DTO.AdminUserResetPasswordDTO;
import com.chx.saleswithagent.DTO.AdminUserStatusDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminAccountService;
import com.chx.saleswithagent.VO.AdminAccountVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理员账号管理（仅 SUPER_ADMIN 可访问） */
@RestController
@RequestMapping("/api/admin/users")
@RequireAdminPermission(AdminPermission.ADMIN_USER_MANAGE)
public class AdminAccountController {

    @Resource
    private AdminAccountService adminAccountService;

    @GetMapping
    public Result<PageResult<AdminAccountVO>> list(
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "10") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String role,
            @RequestParam(required = false) Integer status) {
        return Result.ok(adminAccountService.list(page, size, keyword, role, status));
    }

    @PostMapping
    public Result<AdminAccountVO> create(@RequestBody AdminUserCreateDTO dto) {
        return Result.ok(adminAccountService.create(dto, UserContext.requireUserId()));
    }

    @PostMapping("/{adminId}/status")
    public Result<AdminAccountVO> updateStatus(@PathVariable long adminId,
                                               @RequestBody AdminUserStatusDTO dto) {
        return Result.ok(adminAccountService.updateStatus(
                adminId, dto == null ? null : dto.getStatus(), UserContext.requireUserId()));
    }

    @PostMapping("/{adminId}/reset-password")
    public Result<AdminAccountVO> resetPassword(@PathVariable long adminId,
                                                @RequestBody AdminUserResetPasswordDTO dto) {
        return Result.ok(adminAccountService.resetPassword(
                adminId, dto == null ? null : dto.getPassword(), UserContext.requireUserId()));
    }
}
