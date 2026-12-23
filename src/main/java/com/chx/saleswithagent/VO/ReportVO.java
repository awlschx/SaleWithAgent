package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 举报提交结果 / 举报记录视图。
 */
@Data
public class ReportVO {
    private Long id;
    private String type;
    private String target;
    private String content;
    private Integer status;
    private LocalDateTime createdAt;
}
