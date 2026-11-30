package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.MeSummaryVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MeRepository {
    //注入jdbc
    private final JdbcTemplate jdbc;
    public MeRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /*
    *订单数、地址数、可用券数
    *一条sql三个子查询，省两次往返；券只算没用且没到期的
     */
    public MeSummaryVO summary(Long userId) {
        String sql = "select " +
                "(select count(*) from orders where user_id = ?) as order_count, " +
                "(select count(*) from addresses where user_id = ?) as address_count, " +
                "(select count(*) from user_coupons " +
                " where user_id = ? and used = 0 and expire_at > now()) as coupon_count";
        return jdbc.queryForObject(sql, (rs, i) -> {
            MeSummaryVO vo = new MeSummaryVO();
            vo.setOrderCount(rs.getLong("order_count"));
            vo.setAddressCount(rs.getLong("address_count"));
            vo.setCouponCount(rs.getLong("coupon_count"));
            return vo;
        }, userId, userId, userId);
    }
}
