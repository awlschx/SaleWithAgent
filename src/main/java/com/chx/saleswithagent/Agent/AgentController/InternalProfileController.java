package com.chx.saleswithagent.Agent.AgentController;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.UserProfilePreferenceRequest;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.UserProfileService;
import com.chx.saleswithagent.VO.UserProfileVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/**
 * Python Agent 画像内部接口（仅内部鉴权；画像主数据在 Java/MySQL）。
 */
@RestController
@Slf4j
@RequestMapping("/internal/profile")
public class InternalProfileController {

    @Resource
    private UserProfileService userProfileService;

    @GetMapping
    public Result<UserProfileVO> getProfile() {
        long userId = UserContext.requireUserId();
        return Result.ok(userProfileService.getProfile(userId));
    }

    @PostMapping("/preferences")
    public Result<UserProfileVO> savePreferences(@RequestBody UserProfilePreferenceRequest request) {
        long userId = UserContext.requireUserId();
        return Result.ok(userProfileService.recordExplicitPreferences(userId, request));
    }

    @PostMapping("/clear")
    public Result<Boolean> clearProfile() {
        long userId = UserContext.requireUserId();
        return Result.ok(userProfileService.clearProfile(userId));
    }
}
