package com.chx.saleswithagent.Agent;

import com.chx.saleswithagent.DTO.Candidate;
import com.chx.saleswithagent.DTO.Slot;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

@Slf4j
@Data
@Component
public class HProductsRetriever implements  ProductsRetriever {

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    private static final String DEFAULT_SORT = "价格";


    private final EmbeddingModel embeddingModel;

    public HProductsRetriever(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc, EmbeddingModel embeddingModel) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
        this.embeddingModel = embeddingModel;
    }

    private static final Map<String ,String > SORT_MAP =Map.of(
            "销量","销量",
            "价格","价格",
            "好评","好评"

    );

    @Override
    public List<Candidate> productsRetriever(String query, Slot slots, int topK) {
        if(query == null || query.isBlank()){
            return new ArrayList<>();
        }
        //向量化问题
        float[] embed = embeddingModel.embed(query);
        log.info("Embedding model embed query: {}", embed);
        log.info("slot: {}", slots);
        log.info("topK: {}", topK);
        //先sql检索
        String category = slots.getCategory();
        String brand = slots.getBrand();
        String color = slots.getColor();
        String sort = slots.getSort();
        Boolean inStock = slots.getInStock();
        BigDecimal priceMin = slots.getPriceMin();
        BigDecimal priceMax = slots.getPriceMax();
        String scene = slots.getScene();

        MapSqlParameterSource p =  new MapSqlParameterSource();
        StringBuilder sql = new StringBuilder("select id from products where 1=1 ");
        if(category != null && !category.isBlank()){
            sql.append("and category= :category ");
            p.addValue("category", category);
        }
        if(brand != null && !brand.isBlank()){
            sql.append("and brand= :brand ");
            p.addValue("brand", brand);

        }
        if(color != null && !color.isBlank()){
            sql.append("and color= :color ");
            p.addValue("color", color);
        }
        if(priceMin != null ){
            sql.append("and price_min >= :priceMin ");
            p.addValue("price_min", priceMin);
        }
        if(priceMax != null && priceMax.compareTo(BigDecimal.ZERO) > 0){
            sql.append("and price_max <= :priceMax ");
            p.addValue("price_max", priceMax);
        }
        String orderBy = resolveSort(sort);
        sql.append(" order by :orderBy desc ") ;
        p.addValue("orderBy", orderBy);
        //检索回来的ids
        List<Long> ids = namedJdbc.queryForList(sql.toString(), p, Long.class);
        log.info("ids: {}", ids);
        //test
        List<Candidate> candidates = new ArrayList<>();
        for(Long id : ids){
             Candidate candidate = new Candidate();
             candidate.setProductId(id);
             candidate.setSource("sql检索");
             candidate.setScore(BigDecimal.valueOf(new Random().nextDouble()));
             candidates.add(candidate);
        }
        log.info("candidates: {}", candidates);
        return candidates;
    }
    private String resolveSort(String sort){
        if(sort == null || sort.isBlank()){
            return DEFAULT_SORT;
        }
        return SORT_MAP.getOrDefault(sort, DEFAULT_SORT);
    }
}
