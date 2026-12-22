package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.AlertAckDTO;
import com.chx.saleswithagent.DTO.AlertSilenceDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.SeckillAlertService;
import com.chx.saleswithagent.VO.SeckillAlertVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 告警历史与确认/静默（查看所有有概览权限的角色，确认/静默仅 SUPER_ADMIN/OPERATOR） */
@RestController
@RequestMapping("/api/admin/alerts")
public class AdminAlertController {

    @Resource
    private SeckillAlertService seckillAlertService;

    @GetMapping
    @RequireAdminPermission(AdminPermission.DASHBOARD_VIEW)
    public Result<PageResult<SeckillAlertVO>> list(
            @RequestParam(required = false, defaultValue = "ALL") String status,
            @RequestParam(required = false, defaultValue = "30") int days,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "10") int size) {
        return Result.ok(seckillAlertService.list(status, days, keyword, page, size));
    }

    @PostMapping("/{id}/ack")
    @RequireAdminPermission(AdminPermission.ALERT_MANAGE)
    public Result<SeckillAlertVO> ack(@PathVariable long id,
                                      @RequestBody(required = false) AlertAckDTO dto) {
        return Result.ok(seckillAlertService.ack(id, UserContext.requireUserId(),
                dto == null ? null : dto.getNote()));
    }

    @PostMapping("/{id}/silence")
    @RequireAdminPermission(AdminPermission.ALERT_MANAGE)
    public Result<SeckillAlertVO> silence(@PathVariable long id,
                                          @RequestBody AlertSilenceDTO dto) {
        return Result.ok(seckillAlertService.silence(id, UserContext.requireUserId(),
                dto == null ? null : dto.getMinutes(), dto == null ? null : dto.getReason()));
    }
}
