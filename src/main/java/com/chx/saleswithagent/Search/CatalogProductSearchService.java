package com.chx.saleswithagent.Search;

import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Repository.ProductsRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.VO.ProductsVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * 商品搜索编排：
 * - 带关键词 q 的搜索优先走 Elasticsearch（全文/多字段/模糊/排序/分页），
 *   结果按 id 回表 MySQL 补齐展示字段；
 * - ES 未启用、处于失败冷却期或请求失败时自动降级 MySQL LIKE（仍覆盖名称/分类/规格/描述/详情）；
 * - 无关键词的普通商品浏览保持原 MySQL 分页路径，降低索引迁移期间对首页列表的影响。
 */
@Service
@Slf4j
public class CatalogProductSearchService {

    private final ProductsRepository productsRepository;
    private final ElasticsearchProductIndexClient esClient;
    private final ProductSearchProperties properties;
    private final ProductSearchMetrics metrics;

    public CatalogProductSearchService(ProductsRepository productsRepository,
                                ElasticsearchProductIndexClient esClient,
                                ProductSearchProperties properties,
                                ProductSearchMetrics metrics) {
        this.productsRepository = productsRepository;
        this.esClient = esClient;
        this.properties = properties;
        this.metrics = metrics;
    }

    public PageResult<ProductsVO> search(ProductQueryDTO query) {
        String q = query.getQ() == null ? "" : query.getQ().trim();
        int page = Math.max(1, query.getPage());
        int size = Math.min(100, Math.max(1, query.getSize()));
        boolean keywordSearch = !q.isEmpty();

        if (keywordSearch && properties.isEnabled() && esClient.isAvailable()) {
            long started = System.nanoTime();
            try {
                ElasticsearchProductIndexClient.SearchHits hits = esClient.search(query);
                List<Integer> ids = hits.ids().stream()
                        .filter(Objects::nonNull)
                        .map(Long::intValue)
                        .toList();
                List<ProductsVO> items = productsRepository.findByIds(ids);
                if (hits.total() == 0) {
                    // 索引可能刚创建/尚未重建：零命中时再校验一次 MySQL，避免把未就绪索引误判为“没有商品”；
                    // 若 MySQL 也为空，则正常返回空结果。
                    long fallbackStarted = System.nanoTime();
                    PageResult<ProductsVO> fallback = productsRepository.pageProduct(query);
                    if (fallback.getTotal() > 0) {
                        metrics.search("mysql_fallback", "success", elapsedMs(fallbackStarted));
                        log.warn("Elasticsearch 零命中但 MySQL 有结果（索引可能未就绪），使用降级结果 q={} mysqlTotal={}",
                                q, fallback.getTotal());
                    } else {
                        metrics.search("es", "success", elapsedMs(started));
                    }
                    return fallback;
                }
                if (!items.isEmpty()) {
                    metrics.search("es", "success", elapsedMs(started));
                    return PageResult.of(items, hits.total(), page, size);
                }
                // ES 有命中但回表全部为空，通常说明索引残留/主数据已被清理：降级到 MySQL 校验
                log.warn("Elasticsearch hits have no DB rows, fallback MySQL q={} esTotal={}", q, hits.total());
            } catch (Exception e) {
                metrics.search("es", "error", elapsedMs(started));
                log.warn("Elasticsearch 商品搜索失败，降级 MySQL: q={} reason={}", q, e.getMessage());
            }
        }

        long started = System.nanoTime();
        PageResult<ProductsVO> fallback = productsRepository.pageProduct(query);
        if (keywordSearch) {
            metrics.search("mysql_fallback", "success", elapsedMs(started));
        }
        return fallback;
    }

    private static long elapsedMs(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }
}
