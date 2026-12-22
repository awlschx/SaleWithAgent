package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AfterSaleReviewDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 售后管理端接口。
 *
 * 鉴权使用独立管理员账号 JWT（typ=ADMIN），由 WebMvcConfig 中注册的
 * AdminAuthenticationInterceptor 统一校验；普通用户 JWT 无法访问 /api/admin/**。
 * 操作人 id（admin_user.id）由拦截器写入 UserContext，这里通过 requireUserId() 获取。
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/aftersales")
public class AdminAfterSaleController {

    @Resource
    private AfterSaleService afterSaleService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.AFTER_SALE_VIEW)
    public Result<PageResult<AfterSaleTicketVO>> list(
            @RequestParam(required = false, defaultValue = "all") String status,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "10") Integer size) {
        return Result.ok(afterSaleService.adminList(status, orderNo, page, size));
    }

    @GetMapping("/{ticketNo}")
    @RequireAdminPermission(AdminPermission.AFTER_SALE_VIEW)
    public Result<AfterSaleTicketVO> detail(@PathVariable String ticketNo) {
        return Result.ok(afterSaleService.adminDetail(ticketNo));
    }

    @PostMapping("/{ticketNo}/approve")
    @RequireAdminPermission(AdminPermission.AFTER_SALE_REVIEW)
    public Result<AfterSaleTicketVO> approve(@PathVariable String ticketNo,
                                             @RequestBody(required = false) AfterSaleReviewDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(afterSaleService.approve(ticketNo, dto, operatorId));
    }

    @PostMapping("/{ticketNo}/reject")
    @RequireAdminPermission(AdminPermission.AFTER_SALE_REVIEW)
    public Result<AfterSaleTicketVO> reject(@PathVariable String ticketNo,
                                            @RequestBody(required = false) AfterSaleReviewDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(afterSaleService.reject(ticketNo, dto, operatorId));
    }

    @PostMapping("/{ticketNo}/confirm-return")
    @RequireAdminPermission(AdminPermission.AFTER_SALE_REVIEW)
    public Result<AfterSaleTicketVO> confirmReturn(@PathVariable String ticketNo,
                                                   @RequestBody(required = false) AfterSaleReviewDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(afterSaleService.confirmReturn(ticketNo, dto, operatorId));
    }
}
