package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 管理员独立登录请求 */
@Data
public class AdminLoginDTO {
    private String username;
    private String password;
}
