package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminOrderService;
import com.chx.saleswithagent.VO.AdminOrderVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 商城后台订单管理 */
@RestController
@RequestMapping("/api/admin/orders")
public class AdminOrderController {

    @Resource
    private AdminOrderService adminOrderService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.ORDER_VIEW)
    public Result<PageResult<AdminOrderVO>> list(
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "10") int size,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer orderType) {
        return Result.ok(adminOrderService.list(page, size, orderNo, userId, status, orderType));
    }

    @GetMapping("/{orderNo}")
    @RequireAdminPermission(AdminPermission.ORDER_VIEW)
    public Result<AdminOrderVO> get(@PathVariable String orderNo) {
        return Result.ok(adminOrderService.get(orderNo));
    }

    @PostMapping("/{orderNo}/ship")
    @RequireAdminPermission(AdminPermission.ORDER_MANAGE)
    public Result<AdminOrderVO> ship(@PathVariable String orderNo) {
        return Result.ok(adminOrderService.ship(orderNo, UserContext.requireUserId()));
    }
}
