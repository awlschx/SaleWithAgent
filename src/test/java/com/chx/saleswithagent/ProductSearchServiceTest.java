package com.chx.saleswithagent;

import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Repository.ProductsRepository;
import com.chx.saleswithagent.Result.PageResult;
import com.chx.saleswithagent.Search.ElasticsearchProductIndexClient;
import com.chx.saleswithagent.Search.ProductSearchMetrics;
import com.chx.saleswithagent.Search.ProductSearchProperties;
import com.chx.saleswithagent.Search.CatalogProductSearchService;
import com.chx.saleswithagent.Search.ProductSearchUnavailableException;
import com.chx.saleswithagent.VO.ProductsVO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 搜索编排单元测试：ES 成功/失败/零结果/熔断/无关键词/回表为空时的 MySQL 降级路径。
 */
class ProductSearchServiceTest {

    private ProductsRepository productsRepository;
    private ElasticsearchProductIndexClient esClient;
    private ProductSearchProperties properties;
    private SimpleMeterRegistry registry;
    private CatalogProductSearchService service;

    @BeforeEach
    void setUp() {
        productsRepository = mock(ProductsRepository.class);
        esClient = mock(ElasticsearchProductIndexClient.class);
        properties = new ProductSearchProperties();
        properties.setEnabled(true);
        registry = new SimpleMeterRegistry();
        service = new CatalogProductSearchService(
                productsRepository, esClient, properties, new ProductSearchMetrics(registry));
    }

    @Test
    void esSearchReturnsHydratedProductsInSearchOrder() {
        ProductQueryDTO query = query("耳机", "耳机", "price", "desc");
        when(esClient.isAvailable()).thenReturn(true);
        when(esClient.search(any())).thenReturn(
                new ElasticsearchProductIndexClient.SearchHits(List.of(2L, 1L), 2L));
        when(productsRepository.findByIds(List.of(2, 1)))
                .thenReturn(List.of(product(2), product(1)));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(List.of(2, 1), result.getItems().stream().map(ProductsVO::getId).toList());
        assertEquals(2L, result.getTotal());
        verify(productsRepository, never()).pageProduct(any());
        assertNotNull(registry.find("product.search.requests")
                .tags("mode", "es", "outcome", "success").counter());
        assertEquals(1.0, registry.find("product.search.requests")
                .tags("mode", "es", "outcome", "success").counter().count());
    }

    @Test
    void esZeroHitsChecksMysqlToProtectFreshOrUnbuiltIndex() {
        ProductQueryDTO query = query("不存在的商品", null, "def", "asc");
        when(esClient.isAvailable()).thenReturn(true);
        when(esClient.search(any())).thenReturn(
                new ElasticsearchProductIndexClient.SearchHits(List.of(), 0L));
        when(productsRepository.pageProduct(query))
                .thenReturn(PageResult.of(List.of(), 0L, 1, 8));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(0L, result.getTotal());
        assertEquals(0, result.getItems().size());
        verify(productsRepository).pageProduct(query);
    }

    @Test
    void esZeroHitsButMysqlHasResultReturnsFallbackForUnreadyIndex() {
        ProductQueryDTO query = query("商品说明", null, "def", "asc");
        when(esClient.isAvailable()).thenReturn(true);
        when(esClient.search(any())).thenReturn(
                new ElasticsearchProductIndexClient.SearchHits(List.of(), 0L));
        when(productsRepository.pageProduct(query))
                .thenReturn(PageResult.of(List.of(product(3)), 1L, 1, 8));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(List.of(3), result.getItems().stream().map(ProductsVO::getId).toList());
        assertEquals(1.0, registry.find("product.search.requests")
                .tags("mode", "mysql_fallback", "outcome", "success").counter().count());
    }

    @Test
    void esErrorFallsBackToMysqlAndRecordsMetric() {
        ProductQueryDTO query = query("耳机", null, "def", "asc");
        when(esClient.isAvailable()).thenReturn(true);
        when(esClient.search(any())).thenThrow(new ProductSearchUnavailableException("ES down"));
        when(productsRepository.pageProduct(query))
                .thenReturn(PageResult.of(List.of(product(9)), 1L, 1, 8));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(List.of(9), result.getItems().stream().map(ProductsVO::getId).toList());
        verify(productsRepository).pageProduct(query);
        assertEquals(1.0, registry.find("product.search.requests")
                .tags("mode", "es", "outcome", "error").counter().count());
        assertEquals(1.0, registry.find("product.search.requests")
                .tags("mode", "mysql_fallback", "outcome", "success").counter().count());
    }

    @Test
    void esCooldownFallsBackWithoutCallingEs() {
        ProductQueryDTO query = query("耳机", null, "def", "asc");
        when(esClient.isAvailable()).thenReturn(false);
        when(productsRepository.pageProduct(query))
                .thenReturn(PageResult.of(List.of(product(8)), 1L, 1, 8));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(List.of(8), result.getItems().stream().map(ProductsVO::getId).toList());
        verify(esClient, never()).search(any());
    }

    @Test
    void blankKeywordUsesMysqlBrowsePath() {
        ProductQueryDTO query = query("  ", null, "sales", "desc");
        when(productsRepository.pageProduct(query))
                .thenReturn(PageResult.of(List.of(product(7)), 1L, 1, 8));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(List.of(7), result.getItems().stream().map(ProductsVO::getId).toList());
        verify(esClient, never()).isAvailable();
        verify(esClient, never()).search(any());
    }

    @Test
    void staleEsIdsFallBackToMysql() {
        ProductQueryDTO query = query("旧索引", null, "def", "asc");
        when(esClient.isAvailable()).thenReturn(true);
        when(esClient.search(any())).thenReturn(
                new ElasticsearchProductIndexClient.SearchHits(List.of(99L, 100L), 2L));
        when(productsRepository.findByIds(List.of(99, 100))).thenReturn(List.of());
        when(productsRepository.pageProduct(query))
                .thenReturn(PageResult.of(List.of(product(5)), 1L, 1, 8));

        PageResult<ProductsVO> result = service.search(query);

        assertEquals(List.of(5), result.getItems().stream().map(ProductsVO::getId).toList());
        verify(productsRepository).pageProduct(query);
    }

    private static ProductQueryDTO query(String q, String cat, String sort, String order) {
        ProductQueryDTO query = new ProductQueryDTO();
        query.setQ(q);
        query.setCat(cat);
        query.setSort(sort);
        query.setOrder(order);
        query.setPage(1);
        query.setSize(8);
        return query;
    }

    private static ProductsVO product(int id) {
        ProductsVO vo = new ProductsVO();
        vo.setId(id);
        vo.setName("商品" + id);
        vo.setPrice(new BigDecimal("9.90"));
        return vo;
    }
}
