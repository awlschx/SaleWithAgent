package com.chx.saleswithagent.Repository;


import com.chx.saleswithagent.VO.ProductsVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

@Repository
@Slf4j
public class FavouriteRepository {
    private final JdbcTemplate jdbc;

    public FavouriteRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ProductsVO> getFavorite(Long userId) {
        //从favourite表里面取出所有行
        String sql = "SELECT id,name,category,price,original_price,sales,stock,avatar FROM products " +
                " WHERE id in (SELECT product_id FROM favorites WHERE user_id = ?)";
        return jdbc.query(sql, (rs, i) -> toProductsVO(rs), userId);
    }

    /*
    *收藏夹里的商品详情
    *用 JOIN 而不是 IN 子查询，并按收藏记录的 id 倒序：最近收藏的排在最前面
     */
    public List<ProductsVO> getFavoriteProducts(Long userId) {
        String sql = "SELECT p.id,p.name,p.category,p.price,p.original_price,p.sales,p.stock,p.avatar " +
                "FROM favorites f JOIN products p ON p.id = f.product_id " +
                "WHERE f.user_id = ? ORDER BY f.id DESC";
        return jdbc.query(sql, (rs, i) -> toProductsVO(rs), userId);
    }

    /*
    *商品行映射：两个查询共用，避免字段对不齐
     */
    private ProductsVO toProductsVO(ResultSet rs) throws SQLException {
        ProductsVO productsVO = new ProductsVO();
        productsVO.setId(rs.getInt("id"));
        productsVO.setName(rs.getString("name"));
        productsVO.setCategory(rs.getString("category"));
        productsVO.setPrice(rs.getBigDecimal("price"));
        productsVO.setOriginalPrice(rs.getBigDecimal("original_price"));
        productsVO.setSales(rs.getInt("sales"));
        productsVO.setStock(rs.getInt("stock"));
        productsVO.setAvatar(rs.getString("avatar"));
        return productsVO;
    }

    public Boolean toggleFavorite(Long userId, Long productId) {
        //写入favourite表
        int deleted = jdbc.update(
                "DELETE FROM favorites WHERE user_id = ? AND product_id = ?",
                userId, productId);

        if (deleted > 0) {
            return false;   // 原来有 → 这次是取消收藏
        }

        jdbc.update(
                "INSERT IGNORE INTO favorites (user_id, product_id) VALUES (?, ?)",
                userId, productId);

        return true;
    }

    /** 当前是否已收藏，用于画像行为事件只记录真实变化。 */
    public boolean isFavorite(Long userId, Long productId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM favorites WHERE user_id = ? AND product_id = ?",
                Integer.class, userId, productId);
        return count != null && count > 0;
    }

    /**
     * 幂等设置收藏状态（Agent 直写使用，避免 toggle 在超时重试时反向取消）。
     */
    public Boolean setFavorite(Long userId, Long productId, boolean favorite) {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM products WHERE id = ?", Integer.class, productId);
        if (exists == null || exists == 0) {
            throw new com.chx.saleswithagent.Common.BizException(
                    com.chx.saleswithagent.Constant.ErrorCode.COMMON_ERROR, "商品不存在");
        }
        if (favorite) {
            jdbc.update("INSERT IGNORE INTO favorites (user_id, product_id) VALUES (?, ?)",
                    userId, productId);
            return true;
        }
        jdbc.update("DELETE FROM favorites WHERE user_id = ? AND product_id = ?",
                userId, productId);
        return false;
    }
}
