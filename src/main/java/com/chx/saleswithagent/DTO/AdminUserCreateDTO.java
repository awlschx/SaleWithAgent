package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 超级管理员创建管理员账号 */
@Data
public class AdminUserCreateDTO {
    private String username;
    private String password;
    private String nickname;
    /** SUPER_ADMIN / OPERATOR / AFTER_SALE_REVIEWER / MONITOR_VIEWER */
    private String role;
}
