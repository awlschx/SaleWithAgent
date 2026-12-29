package com.chx.saleswithagent;

import com.chx.saleswithagent.DTO.ProductQueryDTO;
import com.chx.saleswithagent.Search.ElasticsearchProductIndexClient;
import com.chx.saleswithagent.Search.ProductSearchDocument;
import com.chx.saleswithagent.Search.ProductSearchProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ES REST 客户端契约测试（JDK 内置 HttpServer 模拟 ES，不依赖外部服务）：
 * 验证索引创建 mapping、查询 DSL（多字段/中文分词/模糊/分类过滤/分页/排序）与文档写入/删除。
 */
class ElasticsearchProductIndexClientTest {

    private HttpServer server;
    private ObjectMapper objectMapper;
    private String mappingBody;
    private String searchBody;
    private String docBody;
    private int headRequests;
    private int mappingRequests;
    private int docPutRequests;
    private int docDeleteRequests;
    private boolean indexCreated;

    @BeforeEach
    void startServer() throws IOException {
        objectMapper = new ObjectMapper();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void createsIndexSearchesAndUpsertsProductDocument() throws Exception {
        ProductSearchProperties properties = new ProductSearchProperties();
        properties.setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setIndex("products_search");
        properties.setShards(1);
        properties.setReplicas(0);
        ElasticsearchProductIndexClient client = new ElasticsearchProductIndexClient(properties, objectMapper);

        ProductQueryDTO query = new ProductQueryDTO();
        query.setQ(" 降噪耳机 ");
        query.setCat("耳机");
        query.setSort("price");
        query.setOrder("desc");
        query.setPage(2);
        query.setSize(5);

        ElasticsearchProductIndexClient.SearchHits hits = client.search(query);
        assertEquals(2L, hits.total());
        assertEquals(List.of(2L, 1L), hits.ids());

        // 索引 mapping：含描述/详情字段、中文 cjk 分词、动态字段关闭
        assertNotNull(mappingBody);
        assertTrue(mappingBody.contains("\"description\""));
        assertTrue(mappingBody.contains("\"detail\""));
        assertTrue(mappingBody.contains("\"cjk\""));
        assertTrue(mappingBody.contains("\"pinyin_tokenizer\""));
        assertTrue(mappingBody.contains("\"product_pinyin_index\""));
        assertTrue(mappingBody.contains("\"product_pinyin_search\""));
        assertTrue(mappingBody.contains("\"edge_ngram\""));
        assertTrue(mappingBody.contains("\"whitespace\""));
        assertTrue(mappingBody.contains("\"min_gram\":2") || mappingBody.contains("\"min_gram\": 2"));
        assertTrue(mappingBody.contains("\"dynamic\":false") || mappingBody.contains("\"dynamic\": false"));

        // 中文查询 DSL：只走原文词法分支，不再送入拼音字段；模糊容错只作用于词法分支
        JsonNode request = objectMapper.readTree(searchBody);
        JsonNode bool = request.path("query").path("bool");
        JsonNode should = bool.path("should");
        assertEquals(1, should.size());
        JsonNode multiMatch = should.path(0).path("multi_match");
        assertEquals("降噪耳机", multiMatch.path("query").asText());
        assertEquals("AUTO", multiMatch.path("fuzziness").asText());
        assertTrue(multiMatch.path("fields").toString().contains("name^4"));
        assertTrue(multiMatch.path("fields").toString().contains("description^1.5"));
        assertTrue(multiMatch.path("fields").toString().contains("detail^1"));
        assertTrue(!multiMatch.path("fields").toString().contains(".pinyin"));
        assertEquals("耳机", bool.path("filter").path(0).path("term").path("category.keyword").asText());
        assertEquals(5, request.path("from").asInt());
        assertEquals(5, request.path("size").asInt());
        assertTrue(request.path("sort").path(0).has("price"));
        assertTrue(request.path("sort").path(0).path("price").path("order").asText().equals("desc"));

        // 第二次查询复用已创建索引，不重复 HEAD/PUT
        client.search(query);
        assertEquals(1, mappingRequests);
        assertEquals(1, headRequests);

        ProductSearchDocument document = new ProductSearchDocument(
                9L, "测试耳机", "默认", "耳机", "主动降噪卖点", "详细参数与使用说明",
                new BigDecimal("299.00"), 12, 8);
        client.upsert(document);
        JsonNode doc = objectMapper.readTree(docBody);
        assertEquals(9L, doc.path("id").asLong());
        assertEquals("主动降噪卖点", doc.path("description").asText());
        assertEquals("详细参数与使用说明", doc.path("detail").asText());
        assertEquals(12, doc.path("sales").asInt());
        assertEquals(1, docPutRequests);

        client.delete(9L);
        assertEquals(1, docDeleteRequests);
    }

    @Test
    void asciiQueryUsesSeparatePinyinBranchAndRelevanceSort() throws Exception {
        ProductSearchProperties properties = new ProductSearchProperties();
        properties.setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setIndex("products_search");
        ElasticsearchProductIndexClient client = new ElasticsearchProductIndexClient(properties, objectMapper);

        ProductQueryDTO query = new ProductQueryDTO();
        query.setQ("shouji");
        query.setPage(1);
        query.setSize(8);
        client.search(query);

        JsonNode request = objectMapper.readTree(searchBody);
        JsonNode bool = request.path("query").path("bool");
        JsonNode should = bool.path("should");
        assertEquals(2, should.size(), "拉丁查询应有原文词法 + 拼音两个 should 分支");

        JsonNode lexical = should.path(0).path("multi_match");
        assertEquals("AUTO", lexical.path("fuzziness").asText());
        assertTrue(lexical.path("fields").toString().contains("name^4"));

        JsonNode pinyin = should.path(1).path("multi_match");
        assertEquals("shouji", pinyin.path("query").asText());
        assertEquals("and", pinyin.path("operator").asText());
        assertTrue(pinyin.path("fuzziness").isMissingNode() || pinyin.path("fuzziness").isNull(),
                "拼音分支不能启用 fuzzy，否则短拼音会误召回大量无关商品");
        String pinyinFields = pinyin.path("fields").toString();
        assertTrue(pinyinFields.contains("name.pinyin^3.5"));
        assertTrue(pinyinFields.contains("category.pinyin^2"));
        assertTrue(pinyinFields.contains("spec.pinyin^1.5"));
        assertTrue(!pinyinFields.contains("description.pinyin"));
        assertTrue(!pinyinFields.contains("detail.pinyin"));

        assertTrue(request.path("sort").path(0).has("_score"),
                "关键词搜索默认按相关性排序，而不是 id 升序");
        assertTrue(request.path("sort").path(1).has("id"));
    }

    @Test
    void outageEntersCooldownAndRecoversAfterRestart() throws Exception {
        int port = server.getAddress().getPort();
        ProductSearchProperties properties = new ProductSearchProperties();
        properties.setUrl("http://127.0.0.1:" + port);
        properties.setIndex("products_search");
        properties.setConnectTimeoutMs(300);
        properties.setRequestTimeoutMs(500);
        properties.setCooldownSeconds(1);
        ElasticsearchProductIndexClient client = new ElasticsearchProductIndexClient(properties, objectMapper);

        ProductQueryDTO query = new ProductQueryDTO();
        query.setQ("耳机");
        query.setPage(1);
        query.setSize(5);

        // 1) ES 正常时走 ES 命中
        assertEquals(2L, client.search(query).total());
        assertTrue(client.isAvailable());

        // 2) 停掉 ES：抛不可用异常并进入冷却期
        server.stop(0);
        assertThrows(com.chx.saleswithagent.Search.ProductSearchUnavailableException.class,
                () -> client.search(query));
        assertFalse(client.isAvailable());

        // 3) ES 在原端口重启：冷却期过后自动恢复并重新走 ES
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", this::handle);
        server.start();
        Thread.sleep(1150);
        assertTrue(client.isAvailable());
        assertEquals(2L, client.search(query).total());
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        if ("HEAD".equals(method) && "/products_search".equals(path)) {
            headRequests++;
            int status = indexCreated ? 200 : 404;
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        if ("PUT".equals(method) && "/products_search".equals(path)) {
            mappingRequests++;
            mappingBody = readBody(exchange);
            indexCreated = true;
            respond(exchange, 200, "{\"acknowledged\":true}");
            return;
        }
        if ("POST".equals(method) && "/products_search/_search".equals(path)) {
            searchBody = readBody(exchange);
            respond(exchange, 200,
                    "{\"hits\":{\"total\":{\"value\":2},\"hits\":[{\"_id\":\"2\"},{\"_id\":\"1\"}]}}");
            return;
        }
        if ("PUT".equals(method) && "/products_search/_doc/9".equals(path)) {
            docPutRequests++;
            docBody = readBody(exchange);
            respond(exchange, 201, "{\"result\":\"created\"}");
            return;
        }
        if ("DELETE".equals(method) && "/products_search/_doc/9".equals(path)) {
            docDeleteRequests++;
            respond(exchange, 200, "{\"result\":\"deleted\"}");
            return;
        }
        respond(exchange, 404, "{\"error\":\"not found\"}");
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
