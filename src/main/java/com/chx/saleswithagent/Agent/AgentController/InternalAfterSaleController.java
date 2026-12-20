package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 给 Python Agent 用的售后只读接口（X-Internal-Token + X-User-Id，由 PythonAgentInterceptor 统一校验）。
 * 当前只提供查询：Agent 负责资格预检、政策解释与引导，不代用户提交售后单。
 */
@RestController
@RequestMapping("/internal/aftersales")
public class InternalAfterSaleController {

    @Resource
    private AfterSaleService afterSaleService;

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
}
