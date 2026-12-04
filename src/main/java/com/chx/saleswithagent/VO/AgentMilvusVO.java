package com.chx.saleswithagent.VO;

import lombok.Data;

import java.math.BigDecimal;

@Data
public class AgentMilvusVO {
    private int id;
    private String name;
    private String spec;
    private String category;
    private BigDecimal price;
}
