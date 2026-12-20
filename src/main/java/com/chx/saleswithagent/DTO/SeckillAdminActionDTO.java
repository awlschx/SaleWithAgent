package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 冻结/解冻等管理操作的幂等请求 */
@Data
public class SeckillAdminActionDTO {

    /** 管理操作幂等号（唯一审计键） */
    private String requestId;
}
