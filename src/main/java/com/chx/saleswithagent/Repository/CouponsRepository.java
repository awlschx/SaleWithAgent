package com.chx.saleswithagent.Repository;


import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Entity.CouponsTemplateEntity;
import com.chx.saleswithagent.Entity.UserCouponsEntity;
import com.chx.saleswithagent.VO.UserCouponsVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Slf4j
@Repository
public class CouponsRepository {
    private JdbcTemplate jdbc;
    public CouponsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /* Entity 的 RowMapper：查询整行、做业务判断时用 */
    private static final RowMapper<CouponsTemplateEntity> ENTITY_MAPPER_template = (rs, i) -> {
        CouponsTemplateEntity e = new CouponsTemplateEntity();
        e.setId(rs.getLong("id"));
        e.setCategory(rs.getString("category"));
        e.setClaimedCount(rs.getLong("claimed_count"));
        e.setOffAmount(rs.getBigDecimal("off_amount"));
        e.setMinAmount(rs.getBigDecimal("min_amount"));
        e.setStatus(rs.getInt("status"));
        e.setTitle(rs.getString("title"));
        e.setValidDays(rs.getLong("valid_days"));
        e.setTotalStock(rs.getLong("total_stock"));
        var ts = rs.getTimestamp("created_at");
        e.setCreatedAt(ts == null ? null : ts.toLocalDateTime());
        return e;
    };
    /* Entity 的 RowMapper：查询整行、做业务判断时用 */
    private static final RowMapper<UserCouponsEntity> ENTITY_MAPPER_user = (rs, i) -> {
        UserCouponsEntity e = new UserCouponsEntity();
        e.setId(rs.getLong("id"));
        e.setUsed(rs.getInt("used"));
        e.setUserId(rs.getLong("user_id"));
        e.setTemplateId(rs.getLong("template_id"));
        e.setOrderNo(rs.getString("order_no"));
        var ts = rs.getTimestamp("created_at");
        var expiresAt = rs.getTimestamp("expire_at");
        e.setCreatedAt(ts == null ? null : ts.toLocalDateTime());
        e.setExpiresAt(ts == null ? null : expiresAt.toLocalDateTime());
        return e;
    };

    /*
    *用户领取优惠卷
    *
     */
    @Transactional
    public UserCouponsVO clickCoupons(Long userId, Long templateId) {
        /*
         * 先原子占一个模板名额，再插用户券：
         * 旧写法“查 claimed_count 再 insert 再 +1”在并发领最后一张券时会超发；
         * UPDATE ... WHERE claimed_count < total_stock 把判断和扣减合成一条语句。
         * 重复领取抛出的 BizException 会让整个事务回滚，名额自动退回。
         */
        int reserved = jdbc.update(
                "UPDATE coupon_templates SET claimed_count = claimed_count + 1 " +
                        "WHERE id = ? AND status = 1 AND claimed_count < total_stock",
                templateId);
        if (reserved == 0) {
            throw new BizException(ErrorCode.COMMON_ERROR, "优惠券已领完或已下架");
        }

        try {
            int rows = jdbc.update(
                    "INSERT INTO user_coupons (user_id, template_id, used, expire_at) " +
                            "SELECT ?, t.id, 0, DATE_ADD(NOW(), INTERVAL t.valid_days DAY) " +
                            "FROM coupon_templates t WHERE t.id = ?",
                    userId, templateId);
            if (rows == 0) {
                throw new BizException(ErrorCode.COMMON_ERROR, "优惠券已领完或已下架");
            }
        } catch (DuplicateKeyException e) {
            // 同一用户同一模板只能领一张；事务回滚会把上面多占的名额还回去
            throw new BizException(ErrorCode.COMMON_ERROR, "已经领取过该优惠券");
        }

        // 再查一次返回给前端
        return queryUserCoupon(userId, templateId);
    }

    public UserCouponsVO queryUserCoupon(Long userId, Long templateId) {
        String sql =(
                "SELECT uc.id, uc.template_id, t.title, t.min_amount, t.off_amount, " +
                        "       t.category, uc.used, uc.expire_at " +
                        "FROM user_coupons uc " +
                        "JOIN coupon_templates t ON t.id = uc.template_id " +
                        "WHERE uc.user_id = ? AND template_id = ?");
        try {
            return jdbc.queryForObject(sql, (rs, i) -> {
                UserCouponsVO v = new UserCouponsVO();
                v.setId(rs.getLong("id"));
                v.setTemplateId(rs.getLong("template_id"));
                v.setTitle(rs.getString("title"));
                v.setMinAmount(rs.getBigDecimal("min_amount"));
                v.setOffAmount(rs.getBigDecimal("off_amount"));
                v.setCategory(rs.getString("category"));
                v.setUsed(rs.getBoolean("used"));
                v.setExpireAt(rs.getTimestamp("expire_at").toLocalDateTime());
                return v;
            },userId,templateId);
        } catch (EmptyResultDataAccessException e) {
            throw new RuntimeException(e);
        }
    }

