package com.chx.saleswithagent.Search;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 商品搜索（Elasticsearch）运行参数。
 * 通过 application.yaml / 环境变量覆盖；ES 不可用时由搜索服务自动降级到 MySQL。
 */
@Component
@ConfigurationProperties(prefix = "app.search.elasticsearch")
@Data
public class ProductSearchProperties {

    private boolean enabled = true;
    private String url = "http://127.0.0.1:9200";
    private String index = "products_search_v3";
    private String username = "";
    private String password = "";
    private int connectTimeoutMs = 500;
    private int requestTimeoutMs = 1500;
    private int cooldownSeconds = 30;
    private int shards = 1;
    private int replicas = 0;
    private boolean syncOnStartup = false;
}
