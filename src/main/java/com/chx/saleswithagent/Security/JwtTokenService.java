package com.chx.saleswithagent.Security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Service
@Data
@Slf4j
public class JwtTokenService {
    /** token 类型声明：用户和管理员共用 JWT 密钥，但用 typ 隔离，避免 userId 与 adminId 语义串用 */
    public static final String CLAIM_TYPE = "typ";
    public static final String TOKEN_TYPE_USER = "USER";
    public static final String TOKEN_TYPE_ADMIN = "ADMIN";

    private final SecretKey secret;
    private final long ttl;
    private final StringRedisTemplate redis;
    public JwtTokenService(@Value("${app.jwt.secret}") String secret,
                           @Value("${app.jwt.ttl-seconds}") long ttl,
                           StringRedisTemplate redis) {
        this.secret =Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret));
        this.ttl = ttl;
        this.redis = redis;
    }

    /*
    *生成token
     */
    public String generateToken(Long userId) {
        return Jwts.builder()//入口
                .id(UUID.randomUUID().toString())
                .subject(String.valueOf(userId))//token的主体
                .claim(CLAIM_TYPE, TOKEN_TYPE_USER)
                .issuedAt(new Date())//签发token的时间
                .expiration(new Date(System.currentTimeMillis()+this.ttl))//有效时间
                .signWith(secret)//校验用的密钥
                .compact();

    }

    /** 管理员 token：subject 是 admin_user.id，与普通用户 users.id 隔离 */
    public String generateAdminToken(Long adminId, String roleCode) {
        return Jwts.builder()
                .id(UUID.randomUUID().toString())
                .subject(String.valueOf(adminId))
                .claim(CLAIM_TYPE, TOKEN_TYPE_ADMIN)
                .claim("role", roleCode == null ? "SUPER_ADMIN" : roleCode)
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + this.ttl))
                .signWith(secret)
                .compact();
    }

    /** 兼容升级前无 typ 的旧用户 token；管理员 token 必须是显式 typ=ADMIN */
    public boolean isAdminToken(Claims claims) {
        return claims != null && TOKEN_TYPE_ADMIN.equals(claims.get(CLAIM_TYPE));
    }

    public boolean isUserToken(Claims claims) {
        if (claims == null) {
            return false;
        }
        Object type = claims.get(CLAIM_TYPE);
        return type == null || TOKEN_TYPE_USER.equals(type);
    }

    /*
    *解析返回userId
     */
    public Long parseUserId(String token){
            String userId = Jwts.parser()
                    .verifyWith(secret)//用什么密钥校验
                    .build()
                    .parseSignedClaims(token)//解析token
                    .getPayload()//token分为header，payload，signature
                    .getSubject();//获取生成token时声明的subject
            return Long.parseLong(userId);
    }

    public Claims parseClaims(String token){
        Claims claims = Jwts.parser()
                .verifyWith(secret)            // ← 关键：配置验签密钥
                .build()
                .parseSignedClaims(token)
                .getPayload();
        return  claims;
    }
    /*
    *黑名单设置
     */
    public void blacklist(String token){
        Claims claims = Jwts.parser()
                .verifyWith(secret)
                .build()
                .parseSignedClaims(token)
                .getPayload();
        long time = claims.getExpiration().getTime();
        long remaining = time - System.currentTimeMillis();
        if(remaining > 0){
            String id = claims.getId();
            log.info(id);
            redis.opsForValue()
                    .set("jwt:blacklist:"+id,
                            "1",
                            remaining,
                            TimeUnit.MILLISECONDS);
        }
    }

    /*
    *校验当前token是否在黑名单里面
    *
     */
    public boolean isBlacklist(String jti){
        return redis.hasKey("jwt:blacklist:"+jti);
    }
}
