package com.chx.saleswithagent.Search;

import java.math.BigDecimal;

/**
 * 商品搜索文档：由 MySQL products 主数据投影得到。
 * 字段既用于全文检索，也用于排序/过滤；搜索结果最终仍按 id 回表取最新商品视图。
 */
public record ProductSearchDocument(
        long id,
        String name,
        String spec,
        String category,
        String description,
        String detail,
        BigDecimal price,
        int sales,
        int stock
) {
}
