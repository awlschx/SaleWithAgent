package com.chx.saleswithagent.DTO;

import lombok.Data;

@Data
public class MessageRequest {
    private String clientMessageId;
    private String content;
    private String contentType;
}
