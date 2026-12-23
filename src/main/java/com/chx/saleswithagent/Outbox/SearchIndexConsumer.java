package com.chx.saleswithagent.Outbox;

import com.chx.saleswithagent.Search.ProductSearchIndexService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 搜索索引消费者：把商品最新的价格/销量/库存投影到 product_search_doc。
 *
 * 这是“索引投影”的 DB 版实现：接 Elasticsearch 后，把这里的 upsert 换成 ES 客户端即可，
 * 订单事务不需要知道索引存在。索引可随时从 products 全量重建。
 */
@Component
@Slf4j
public class SearchIndexConsumer implements OutboxConsumer {

    private static final String NAME = "product-search-index";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ConsumeLog consumeLog;
    private final ProductSearchIndexService productSearchIndexService;

    public SearchIndexConsumer(JdbcTemplate jdbc, ObjectMapper objectMapper, ConsumeLog consumeLog,
                               ProductSearchIndexService productSearchIndexService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.consumeLog = consumeLog;
        this.productSearchIndexService = productSearchIndexService;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Set<String> eventTypes() {
        return Set.of(OutboxEventTypes.ORDER_CREATED, OutboxEventTypes.ORDER_CANCELED,
                OutboxEventTypes.ORDER_PAID, OutboxEventTypes.ORDER_REFUNDED);
    }

    @Override
    @Transactional
    public void consume(OutboxEvent event) throws Exception {
        if (!consumeLog.markOnce(event.getEventId(), NAME)) {
            return;
        }

        JsonNode payload = objectMapper.readTree(event.getPayload());
        JsonNode items = payload.path("items");
        if (!items.isArray() || items.size() == 0) {
            return;
        }

        Set<Long> productIds = new LinkedHashSet<>();
        for (JsonNode item : items) {
            productIds.add(item.path("productId").asLong());
        }

        int updated = 0;
        for (Long productId : productIds) {
            List<ProductDoc> docs = jdbc.query(
                    "SELECT id, name, category, spec, description, detail, price, sales, stock FROM products WHERE id = ?",
                    (rs, i) -> new ProductDoc(
                            rs.getLong("id"), rs.getString("name"), rs.getString("category"),
                            rs.getString("spec"), rs.getString("description"), rs.getString("detail"),
                            rs.getBigDecimal("price"), rs.getInt("sales"), rs.getInt("stock")),
                    productId);
            if (docs.isEmpty()) {
                continue;
            }
            ProductDoc doc = docs.get(0);
            jdbc.update(
                    "INSERT INTO product_search_doc (product_id, name, category, spec, description, detail, price, sales, stock, updated_at) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NOW()) " +
                            "ON DUPLICATE KEY UPDATE name = VALUES(name), category = VALUES(category), spec = VALUES(spec), " +
                            "description = VALUES(description), detail = VALUES(detail), price = VALUES(price), " +
                            "sales = VALUES(sales), stock = VALUES(stock), updated_at = NOW()",
                    doc.id(), doc.name(), doc.category(), doc.spec(), doc.description(), doc.detail(),
                    doc.price(), doc.sales(), doc.stock());
            updated++;
        }
        // 销量/库存变化会影响 ES 排序与过滤；事务提交后再同步，失败不影响 Outbox 消费（搜索自动降级 MySQL）
        productSearchIndexService.syncAfterCommit(productIds);
        log.info("search projection updated orderNo={} products={}",
                payload.path("orderNo").asText(), updated);
    }

    private record ProductDoc(long id, String name, String category, String spec,
                              String description, String detail,
                              BigDecimal price, int sales, int stock) {
    }
}
