package com.chx.saleswithagent.DTO;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * Milvus 语义召回候选 id → Java 权威元数据校验（仅返回当前用户 ACTIVE 记忆）。
 */
@Data
public class UserMemoryResolveRequest {
    private List<Long> ids = new ArrayList<>();
}
