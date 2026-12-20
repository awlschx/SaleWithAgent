package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.SeckillSubmitDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.SeckillAdmissionService;
import com.chx.saleswithagent.VO.SeckillSubmitVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 秒杀提交入口（需要登录，/api/** 由 JwtAuthenticationInterceptor 校验）。
 *
 * 当前只实现受理接口：返回 PROCESSING / SUCCESS（已有成功订单）/ DUPLICATE_CLICK / FAILED。
 * 结果查询与活动展示接口在后续前端联调步骤补齐。
 */
@RestController
@RequestMapping("/api/seckill")
@Slf4j
public class SeckillController {

    @Resource
    private SeckillAdmissionService seckillAdmissionService;

    @PostMapping("/activities/{activityId}/products/{productId}/orders")
    public Result<SeckillSubmitVO> submit(@PathVariable long activityId,
                                          @PathVariable long productId,
                                          @RequestBody(required = false) SeckillSubmitDTO body) {
        long userId = UserContext.requireUserId();
        Long addressId = body == null ? null : body.getAddressId();
        return Result.ok(seckillAdmissionService.submit(activityId, productId, userId, addressId));
    }
}
