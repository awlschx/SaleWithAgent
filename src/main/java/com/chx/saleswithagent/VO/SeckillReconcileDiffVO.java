package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/** 对账差异证据视图 */
@Data
public class SeckillReconcileDiffVO {

    private long id;
    private long activityId;
    private long productId;
    private String diffType;
    private String expectedJson;
    private String actualJson;
    private String status;
    private LocalDateTime createdAt;
    private Long resolvedBy;
    private LocalDateTime resolvedAt;
}
