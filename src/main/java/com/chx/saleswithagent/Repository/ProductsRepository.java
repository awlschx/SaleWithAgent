package com.chx.saleswithagent.Repository;

import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Entity.CartItemEntity;
import com.chx.saleswithagent.Entity.ProductsEntity;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Search.ProductSearchDocument;
import com.chx.saleswithagent.VO.CartItemVO;
import com.chx.saleswithagent.VO.ProductsVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@Repository
@Slf4j
public class ProductsRepository {
    //注入jdbc
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate namedJdbc;
    public ProductsRepository(JdbcTemplate jdbc, NamedParameterJdbcTemplate namedParameterJdbcTemplate) {
        this.jdbc = jdbc;
        this.namedJdbc = namedParameterJdbcTemplate;
    }
    /*
    *和数据库表做映射
    *
     */
    /* Entity 的 RowMapper：查询整行、做业务判断时用 */
    private static final RowMapper<ProductsEntity> ENTITY_MAPPER = (rs, i) -> {
        ProductsEntity e = new ProductsEntity();
        e.setId(rs.getInt("id"));
        e.setName(rs.getString("name"));
        e.setPrice(rs.getFloat("price"));
        e.setCategory(rs.getString("category"));
        e.setOriginalPrice(rs.getFloat("original_price"));
        e.setSales(rs.getInt("sales"));
        e.setStock(rs.getInt("stock"));

        e.setFlashPrice(rs.getFloat("flash_price"));
        e.setFlashPercent(rs.getInt("flash_percent"));
        var ts1 = rs.getTimestamp("created_at");
        var ts2 = rs.getTimestamp("updated_at");
        e.setCreateTime(ts1 == null ? null : ts1.toLocalDateTime());
        e.setUpdateTime(ts2 == null ? null : ts2.toLocalDateTime());
        return e;
    };

    /*
    *商品行转VO：列表、分页、秒杀、详情共用，避免字段对不齐
     */
    private static ProductsVO toProductsVO(ResultSet rs) throws SQLException {
        ProductsVO v = new ProductsVO();
        v.setId(rs.getInt("id"));
        v.setAvatar(rs.getString("avatar"));
        v.setName(rs.getString("name"));
        v.setPrice(rs.getBigDecimal("price"));
        v.setCategory(rs.getString("category"));
        v.setDescription(rs.getString("description"));
        v.setDetail(rs.getString("detail"));
        v.setOriginalPrice(rs.getBigDecimal("original_price"));
        v.setSales(rs.getInt("sales"));
        v.setStock(rs.getInt("stock"));
        v.setFlashPrice(rs.getBigDecimal("flash_price"));
        v.setFlashPercent(rs.getInt("flash_percent"));
        var ts1 = rs.getTimestamp("created_at");
        var ts2 = rs.getTimestamp("updated_at");
        v.setCreateTime(ts1 == null ? null : ts1.toLocalDateTime());
        v.setUpdateTime(ts2 == null ? null : ts2.toLocalDateTime());
        return v;
    }

    /**
     * 按 Elasticsearch 返回的商品 id 批量回表，并严格保持检索排序。
     * 返回结果缺失的 id 会被跳过（索引中已删除/下架的旧文档不影响列表）。
     */
    public List<ProductsVO> findByIds(List<Integer> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        params.addValue("ids", ids);
        List<ProductsVO> rows = namedJdbc.query(
                "select * from products where id in (:ids)", params, (rs, i) -> toProductsVO(rs));
        Map<Integer, ProductsVO> byId = new LinkedHashMap<>();
        for (ProductsVO row : rows) {
            byId.put(row.getId(), row);
        }
        return ids.stream()
                .filter(Objects::nonNull)
                .map(byId::get)
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * 搜索索引文档读取：Elasticsearch 文档和 MySQL 降级投影共用同一主数据口径。
     */
    public List<ProductSearchDocument> findSearchDocumentsByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource();
        params.addValue("ids", ids);
        return namedJdbc.query(
                "select id, name, spec, category, description, detail, price, sales, stock "
                        + "from products where id in (:ids)",
                params, (rs, i) -> toSearchDocument(rs));
    }

    public List<ProductSearchDocument> findAllSearchDocuments() {
        return jdbc.query(
                "select id, name, spec, category, description, detail, price, sales, stock from products order by id",
                (rs, i) -> toSearchDocument(rs));
    }

    private static ProductSearchDocument toSearchDocument(ResultSet rs) throws SQLException {
        return new ProductSearchDocument(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("spec"),
                rs.getString("category"),
                rs.getString("description"),
                rs.getString("detail"),
                rs.getBigDecimal("price"),
                rs.getInt("sales"),
                rs.getInt("stock"));
    }

    /*
    *商品获取展示
    *
     */
    public List<ProductsVO> ListProducts(){

        String sql = "SELECT * FROM products";
        return jdbc.query(sql, (rs, i) -> toProductsVO(rs));
    }

