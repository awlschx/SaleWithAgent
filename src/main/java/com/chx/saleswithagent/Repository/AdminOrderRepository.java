package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.AddressVO;
import com.chx.saleswithagent.VO.AdminOrderVO;
import com.chx.saleswithagent.VO.OrderItemsVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 商城后台订单只读查询（跨用户）；状态推进仍复用原 OrdersService/OrdersRepository 状态机。 */
@Repository
public class AdminOrderRepository {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AdminOrderRepository(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public long count(String orderNo, Long userId, String status, Integer orderType) {
        List<Object> args = new ArrayList<>();
        String where = where(orderNo, userId, status, orderType, args);
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM orders o" + where, Long.class, args.toArray());
        return value == null ? 0 : value;
    }

    public List<AdminOrderVO> list(String orderNo, Long userId, String status, Integer orderType,
                                   int offset, int limit) {
        List<Object> args = new ArrayList<>();
        String where = where(orderNo, userId, status, orderType, args);
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));
        return jdbc.query(
                baseSelect() + where + " ORDER BY o.id DESC LIMIT ? OFFSET ?",
                (rs, i) -> map(rs, false), args.toArray());
    }

    public AdminOrderVO findByOrderNo(String orderNo) {
        List<AdminOrderVO> list = jdbc.query(
                baseSelect() + " WHERE o.order_no = ?",
                (rs, i) -> map(rs, true), orderNo);
        return list.isEmpty() ? null : list.get(0);
    }

    private String baseSelect() {
        return "SELECT o.id, o.order_no, o.user_id, o.status, o.order_type, o.seckill_qualification_id, " +
                "o.pay_expire_at, o.paid_at, o.payment_no, o.item_amount, o.ship_fee, o.discount, o.pay_amount, " +
                "o.address_snapshot, o.user_coupon_id, o.created_at, o.ship_time, o.receive_time, " +
                "EXISTS (SELECT 1 FROM after_sale_tickets t WHERE " +
                "t.order_no COLLATE utf8mb4_0900_ai_ci = o.order_no " +
                "AND t.status IN ('PENDING_REVIEW','APPROVED','RETURNING')) AS after_sale_active, " +
                "(SELECT t.status FROM after_sale_tickets t WHERE " +
                "t.order_no COLLATE utf8mb4_0900_ai_ci = o.order_no " +
                "ORDER BY t.id DESC LIMIT 1) AS after_sale_status " +
                "FROM orders o";
    }

    private String where(String orderNo, Long userId, String status, Integer orderType, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (orderNo != null && !orderNo.isBlank()) {
            where.append(" AND o.order_no LIKE ?");
            args.add("%" + orderNo.trim() + "%");
        }
        if (userId != null) {
            where.append(" AND o.user_id = ?");
            args.add(userId);
        }
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status.trim())
                && !"全部".equals(status.trim())) {
            where.append(" AND o.status = ?");
            args.add(status.trim());
        }
        if (orderType != null) {
            where.append(" AND o.order_type = ?");
            args.add(orderType);
        }
        return where.toString();
    }

    private AdminOrderVO map(ResultSet rs, boolean withItems) throws SQLException {
        AdminOrderVO vo = new AdminOrderVO();
        vo.setId(rs.getLong("id"));
        vo.setOrderNo(rs.getString("order_no"));
        vo.setUserId(rs.getLong("user_id"));
        vo.setStatus(rs.getString("status"));
        vo.setOrderType(rs.getInt("order_type"));
        vo.setSeckillQualificationId(rs.getString("seckill_qualification_id"));
        vo.setPayExpireAt(toLocal(rs.getTimestamp("pay_expire_at")));
        vo.setPaidAt(toLocal(rs.getTimestamp("paid_at")));
        vo.setPaymentNo(rs.getString("payment_no"));
        vo.setItemAmount(rs.getBigDecimal("item_amount"));
        vo.setShipFee(rs.getBigDecimal("ship_fee"));
        vo.setDiscount(rs.getBigDecimal("discount"));
        vo.setPayAmount(rs.getBigDecimal("pay_amount"));
        vo.setUserCouponId((Long) rs.getObject("user_coupon_id", Long.class));
        vo.setCreatedAt(toLocal(rs.getTimestamp("created_at")));
        vo.setShipTime(toLocal(rs.getTimestamp("ship_time")));
        vo.setReceiveTime(toLocal(rs.getTimestamp("receive_time")));
        vo.setAfterSaleActive(rs.getBoolean("after_sale_active"));
        vo.setAfterSaleStatus(rs.getString("after_sale_status"));
        String addressJson = rs.getString("address_snapshot");
        if (addressJson != null && !addressJson.isBlank()) {
            try {
                vo.setAddressSnapshot(objectMapper.readValue(addressJson, AddressVO.class));
            } catch (Exception ignored) {
                vo.setAddressSnapshot(null);
            }
        }
        if (withItems) {
            vo.setItems(listItems(vo.getId()));
        }
        return vo;
    }

    private List<OrderItemsVO> listItems(long orderId) {
        return jdbc.query(
                "SELECT id AS order_item_id, product_id, product_name, spec, quantity, price " +
                        "FROM order_items WHERE order_id = ? ORDER BY id",
                (rs, i) -> {
                    OrderItemsVO item = new OrderItemsVO();
                    item.setOrderItemId(rs.getLong("order_item_id"));
                    item.setProductId(rs.getLong("product_id"));
                    item.setProductName(rs.getString("product_name"));
                    item.setSpec(rs.getString("spec"));
                    item.setQuantity(rs.getInt("quantity"));
                    item.setPrice(rs.getBigDecimal("price"));
                    return item;
                }, orderId);
    }

    private LocalDateTime toLocal(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
