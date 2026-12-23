package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.DTO.FeedbackDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.FeedbackService;
import com.chx.saleswithagent.VO.FeedbackVO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 意见反馈提交入口：POST /api/feedback，与前端 api.js submitFeedback 对应。
 * 路径不在 JWT 白名单内，必须登录；userId 从 UserContext 获取。
 */
@RestController
@RequestMapping("/api/feedback")
public class FeedbackController {

    @Resource
    private FeedbackService feedbackService;

    @PostMapping
    public Result<FeedbackVO> submitFeedback(@RequestBody FeedbackDTO dto) {
        long userId = UserContext.requireUserId();
        return Result.ok(feedbackService.submitFeedback(userId, dto));
    }
}
