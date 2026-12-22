package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 启用/禁用管理员账号 */
@Data
public class AdminUserStatusDTO {
    /** 1=启用，0=禁用 */
    private Integer status;
}
