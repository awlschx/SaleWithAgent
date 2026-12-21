package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.Entity.AfterSaleItemEntity;
import com.chx.saleswithagent.Entity.AfterSaleLogEntity;
import com.chx.saleswithagent.Entity.AfterSaleTicketEntity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 售后服务域仓储。所有状态迁移都用带旧状态条件的 UPDATE，影响 0 行由上层转成业务异常，
 * 避免并发下重复审核/重复退款；金额、时间、单号均由服务端生成。
 */
@Slf4j
@Repository
public class AfterSaleRepository {

    private static final String TICKET_COLUMNS =
            "id, ticket_no, user_id, order_no, after_sale_type, status, reason_code, reason_text, " +
                    "self_reported_facts, apply_amount, refund_amount, policy_version, idempotency_key, " +
                    "return_company, return_tracking_no, returned_at, review_remark, created_at, updated_at, " +
                    "reviewed_at, refunded_at, closed_at";

    private static final RowMapper<AfterSaleTicketEntity> TICKET_MAPPER = (rs, i) -> {
        AfterSaleTicketEntity e = new AfterSaleTicketEntity();
        e.setId(rs.getLong("id"));
        e.setTicketNo(rs.getString("ticket_no"));
        e.setUserId(rs.getLong("user_id"));
        e.setOrderNo(rs.getString("order_no"));
        e.setAfterSaleType(rs.getString("after_sale_type"));
        e.setStatus(rs.getString("status"));
        e.setReasonCode(rs.getString("reason_code"));
        e.setReasonText(rs.getString("reason_text"));
        e.setSelfReportedFacts(rs.getString("self_reported_facts"));
        e.setApplyAmount(rs.getBigDecimal("apply_amount"));
        e.setRefundAmount(rs.getBigDecimal("refund_amount"));
        e.setPolicyVersion(rs.getString("policy_version"));
        e.setIdempotencyKey(rs.getString("idempotency_key"));
        e.setReturnCompany(rs.getString("return_company"));
        e.setReturnTrackingNo(rs.getString("return_tracking_no"));
        e.setReturnedAt(toLocalDateTime(rs.getTimestamp("returned_at")));
        e.setReviewRemark(rs.getString("review_remark"));
        e.setCreatedAt(toLocalDateTime(rs.getTimestamp("created_at")));
        e.setUpdatedAt(toLocalDateTime(rs.getTimestamp("updated_at")));
        e.setReviewedAt(toLocalDateTime(rs.getTimestamp("reviewed_at")));
        e.setRefundedAt(toLocalDateTime(rs.getTimestamp("refunded_at")));
        e.setClosedAt(toLocalDateTime(rs.getTimestamp("closed_at")));
        return e;
    };

    private static final RowMapper<AfterSaleItemEntity> ITEM_MAPPER = (rs, i) -> {
        AfterSaleItemEntity e = new AfterSaleItemEntity();
        e.setId(rs.getLong("id"));
        e.setTicketId(rs.getLong("ticket_id"));
        e.setOrderItemId(rs.getLong("order_item_id"));
        e.setProductId(rs.getLong("product_id"));
        e.setProductName(rs.getString("product_name"));
        e.setSpec(rs.getString("spec"));
        e.setPrice(rs.getBigDecimal("price"));
        e.setQuantity(rs.getInt("quantity"));
        e.setRefundAmount(rs.getBigDecimal("refund_amount"));
        return e;
    };

    private final JdbcTemplate jdbc;

    public AfterSaleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 订单列表/详情的售后摘要：每个订单只取一张“最相关”的售后单。
     * 优先级：进行中（PENDING_REVIEW/APPROVED/RETURNING）> 最近已完成（COMPLETED）；
     * 被拒绝/已取消的售后单不进入订单摘要（订单恢复为无售后状态），历史仍可在售后记录里查看。
     */
    public Map<String, AfterSaleTicketEntity> findLatestRelevantByOrderNos(List<String> orderNos) {
        Map<String, AfterSaleTicketEntity> result = new HashMap<>();
        if (orderNos == null || orderNos.isEmpty()) {
            return result;
        }
        String placeholders = String.join(",", Collections.nCopies(orderNos.size(), "?"));
        String sql = "SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets " +
                "WHERE order_no IN (" + placeholders + ") " +
                "AND status IN ('PENDING_REVIEW','APPROVED','RETURNING','COMPLETED') " +
                "ORDER BY order_no, CASE status " +
                "WHEN 'PENDING_REVIEW' THEN 0 WHEN 'APPROVED' THEN 1 WHEN 'RETURNING' THEN 2 ELSE 3 END, id DESC";
        List<AfterSaleTicketEntity> rows = jdbc.query(sql, TICKET_MAPPER, orderNos.toArray());
        for (AfterSaleTicketEntity ticket : rows) {
            result.putIfAbsent(ticket.getOrderNo(), ticket);
        }
        return result;
    }

