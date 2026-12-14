package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.DTO.MessageRequest;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.SupportService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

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

    /*
    *发送消息（SSE 流式）：Python 事件 start/tool/token/reset/done/error 原样透传，
    *Java 额外补 meta（用户消息已落库）与 persisted（助手回复已落库）。
     */
    @PostMapping(value = "/conversations/{id}/messages/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> sendMessageStream(@PathVariable int id,
                                                                   @RequestBody MessageRequest messageRequest) {
        StreamingResponseBody body = supportService.sendMessageStream(id, messageRequest.getContent());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/event-stream;charset=UTF-8"))
                .header("Cache-Control", "no-cache, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(body);
    }
}