    public PageResult<ProductsVO> pageProduct(ProductQueryDTO productQueryDTO) {
        MapSqlParameterSource p = new  MapSqlParameterSource();
        //查总数和查具体共用一个条件体
        //先查一下有多少条，前端要展示“总共N条”
        StringBuilder countSql = new StringBuilder("select count(*) from products where 1=1");

        //productvo查询
        StringBuilder selectSql = new StringBuilder("select * from products where 1=1");
        //通用条件体的构建
        StringBuilder commonSql = new StringBuilder();
        //判断cat，是否按分类
        if (productQueryDTO.getCat() != null && !productQueryDTO.getCat().isBlank()) {
            commonSql.append(" and category =:cat ");
            p.addValue("cat",productQueryDTO.getCat().trim());
        }
        //判断q是不是非空，是不是在搜索栏搜索了（MySQL 降级路径：与 ES 保持相同的可检索字段口径）
        if (productQueryDTO.getQ() != null && !productQueryDTO.getQ().isBlank()) {
            commonSql.append(" and (name like :kw or category like :kw or spec like :kw "
                    + "or description like :kw or detail like :kw)");
            p.addValue("kw", "%" + escapeLike(productQueryDTO.getQ().trim()) + "%");
        }
        countSql.append(commonSql);
        String col = resolveColumn(productQueryDTO.getSort());
        String order = resolveOrder(productQueryDTO.getOrder());
        String orderBy = "id".equals(col)?col+" "+order:col+" "+order+",id asc";
        commonSql.append(" order by ").append(orderBy);
        //算出要跳过多少条
        int offset = (productQueryDTO.getPage()-1)*productQueryDTO.getSize();
        commonSql.append(" limit :size ").append(" offset :offset ");
        p.addValue("size", productQueryDTO.getSize()).addValue("offset", offset);
        //拼接

        selectSql.append(commonSql);
        long total = Objects.requireNonNullElse(
                namedJdbc.queryForObject(countSql.toString(),p,Long.class),0L);
        List<ProductsVO> selectQuery = namedJdbc.query(selectSql.toString(), p,
                (rs, i) -> toProductsVO(rs));


        return PageResult.<ProductsVO>of(selectQuery,total,productQueryDTO.getPage(),productQueryDTO.getSize());

    }
    /*
    *orderby的白名单设置
    *
     */
    private static final Map<String,String> SORT_COLUMN = Map.of(
            "def","id",
            "sales","sales",
            "price","price"
    );
    private static final String DEFAULT_COLUMN = "id";
    //解决映射字段排序
    private static String resolveColumn(String sort){
        if(sort == null || sort.isEmpty()){
            return DEFAULT_COLUMN;
        }
        return SORT_COLUMN.getOrDefault(sort.trim().toLowerCase(Locale.ROOT), DEFAULT_COLUMN);//locale.root解决土耳其语的问题

    }
    //解决映射升降序
    private static String resolveOrder(String order){
        return "desc".equalsIgnoreCase(order) ? "DESC" : "ASC";
    }
    /*
    *字符转义
     */
    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    public PageResult<ProductsVO> flashProducts(ProductQueryDTO productQueryDTO) {
        //按秒杀价格判断是否是在参与秒杀的物品
        String selectSql  = "select * from products where flash_price is not null and flash_price > 0 ";
        String countSql =  "select count(*) from products where flash_price is not null and flash_price > 0 ";
        long total = Objects.requireNonNullElse(
                jdbc.queryForObject(countSql, long.class),0L
        );
        List<ProductsVO> query = jdbc.query(selectSql, (rs, i) -> {
            ProductsVO v = toProductsVO(rs);
            var ts3 = rs.getTimestamp("flash_start_at");
            var ts4 = rs.getTimestamp("flash_end_at");
            v.setFlashStock(rs.getInt("flash_stock"));
            v.setFlashStartAt(ts3 == null ? null : ts3.toLocalDateTime());
            v.setFlashEndAt(ts4 == null ? null : ts4.toLocalDateTime());
            return v;
        });
        log.info("Query:{}",query);
        return PageResult.<ProductsVO> of(query,total,productQueryDTO.getPage(),productQueryDTO.getSize());

    }

    public ProductsVO getProduct(long id) {
        String selectSql  = "select * from products where id = ?";
        return jdbc.queryForObject(selectSql,
                (rs,i)->{
            ProductsVO v = toProductsVO(rs);
            String spec = rs.getString("spec");
            v.setSpecs(spec == null || spec.isBlank() ? List.of() : List.of(spec));
            var ts1 = rs.getTimestamp("created_at");
            var ts2 = rs.getTimestamp("updated_at");
            v.setFlashStartAt(ts1 == null ? null : ts1.toLocalDateTime());
            v.setFlashEndAt(ts2 == null ? null : ts2.toLocalDateTime());
            return v;
                },id);
    }

    /*
    *首页分类列表
    *直接从商品表按分类聚合，不再单独维护一张分类表，加分类只需要加商品
     */
    public List<Map<String, Object>> getCategories() {
        String sql = "SELECT category AS name, COUNT(*) AS total FROM products " +
                "WHERE category IS NOT NULL AND category <> '' GROUP BY category ORDER BY MIN(id)";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", rs.getString("name"));
            m.put("desc", rs.getLong("total") + " 件商品");
            return m;
        });
    }

    /*
    *商品的规格选项
    *现在是单规格模型（规格存在products.spec上），所以最多返回一个
     */
    public List<String> getProductSpecs(long id) {
        String sql = "SELECT spec FROM products WHERE id = ?";
        List<String> list = jdbc.query(sql, (rs, i) -> rs.getString("spec"), id);
        if (list.isEmpty()) {
            return List.of();
        }
        String spec = list.get(0);
        return spec == null || spec.isBlank() ? List.of() : List.of(spec);
    }
}
