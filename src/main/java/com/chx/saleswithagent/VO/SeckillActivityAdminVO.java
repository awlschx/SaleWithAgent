package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 管理端秒杀活动视图 */
@Data
public class SeckillActivityAdminVO {

    private long id;
    private String name;
    private int status;
    private int frozen;
    private LocalDateTime startAt;
    private LocalDateTime endAt;
    private List<SeckillActivityProductAdminVO> products;
}
