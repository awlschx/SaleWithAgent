package com.chx.saleswithagent.Search;

import com.chx.saleswithagent.Common.BizException;
import com.chx.saleswithagent.Constant.ErrorCode;
import com.chx.saleswithagent.Repository.ProductsRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.List;

/**
 * 商品搜索索引同步编排：
 * - 商品后台写入/Outbox 事件消费后，在事务提交后增量同步 ES，避免未提交数据进入索引；
 * - 同步失败只记录日志与指标，不阻断商品主数据事务/订单事件消费，搜索侧会自动降级 MySQL；
 * - 提供全量重建入口，修复索引漂移或首次建索引。
 */
@Service
@Slf4j
public class ProductSearchIndexService {

    private final ProductSearchProperties properties;
    private final ElasticsearchProductIndexClient esClient;
    private final ProductsRepository productsRepository;
    private final ProductSearchMetrics metrics;

    public ProductSearchIndexService(ProductSearchProperties properties,
                                     ElasticsearchProductIndexClient esClient,
                                     ProductsRepository productsRepository,
                                     ProductSearchMetrics metrics) {
        this.properties = properties;
        this.esClient = esClient;
        this.productsRepository = productsRepository;
        this.metrics = metrics;
    }

    public boolean isEnabled() {
        return properties.isEnabled();
    }

    /**
     * 商品新建/修改、订单销量/库存变化后调用；同事务内注册 afterCommit，事务失败不会污染索引。
     */
    public void syncAfterCommit(Collection<Long> productIds) {
        if (!properties.isEnabled() || productIds == null || productIds.isEmpty()) {
            return;
        }
        List<Long> ids = productIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        runAfterCommit(() -> syncNow(ids));
    }

    public void deleteAfterCommit(long productId) {
        if (!properties.isEnabled()) {
            return;
        }
        runAfterCommit(() -> {
            try {
                esClient.delete(productId);
                metrics.index("delete", "success", 1);
            } catch (Exception e) {
                metrics.index("delete", "error", 0);
                log.warn("ES 商品删除同步失败 productId={} reason={}", productId, e.getMessage());
            }
        });
    }

    /**
     * 全量重建当前商品索引：按主数据全量 upsert，并清理不再存在的旧文档。
     */
    public int rebuildAll() {
        if (!properties.isEnabled()) {
            throw new BizException(ErrorCode.COMMON_ERROR, "Elasticsearch 商品搜索未启用");
        }
        long started = System.nanoTime();
        try {
            // 人工重建是显式恢复动作，跳过失败冷却窗口立即重试
            esClient.resetCircuit();
            List<ProductSearchDocument> docs = productsRepository.findAllSearchDocuments();
            esClient.rebuildAll(docs);
            metrics.index("rebuild", "success", docs.size());
            log.info("Elasticsearch 商品索引重建完成 index={} documents={} elapsedMs={}",
                    esClient.indexName(), docs.size(), (System.nanoTime() - started) / 1_000_000L);
            return docs.size();
        } catch (Exception e) {
            metrics.index("rebuild", "error", 0);
            log.error("Elasticsearch 商品索引重建失败", e);
            throw new BizException(ErrorCode.COMMON_ERROR, "商品搜索索引重建失败，请稍后重试");
        }
    }

    private void syncNow(List<Long> productIds) {
        try {
            List<ProductSearchDocument> docs = productsRepository.findSearchDocumentsByIds(productIds);
            for (ProductSearchDocument doc : docs) {
                esClient.upsert(doc);
            }
            metrics.index("sync", "success", docs.size());
        } catch (Exception e) {
            metrics.index("sync", "error", 0);
            log.warn("ES 商品增量同步失败 productIds={} reason={}", productIds, e.getMessage());
        }
    }

    private void runAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }
}
