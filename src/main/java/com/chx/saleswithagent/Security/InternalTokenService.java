package com.chx.saleswithagent.Security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Slf4j
@Service
public class InternalTokenService {

    private final String trueInternalToken;

    public InternalTokenService(@Value("${app.internal.token:}") String trueInternalToken) {
        this.trueInternalToken = trueInternalToken;
        if (trueInternalToken == null || trueInternalToken.isBlank()) {
            log.warn("app.internal.token 未配置或为空，所有内部接口鉴权将默认拒绝（fail-closed）");
        }
    }

    /** 校验内部共享密钥：服务端未配置或请求缺头一律 fail-closed，使用常量时间比较防止时序侧信道。 */
    public boolean identify(String internalToken) {
        if (trueInternalToken == null || trueInternalToken.isBlank()) {
            return false;
        }
        if (internalToken == null || internalToken.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                internalToken.getBytes(StandardCharsets.UTF_8),
                trueInternalToken.getBytes(StandardCharsets.UTF_8));
    }

    public boolean identify(long userId, String internalToken) {
        return identify(internalToken);
    }
}
