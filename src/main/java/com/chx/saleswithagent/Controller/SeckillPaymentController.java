package com.chx.saleswithagent.Controller;

import com.chx.saleswithagent.DTO.SeckillPaymentCallbackDTO;
import com.chx.saleswithagent.Result.Result;
import com.chx.saleswithagent.Service.SeckillPaymentService;
import com.chx.saleswithagent.VO.SeckillPaymentCallbackVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 秒杀支付回调入口（支付模块/支付渠道调用，不走用户 JWT）。
 *
 * 当前工程没有真实支付模块，先用 X-Payment-Token 共享密钥完成回调契约；
 * 正式接入支付渠道时应替换为渠道签名验签 + 时间戳防重放，并保留同一路由语义。
 * JWT 拦截器已在 WebMvcConfig 中排除该路径。
 */
@RestController
@RequestMapping("/api/payments")
@Slf4j
public class SeckillPaymentController {

    private final SeckillPaymentService seckillPaymentService;
    private final String callbackToken;

    public SeckillPaymentController(SeckillPaymentService seckillPaymentService,
                                    @Value("${app.payment.callback-token:}") String callbackToken) {
        this.seckillPaymentService = seckillPaymentService;
        this.callbackToken = callbackToken;
    }

    @PostMapping("/seckill/callback")
    public ResponseEntity<Result<SeckillPaymentCallbackVO>> seckillCallback(
            @RequestHeader(value = "X-Payment-Token", required = false) String token,
            @RequestBody SeckillPaymentCallbackDTO callback) {
        if (!tokenMatches(token)) {
            log.warn("秒杀支付回调鉴权失败");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Result.fail(401, "支付回调鉴权失败"));
        }
        return ResponseEntity.ok(Result.ok(seckillPaymentService.handleCallback(callback)));
    }

    /** 定长比较，避免普通字符串比较的时序差异；服务端未配置或请求缺头一律 fail-closed */
    private boolean tokenMatches(String token) {
        if (token == null || token.isBlank() || callbackToken == null || callbackToken.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                callbackToken.getBytes(StandardCharsets.UTF_8));
    }
}
