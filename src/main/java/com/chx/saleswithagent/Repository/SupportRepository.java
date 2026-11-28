package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.SupportVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Repository
@Slf4j
public class SupportRepository {
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;

    public SupportRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
    }

    public PageResult<SupportVO> getConversations(int page, int size) {
        long userId = UserContext.getUserId();
        int offset = (page - 1)* size;
        String sql = "select id,title,last_message,last_at from agent_conversations where user_id = :userId " +
                "order by last_at desc ,id desc " +
                "limit :size offset :offset ";

        String countSql = "select count(*) from agent_conversations where user_id = ? ";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("userId", userId);
        p.addValue("offset", offset);
        p.addValue("size", size);
        List<SupportVO> svos =  namedJdbc.query(sql,p,(rs,i) ->{
            SupportVO svo = new SupportVO();
            svo.setId(rs.getInt("id"));
            svo.setTitle(rs.getString("title"));
            svo.setLastMessage(rs.getString("last_message"));
            var lastAt = rs.getTimestamp("last_at");
            svo.setLastAt(lastAt == null? null:lastAt.toLocalDateTime());
            return svo;
        });
        long total = Objects.requireNonNullElse(
                jdbc.queryForObject(countSql,long.class, userId),0L
        );
        return PageResult.<SupportVO>of(svos,total,page,size);

    }
}
