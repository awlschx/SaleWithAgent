package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/** 用户端秒杀活动展示 */
@Data
public class SeckillActivityVO {
    private long id;
    private String name;
    private LocalDateTime startAt;
    private LocalDateTime endAt;
    /** 0 未开始 / 1 进行中 / 2 已结束 */
    private int status;
    /** 0 正常 / 1 冻结（只停新提交） */
    private int frozen;
    private boolean admissionEnabled;
    private List<SeckillActivityProductVO> products;
}
