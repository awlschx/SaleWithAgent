package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AdminCouponDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminCouponService;
import com.chx.saleswithagent.VO.AdminCouponVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 商城后台优惠券模板管理 */
@RestController
@RequestMapping("/api/admin/coupons")
public class AdminCouponController {

    @Resource
    private AdminCouponService adminCouponService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.COUPON_VIEW)
    public Result<PageResult<AdminCouponVO>> list(
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "10") int size,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer status) {
        return Result.ok(adminCouponService.list(page, size, keyword, status));
    }

    @GetMapping("/{id}")
    @RequireAdminPermission(AdminPermission.COUPON_VIEW)
    public Result<AdminCouponVO> get(@PathVariable long id) {
        return Result.ok(adminCouponService.get(id));
    }

    @PostMapping
    @RequireAdminPermission(AdminPermission.COUPON_MANAGE)
    public Result<AdminCouponVO> create(@RequestBody AdminCouponDTO dto) {
        return Result.ok(adminCouponService.create(dto, UserContext.requireUserId()));
    }

    @PutMapping("/{id}")
    @RequireAdminPermission(AdminPermission.COUPON_MANAGE)
    public Result<AdminCouponVO> update(@PathVariable long id, @RequestBody AdminCouponDTO dto) {
        return Result.ok(adminCouponService.update(id, dto, UserContext.requireUserId()));
    }

    @DeleteMapping("/{id}")
    @RequireAdminPermission(AdminPermission.COUPON_MANAGE)
    public Result<Void> delete(@PathVariable long id) {
        adminCouponService.delete(id, UserContext.requireUserId());
        return Result.ok(null);
    }
}
