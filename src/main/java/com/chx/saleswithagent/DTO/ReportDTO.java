package com.chx.saleswithagent.DTO;

import lombok.Data;

/**
 * 举报中心提交请求。
 * 字段与前端 HelpCenter 弹窗提交体保持一致：{ type, target?, content }。
 */
@Data
public class ReportDTO {
    private String type;
    private String target;
    private String content;
}