    /*
    *获取模板优惠卷展示
    *
     */
    public List<CouponsTemplateEntity> listCoupons(){
        String sql = "SELECT * FROM coupon_templates";
        return jdbc.query(sql, ENTITY_MAPPER_template);
    }
    /*
    *展示我的优惠卷
    *
     */
    public List<UserCouponsVO> mineCoupons(Long userId, String status) {
        StringBuilder sql = new StringBuilder(
                "SELECT uc.id, uc.template_id, t.title, t.min_amount, t.off_amount, " +
                        "       t.category, uc.used, uc.expire_at " +
                        "FROM user_coupons uc " +
                        "JOIN coupon_templates t ON t.id = uc.template_id " +
                        "WHERE uc.user_id = ? ");
        if ("ok".equals(status)) {
            sql.append("AND uc.used = 0 AND uc.expire_at > NOW() ");
        } else if ("dead".equals(status)) {
            sql.append("AND (uc.used = 1 OR uc.expire_at <= NOW()) ");
        }
        sql.append("ORDER BY uc.expire_at");

        return jdbc.query(sql.toString(), (rs, i) -> {
            UserCouponsVO v = new UserCouponsVO();
            v.setId(rs.getLong("id"));
            v.setTemplateId(rs.getLong("template_id"));
            v.setTitle(rs.getString("title"));
            v.setMinAmount(rs.getBigDecimal("min_amount"));
            v.setOffAmount(rs.getBigDecimal("off_amount"));
            v.setCategory(rs.getString("category"));
            v.setUsed(rs.getBoolean("used"));
            v.setExpireAt(rs.getTimestamp("expire_at").toLocalDateTime());
            return v;
        }, userId);
    }
    /*
    *根据user_coupon的id查优惠卷
    *过期的券按“不可用”处理，避免结算页停留在旧数据时把过期券算进优惠
     */
    public UserCouponsVO queryUserCouponById(Long userId, Long userCouponId) {
        String sql =
                "SELECT uc.id, uc.template_id, t.title, t.min_amount, t.off_amount, " +
                        "       t.category, uc.used, uc.expire_at " +
                        "FROM user_coupons uc " +
                        "JOIN coupon_templates t ON t.id = uc.template_id " +
                        "WHERE uc.id = ? AND uc.user_id = ? AND uc.expire_at > NOW()";
        List<UserCouponsVO> list = jdbc.query(sql, (rs, i) -> {
            UserCouponsVO v = new UserCouponsVO();
            v.setId(rs.getLong("id"));
            v.setTemplateId(rs.getLong("template_id"));
            v.setTitle(rs.getString("title"));
            v.setMinAmount(rs.getBigDecimal("min_amount"));
            v.setOffAmount(rs.getBigDecimal("off_amount"));
            v.setCategory(rs.getString("category"));
            v.setUsed(rs.getBoolean("used"));
            v.setExpireAt(rs.getTimestamp("expire_at").toLocalDateTime());
            return v;
        }, userCouponId, userId);
        return list.isEmpty() ? null : list.get(0);
    }

    /*
     *核销优惠券：判断、改状态、写订单号合成一条 UPDATE。
     *返回 0 行说明券已被别的请求用掉/已过期，调用方必须失败并回滚整单。
     */
    public int consumeCoupon(Long userId, Long userCouponId, String orderNo) {
        return jdbc.update(
                "UPDATE user_coupons SET used = 1, used_at = NOW(), order_no = ? " +
                        "WHERE id = ? AND user_id = ? AND used = 0 AND expire_at > NOW()",
                orderNo, userCouponId, userId);
    }

    /*
     *取消订单时退回优惠券：只退还没过期的券，过期券按业务规则作废（保持 used=1）。
     *按订单号回查，避免依赖订单表里的 user_coupon_id 是否还在。
     */
    public int releaseCoupon(String orderNo) {
        return jdbc.update(
                "UPDATE user_coupons SET used = 0, used_at = NULL, order_no = NULL " +
                        "WHERE order_no = ? AND used = 1 AND expire_at > NOW()",
                orderNo);
    }

    /*
    *用户主动删除自己的优惠卷：只能删自己且未使用的券。
    *已使用的券必须保留，否则订单的 user_coupon_id 会变成悬空引用，退款/对账无法还原。
     */
    public Boolean deleteCoupons(Long userId, Long userCouponsId) {
        String sql = "DELETE FROM user_coupons WHERE id = ? AND user_id = ? AND used = 0";
        return jdbc.update(sql, userCouponsId, userId) > 0;
    }
}
