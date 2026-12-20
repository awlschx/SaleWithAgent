package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AfterSaleReviewDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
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
 * 鉴权沿用项目已有的 /api/admin/** 双因子：用户 JWT（识别操作人）+ X-Admin-Token 共享密钥，
 * 由 WebMvcConfig 中已注册的 JwtAuthenticationInterceptor 与 SeckillAdminInterceptor 统一拦截；
 * 这里不新增另一套管理员 token 配置。操作人 id 取 UserContext.requireUserId()。
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/aftersales")
public class AdminAfterSaleController {

    @Resource
    private AfterSaleService afterSaleService;

    @GetMapping
    public Result<PageResult<AfterSaleTicketVO>> list(
            @RequestParam(required = false, defaultValue = "all") String status,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "10") Integer size) {
        return Result.ok(afterSaleService.adminList(status, orderNo, page, size));
    }

    @GetMapping("/{ticketNo}")
    public Result<AfterSaleTicketVO> detail(@PathVariable String ticketNo) {
        return Result.ok(afterSaleService.adminDetail(ticketNo));
    }

    @PostMapping("/{ticketNo}/approve")
    public Result<AfterSaleTicketVO> approve(@PathVariable String ticketNo,
                                             @RequestBody(required = false) AfterSaleReviewDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(afterSaleService.approve(ticketNo, dto, operatorId));
    }

    @PostMapping("/{ticketNo}/reject")
    public Result<AfterSaleTicketVO> reject(@PathVariable String ticketNo,
                                            @RequestBody(required = false) AfterSaleReviewDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(afterSaleService.reject(ticketNo, dto, operatorId));
    }

    @PostMapping("/{ticketNo}/confirm-return")
    public Result<AfterSaleTicketVO> confirmReturn(@PathVariable String ticketNo,
                                                   @RequestBody(required = false) AfterSaleReviewDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(afterSaleService.confirmReturn(ticketNo, dto, operatorId));
    }
}
