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

    @PostMapping("/conversations")
    public Result createConversation() {
        return Result.ok(supportService.createConversation());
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
    public Result sendMessage(@PathVariable int id, @RequestBody MessageRequest messageRequest,
                              @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return Result.ok(supportService.sendMessage(id, messageRequest.getContent(),
                messageKey(messageRequest, key), messageRequest.getApprovalId()));
    }

    /*
     * 操作卡片完成后移除卡片本身：只去掉当前用户会话中助手消息 extra 的 ui_action/approval，
     * 保留 Agent 回复正文；跨用户/跨会话拒绝。
     */
    @DeleteMapping("/conversations/{conversationId}/messages/{messageId}/card")
    public Result retireOperationCard(@PathVariable int conversationId, @PathVariable long messageId) {
        return Result.ok(supportService.retireOperationCard(conversationId, messageId));
    }

    /*
    *发送消息（SSE 流式）：Python 事件 start/tool/token/reset/done/error 原样透传，
    *Java 额外补 meta（用户消息已落库）与 persisted（助手回复已落库）。
     */
    @PostMapping(value = "/conversations/{id}/messages/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> sendMessageStream(@PathVariable int id,
                                                                   @RequestBody MessageRequest messageRequest,
                                                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        StreamingResponseBody body = supportService.sendMessageStream(id, messageRequest.getContent(),
                messageKey(messageRequest, key), messageRequest.getApprovalId());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/event-stream;charset=UTF-8"))
                .header("Cache-Control", "no-cache, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(body);
    }

    private String messageKey(MessageRequest request, String header) {
        String key = request.getClientMessageId();
        return key == null || key.isBlank() ? header : key;
    }
}
