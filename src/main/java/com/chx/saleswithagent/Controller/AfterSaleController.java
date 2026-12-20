package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AfterSaleApplyDTO;
import com.chx.saleswithagent.DTO.AfterSaleReturnShipmentDTO;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户端售后服务接口（JWT，只能操作自己的售后单）。
 * 前端售后申请页、订单详情页与“我的售后”都走这里；资格判定以服务端为准。
 */
@Slf4j
@RestController
@RequestMapping("/api/aftersales")
public class AfterSaleController {

    @Resource
    private AfterSaleService afterSaleService;

    @PostMapping
    public Result<AfterSaleTicketVO> apply(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody AfterSaleApplyDTO dto) {
        long userId = UserContext.requireUserId();
        return Result.ok(afterSaleService.apply(dto, userId, idempotencyKey));
    }

    @GetMapping
    public Result<PageResult<AfterSaleTicketVO>> list(
            @RequestParam(required = false, defaultValue = "all") String status,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false, defaultValue = "1") Integer page,
            @RequestParam(required = false, defaultValue = "10") Integer size) {
        long userId = UserContext.requireUserId();
        return Result.ok(afterSaleService.listMine(userId, status, orderNo, page, size));
    }

    @GetMapping("/{ticketNo}")
    public Result<AfterSaleTicketVO> detail(@PathVariable String ticketNo) {
        long userId = UserContext.requireUserId();
        return Result.ok(afterSaleService.detailMine(userId, ticketNo));
    }

    @PostMapping("/{ticketNo}/cancel")
    public Result<AfterSaleTicketVO> cancel(@PathVariable String ticketNo) {
        long userId = UserContext.requireUserId();
        return Result.ok(afterSaleService.cancelMine(userId, ticketNo));
    }

    @PostMapping("/{ticketNo}/return-shipment")
    public Result<AfterSaleTicketVO> submitReturnShipment(
            @PathVariable String ticketNo,
            @RequestBody AfterSaleReturnShipmentDTO dto) {
        long userId = UserContext.requireUserId();
        return Result.ok(afterSaleService.submitReturnShipment(userId, ticketNo, dto));
    }
}
