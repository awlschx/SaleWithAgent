package com.chx.saleswithagent.Agent.AgentService;


import com.chx.saleswithagent.Agent.HProductsRetriever;
import com.chx.saleswithagent.DTO.Candidate;
import com.chx.saleswithagent.DTO.Slot;
import com.chx.saleswithagent.Result.PageResult;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Service
@Slf4j
public class ProductSearchService {

    @Resource
    private HProductsRetriever hProductsRetriever;

    private final NamedParameterJdbcTemplate namedJdbc;
    private final JdbcTemplate jdbc;

    private static final int RECALL_TOP_K = 20;
    private static final int DISPLAY_LIMIT = 5;
    private static final int MAX_DISPLAY = 10;

    public ProductSearchService(NamedParameterJdbcTemplate namedJdbc, JdbcTemplate jdbc) {
        this.namedJdbc = namedJdbc;
        this.jdbc = jdbc;
    }

    public record test(long id, String name, BigDecimal price,int sales){}
    public String doSearch(String query, Slot slot){
        List<Candidate> candidates = hProductsRetriever.productsRetriever(query, slot, RECALL_TOP_K);
        candidates.sort(Comparator.comparing(Candidate::getScore).reversed());
        candidates = candidates.subList(0, Math.min(DISPLAY_LIMIT, MAX_DISPLAY));

        //test
        List<Long> ids = new ArrayList<>();
        for(Candidate c : candidates){
            ids.add(c.getProductId());
        }
        String sql = "select id,name,price,sales from products where id in (:ids) ";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("ids", ids);
        log.info("id {}",ids);
        List<test> query1 = namedJdbc.query(sql,p,(rs,i)->new test(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getBigDecimal("price"),
                    rs.getInt("sales")
            )
        );
        log.info("query1={}", query1);
        return query1.toString();
    }
}
