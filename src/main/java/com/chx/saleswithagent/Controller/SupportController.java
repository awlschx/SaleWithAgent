package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.DTO.MessageRequest;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.SupportService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

@RestController
@Slf4j
@RequestMapping("/api/support")
public class SupportController {
    @Resource
    private SupportService supportService;


    /*
    *获取会话列表
     */
    @GetMapping("/conversations")
    public Result getConversations(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
            return Result.ok(supportService.getConversations(page,size));
    }

    /*
    *获取会话的具体消息
     */
    @GetMapping("/conversations/{conversationId}/messages")
    public Result getMessages(@PathVariable int conversationId,
                              @RequestParam int limit,
                              @RequestParam(required = false) Long cursor){
        return Result.ok(supportService.getMessages(conversationId,limit,cursor));
    }
    /*
    *发送消息
     */
    @PostMapping("/conversations/{id}/messages")
    public Result sendMessage(@PathVariable int id, @RequestBody MessageRequest  messageRequest){
        return Result.ok(supportService.sendMessage(id,messageRequest.getContent()));
    }
}
