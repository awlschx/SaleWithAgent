package com.chx.saleswithagent.Agent.AgentService;

import com.chx.saleswithagent.Agent.ProductsRetriever;
import com.chx.saleswithagent.DTO.Candidate;
import com.chx.saleswithagent.DTO.Slot;
import com.chx.saleswithagent.Repository.ProductsRepository;
import com.chx.saleswithagent.Result.SliceResult;
import com.chx.saleswithagent.Service.Impl.ProductsServiceImpl;
import com.chx.saleswithagent.VO.AgentMilvusVO;
import com.chx.saleswithagent.VO.ProductsVO;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/*
*导购检索编排：召回 -> 按排名取前几条 -> 批量回表 -> 拼成模型能读的文本
*
*为什么在这里拼文本而不是直接返回对象：
*模型读"一行一个商品"比读 JSON 数组省 token，也更不容易看串
 */
@Service
@Slf4j
public class ProductSearchService {

    /* 召回条数：给截断和后续融合留余量 */
    private static final int RECALL_TOP_K = 20;

    /* 真正塞给模型的条数：再多会挤占上下文 */
    private static final int DISPLAY_LIMIT = 5;

    @Resource
    private ProductsRepository productsRepository;
    private final ProductsRetriever productsRetriever;
    private final NamedParameterJdbcTemplate namedJdbc;

    public ProductSearchService(ProductsRetriever productsRetriever, NamedParameterJdbcTemplate namedJdbc) {
        this.productsRetriever = productsRetriever;
        this.namedJdbc = namedJdbc;
    }

    //获取所有商品向量化
    public SliceResult<AgentMilvusVO> getAllProducts(int currentProductId,int limit) {
        String sql = "select id,name,spec,price,category from products " +
                "where id > :currentProductId order by id limit :limit ";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("currentProductId", currentProductId);
        p.addValue("limit", limit+1);
        List<AgentMilvusVO> milvusProducts = namedJdbc.query(sql, p, (rs,i)->{
            AgentMilvusVO a = new AgentMilvusVO();
            a.setId(rs.getInt("id"));
            a.setName(rs.getString("name"));
            a.setCategory(rs.getString("category"));
            a.setSpec(rs.getString("spec"));
            a.setPrice(rs.getBigDecimal("price"));
            return a;
        });
        boolean hasMore = milvusProducts.size()>limit;
        Long nextCursor = milvusProducts.isEmpty() ? null : (long) milvusProducts.getLast().getId();
        return SliceResult.<AgentMilvusVO> of (milvusProducts,hasMore,nextCursor);
    }

    public String agentRebackSearch(List<Integer> ids) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        String sql = "select id,name,spec,category,price from products where id in (:ids) order by id ";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("ids", ids);
        List<RebackProductRow> rows = namedJdbc.query(sql, p, (rs, i) -> new RebackProductRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getBigDecimal("price"),
                rs.getString("category"),
                rs.getString("spec")));

        return rows.stream()
                .map(RebackProductRow::toLine)
                .collect(Collectors.joining("\n"));
    }

    /* 回表用的一行：只放模型需要的字段 */
    public record ProductRow(long id, String name, BigDecimal price, int stock) {
        String toLine() {
            return id + "｜" + name + "｜" + price + "元｜库存" + stock;
        }
    }
    public record RebackProductRow(long id, String name, BigDecimal price, String category,String spec) {
        String toLine() {
            return id + "｜" + name + "｜" + price + "元｜分类" + category+" | "+spec;
        }
    }

    public String doSearch(String query, Slot slot) {
        try {
            List<Candidate> candidates = productsRetriever.productsRetriever(query, slot, RECALL_TOP_K);
            if (candidates.isEmpty()) {
                return "没有找到符合条件的商品";
            }

            /* 按检索排名取前 N 个 id，再一次性回表，避免 N 次查询 */
            List<Long> ids = candidates.stream()
                    .map(Candidate::getProductId)
                    .limit(DISPLAY_LIMIT)
                    .collect(Collectors.toList());

            Map<Long, ProductRow> byId = loadByIds(ids);
            /* IN 查询不保证顺序，按检索排名重排 */
            List<ProductRow> rows = ids.stream()
                    .map(byId::get)
                    .filter(Objects::nonNull)
                    .toList();

            if (rows.isEmpty()) {
                return "没有找到符合条件的商品";
            }

            String text = rows.stream().map(ProductRow::toLine).collect(Collectors.joining("\n"));
            if (candidates.size() > rows.size()) {
                return text + "\n（仅列出前 " + rows.size() + " 个，共召回 " + candidates.size() + " 个）";
            }
            return text;
        } catch (Exception e) {
            /* 检索失败不抛给模型：返回一句人话，让它转述给用户 */
            log.error("商品检索失败 query={} slot={}", query, slot, e);
            return "商品检索暂时不可用，请稍后再试";
        }
    }

    public String  getProduct(long id) {
        ProductsVO productsVO =  productsRepository.getProduct(id);
       ProductDetail detail =  new ProductDetail(productsVO.getId(),
                productsVO.getName(),
                productsVO.getSpecs(),
                productsVO.getCategory(),
                productsVO.getPrice(),
                productsVO.getSales(),
                productsVO.getStock());
        return detail.id+"|"+detail.name+"规格|"+detail.spec+"类别|"+detail.category+"价格|"+detail.price+"销量|"+detail.sales+"库存|"+detail.stock;
    }

    public record ProductDetail(int id, String name, List<String> spec, String category
            , BigDecimal price,int sales,int stock){
//        String toLine(){
//            return id+"|"+name+"规格|"+spec+"类别|"+category+"价格|"+price+"销量|"+sales+"库存|"+stock;
//        }
    }

    private Map<Long, ProductRow> loadByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        String sql = "select id, name, price, stock from products "
                + "where stock > 0 and id in (:ids)";
        MapSqlParameterSource p = new MapSqlParameterSource();
        p.addValue("ids", ids);

        List<ProductRow> rows = namedJdbc.query(sql, p, (rs, i) -> new ProductRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getBigDecimal("price"),
                rs.getInt("stock")));

        Map<Long, ProductRow> byId = new HashMap<>(Math.max(8, rows.size() * 2));
        for (ProductRow row : rows) {
            byId.put(row.id(), row);
        }
        return byId;
    }

    //获取所有商品
}
