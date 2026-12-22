package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/** 管理员账号列表/详情视图（不返回密码哈希） */
@Data
public class AdminAccountVO {
    private Long id;
    private String username;
    private String nickname;
    private String role;
    private String roleName;
    private Integer status;
    private LocalDateTime lastLoginAt;
    private LocalDateTime createdAt;
}
