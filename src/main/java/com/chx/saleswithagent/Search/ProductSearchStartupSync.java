package com.chx.saleswithagent.Search;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 可选的启动时索引初始化/重建：
 * 设置 app.search.elasticsearch.sync-on-startup=true 时，应用启动后把当前 products 全量同步到 ES。
 * 默认关闭，避免每次启动都扫描全量商品；生产通过管理入口手动重建或按需开启。
 */
@Component
@Slf4j
public class ProductSearchStartupSync implements ApplicationRunner {

    private final ProductSearchProperties properties;
    private final ProductSearchIndexService indexService;

    public ProductSearchStartupSync(ProductSearchProperties properties, ProductSearchIndexService indexService) {
        this.properties = properties;
        this.indexService = indexService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isEnabled() || !properties.isSyncOnStartup()) {
            return;
        }
        try {
            int count = indexService.rebuildAll();
            log.info("启动时商品搜索索引同步完成 count={}", count);
        } catch (Exception e) {
            log.warn("启动时商品搜索索引同步失败，搜索将降级 MySQL: {}", e.getMessage());
        }
    }
}
