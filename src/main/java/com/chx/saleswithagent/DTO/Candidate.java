package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.math.BigDecimal;
import java.text.DecimalFormat;

@Data
public class Candidate {
    private long productId;
    private BigDecimal score;
    private String source;//来源：sql，向量，相似度
}
