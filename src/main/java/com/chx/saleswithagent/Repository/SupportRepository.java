package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Agent.Reply;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.VO.MessageVO;
import com.chx.saleswithagent.VO.SupportVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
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

    public SliceResult<MessageVO> getMessages(int conversationId, int limit, Long cursor) {
        StringBuilder sql = new StringBuilder("select id,role,content,created_at from agent_messages " +
                "where conversation_id = :conversationId " );
        MapSqlParameterSource p = new MapSqlParameterSource();
        if(cursor!=null){
            sql.append(" and id < :cursor ");
            p.addValue("cursor", cursor);
        }
        sql.append("order by id desc " +
                        "limit :limit ");

        p.addValue("conversationId", conversationId);
        p.addValue("limit", limit+1);
        List<MessageVO> messages = namedJdbc.query(sql.toString(), p, (rs, i) -> {
            MessageVO mvo = new MessageVO();
            mvo.setId(rs.getInt("id"));
            mvo.setRole(rs.getString("role"));
            mvo.setContent(rs.getString("content"));
            var v1 = rs.getTimestamp("created_at");
            mvo.setCreatedAt(v1 == null ? null : v1.toLocalDateTime());
            return mvo;
        });
        boolean hasMore = messages.size() > limit;
        if(hasMore){
            messages.removeLast();
        }
        Collections.reverse(messages);
        Long nextCursor = (long) messages.getLast().getId();
        return SliceResult.<MessageVO>of(messages,hasMore,nextCursor);
    }

    public void sendMessage(int id, String message) {

    }
}
