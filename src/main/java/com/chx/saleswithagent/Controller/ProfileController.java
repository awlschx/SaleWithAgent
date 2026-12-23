package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Agent.AgentService.SemanticMemoryClient;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.UserProfileService;
import com.chx.saleswithagent.VO.UserProfileVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户侧画像查看/清除接口（JWT 鉴权，仅操作当前登录用户）。
 * 方案 B 治理：默认可生成长期画像，但提供清除能力；清除只删画像与行为统计，不删订单/评价等源数据。
 */
@RestController
@RequestMapping("/api/profile")
public class ProfileController {

    @Resource
    private UserProfileService userProfileService;
    @Resource
    private SemanticMemoryClient semanticMemoryClient;

    @GetMapping
    public Result<UserProfileVO> getProfile() {
        return Result.ok(userProfileService.getProfile(UserContext.requireUserId()));
    }

    @DeleteMapping
    public Result<Boolean> clearProfile() {
        long userId = UserContext.requireUserId();
        boolean cleared = userProfileService.clearProfile(userId);
        semanticMemoryClient.clearUserMemories(userId);
        return Result.ok(cleared);
    }
}
