package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Common.UserContext;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.DTO.ReviewDTO;
import com.chx.saleswithagent.DTO.ReviewQueryDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.ReviewSummaryVO;
import com.chx.saleswithagent.VO.ReviewUsefulVO;
import com.chx.saleswithagent.VO.ReviewVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

@Repository
@Slf4j
public class ReviewsRepository {
    //注入jdbc
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    public ReviewsRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedJdbc) {
        this.jdbc = jdbc;
        this.namedJdbc = namedJdbc;
    }

    /*
    *评价的公共查询片段
    *列表和提交后回显共用，避免两处字段和映射写歪
    *列都起了别名，取值时不依赖驱动对表别名前缀的处理
     */
    private static final String REVIEW_SELECT =
            "select r.id as id, r.product_id as product_id, u.nickname as nickname, u.avatar as avatar, " +
            "r.rating as rating, r.content as content, r.spec as spec, " +
            "r.useful_count as useful_count, r.updated_at as updated_at, " +
            "(ru.user_id is not null) as useful " +
            "from reviews r " +
            "join users u on r.user_id = u.id " +
            "left join review_useful ru on ru.review_id = r.id and ru.user_id = :userId ";

    /*
    *结果集转VO
     */
    private static ReviewVO toReviewVO(ResultSet rs) throws SQLException {
        ReviewVO v = new ReviewVO();
        v.setId(rs.getLong("id"));
        v.setProductId(rs.getInt("product_id"));
        v.setUserName(rs.getString("nickname"));
        v.setAvatar(rs.getString("avatar"));
        v.setRating(rs.getInt("rating"));
        v.setUsefulCount(rs.getInt("useful_count"));
        v.setContent(rs.getString("content"));
        v.setSpec(rs.getString("spec"));
        v.setUseful(rs.getInt("useful"));
        var ts = rs.getTimestamp("updated_at");
        v.setUpdateTime(ts == null ? null : ts.toLocalDateTime());
        return v;
    }

    /*
    *某件商品的评价列表
    *总数和列表用同一套条件，否则按星级筛选后前端「加载更多」会算错
     */
    public PageResult<ReviewVO> getProductReviews(long productId, ReviewQueryDTO reviewQueryDTO) {
        int page = reviewQueryDTO.getPage() == null ? 1 : reviewQueryDTO.getPage();
        int size = reviewQueryDTO.getSize() == null ? 5 : reviewQueryDTO.getSize();
        MapSqlParameterSource p = new MapSqlParameterSource();
        //productId 必须在count之前放进去，count语句也用到它
        p.addValue("productId", productId);
        String ratingSql = "";
        if (reviewQueryDTO.getRating() != null) {
            ratingSql = " and r.rating = :rating ";
            p.addValue("rating", reviewQueryDTO.getRating());
        }
        String cond = " where r.product_id = :productId and r.status = 1 " + ratingSql;
        String countSql = "select count(*) from reviews r" + cond;
        long total = Objects.requireNonNullElse(
                namedJdbc.queryForObject(countSql, p, Long.class), 0L);

        String selectSql = REVIEW_SELECT + cond + " order by r.updated_at desc limit :size offset :offset";
        p.addValue("size", size)
                .addValue("offset", (page - 1) * size)
                .addValue("userId", UserContext.getUserId());
        log.info("评价列表条件{}", p);
        var list = namedJdbc.query(selectSql, p, (rs, i) -> toReviewVO(rs));
        return PageResult.<ReviewVO> of(list, total, page, size);
    }

    /*
    *某件商品的评价统计
    *平均分、总数、各星级条数合成一条sql，避免前端发好几次请求
     */
    public ReviewSummaryVO getReviewSummary(long productId) {
        String sql = "select count(*) as total, " +
                "coalesce(round(avg(rating),1),0) as average, " +
                "coalesce(sum(rating = 5),0) as s5, " +
                "coalesce(sum(rating = 4),0) as s4, " +
                "coalesce(sum(rating = 3),0) as s3, " +
                "coalesce(sum(rating = 2),0) as s2, " +
                "coalesce(sum(rating = 1),0) as s1 " +
                "from reviews where product_id = ? and status = 1";
        return jdbc.queryForObject(sql, (rs, i) -> {
            ReviewSummaryVO vo = new ReviewSummaryVO();
            vo.setTotal(rs.getLong("total"));
            vo.setAverage(rs.getBigDecimal("average"));
            //没有的星级也要给0，前端按5~1的顺序画分布条
            Map<String, Long> distribution = new LinkedHashMap<>();
            distribution.put("5", rs.getLong("s5"));
            distribution.put("4", rs.getLong("s4"));
            distribution.put("3", rs.getLong("s3"));
            distribution.put("2", rs.getLong("s2"));
            distribution.put("1", rs.getLong("s1"));
            vo.setDistribution(distribution);
            return vo;
        }, productId);
    }

    /*
    *订单概览，只取评价要用到的三个字段
     */
    private record OrderBrief(Long id, Long userId, String status) {
    }

    /*
    *对某个订单里的商品发表评价
    *四个前提：订单是本人的、订单已完成、订单项存在、这个订单项还没评过
     */
    @Transactional
    public ReviewVO reviewOrders(String orderNo, ReviewDTO reviewDTO, long userId) {
        log.info("提交评价{}", reviewDTO.toString());
        //校验星级和内容，前端限制只是体验，这里才是边界
        if (reviewDTO.getRating() < 1 || reviewDTO.getRating() > 5) {
            throw new BizException(ErrorCode.COMMON_ERROR, "评分必须是1~5星");
        }
        if (reviewDTO.getContent() == null || reviewDTO.getContent().isBlank()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "评价内容不能为空");
        }
        String orderSql = "select id, user_id, status from orders where order_no = ?";
        OrderBrief order = jdbc.query(orderSql, rs -> rs.next()
                ? new OrderBrief(rs.getLong("id"), rs.getLong("user_id"), rs.getString("status"))
                : null, orderNo);
        if (order == null) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        //不是本人的订单，和查不到一样处理，不暴露订单是否存在
        if (!Objects.equals(order.userId(), userId)) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!"已完成".equals(order.status())) {
            throw new BizException(ErrorCode.ORDER_NOT_FINISHED);
        }
        String itemSql = "select count(*) from order_items where order_id = ? and product_id = ? " +
                "and coalesce(trim(spec),'') = coalesce(trim(?),'')";
        Integer exist = jdbc.queryForObject(itemSql, Integer.class,
                order.id(), reviewDTO.getProductId(), reviewDTO.getSpec());
        if (exist == null || exist == 0) {
            throw new BizException(ErrorCode.ORDER_NOT_FOUND, "该商品不在这笔订单里");
        }

        String insertSql = "insert into " +
                "reviews (product_id,user_id,order_id,rating,content,spec,status) " +
                "values (:productId,:userId,:orderId,:rating,:content," +
                "coalesce(nullif(trim(:spec),''),'默认'),1)";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("productId", reviewDTO.getProductId())
                .addValue("userId", userId)
                .addValue("orderId", order.id())
                .addValue("rating", reviewDTO.getRating())
                .addValue("content", reviewDTO.getContent())
                .addValue("spec", reviewDTO.getSpec());
        try {
            namedJdbc.update(insertSql, p);
        } catch (DuplicateKeyException e) {
            //唯一键 uk_order_item 兜底，防止同一订单项被评两次
            throw new BizException(ErrorCode.REVIEW_DUPLICATED);
        }

        MapSqlParameterSource q = new MapSqlParameterSource();
        q.addValue("orderId", order.id())
                .addValue("productId", reviewDTO.getProductId())
                .addValue("userId", userId);
        String sql = REVIEW_SELECT + " where r.order_id = :orderId and r.product_id = :productId " +
                "and r.status = 1 ";
        return namedJdbc.queryForObject(sql, q, (rs, i) -> toReviewVO(rs));
    }

    /*
    *点有用，再点一次取消
    *先往明细表插一票：插进去了说明这次是「点上」，插不进去说明已经点过，那就删掉这一票
    *最后用明细表重算 useful_count，保证汇总和明细永远一致
     */
    @Transactional
    public ReviewUsefulVO toggleUseful(long reviewId, long userId) {
        String existSql = "select count(*) from reviews where id = ? and status = 1";
        Integer exist = jdbc.queryForObject(existSql, Integer.class, reviewId);
        if (exist == null || exist == 0) {
            throw new BizException(ErrorCode.REVIEW_NOT_FOUND);
        }
        //insert ignore：主键冲突时返回0，不抛异常
        String insertSql = "insert ignore into review_useful (review_id, user_id) values (?,?)";
        int inserted = jdbc.update(insertSql, reviewId, userId);
        boolean useful;
        if (inserted == 1) {
            useful = true;
        } else {
            jdbc.update("delete from review_useful where review_id = ? and user_id = ?", reviewId, userId);
            useful = false;
        }
        String countSql = "select count(*) from review_useful where review_id = ?";
        int usefulCount = Objects.requireNonNullElse(
                jdbc.queryForObject(countSql, Integer.class, reviewId), 0);
        jdbc.update("update reviews set useful_count = ? where id = ?", usefulCount, reviewId);
        log.info("reviewId{} userId{} useful{} usefulCount{}", reviewId, userId, useful, usefulCount);

        ReviewUsefulVO vo = new ReviewUsefulVO();
        vo.setUsefulCount(usefulCount);
        vo.setUseful(useful);
        return vo;
    }

    /**
     * 幂等设置“有用”状态（Agent 直写使用，true=点赞；不会把已点赞的评价反向取消）。
     */
    public ReviewUsefulVO setUseful(long reviewId, long userId, boolean useful) {
        Integer exist = jdbc.queryForObject(
                "select count(*) from reviews where id = ? and status = 1", Integer.class, reviewId);
        if (exist == null || exist == 0) {
            throw new BizException(ErrorCode.REVIEW_NOT_FOUND);
        }
        if (useful) {
            jdbc.update("insert ignore into review_useful (review_id, user_id) values (?,?)", reviewId, userId);
        } else {
            jdbc.update("delete from review_useful where review_id = ? and user_id = ?", reviewId, userId);
        }
        Integer count = jdbc.queryForObject(
                "select count(*) from review_useful where review_id = ?", Integer.class, reviewId);
        int usefulCount = Objects.requireNonNullElse(count, 0);
        jdbc.update("update reviews set useful_count = ? where id = ?", usefulCount, reviewId);
        ReviewUsefulVO vo = new ReviewUsefulVO();
        vo.setUsefulCount(usefulCount);
        vo.setUseful(useful);
        return vo;
    }
}
