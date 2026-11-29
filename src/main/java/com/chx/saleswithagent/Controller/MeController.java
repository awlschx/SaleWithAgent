package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.MeService;
import com.chx.saleswithagent.VO.MeSummaryVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/*
*「我的」相关汇总
*
*/
@Slf4j
@RestController
@RequestMapping("/api/me")
public class MeController {

    @Resource
    private MeService meService;

    /*
    *订单数、地址数、可用券数，首页右侧卡片用
     */
    @GetMapping("/summary")
    public Result<MeSummaryVO> summary(){
        Long userId = UserContext.getUserId();
        return Result.ok(meService.summary(userId));
    }
}
