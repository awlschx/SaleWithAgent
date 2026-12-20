package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/*
*内部评价列表项：去掉 userName/avatar 等 PII，只保留客服分析需要的字段
 */
@Data
public class ReviewItemVO {
    private Long id;
    private int productId;
    private int rating;
    private String content;
    private String spec;
    private Integer usefulCount;
    private LocalDateTime updateTime;
    private List<String> images;
}
