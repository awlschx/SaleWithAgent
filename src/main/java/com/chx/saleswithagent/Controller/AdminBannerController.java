package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AdminBannerDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminBannerService;
import com.chx.saleswithagent.VO.AdminBannerVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 商城后台轮播图管理 */
@RestController
@RequestMapping("/api/admin/banners")
public class AdminBannerController {

    @Resource
    private AdminBannerService adminBannerService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.BANNER_VIEW)
    public Result<List<AdminBannerVO>> list() {
        return Result.ok(adminBannerService.list());
    }

    @GetMapping("/{id}")
    @RequireAdminPermission(AdminPermission.BANNER_VIEW)
    public Result<AdminBannerVO> get(@PathVariable long id) {
        return Result.ok(adminBannerService.get(id));
    }

    @PostMapping
    @RequireAdminPermission(AdminPermission.BANNER_MANAGE)
    public Result<AdminBannerVO> create(@RequestBody AdminBannerDTO dto) {
        return Result.ok(adminBannerService.create(dto, UserContext.requireUserId()));
    }

    @PutMapping("/{id}")
    @RequireAdminPermission(AdminPermission.BANNER_MANAGE)
    public Result<AdminBannerVO> update(@PathVariable long id, @RequestBody AdminBannerDTO dto) {
        return Result.ok(adminBannerService.update(id, dto, UserContext.requireUserId()));
    }

    @DeleteMapping("/{id}")
    @RequireAdminPermission(AdminPermission.BANNER_MANAGE)
    public Result<Void> delete(@PathVariable long id) {
        adminBannerService.delete(id, UserContext.requireUserId());
        return Result.ok(null);
    }
}
