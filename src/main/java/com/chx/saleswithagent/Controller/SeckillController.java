package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.SeckillSubmitDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.SeckillAdmissionService;
import com.chx.saleswithagent.Service.SeckillCatalogService;
import com.chx.saleswithagent.Service.SeckillResultService;
import com.chx.saleswithagent.VO.SeckillActivityVO;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 秒杀用户端入口（需要登录，/api/** 由 JwtAuthenticationInterceptor 校验）：
 * 活动展示、资格受理、资格结果查询（前端提交后轮询/手动复查）。
 */
@RestController
@RequestMapping("/api/seckill")
@Slf4j
public class SeckillController {

    @Resource
    private SeckillAdmissionService seckillAdmissionService;

    @Resource
    private SeckillCatalogService seckillCatalogService;

    @Resource
    private SeckillResultService seckillResultService;

    /** 当前未结束的秒杀活动及商品（活动池库存 best-effort 展示） */
    @GetMapping("/activities")
    public Result<List<SeckillActivityVO>> activities() {
        return Result.ok(seckillCatalogService.listOpenActivities());
    }

    /** 资格结果查询：DB 资格为权威；未落库时用 Redis 在途状态确认当前用户处理中 */
    @GetMapping("/activities/{activityId}/products/{productId}/qualifications/{qualificationId}")
    public Result<SeckillSubmitVO> result(@PathVariable long activityId,
                                          @PathVariable long productId,
                                          @PathVariable String qualificationId) {
        long userId = UserContext.requireUserId();
        return Result.ok(seckillResultService.queryResult(activityId, productId, qualificationId, userId));
    }

    @PostMapping("/activities/{activityId}/products/{productId}/orders")
    public Result<SeckillSubmitVO> submit(@PathVariable long activityId,
                                          @PathVariable long productId,
                                          @RequestBody(required = false) SeckillSubmitDTO body) {
        long userId = UserContext.requireUserId();
        Long addressId = body == null ? null : body.getAddressId();
        return Result.ok(seckillAdmissionService.submit(activityId, productId, userId, addressId));
    }
}
