package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class MessageVO {
    private int id;
    private String role;
    private String content;
    private LocalDateTime createdAt;
}
