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
    /** 当前 OPEN 对账差异数；>0 时管理端禁止解冻 */
    private long openDiffCount;
    private List<SeckillActivityProductAdminVO> products;
}
