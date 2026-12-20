package com.chx.saleswithagent.DTO;

import lombok.Data;

/** 管理端标记对账差异已人工处理请求 */
@Data
public class SeckillResolveDiffDTO {

    /** 管理操作幂等号（唯一审计键） */
    private String requestId;
    private String remark;
}
