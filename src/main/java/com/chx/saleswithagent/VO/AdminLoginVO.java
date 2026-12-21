package com.chx.saleswithagent.VO;

import lombok.Data;

/** 管理员登录/当前身份视图 */
@Data
public class AdminLoginVO {
    private String token;
    private Long id;
    private String username;
    private String nickname;
    /** 角色编码（当前仅 SUPER_ADMIN，权限细分后续实现） */
    private String role;
}
