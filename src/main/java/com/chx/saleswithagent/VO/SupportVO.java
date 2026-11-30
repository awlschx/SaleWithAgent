package com.chx.saleswithagent.VO;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class SupportVO {
    private long id;
    private String title;
    private String lastMessage;
    private LocalDateTime lastAt;
}
