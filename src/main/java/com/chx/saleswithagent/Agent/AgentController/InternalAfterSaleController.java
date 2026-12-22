package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AfterSalePrecheckDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.AfterSaleRuleMetadataService;
import com.chx.saleswithagent.Service.AfterSaleService;
import com.chx.saleswithagent.VO.AfterSalePrecheckVO;
import com.chx.saleswithagent.VO.AfterSaleTicketVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * 给 Python Agent 用的售后只读接口（X-Internal-Token + X-User-Id，由 PythonAgentInterceptor 统一校验）。
 * 当前只提供查询：Agent 负责政策解释与引导，不代用户提交售后单；
 * 资格结论以 /precheck 返回的 Java 规则元数据引擎结论为准。
 */
@RestController
@RequestMapping("/internal/aftersales")
public class InternalAfterSaleController {

    @Resource
    private AfterSaleService afterSaleService;

    @Resource
    private AfterSaleRuleMetadataService ruleMetadataService;

    /** Java 售后规则元数据（policy_version + 规则条件/决策/原因码），供 Python/CI 对齐检查 */
    @GetMapping("/policy-metadata")
    public Result<JsonNode> policyMetadata() {
        return Result.ok(ruleMetadataService.metadata());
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

    /**
     * 只读预检支撑（不创建售后单、不锁单、不写库）：
     * Python Agent 用订单事实跑政策规则，用 items/itemsValid/applyAmount 做商品行/数量/金额预检。
     */
    @PostMapping("/precheck")
    public Result<AfterSalePrecheckVO> precheck(@RequestBody AfterSalePrecheckDTO dto) {
        long userId = UserContext.requireUserId();
        return Result.ok(afterSaleService.precheck(userId, dto));
    }
}