    public List<AfterSaleTicketEntity> listTickets(Long userId, String status, String orderNo,
                                                   int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        appendFilters(sql, args, userId, status, orderNo);
        sql.append("ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), TICKET_MAPPER, args.toArray());
    }

    public long countTickets(Long userId, String status, String orderNo) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM after_sale_tickets WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        appendFilters(sql, args, userId, status, orderNo);
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0L : total;
    }

    private void appendFilters(StringBuilder sql, List<Object> args,
                               Long userId, String status, String orderNo) {
        if (userId != null) {
            sql.append("AND user_id = ? ");
            args.add(userId);
        }
        if (status != null && !status.isBlank()) {
            sql.append("AND status = ? ");
            args.add(status);
        }
        if (orderNo != null && !orderNo.isBlank()) {
            sql.append("AND order_no = ? ");
            args.add(orderNo);
        }
    }

    public AfterSaleTicketEntity findByTicketNo(String ticketNo) {
        return queryOne("SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets WHERE ticket_no = ?", ticketNo);
    }

    public AfterSaleTicketEntity findByTicketNoAndUser(String ticketNo, Long userId) {
        return queryOne("SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets WHERE ticket_no = ? AND user_id = ?",
                ticketNo, userId);
    }

    public AfterSaleTicketEntity lockByTicketNo(String ticketNo) {
        return queryOne("SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets WHERE ticket_no = ? FOR UPDATE",
                ticketNo);
    }

    public AfterSaleTicketEntity lockByTicketNoAndUser(String ticketNo, Long userId) {
        return queryOne("SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets " +
                "WHERE ticket_no = ? AND user_id = ? FOR UPDATE", ticketNo, userId);
    }

    public AfterSaleTicketEntity findByIdempotencyKey(Long userId, String idempotencyKey) {
        return queryOne("SELECT " + TICKET_COLUMNS + " FROM after_sale_tickets " +
                "WHERE user_id = ? AND idempotency_key = ?", userId, idempotencyKey);
    }

