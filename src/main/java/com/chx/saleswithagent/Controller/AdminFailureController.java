package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.SeckillAdminActionDTO;
import com.chx.saleswithagent.Repository.FailureEventRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.FailureRecoveryService;
import com.chx.saleswithagent.VO.FailureEventVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 死信恢复管理接口：查询失败事件、一致性校验、人工重放、重放审计。
 * 所有写操作需要 ALERT_MANAGE；requestId 作为重放幂等键。
 */
@RestController
@RequestMapping("/api/admin/failures")
public class AdminFailureController {

    @Resource
    private FailureRecoveryService failureRecoveryService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.DASHBOARD_VIEW)
    public Result<PageResult<FailureEventVO>> list(
            @RequestParam(required = false, defaultValue = "OPEN") String status,
            @RequestParam(required = false) String source,
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "20") int size) {
        return Result.ok(failureRecoveryService.list(status, source, page, size));
    }

    @GetMapping("/{id}/consistency")
    @RequireAdminPermission(AdminPermission.DASHBOARD_VIEW)
    public Result<FailureEventVO> consistency(@PathVariable long id) {
        return Result.ok(failureRecoveryService.consistency(id));
    }

    @GetMapping("/{id}/audits")
    @RequireAdminPermission(AdminPermission.DASHBOARD_VIEW)
    public Result<List<FailureEventRepository.ReplayAudit>> audits(@PathVariable long id) {
        return Result.ok(failureRecoveryService.audits(id));
    }

    @PostMapping("/{id}/replay")
    @RequireAdminPermission(AdminPermission.ALERT_MANAGE)
    public Result<FailureEventVO> replay(@PathVariable long id,
                                         @RequestBody(required = false) SeckillAdminActionDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(failureRecoveryService.replay(id, operatorId,
                dto == null ? null : dto.getRequestId()));
    }
}
