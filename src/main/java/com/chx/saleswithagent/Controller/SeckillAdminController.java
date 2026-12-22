package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.SeckillActivityCreateDTO;
import com.chx.saleswithagent.DTO.SeckillAdminActionDTO;
import com.chx.saleswithagent.DTO.SeckillResolveDiffDTO;
import com.chx.saleswithagent.DTO.SeckillStockAdjustDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.SeckillAdminService;
import com.chx.saleswithagent.Service.SeckillMonitorService;
import com.chx.saleswithagent.Service.SeckillReconcileService;
import com.chx.saleswithagent.VO.SeckillActivityAdminVO;
import com.chx.saleswithagent.VO.SeckillMonitorOverviewVO;
import com.chx.saleswithagent.VO.SeckillReconcileDiffVO;
import com.chx.saleswithagent.VO.SeckillReconcileResultVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 秒杀管理接口（需要独立管理员账号 JWT，typ=ADMIN；由 AdminAuthenticationInterceptor 校验）。
 *
 * 每个写操作都带 requestId，作为 seckill_admin_audit.request_id 幂等键；
 * 对账不一致只会冻结活动并生成差异，不会自动修库存；人工处理后先 resolve 差异，再单独 unfreeze。
 */
@RestController
@RequestMapping("/api/admin/seckill")
@Slf4j
public class SeckillAdminController {

    @Resource
    private SeckillAdminService seckillAdminService;

    @Resource
    private SeckillReconcileService seckillReconcileService;

    @Resource
    private SeckillMonitorService seckillMonitorService;

    /** 秒杀指标告警面板数据：DB 计数 + Micrometer 计数器 + 当前告警 */
    @GetMapping("/monitor/overview")
    @RequireAdminPermission(AdminPermission.DASHBOARD_VIEW)
    public Result<SeckillMonitorOverviewVO> monitorOverview() {
        return Result.ok(seckillMonitorService.overview());
    }

    @PostMapping("/activities")
    @RequireAdminPermission(AdminPermission.ACTIVITY_MANAGE)
    public Result<SeckillActivityAdminVO> createActivity(@RequestBody SeckillActivityCreateDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(seckillAdminService.createActivity(dto, operatorId));
    }

    /** 管理端活动列表：分页 + 状态/名称筛选（列表不读取 Redis 活动池库存，详情页按需读取） */
    @GetMapping("/activities")
    @RequireAdminPermission(AdminPermission.ACTIVITY_VIEW)
    public Result<PageResult<SeckillActivityAdminVO>> listActivities(
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "10") int size,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword) {
        return Result.ok(seckillAdminService.listActivities(page, size, status, keyword));
    }

    @GetMapping("/activities/{activityId}")
    @RequireAdminPermission(AdminPermission.ACTIVITY_VIEW)
    public Result<SeckillActivityAdminVO> getActivity(@PathVariable long activityId) {
        return Result.ok(seckillAdminService.getActivity(activityId));
    }

    @PostMapping("/activities/{activityId}/freeze")
    @RequireAdminPermission(AdminPermission.ACTIVITY_MANAGE)
    public Result<SeckillActivityAdminVO> freezeActivity(@PathVariable long activityId,
                                                         @RequestBody(required = false) SeckillAdminActionDTO dto) {
        long operatorId = UserContext.requireUserId();
        String requestId = dto == null ? null : dto.getRequestId();
        return Result.ok(seckillAdminService.freezeActivity(activityId, requestId, operatorId));
    }

    @PostMapping("/activities/{activityId}/unfreeze")
    @RequireAdminPermission(AdminPermission.ACTIVITY_MANAGE)
    public Result<SeckillActivityAdminVO> unfreezeActivity(@PathVariable long activityId,
                                                           @RequestBody(required = false) SeckillAdminActionDTO dto) {
        long operatorId = UserContext.requireUserId();
        String requestId = dto == null ? null : dto.getRequestId();
        return Result.ok(seckillAdminService.unfreezeActivity(activityId, requestId, operatorId));
    }

    @PostMapping("/activities/{activityId}/end")
    @RequireAdminPermission(AdminPermission.ACTIVITY_MANAGE)
    public Result<SeckillActivityAdminVO> endActivity(@PathVariable long activityId,
                                                      @RequestBody(required = false) SeckillAdminActionDTO dto) {
        long operatorId = UserContext.requireUserId();
        String requestId = dto == null ? null : dto.getRequestId();
        return Result.ok(seckillAdminService.endActivity(activityId, requestId, operatorId));
    }

    @PostMapping("/activities/{activityId}/products/{productId}/stock/adjust")
    @RequireAdminPermission(AdminPermission.ACTIVITY_MANAGE)
    public Result<SeckillActivityAdminVO> adjustStock(@PathVariable long activityId,
                                                      @PathVariable long productId,
                                                      @RequestBody SeckillStockAdjustDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(seckillAdminService.adjustStock(activityId, productId, dto, operatorId));
    }

    @PostMapping("/reconcile/activities/{activityId}")
    @RequireAdminPermission(AdminPermission.RECONCILE_MANAGE)
    public Result<SeckillReconcileResultVO> reconcileActivity(@PathVariable long activityId) {
        return Result.ok(seckillReconcileService.reconcileActivity(activityId));
    }

    @GetMapping("/reconcile/diffs")
    @RequireAdminPermission(AdminPermission.RECONCILE_VIEW)
    public Result<List<SeckillReconcileDiffVO>> listDiffs(
            @RequestParam(required = false, defaultValue = "OPEN") String status,
            @RequestParam(required = false, defaultValue = "100") int limit) {
        return Result.ok(seckillReconcileService.listDiffs(status, limit));
    }

    @PostMapping("/reconcile/diffs/{diffId}/resolve")
    @RequireAdminPermission(AdminPermission.RECONCILE_MANAGE)
    public Result<SeckillReconcileDiffVO> resolveDiff(@PathVariable long diffId,
                                                      @RequestBody SeckillResolveDiffDTO dto) {
        long operatorId = UserContext.requireUserId();
        return Result.ok(seckillReconcileService.resolveDiff(diffId, dto, operatorId));
    }
}
