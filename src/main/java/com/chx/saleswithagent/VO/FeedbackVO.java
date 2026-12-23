package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 意见反馈提交结果 / 反馈记录视图。
 */
@Data
public class FeedbackVO {
    private Long id;
    private String type;
    private String content;
    private String contact;
    private Integer status;
    private LocalDateTime createdAt;
}
