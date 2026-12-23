package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.ReportDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.ReportService;
import com.chx.saleswithagent.VO.ReportVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 举报中心提交入口：POST /api/reports，与前端 api.js submitReport 对应。
 * 路径不在 JWT 白名单内，必须登录；userId 从 UserContext 获取。
 */
@RestController
@RequestMapping("/api/reports")
public class ReportController {

    @Resource
    private ReportService reportService;

    @PostMapping
    public Result<ReportVO> submitReport(@RequestBody ReportDTO dto) {
        long userId = UserContext.requireUserId();
        return Result.ok(reportService.submitReport(userId, dto));
    }
}
