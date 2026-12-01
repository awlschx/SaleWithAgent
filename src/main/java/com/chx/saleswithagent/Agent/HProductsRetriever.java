package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.DTO.Candidate;
import com.chx.saleswithagent.DTO.Slot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/*
*导购检索的默认实现：SQL 过滤召回
*
*约定：
*1. 只用 products 真实存在的列（id / name / category / price / stock）
*2. 排序列只能来自白名单，参数化列名在 MySQL 里会被当成常量，等于没排序
*3. 候选按顺序给出确定性分数，不用随机分
*
*向量通道（待实现，扩展位已留好）：
*计划 query 向量化 -> 在 prefilter 候选集内算余弦 -> 与 SQL 名次分融合
*EmbeddingModel 已注入，实现时在上面的打分循环里补全即可，构造器和上层调用都不用改
 */
@Slf4j
@Component
public class HProductsRetriever implements ProductsRetriever {

    /* 单次召回上限：再多也没用，后面只取前几条给模型 */
    private static final int CANDIDATE_LIMIT = 200;

    /* 排序字段白名单：列名只能来自这里，绝不拼用户输入 */
    private static final Map<String, String> SORT_COLUMN = Map.of(
            "价格", "price",
            "销量", "sales"
    );
    private static final String DEFAULT_SORT_COLUMN = "sales";

    /* 相邻候选的分差：让排序结果在分数上也保持单调，便于上层稳定排序 */
    private static final BigDecimal SCORE_STEP = new BigDecimal("0.01");

    private final NamedParameterJdbcTemplate namedJdbc;

    /* 向量通道预留：实现向量召回时直接用，不要在实现里重新 new */
    private final EmbeddingModel embeddingModel;

    public HProductsRetriever(NamedParameterJdbcTemplate namedJdbc, EmbeddingModel embeddingModel) {
        this.namedJdbc = namedJdbc;
        this.embeddingModel = embeddingModel;
    }

    @Override
    public List<Candidate> productsRetriever(String query, Slot slots, int topK) {
        if (query == null || query.isBlank() || topK <= 0) {
            return List.of();
        }
        long start = System.currentTimeMillis();

        List<Long> ids = prefilter(slots);
        if (ids.isEmpty()) {
            log.info("导购检索 query={} 无候选", query);
            return List.of();
        }

        int size = Math.min(topK, ids.size());
        List<Candidate> candidates = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            Candidate candidate = new Candidate();
            candidate.setProductId(ids.get(i));
            /* 名次越靠前分越高：SQL 已经排好序，这里只把顺序翻译成分数 */
            candidate.setScore(BigDecimal.ONE.subtract(SCORE_STEP.multiply(BigDecimal.valueOf(i))));
            candidate.setSource("sql");
            candidates.add(candidate);
        }

        log.info("导购检索 query={} 候选={} 返回={} 耗时={}ms",
                query, ids.size(), candidates.size(), System.currentTimeMillis() - start);
        return candidates;
    }

    /*
    *SQL 过滤召回：stock / category / price 都是 products 真实存在的列
    *products 表没有 status 列，所以这里只能用"有货"表达可售；要按上架状态过滤需先加列
     */
    private List<Long> prefilter(Slot slots) {
        StringBuilder sql = new StringBuilder("select id from products where stock > 0 ");
        MapSqlParameterSource p = new MapSqlParameterSource();

        if (slots != null && hasText(slots.getCategory())) {
            sql.append("and category = :category ");
            p.addValue("category", slots.getCategory());
        }
        if (slots != null && slots.getPriceMin() != null) {
            sql.append("and price >= :priceMin ");
            p.addValue("priceMin", slots.getPriceMin());
        }
        if (slots != null && slots.getPriceMax() != null
                && slots.getPriceMax().compareTo(BigDecimal.ZERO) > 0) {
            sql.append("and price <= :priceMax ");
            p.addValue("priceMax", slots.getPriceMax());
        }

        sql.append("order by ").append(resolveSortColumn(slots == null ? null : slots.getSort()))
                .append(" desc, id desc ");
        sql.append("limit :limit");
        p.addValue("limit", CANDIDATE_LIMIT);

        return namedJdbc.queryForList(sql.toString(), p, Long.class);
    }

    private String resolveSortColumn(String sort) {
        if (!hasText(sort)) {
            return DEFAULT_SORT_COLUMN;
        }
        return SORT_COLUMN.getOrDefault(sort, DEFAULT_SORT_COLUMN);
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
