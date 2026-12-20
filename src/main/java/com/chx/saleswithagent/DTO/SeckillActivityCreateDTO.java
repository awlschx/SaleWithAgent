package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 管理端创建秒杀活动请求 */
@Data
public class SeckillActivityCreateDTO {

    /** 管理操作幂等号（唯一审计键） */
    private String requestId;
    private String name;
    private LocalDateTime startAt;
    private LocalDateTime endAt;
    private List<SeckillActivityProductCreateDTO> products;
}
