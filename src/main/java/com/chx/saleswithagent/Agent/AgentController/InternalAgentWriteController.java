package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Agent.AgentService.InternalWriteService;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.Result;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Python Agent 写桥接入口（仅内部鉴权，PythonAgentInterceptor 校验 X-Internal-Token + X-User-Id）。
 *
 * 只开放注册的 Tier A（低风险直写）与 Tier B（二次确认后写）动作；
 * 支付/下单/确认收货/秒杀等 Tier C 动作不在此控制器中实现。
 */
@RestController
@Slf4j
@RequestMapping("/internal/agent/writes")
public class InternalAgentWriteController {

    @Resource
    private InternalWriteService internalWriteService;

    @PostMapping("/{action}")
    public Result<Map<String, Object>> write(
            @PathVariable String action,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) Map<String, Object> params) {
        long userId = UserContext.requireUserId();
        Map<String, Object> result = internalWriteService.execute(userId, action, params, idempotencyKey);
        return Result.ok(result);
    }
}
