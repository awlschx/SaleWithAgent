package com.chx.saleswithagent.Entity;

import lombok.Data;

import java.time.LocalDateTime;

/** 独立管理员账号（与商城 users 表完全隔离） */
@Data
public class AdminUserEntity {
    private Long id;
    private String username;
    private String passwordHash;
    private String nickname;
    private String roleCode;
    private Integer status;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
}