    public int countActiveByOrderNo(String orderNo) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM after_sale_tickets WHERE order_no = ? " +
                        "AND status IN ('PENDING_REVIEW','APPROVED','RETURNING')",
                Integer.class, orderNo);
        return count == null ? 0 : count;
    }

    /**
     * 已占用售后数量（未关闭 + 已完成）；REJECTED/CANCELLED 不占数量，可再次申请。
     */
    public Map<Long, Integer> getUsedQuantitiesByOrderItem(String orderNo) {
        Map<Long, Integer> result = new HashMap<>();
        jdbc.query("SELECT i.order_item_id, SUM(i.quantity) AS used_qty " +
                        "FROM after_sale_items i JOIN after_sale_tickets t ON t.id = i.ticket_id " +
                        "WHERE t.order_no = ? AND t.status IN ('PENDING_REVIEW','APPROVED','RETURNING','COMPLETED') " +
                        "GROUP BY i.order_item_id",
                rs -> {
                    result.put(rs.getLong("order_item_id"), rs.getInt("used_qty"));
                }, orderNo);
        return result;
    }

    public Long insertTicket(AfterSaleTicketEntity ticket) {
        String sql = "INSERT INTO after_sale_tickets " +
                "(ticket_no, user_id, order_no, after_sale_type, status, reason_code, reason_text, " +
                "self_reported_facts, apply_amount, refund_amount, policy_version, idempotency_key, " +
                "created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON), ?, ?, ?, ?, NOW(), NOW())";
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, ticket.getTicketNo());
            ps.setLong(2, ticket.getUserId());
            ps.setString(3, ticket.getOrderNo());
            ps.setString(4, ticket.getAfterSaleType());
            ps.setString(5, ticket.getStatus());
            ps.setString(6, ticket.getReasonCode());
            ps.setString(7, ticket.getReasonText());
            ps.setString(8, ticket.getSelfReportedFacts());
            ps.setBigDecimal(9, ticket.getApplyAmount());
            ps.setBigDecimal(10, ticket.getRefundAmount());
            ps.setString(11, ticket.getPolicyVersion());
            ps.setString(12, ticket.getIdempotencyKey());
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? null : key.longValue();
    }

    public void insertItems(long ticketId, List<AfterSaleItemEntity> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO after_sale_items " +
                "(ticket_id, order_item_id, product_id, product_name, spec, price, quantity, refund_amount) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
        List<Object[]> args = new ArrayList<>(items.size());
        for (AfterSaleItemEntity item : items) {
            args.add(new Object[]{
                    ticketId, item.getOrderItemId(), item.getProductId(), item.getProductName(),
                    item.getSpec(), item.getPrice(), item.getQuantity(), item.getRefundAmount()
            });
        }
        jdbc.batchUpdate(sql, args);
    }

    public List<AfterSaleItemEntity> getItemsByTicketId(long ticketId) {
        return jdbc.query("SELECT id, ticket_id, order_item_id, product_id, product_name, spec, price, " +
                "quantity, refund_amount FROM after_sale_items WHERE ticket_id = ? ORDER BY id", ITEM_MAPPER, ticketId);
    }

    public Map<Long, List<AfterSaleItemEntity>> getItemsByTicketIds(List<Long> ticketIds) {
        Map<Long, List<AfterSaleItemEntity>> result = new LinkedHashMap<>();
        if (ticketIds == null || ticketIds.isEmpty()) {
            return result;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ticketIds.size(), "?"));
        String sql = "SELECT id, ticket_id, order_item_id, product_id, product_name, spec, price, " +
                "quantity, refund_amount FROM after_sale_items WHERE ticket_id IN (" + placeholders + ") ORDER BY id";
        jdbc.query(sql, rs -> {
            AfterSaleItemEntity item = ITEM_MAPPER.mapRow(rs, 0);
            if (item == null) {
                return;
            }
            result.computeIfAbsent(item.getTicketId(), k -> new ArrayList<>()).add(item);
        }, ticketIds.toArray());
        return result;
    }

    public void insertLog(AfterSaleLogEntity logEntity) {
        jdbc.update("INSERT INTO after_sale_logs " +
                        "(ticket_id, action, from_status, to_status, operator_type, operator_id, remark, trace_id, created_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW())",
                logEntity.getTicketId(), logEntity.getAction(), logEntity.getFromStatus(), logEntity.getToStatus(),
                logEntity.getOperatorType(), logEntity.getOperatorId(), logEntity.getRemark(), logEntity.getTraceId());
    }

    public int completeRefundOnly(long ticketId, String remark, BigDecimal refundAmount, LocalDateTime now) {
        return jdbc.update("UPDATE after_sale_tickets SET status = 'COMPLETED', refund_amount = ?, " +
                        "review_remark = ?, reviewed_at = ?, refunded_at = ?, closed_at = ?, updated_at = ? " +
                        "WHERE id = ? AND status = 'PENDING_REVIEW'",
                refundAmount, remark, now, now, now, now, ticketId);
    }

    public int approveReturnRefund(long ticketId, String remark, LocalDateTime now) {
        return jdbc.update("UPDATE after_sale_tickets SET status = 'APPROVED', review_remark = ?, " +
                        "reviewed_at = ?, updated_at = ? WHERE id = ? AND status = 'PENDING_REVIEW'",
                remark, now, now, ticketId);
    }

    public int reject(long ticketId, String remark, LocalDateTime now) {
        return jdbc.update("UPDATE after_sale_tickets SET status = 'REJECTED', review_remark = ?, " +
                        "reviewed_at = ?, closed_at = ?, updated_at = ? WHERE id = ? AND status = 'PENDING_REVIEW'",
                remark, now, now, now, ticketId);
    }

    public int cancelByUser(long ticketId, long userId, LocalDateTime now) {
        return jdbc.update("UPDATE after_sale_tickets SET status = 'CANCELLED', closed_at = ?, updated_at = ? " +
                        "WHERE id = ? AND user_id = ? AND status IN ('PENDING_REVIEW','APPROVED')",
                now, now, ticketId, userId);
    }

    public int submitReturnShipment(long ticketId, long userId, String company, String trackingNo,
                                    LocalDateTime now) {
        return jdbc.update("UPDATE after_sale_tickets SET status = 'RETURNING', return_company = ?, " +
                        "return_tracking_no = ?, returned_at = ?, updated_at = ? " +
                        "WHERE id = ? AND user_id = ? AND status = 'APPROVED' AND after_sale_type = 'RETURN_REFUND'",
                company, trackingNo, now, now, ticketId, userId);
    }

    public int confirmReturnCompleted(long ticketId, String remark, BigDecimal refundAmount, LocalDateTime now) {
        return jdbc.update("UPDATE after_sale_tickets SET status = 'COMPLETED', refund_amount = ?, " +
                        "review_remark = COALESCE(?, review_remark), refunded_at = ?, closed_at = ?, updated_at = ? " +
                        "WHERE id = ? AND status = 'RETURNING'",
                refundAmount, remark, now, now, now, ticketId);
    }

    /** 确认收到退货后回补库存（调用方负责只在库存确实扣减过的订单上调用） */
    public int addStock(long productId, int quantity) {
        return jdbc.update("UPDATE products SET stock = stock + ? WHERE id = ?", quantity, productId);
    }

    /** 确认收到退货/退款完成后回退销量；用 sales >= ? 防减成负数 */
    public int decreaseSales(long productId, int quantity) {
        return jdbc.update("UPDATE products SET sales = sales - ? WHERE id = ? AND sales >= ?",
                quantity, productId, quantity);
    }

    private AfterSaleTicketEntity queryOne(String sql, Object... args) {
        List<AfterSaleTicketEntity> list = jdbc.query(sql, TICKET_MAPPER, args);
        return list.isEmpty() ? null : list.get(0);
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
