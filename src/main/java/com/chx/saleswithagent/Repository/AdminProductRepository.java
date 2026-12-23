package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.VO.AdminProductVO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/** 商城后台商品 CRUD。库存/销量字段是商品主数据，删除前必须检查所有业务引用。 */
@Repository
public class AdminProductRepository {

    private final JdbcTemplate jdbc;

    public AdminProductRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long count(String keyword, String category) {
        List<Object> args = new ArrayList<>();
        String where = where(keyword, category, args);
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM products" + where, Long.class, args.toArray());
        return value == null ? 0 : value;
    }

    public List<AdminProductVO> list(String keyword, String category, int offset, int limit) {
        List<Object> args = new ArrayList<>();
        String where = where(keyword, category, args);
        args.add(Math.max(1, limit));
        args.add(Math.max(0, offset));
        return jdbc.query(
                "SELECT id, name, spec, category, description, detail, price, original_price, sales, stock, hue, avatar, " +
                        "created_at, updated_at FROM products" + where + " ORDER BY id DESC LIMIT ? OFFSET ?",
                (rs, i) -> map(rs), args.toArray());
    }

    private String where(String keyword, String category, List<Object> args) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        if (category != null && !category.isBlank()) {
            where.append(" AND category = ?");
            args.add(category.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            where.append(" AND (name LIKE ? OR spec LIKE ? OR category LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
        }
        return where.toString();
    }

    public AdminProductVO findById(long id) {
        List<AdminProductVO> list = jdbc.query(
                "SELECT id, name, spec, category, description, detail, price, original_price, sales, stock, hue, avatar, " +
                        "created_at, updated_at FROM products WHERE id = ?",
                (rs, i) -> map(rs), id);
        return list.isEmpty() ? null : list.get(0);
    }

    public long insert(String name, String spec, String category, String description, String detail,
                       BigDecimal price, BigDecimal originalPrice, int stock, int hue, String avatar) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO products (name, spec, category, description, detail, price, original_price, sales, stock, hue, avatar) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, spec);
            ps.setString(3, category);
            ps.setString(4, description);
            ps.setString(5, detail);
            ps.setBigDecimal(6, price);
            ps.setBigDecimal(7, originalPrice);
            ps.setInt(8, stock);
            ps.setInt(9, hue);
            ps.setString(10, avatar);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("products 主键生成失败");
        }
        return key.longValue();
    }

    public int update(long id, String name, String spec, String category, String description, String detail,
                      BigDecimal price, BigDecimal originalPrice, int stock, int hue, String avatar) {
        return jdbc.update(
                "UPDATE products SET name = ?, spec = ?, category = ?, description = ?, detail = ?, price = ?, original_price = ?, " +
                        "stock = ?, hue = ?, avatar = ? WHERE id = ?",
                name, spec, category, description, detail, price, originalPrice, stock, hue, avatar, id);
    }

    public int countReferences(long productId) {
        Integer count = jdbc.queryForObject(
                "SELECT " +
                        "(SELECT COUNT(*) FROM order_items WHERE product_id = ?) + " +
                        "(SELECT COUNT(*) FROM cart_items WHERE product_id = ?) + " +
                        "(SELECT COUNT(*) FROM seckill_activity_product WHERE product_id = ?) + " +
                        "(SELECT COUNT(*) FROM reviews WHERE product_id = ?) + " +
                        "(SELECT COUNT(*) FROM favorites WHERE product_id = ?)",
                Integer.class, productId, productId, productId, productId, productId);
        return count == null ? 0 : count;
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM products WHERE id = ?", id);
    }

    /**
     * 后台商品写入后同步 DB 搜索投影，避免 product_search_doc 仍保留旧名称/价格/库存。
     * 订单链路仍通过 Outbox 驱动该投影，这里在主数据事务内做同样的 upsert。
     */
    public void upsertSearchDoc(long id) {
        jdbc.update(
                "INSERT INTO product_search_doc (product_id, name, category, spec, description, detail, price, sales, stock, updated_at) " +
                        "SELECT id, name, category, spec, description, detail, price, sales, stock, NOW() FROM products WHERE id = ? " +
                        "ON DUPLICATE KEY UPDATE name = VALUES(name), category = VALUES(category), spec = VALUES(spec), " +
                        "description = VALUES(description), detail = VALUES(detail), price = VALUES(price), " +
                        "sales = VALUES(sales), stock = VALUES(stock), updated_at = NOW()",
                id);
    }

    public void deleteSearchDoc(long id) {
        jdbc.update("DELETE FROM product_search_doc WHERE product_id = ?", id);
    }

    private AdminProductVO map(ResultSet rs) throws SQLException {
        AdminProductVO vo = new AdminProductVO();
        vo.setId(rs.getLong("id"));
        vo.setName(rs.getString("name"));
        vo.setSpec(rs.getString("spec"));
        vo.setCategory(rs.getString("category"));
        vo.setDescription(rs.getString("description"));
        vo.setDetail(rs.getString("detail"));
        vo.setPrice(rs.getBigDecimal("price"));
        vo.setOriginalPrice(rs.getBigDecimal("original_price"));
        vo.setStock(rs.getInt("stock"));
        vo.setSales(rs.getInt("sales"));
        vo.setHue(rs.getObject("hue", Integer.class));
        vo.setAvatar(rs.getString("avatar"));
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        vo.setCreatedAt(created == null ? null : created.toLocalDateTime());
        vo.setUpdatedAt(updated == null ? null : updated.toLocalDateTime());
        return vo;
    }
}
