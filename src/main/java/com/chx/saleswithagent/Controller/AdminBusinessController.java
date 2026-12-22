package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Security.AdminPermission;
import com.chx.saleswithagent.Security.RequireAdminPermission;
import com.chx.saleswithagent.Service.AdminBusinessService;
import com.chx.saleswithagent.VO.AdminBusinessOverviewVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 业务经营看板（所有具备概览权限的角色可查看） */
@RestController
@RequestMapping("/api/admin/business")
public class AdminBusinessController {

    @Resource
    private AdminBusinessService adminBusinessService;

    @GetMapping("/overview")
    @RequireAdminPermission(AdminPermission.DASHBOARD_VIEW)
    public Result<AdminBusinessOverviewVO> overview(
            @RequestParam(required = false, defaultValue = "7") int days) {
        return Result.ok(adminBusinessService.overview(days));
    }
}
