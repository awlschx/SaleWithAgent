package com.chx.saleswithagent;

import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Search.ElasticsearchProductIndexClient;
import com.chx.saleswithagent.Search.ProductSearchIndexService;
import com.chx.saleswithagent.Service.ProductsService;
import com.chx.saleswithagent.VO.ProductsVO;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Elasticsearch 集成验收（本地/CI 有 ES 时执行，否则跳过）：
 * 验证索引 mapping 创建、全量重建、中文分词检索（含描述/详情字段）与回表排序。
 * 使用独立测试索引 products_search_it，结束后删除，避免污染开发索引。
 */
@SpringBootTest(properties = {
        "app.search.elasticsearch.enabled=true",
        "app.search.elasticsearch.url=http://127.0.0.1:9200",
        "app.search.elasticsearch.index=products_search_it",
        "app.search.elasticsearch.sync-on-startup=false",
        "app.search.elasticsearch.connect-timeout-ms=500",
        "app.search.elasticsearch.request-timeout-ms=5000"
})
class ProductSearchElasticsearchIntegrationTest {

    private static final String TEST_INDEX = "products_search_it";
    private static final String ES_URL = "http://127.0.0.1:9200";

    @Resource
    private ProductSearchIndexService indexService;
    @Resource
    private ProductsService productsService;
    @Resource
    private ElasticsearchProductIndexClient esClient;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(500))
            .build();

    @BeforeEach
    void requireElasticsearch() {
        Assumptions.assumeTrue(esAvailable(), "Elasticsearch 未在 127.0.0.1:9200 启动，跳过真实 ES 集成测试");
    }

    @AfterEach
    void cleanupIndex() {
        try {
            http.send(HttpRequest.newBuilder(URI.create(ES_URL + "/" + TEST_INDEX))
                    .timeout(Duration.ofSeconds(3)).DELETE().build(), HttpResponse.BodyHandlers.discarding());
        } catch (Exception ignore) {
            // 测试清理失败不覆盖主断言；下次 run 会重建索引
        }
    }

    @Test
    void rebuildsIndexAndSearchesDescriptionDetailViaElasticsearch() {
        int indexed = indexService.rebuildAll();
        assertTrue(indexed > 0, "应至少索引一件商品");

        // 描述/详情回填内容包含“商品说明”，应能命中详情字段并回表返回完整 VO
        ProductQueryDTO byDetail = new ProductQueryDTO();
        byDetail.setQ("商品说明");
        byDetail.setPage(1);
        byDetail.setSize(5);
        // 先直接断言 ES 查询命中（避免 MySQL 零命中回查兜底掩盖 ES 查询问题）
        ElasticsearchProductIndexClient.SearchHits detailHits = esClient.search(byDetail);
        assertTrue(detailHits.total() > 0, "ES 应按 detail 字段召回商品");
        assertFalse(detailHits.ids().isEmpty());
        PageResult<ProductsVO> detailPage = productsService.pageProduct(byDetail);
        assertTrue(detailPage.getTotal() > 0, "ES 应按 detail 字段召回商品");
        assertFalse(detailPage.getItems().isEmpty());
        assertNotNull(detailPage.getItems().getFirst().getDetail());

        // 带分类过滤与价格排序：验证过滤/排序 DSL 生效且结果分类一致
        ProductQueryDTO filtered = new ProductQueryDTO();
        filtered.setQ("手机");
        filtered.setCat("手机");
        filtered.setSort("price");
        filtered.setOrder("desc");
        filtered.setPage(1);
        filtered.setSize(5);
        ElasticsearchProductIndexClient.SearchHits phoneHits = esClient.search(filtered);
        assertTrue(phoneHits.total() > 0, "ES 应按分类过滤并召回手机商品");
        PageResult<ProductsVO> phonePage = productsService.pageProduct(filtered);
        assertTrue(phonePage.getTotal() > 0, "ES 应按分类过滤并召回手机商品");
        for (ProductsVO vo : phonePage.getItems()) {
            assertEquals("手机", vo.getCategory());
        }
        assertEquals(5, phonePage.getSize());

        // 拼音全拼与首字母：手机 -> shouji / sj，验证 analysis-pinyin 分析与 edge_ngram 生效
        ProductQueryDTO pinyinFull = new ProductQueryDTO();
        pinyinFull.setQ("shouji");
        pinyinFull.setPage(1);
        pinyinFull.setSize(5);
        ElasticsearchProductIndexClient.SearchHits fullHits = esClient.search(pinyinFull);
        assertTrue(fullHits.total() > 0, "ES 应支持全拼 shouji 检索手机商品");
        PageResult<ProductsVO> pinyinPage = productsService.pageProduct(pinyinFull);
        assertTrue(pinyinPage.getTotal() > 0, "搜索框走 ES 应能通过全拼召回商品");

        ProductQueryDTO pinyinInitial = new ProductQueryDTO();
        pinyinInitial.setQ("sj");
        pinyinInitial.setPage(1);
        pinyinInitial.setSize(5);
        ElasticsearchProductIndexClient.SearchHits initialHits = esClient.search(pinyinInitial);
        assertTrue(initialHits.total() > 0, "ES 应支持首字母 sj 检索手机商品");

        // 回归：中文查询“男装夏”不得被拼音音节/拼音边 ngram/fuzzy 放大成全库命中（此前返回 2200 且首屏全是手机）
        ProductQueryDTO chineseExtra = new ProductQueryDTO();
        chineseExtra.setQ("男装夏");
        chineseExtra.setPage(1);
        chineseExtra.setSize(10);
        ElasticsearchProductIndexClient.SearchHits extraHits = esClient.search(chineseExtra);
        assertTrue(extraHits.total() < 500, "中文查询不应命中接近全库的商品，实际 total=" + extraHits.total());
        PageResult<ProductsVO> extraPage = productsService.pageProduct(chineseExtra);
        assertTrue(extraPage.getItems().stream().noneMatch(v -> "手机".equals(v.getCategory())),
                "中文查询“男装夏”不应返回手机类目商品");
    }

    private boolean esAvailable() {
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(ES_URL + "/")).timeout(Duration.ofSeconds(1)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return response.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }
}
