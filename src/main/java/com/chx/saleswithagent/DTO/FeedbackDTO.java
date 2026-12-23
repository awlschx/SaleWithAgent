package com.chx.saleswithagent.DTO;

import lombok.Data;

/**
 * 意见反馈提交请求。
 * 字段与前端 HelpCenter 弹窗提交体保持一致：{ type, content, contact? }。
 */
@Data
public class FeedbackDTO {
    private String type;
    private String content;
    private String contact;
}
