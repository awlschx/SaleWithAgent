package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.Common.TraceContext;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Repository.SupportRepository;
import com.chx.saleswithagent.VO.MessageVO;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Python Agent SSE 透传：字节级转发 POST {base_url}/agent/chat/stream。
 *
 * <p>Python 事件（start / tool / token / reset / done / error）原样透传；
 * Java 额外补两个事件，让前端能对齐落库后的真实消息：
 * <pre>
 *   event: meta       data: {"userMessage": {...}}   用户消息已落库（流开始最先发）
 *   event: persisted  data: {"reply": {...}}         助手回复已落库（在 done 之前发）
 * </pre>
 *
 * <p>落库口径与同步路径一致：一轮对话恰好落一条 user + 一条 assistant。
 * 流中途出错 / 上游没给 done 时，落兜底文案 {@link #FALLBACK}，保证刷新后历史一致。
 *
 * <p>注意两个 ThreadLocal：拦截器在请求线程写入的 {@code UserContext} 与 MDC traceId
 * 不会带进 MVC 异步线程，所以在这里捕获参数、在流线程里重新设置，结束后清理。
 */
@Slf4j
@Component
public class PythonAgentStream {

    private static final String FALLBACK = "助手暂时不可用，请稍后再试。";
    private static final String WRITE_UNCERTAIN_FALLBACK =
            "上一条操作已进入执行阶段但回答中断，结果暂不确定。为避免重复操作，系统未自动重试，"
                    + "请刷新订单/售后页面核对结果后再决定是否重新操作。";
    private static final String STREAM_PATH = "/agent/chat/stream";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    /** Python 单轮上限 300s，请求超时留余量 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(6);
    /** 流式任务租约续期间隔（任务租约默认 180s，续期间隔必须显著小于租约） */
    private static final long LEASE_RENEW_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(20);
    private static final ScheduledExecutorService IDLE_WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-idle-watchdog");
        t.setDaemon(true);
        return t;
    });

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String internalToken;
    private final ObjectMapper objectMapper;
    private final SupportRepository supportRepository;
    private double idleTimeoutSeconds = 45;

    @Value("${app.agent.stream.idle-timeout-seconds:45}")
    private double configuredIdleTimeoutSeconds = 45;

    @org.springframework.beans.factory.annotation.Autowired
    public PythonAgentStream(@Value("${app.agent.base_url}") String baseUrl,
                             @Value("${app.internal.token:}") String internalToken,
                             ObjectMapper objectMapper,
                             SupportRepository supportRepository) {
        this(baseUrl, internalToken, objectMapper, supportRepository, HttpClient.newBuilder()
                // 必须钉死 HTTP/1.1：JDK HttpClient 默认 HTTP/2，对 http:// 会先发 h2c 升级头
                // （Upgrade: h2c / Connection: Upgrade），uvicorn 只支持 HTTP/1.1，升级请求会让它读不到 body，
                // FastAPI 因此报 422 "body: Field required"。同步路径用 RestClient 走 1.1 所以没踩过。
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build(), 45);
    }

    PythonAgentStream(String baseUrl, ObjectMapper objectMapper, SupportRepository supportRepository) {
        this(baseUrl, "", objectMapper, supportRepository);
    }

    PythonAgentStream(String baseUrl, ObjectMapper objectMapper, SupportRepository repository, HttpClient client) {
        this(baseUrl, "", objectMapper, repository, client, 45);
    }

    PythonAgentStream(String baseUrl, ObjectMapper objectMapper, SupportRepository repository,
                      HttpClient client, double idleTimeoutSeconds) {
        this(baseUrl, "", objectMapper, repository, client, idleTimeoutSeconds);
    }

    PythonAgentStream(String baseUrl, String internalToken, ObjectMapper objectMapper, SupportRepository repository,
                      HttpClient client, double idleTimeoutSeconds) {
        this.baseUrl = baseUrl;
        this.internalToken = internalToken == null ? "" : internalToken;
        this.objectMapper = objectMapper;
        this.supportRepository = repository;
        this.httpClient = client;
        this.idleTimeoutSeconds = idleTimeoutSeconds;
        this.configuredIdleTimeoutSeconds = idleTimeoutSeconds;
    }

    /**
     * 创建一个 SSE 流式响应体。
     *
     * @param userMessageId 刚落库的用户消息 id（Python 用它做 beforeMessageId 取历史）
     */
    public StreamingResponseBody stream(int conversationId,
                                        MessageVO userMessage,
                                        long userMessageId,
                                        String message,
                                        long userId) {
        return stream(conversationId, userMessage, userMessageId, message, userId, null, null);
    }

    /**
     * @param taskId 客服轮次任务 id（null 表示兼容旧路径/单测）
     * @param leaseToken 轮次任务租约令牌；流执行期间定期续租，租约丢失时拒绝落库
     */
    public StreamingResponseBody stream(int conversationId,
                                        MessageVO userMessage,
                                        long userMessageId,
                                        String message,
                                        long userId,
                                        Long taskId,
                                        String leaseToken) {
        String traceId = MDC.get(TraceContext.MDC_KEY);
        return output -> {
            try (TraceContext.Scope ignored = TraceContext.withTraceId(traceId)) {
                UserContext.setUserId(userId);
                try {
                    relay(conversationId, userMessage, userMessageId, message, userId,
                            taskId, leaseToken, output);
                } finally {
                    UserContext.clear();
                }
            }
        };
    }

    public StreamingResponseBody replay(MessageVO user, MessageVO reply) {
        return output -> {
            SseSink sink = new SseSink(output, objectMapper);
            sink.event("meta", Map.of("userMessage", user));
            if (reply == null) {
                sink.event("done", Map.of("status", "AWAITING_REPLY"));
            } else {
                sink.event("persisted", Map.of("reply", reply));
                sink.event("done", Map.of("status", "SENT", "content", reply.getContent()));
            }
        };
    }

    private void relay(int conversationId,
                       MessageVO userMessage,
                       long currentMessageId,
                       String message,
                       long userId,
                       Long taskId,
                       String leaseToken,
                       OutputStream output) {
        SseSink sink = new SseSink(output, objectMapper);
        sink.event("meta", Map.of("userMessage", userMessage));

        boolean doneSeen = false;
        boolean errorSeen = false;
        boolean writeStarted = false;
        String failureDetail = "stream_interrupted";

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("message", message);
            payload.put("conversationId", conversationId);
            payload.put("currentMessageId", currentMessageId);
            payload.put("userId", userId);
            String body = objectMapper.writeValueAsString(payload);

            HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(URI.create(baseUrl + STREAM_PATH))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .header("X-Internal-Token", internalToken);
            // 跨服务 traceId：把当前 Java 网关请求的 traceId 传给 Python，Python 会继续透传给 /internal 调用
            String traceId = MDC.get(TraceContext.MDC_KEY);
            if (traceId != null && !traceId.isBlank()) {
                requestBuilder.header(TraceContext.HEADER, traceId);
            }
            HttpRequest request = requestBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();

            long upstreamStart = System.nanoTime();
            HttpResponse<InputStream> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (traceId != null && traceId.startsWith("bench-")) {
                log.info("BENCH_UPSTREAM trace={} status={} duration_ms={}", traceId,
                        response.statusCode(), (System.nanoTime() - upstreamStart) / 1_000_000.0);
            }

            if (response.statusCode() != 200) {
                String errorBody = "";
                try (InputStream err = response.body()) {
                    errorBody = new String(err.readNBytes(2048), StandardCharsets.UTF_8);
                } catch (Exception ignore) {
                    // 读不到错误体不影响主流程
                }
                log.warn("python stream non-200 status={} conversationId={} body={}",
                        response.statusCode(), conversationId, errorBody);
                throw new IOException("python stream status " + response.statusCode());
            }

            InputStream bodyStream = response.body();
            AtomicLong lastActivity = new AtomicLong(System.nanoTime());
            AtomicBoolean idleClosed = new AtomicBoolean(false);
            ScheduledFuture<?> idleWatchdog = startIdleWatchdog(conversationId, bodyStream, lastActivity, idleClosed);
            long lastLeaseRenewal = System.nanoTime();
            try (InputStream in = bodyStream;
                 BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                List<String> lines = new ArrayList<>();
                StringBuilder data = new StringBuilder();
                String event = null;
                String line;
                while ((line = reader.readLine()) != null) {
                    lastActivity.set(System.nanoTime());
                    if (taskId != null && System.nanoTime() - lastLeaseRenewal >= LEASE_RENEW_INTERVAL_NANOS) {
                        lastLeaseRenewal = System.nanoTime();
                        if (!supportRepository.renewTaskLease(taskId, leaseToken)) {
                            throw new IOException("support task lease lost");
                        }
                    }
                    if (line.isEmpty()) {
                        // 一帧结束（空行分隔）：先处理再转发
                        if (!lines.isEmpty()) {
                            String raw = String.join("\n", lines) + "\n\n";
                            String frameEvent = event == null ? "message" : event;
                            String frameData = data.toString();
                            if ("done".equals(frameEvent)) {
                                doneSeen = true;
                                removeApprovalCardIfPresent(conversationId, userId, frameData);
                                MessageVO reply = persistReply(conversationId, userMessage, contentOf(frameData),
                                        extraOf(frameData), taskId, leaseToken);
                                if (reply != null) {
                                    sink.event("persisted", Map.of("reply", reply));
                                }
                                sink.raw(raw);
                            } else {
                                if ("error".equals(frameEvent)) {
                                    errorSeen = true;
                                }
                                if ("tool".equals(frameEvent) && taskId != null) {
                                    if (markWriteStartedIfNeeded(taskId, leaseToken, frameData)) {
                                        writeStarted = true;
                                    }
                                }
                                sink.raw(raw);
                            }
                        }
                        lines.clear();
                        data.setLength(0);
                        event = null;
                        continue;
                    }
                    lines.add(line);
                    if (line.startsWith("event:")) {
                        event = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        if (data.length() > 0) {
                            data.append('\n');
                        }
                        String value = line.substring(5);
                        if (value.startsWith(" ")) {
                            value = value.substring(1);
                        }
                        data.append(value);
                    }
                    // 以 ':' 开头的注释行（心跳 ping）没有 event/data，整帧原样转发即可
                }
            } finally {
                if (idleWatchdog != null) {
                    idleWatchdog.cancel(false);
                }
                idleClosed.set(true);
            }

            if (!doneSeen) {
                // 上游提前结束（error 或断流）：保证历史里也有一条 assistant 回复，且任务状态准确记录失败/待核对
                if (!errorSeen) {
                    sink.event("error", Map.of("message", "回答中断，请重试"));
                }
                failureDetail = idleClosed.get() && !errorSeen
                        ? "stream_idle_timeout"
                        : (errorSeen ? "upstream_error_frame" : "upstream_closed_without_done");
                persistFallback(conversationId, userMessage, sink, taskId, leaseToken, writeStarted, failureDetail);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("python stream interrupted conversationId={}", conversationId, e);
            failGracefully(conversationId, userMessage, doneSeen, errorSeen, sink, taskId, leaseToken,
                    writeStarted, "stream_interrupted");
        } catch (Exception e) {
            log.error("python stream failed conversationId={}", conversationId, e);
            failGracefully(conversationId, userMessage, doneSeen, errorSeen, sink, taskId, leaseToken,
                    writeStarted, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private ScheduledFuture<?> startIdleWatchdog(int conversationId, InputStream bodyStream,
                                                  AtomicLong lastActivity, AtomicBoolean idleClosed) {
        double timeoutSeconds = configuredIdleTimeoutSeconds > 0
                ? configuredIdleTimeoutSeconds : idleTimeoutSeconds;
        if (timeoutSeconds <= 0) {
            return null;
        }
        long timeoutNanos = (long) (timeoutSeconds * 1_000_000_000L);
        long intervalMillis = Math.max(100, Math.min(1000, (long) (timeoutSeconds * 500)));
        return IDLE_WATCHDOG.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - lastActivity.get() >= timeoutNanos && idleClosed.compareAndSet(false, true)) {
                log.warn("python stream idle timeout conversationId={} idleSeconds={}",
                        conversationId, timeoutSeconds);
                try {
                    bodyStream.close();
                } catch (Exception ignored) {
                    // 关闭读流失败不影响兜底落库
                }
            }
        }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    private boolean markWriteStartedIfNeeded(long taskId, String leaseToken, String frameData) {
        try {
            JsonNode node = objectMapper.readTree(frameData);
            String name = node.path("name").asText("");
            if (!name.startsWith("write:")) {
                return false;
            }
            String action = name.substring("write:".length());
            String actionId = node.path("action_id").asText("");
            boolean marked = supportRepository.markTaskWriteStarted(taskId, leaseToken, action,
                    actionId.isBlank() ? null : actionId);
            if (!marked) {
                log.warn("mark support task write started failed taskId={} action={}", taskId, action);
            }
            return true;
        } catch (Exception e) {
            log.debug("parse write tool event failed: {}", e.toString());
            return false;
        }
    }

    private void failGracefully(int conversationId, MessageVO userMessage, boolean doneSeen, boolean errorSeen,
                                SseSink sink, Long taskId, String leaseToken,
                                boolean writeStarted, String failureDetail) {
        if (doneSeen) {
            return;
        }
        if (!errorSeen) {
            sink.event("error", Map.of("message", "回答中断，请重试"));
        }
        persistFallback(conversationId, userMessage, sink, taskId, leaseToken, writeStarted, failureDetail);
    }

    private void persistFallback(int conversationId, MessageVO userMessage, SseSink sink,
                                 Long taskId, String leaseToken, boolean writeStarted, String failureDetail) {
        String content = writeStarted ? WRITE_UNCERTAIN_FALLBACK : FALLBACK;
        String finalStatus = writeStarted ? "NEEDS_REVIEW" : "FAILED";
        String detail = writeStarted ? "write_stream_interrupted:" + failureDetail : failureDetail;
        MessageVO reply = persistTaskFallback(conversationId, userMessage, content, taskId, leaseToken,
                finalStatus, detail);
        if (reply != null) {
            sink.event("persisted", Map.of("reply", reply));
        }
    }

    private MessageVO persistTaskFallback(int conversationId, MessageVO userMessage, String content,
                                          Long taskId, String leaseToken, String finalStatus, String detail) {
        try {
            if (taskId != null && leaseToken != null) {
                return supportRepository.completeTaskTurn(conversationId, userMessage.getId(), content,
                        null, taskId, leaseToken, finalStatus, detail);
            }
            return persistReply(conversationId, userMessage, content, null, null, null);
        } catch (Exception e) {
            log.error("persist fallback failed conversationId={} taskId={} status={}",
                    conversationId, taskId, finalStatus, e);
            return null;
        }
    }

    private MessageVO persistReply(int conversationId, MessageVO userMessage, String content, String extraJson,
                                   Long taskId, String leaseToken) {
        try {
            if (taskId != null && leaseToken != null) {
                return supportRepository.completeTurn(conversationId, userMessage.getId(), content,
                        extraJson, taskId, leaseToken);
            }
            if (userMessage.getExtra() != null && userMessage.getExtra().has("clientMessageId")) {
                return supportRepository.completeTurn(conversationId, userMessage.getId(), content, extraJson);
            }
            if (extraJson != null && !extraJson.isBlank()) {
                return supportRepository.insertReply(conversationId, content, "assistant", extraJson);
            }
            return supportRepository.insertReply(conversationId, content, "assistant");
        } catch (Exception e) {
            log.error("persist reply failed conversationId={} taskId={}", conversationId, taskId, e);
            return null;
        }
    }

    /**
     * 从 Python done 帧提取持久化元数据：
     * - ui_action：UI 操作卡片（打开业务界面）；
     * - approval：Tier B 写动作待确认卡片（仅 status=pending 的 action_write 落库到该助手消息）。
     * 无元数据/非 JSON/解析失败返回 null，不影响正常回复落库。
     */
    private String extraOf(String data) {
        if (data == null || data.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(data);
            ObjectNode extra = objectMapper.createObjectNode();
            JsonNode action = node.get("ui_action");
            if (action != null && !action.isNull() && !action.isEmpty()) {
                extra.set("ui_action", action);
            }
            JsonNode approval = node.get("approval");
            if (approval != null && !approval.isNull()
                    && "action_write".equals(approval.path("kind").asText())
                    && "pending".equals(approval.path("status").asText())) {
                extra.set("approval", approval);
            }
            if (extra.isEmpty()) {
                return null;
            }
            return objectMapper.writeValueAsString(extra);
        } catch (Exception e) {
            log.warn("parse done extra failed: {}", e.toString());
            return null;
        }
    }

    /**
     * 用户确认/取消后，Python done 帧带 approval_resolution：
     * 只从原审批提示消息的 extra 中移除 approval 卡片，保留 Agent 回复正文；
     * 前端也会在 approval_resolved 事件时移除本地卡片；任一侧先完成移除都视为幂等成功。
     */
    private void removeApprovalCardIfPresent(int conversationId, long userId, String data) {
        if (data == null || data.isBlank()) {
            return;
        }
        try {
            JsonNode node = objectMapper.readTree(data);
            JsonNode resolution = node.get("approval_resolution");
            if (resolution == null || resolution.isNull()) {
                return;
            }
            String id = resolution.path("id").asText("");
            String status = resolution.path("status").asText("");
            if (!id.isBlank() && !status.isBlank()) {
                boolean ok = supportRepository.removeApprovalCardMessage(conversationId, userId, id);
                if (!ok) {
                    log.info("approval card already removed or not found conversationId={} approvalId={} status={}",
                            conversationId, id, status);
                }
            }
        } catch (Exception e) {
            log.warn("remove approval card failed conversationId={}: {}", conversationId, e.toString());
        }
    }

    private String contentOf(String data) {
        if (data == null || data.isBlank()) {
            return "";
        }
        try {
            JsonNode node = objectMapper.readTree(data);
            return node.path("content").asText("");
        } catch (Exception e) {
            log.warn("parse done frame failed: {}", e.toString());
            return "";
        }
    }

    /**
     * SSE 写出口：客户端断开（IOException）只标记 dead 不再写，
     * 但不打断上游读取 —— 继续读到 done 把回复落库，刷新后历史才完整。
     */
    private static final class SseSink {

        private final OutputStream out;
        private final ObjectMapper objectMapper;
        private boolean dead;

        private SseSink(OutputStream out, ObjectMapper objectMapper) {
            this.out = out;
            this.objectMapper = objectMapper;
        }

        private void event(String name, Object payload) {
            try {
                String json = objectMapper.writeValueAsString(payload);
                write("event: " + name + "\ndata: " + json + "\n\n");
            } catch (Exception e) {
                log.warn("sse encode failed event={}", name, e);
            }
        }

        private void raw(String frame) {
            write(frame);
        }

        private void write(String text) {
            if (dead) {
                return;
            }
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                dead = true;
                log.info("sse client gone: {}", e.getMessage());
            }
        }
    }
}
