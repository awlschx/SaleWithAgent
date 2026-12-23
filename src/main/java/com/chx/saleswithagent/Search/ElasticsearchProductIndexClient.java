package com.chx.saleswithagent.Search;

import com.chx.saleswithagent.DTO.ProductQueryDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Elasticsearch 商品索引薄客户端：直接使用 JDK HttpClient + ES REST API，不额外引入 ES Java SDK 依赖。
 *
 * 设计边界：
 * - 只负责索引创建、文档写入/删除、查询和重建；
 * - 连接失败/超时/非 2xx 抛 ProductSearchUnavailableException 并进入冷却期，由上层 ProductSearchService 自动降级 MySQL；
 * - 搜索结果只返回 id 与 total，最终展示字段由 MySQL 回表补齐，避免 ES 文档与商品主数据字段漂移。
 */
@Component
@Slf4j
public class ElasticsearchProductIndexClient {

    private static final Pattern INDEX_NAME = Pattern.compile("^[a-z0-9][a-z0-9_-]*$");
    private static final int BULK_CHUNK_SIZE = 500;

    private final ProductSearchProperties properties;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final String baseUrl;
    private final String index;
    private final String basicAuth;
    private volatile long unavailableUntilMillis = 0L;
    private volatile boolean indexReady = false;

    public ElasticsearchProductIndexClient(ProductSearchProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        String configuredIndex = properties.getIndex() == null ? "" : properties.getIndex().trim();
        if (!INDEX_NAME.matcher(configuredIndex).matches()) {
            throw new IllegalArgumentException("app.search.elasticsearch.index 非法: " + configuredIndex);
        }
        String configuredUrl = properties.getUrl() == null ? "" : properties.getUrl().trim();
        while (configuredUrl.endsWith("/")) {
            configuredUrl = configuredUrl.substring(0, configuredUrl.length() - 1);
        }
        if (configuredUrl.isEmpty()) {
            throw new IllegalArgumentException("app.search.elasticsearch.url 不能为空");
        }
        this.baseUrl = configuredUrl;
        this.index = configuredIndex;
        String username = properties.getUsername() == null ? "" : properties.getUsername().trim();
        String password = properties.getPassword() == null ? "" : properties.getPassword();
        this.basicAuth = username.isEmpty()
                ? ""
                : "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(Math.max(100, properties.getConnectTimeoutMs())))
                .build();
    }

    public boolean isEnabled() {
        return properties.isEnabled();
    }

    /**
     * 是否允许尝试 ES：开关打开且不在失败冷却期内。
     * 冷却期避免 ES 宕机时每个搜索请求都等待连接超时。
     */
    public boolean isAvailable() {
        return properties.isEnabled() && System.currentTimeMillis() >= unavailableUntilMillis;
    }

    public SearchHits search(ProductQueryDTO query) {
        ensureIndex();
        Map<String, Object> body = buildSearchBody(query);
        try {
            String json = objectMapper.writeValueAsString(body);
            HttpRequest request = builder("/" + index + "/_search")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = send(request);
            if (!is2xx(response.statusCode())) {
                throw failure("search", response);
            }
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode hitsNode = root.path("hits");
            JsonNode totalNode = hitsNode.path("total");
            long total = totalNode.isNumber() ? totalNode.asLong() : totalNode.path("value").asLong();
            List<Long> ids = new ArrayList<>();
            for (JsonNode hit : hitsNode.path("hits")) {
                JsonNode idNode = hit.path("_id");
                if (idNode.isMissingNode() || idNode.isNull()) {
                    idNode = hit.path("_source").path("id");
                }
                if (idNode.isMissingNode() || idNode.isNull()) {
                    continue;
                }
                try {
                    ids.add(Long.parseLong(idNode.asText()));
                } catch (NumberFormatException ignore) {
                    // 非商品 id 文档忽略，避免污染搜索结果
                }
            }
            return new SearchHits(ids, total);
        } catch (ProductSearchUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable("search", e);
        }
    }

    public void upsert(ProductSearchDocument doc) {
        if (doc == null) {
            return;
        }
        ensureIndex();
        try {
            String json = objectMapper.writeValueAsString(toSource(doc));
            HttpRequest request = builder("/" + index + "/_doc/" + doc.id() + "?refresh=wait_for")
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = send(request);
            if (!is2xx(response.statusCode())) {
                throw failure("upsert doc " + doc.id(), response);
            }
        } catch (ProductSearchUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable("upsert doc " + doc.id(), e);
        }
    }

    public void delete(long productId) {
        ensureIndex();
        try {
            HttpRequest request = builder("/" + index + "/_doc/" + productId + "?refresh=wait_for")
                    .DELETE().build();
            HttpResponse<String> response = send(request);
            if (response.statusCode() == 404 || is2xx(response.statusCode())) {
                return;
            }
            throw failure("delete doc " + productId, response);
        } catch (ProductSearchUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable("delete doc " + productId, e);
        }
    }

    /**
     * 全量重建：分批 bulk 写入当前商品，再由 delete_by_query 清理已不存在的旧文档。
     * 不使用 delete index，避免重建期间商品搜索完全不可用；重建期间搜索查询可能看到新旧混合结果，
     * 写完后通过 refresh 使新文档可见，业务侧可另行通过重建接口/监控确认完成。
     */
    public void rebuildAll(List<ProductSearchDocument> docs) {
        ensureIndex();
        List<ProductSearchDocument> safeDocs = docs == null ? List.of() : docs;
        for (int from = 0; from < safeDocs.size(); from += BULK_CHUNK_SIZE) {
            int to = Math.min(safeDocs.size(), from + BULK_CHUNK_SIZE);
            bulkIndex(safeDocs.subList(from, to));
        }
        refresh();
        deleteNotIn(safeDocs.stream().map(ProductSearchDocument::id).toList());
    }

    /**
     * 确保索引存在：不存在时创建带字段映射的索引；已存在时复用。
     * 索引映射字段与 ProductSearchDocument 对应，新增可检索字段需要同步修改 mapping 并重建索引。
     */
    public void ensureIndex() {
        if (!properties.isEnabled()) {
            throw new ProductSearchUnavailableException("Elasticsearch 已禁用");
        }
        if (System.currentTimeMillis() < unavailableUntilMillis) {
            // 熔断冷却期内直接快速失败，避免批量同步/连续请求反复等待连接超时
            throw new ProductSearchUnavailableException("Elasticsearch 暂不可用（冷却中）");
        }
        if (indexReady) {
            return;
        }
        synchronized (this) {
            if (indexReady) {
                return;
            }
            try {
                HttpRequest head = builder("/" + index).method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
                HttpResponse<String> headResponse = send(head);
                if (headResponse.statusCode() == 200) {
                    indexReady = true;
                    return;
                }
                if (headResponse.statusCode() != 404) {
                    throw failure("HEAD index", headResponse);
                }
                String mapping = objectMapper.writeValueAsString(buildIndexDefinition());
                HttpRequest put = builder("/" + index)
                        .header("Content-Type", "application/json")
                        .PUT(HttpRequest.BodyPublishers.ofString(mapping, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> putResponse = send(put);
                if (!is2xx(putResponse.statusCode())) {
                    throw failure("create index", putResponse);
                }
                indexReady = true;
                log.info("Elasticsearch 商品索引已创建 index={} url={}", index, baseUrl);
            } catch (ProductSearchUnavailableException e) {
                throw e;
            } catch (Exception e) {
                throw unavailable("ensure index", e);
            }
        }
    }

    public String indexName() {
        return index;
    }

    /**
     * 人工触发重建（后台重试入口）时跳过冷却窗口，允许 ES 恢复后立即重试。
     */
    public void resetCircuit() {
        unavailableUntilMillis = 0L;
        indexReady = false;
    }

    private void bulkIndex(List<ProductSearchDocument> docs) {
        if (docs.isEmpty()) {
            return;
        }
        try {
            StringBuilder ndjson = new StringBuilder();
            for (ProductSearchDocument doc : docs) {
                Map<String, Object> action = new LinkedHashMap<>();
                action.put("_index", index);
                action.put("_id", doc.id());
                ndjson.append(objectMapper.writeValueAsString(Map.of("index", action))).append('\n');
                ndjson.append(objectMapper.writeValueAsString(toSource(doc))).append('\n');
            }
            HttpRequest request = builder("/_bulk")
                    .header("Content-Type", "application/x-ndjson")
                    .POST(HttpRequest.BodyPublishers.ofString(ndjson.toString(), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = send(request);
            if (!is2xx(response.statusCode())) {
                throw failure("bulk index", response);
            }
            JsonNode root = objectMapper.readTree(response.body());
            if (root.path("errors").asBoolean(false)) {
                markUnavailable();
                throw new ProductSearchUnavailableException("ES bulk index 部分文档失败: "
                        + truncate(response.body(), 500));
            }
        } catch (ProductSearchUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable("bulk index", e);
        }
    }

    private void refresh() {
        try {
            HttpRequest request = builder("/" + index + "/_refresh")
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            HttpResponse<String> response = send(request);
            if (!is2xx(response.statusCode())) {
                throw failure("refresh", response);
            }
        } catch (ProductSearchUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable("refresh", e);
        }
    }

    private void deleteNotIn(List<Long> keepIds) {
        Map<String, Object> query;
        if (keepIds == null || keepIds.isEmpty()) {
            query = Map.of("match_all", Map.of());
        } else {
            List<Long> values = new ArrayList<>(keepIds);
            query = Map.of("bool", Map.of("must_not", List.of(Map.of("ids", Map.of("values", values)))));
        }
        try {
            String json = objectMapper.writeValueAsString(Map.of("query", query));
            HttpRequest request = builder("/" + index + "/_delete_by_query?conflicts=proceed")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = send(request);
            if (!is2xx(response.statusCode())) {
                throw failure("delete stale docs", response);
            }
            JsonNode root = objectMapper.readTree(response.body());
            if (root.path("failures").isArray() && root.path("failures").size() > 0) {
                markUnavailable();
                throw new ProductSearchUnavailableException("ES 清理旧文档失败: " + truncate(response.body(), 500));
            }
        } catch (ProductSearchUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw unavailable("delete stale docs", e);
        }
    }

    private Map<String, Object> buildSearchBody(ProductQueryDTO query) {
        int page = Math.max(1, query.getPage());
        int size = Math.min(100, Math.max(1, query.getSize()));
        String q = query.getQ() == null ? "" : query.getQ().trim();
        String cat = query.getCat() == null ? "" : query.getCat().trim();

        Map<String, Object> bool = new LinkedHashMap<>();
        if (!q.isEmpty()) {
            Map<String, Object> multiMatch = new LinkedHashMap<>();
            multiMatch.put("query", q);
            multiMatch.put("fields", List.of(
                    "name^4", "name.pinyin^3.5",
                    "category^2", "category.pinyin^2",
                    "spec^2", "spec.pinyin^1.5",
                    "description^1.5", "description.pinyin^1",
                    "detail^1", "detail.pinyin^0.5"));
            multiMatch.put("type", "best_fields");
            multiMatch.put("operator", "or");
            // 中文 cjk bigram 下用比例门槛，避免长词组因跨词 bigram 被 AND 误杀
            multiMatch.put("minimum_should_match", "60%");
            // 拼写容错；AUTO 对短词更保守，长词自动放宽
            multiMatch.put("fuzziness", "AUTO");
            bool.put("must", List.of(Map.of("multi_match", multiMatch)));
        } else {
            bool.put("must", List.of(Map.of("match_all", Map.of())));
        }
        if (!cat.isEmpty()) {
            // category 现在是 text（含 pinyin 子字段），精确过滤使用 keyword 子字段
            bool.put("filter", List.of(Map.of("term", Map.of("category.keyword", cat))));
        }

        String sort = query.getSort() == null ? "" : query.getSort().trim().toLowerCase(Locale.ROOT);
        String order = "desc".equalsIgnoreCase(query.getOrder()) ? "desc" : "asc";
        String field = switch (sort) {
            case "sales" -> "sales";
            case "price" -> "price";
            default -> "id";
        };
        List<Map<String, Object>> sorts = new ArrayList<>();
        sorts.add(Map.of(field, Map.of("order", order)));
        if (!"id".equals(field)) {
            sorts.add(Map.of("id", Map.of("order", "asc")));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", Map.of("bool", bool));
        body.put("from", (page - 1) * size);
        body.put("size", size);
        body.put("track_total_hits", true);
        body.put("_source", false);
        body.put("sort", sorts);
        return body;
    }

    private Map<String, Object> buildIndexDefinition() {
        Map<String, Object> pinyinIndexAnalyzer = new LinkedHashMap<>();
        pinyinIndexAnalyzer.put("type", "text");
        pinyinIndexAnalyzer.put("analyzer", "product_pinyin_index");
        pinyinIndexAnalyzer.put("search_analyzer", "product_pinyin_search");

        Map<String, Object> name = new LinkedHashMap<>();
        name.put("type", "text");
        name.put("analyzer", "cjk");
        name.put("search_analyzer", "cjk");
        name.put("fields", Map.of(
                "keyword", Map.of("type", "keyword", "ignore_above", 256),
                "pinyin", pinyinIndexAnalyzer));

        Map<String, Object> category = new LinkedHashMap<>();
        category.put("type", "text");
        category.put("analyzer", "cjk");
        category.put("search_analyzer", "cjk");
        category.put("fields", Map.of(
                "keyword", Map.of("type", "keyword", "ignore_above", 256),
                "pinyin", pinyinIndexAnalyzer));

        Map<String, Object> textCjk = new LinkedHashMap<>();
        textCjk.put("type", "text");
        textCjk.put("analyzer", "cjk");
        textCjk.put("search_analyzer", "cjk");
        textCjk.put("fields", Map.of("pinyin", pinyinIndexAnalyzer));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("id", Map.of("type", "long"));
        properties.put("name", name);
        properties.put("category", category);
        properties.put("spec", textCjk);
        properties.put("description", textCjk);
        properties.put("detail", textCjk);
        properties.put("price", Map.of("type", "double"));
        properties.put("sales", Map.of("type", "integer"));
        properties.put("stock", Map.of("type", "integer"));

        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("number_of_shards", Math.max(1, this.properties.getShards()));
        settings.put("number_of_replicas", Math.max(0, this.properties.getReplicas()));
        settings.put("analysis", buildPinyinAnalysis());

        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("settings", settings);
        definition.put("mappings", Map.of("dynamic", false, "properties", properties));
        return definition;
    }

    /**
     * analysis-pinyin 分析链：
     * - product_pinyin_index：中文 -> 全拼/首字母/joined 全拼等 token，再套 edge_ngram，支持“jiangzao”匹配“降噪耳机”；
     * - product_pinyin_search：查询侧只做 pinyin tokenizer + lowercase，不做 edge_ngram，避免查询被拆成过多前缀造成噪声。
     */
    private Map<String, Object> buildPinyinAnalysis() {
        Map<String, Object> pinyinTokenizer = new LinkedHashMap<>();
        pinyinTokenizer.put("type", "pinyin");
        pinyinTokenizer.put("keep_original", false);
        pinyinTokenizer.put("keep_first_letter", true);
        pinyinTokenizer.put("keep_separate_first_letter", false);
        pinyinTokenizer.put("keep_full_pinyin", true);
        pinyinTokenizer.put("keep_joined_full_pinyin", true);
        pinyinTokenizer.put("keep_none_chinese", true);
        pinyinTokenizer.put("keep_none_chinese_together", true);
        pinyinTokenizer.put("keep_none_chinese_in_first_letter", true);
        pinyinTokenizer.put("keep_none_chinese_in_joined_full_pinyin", false);
        pinyinTokenizer.put("none_chinese_pinyin_tokenize", true);
        pinyinTokenizer.put("lowercase", true);

        Map<String, Object> edgeNgram = new LinkedHashMap<>();
        edgeNgram.put("type", "edge_ngram");
        edgeNgram.put("min_gram", 1);
        edgeNgram.put("max_gram", 40);

        Map<String, Object> indexAnalyzer = new LinkedHashMap<>();
        indexAnalyzer.put("type", "custom");
        indexAnalyzer.put("tokenizer", "pinyin_tokenizer");
        indexAnalyzer.put("filter", List.of("lowercase", "pinyin_edge_ngram"));

        Map<String, Object> searchAnalyzer = new LinkedHashMap<>();
        searchAnalyzer.put("type", "custom");
        searchAnalyzer.put("tokenizer", "pinyin_tokenizer");
        searchAnalyzer.put("filter", List.of("lowercase"));

        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("tokenizer", Map.of("pinyin_tokenizer", pinyinTokenizer));
        analysis.put("filter", Map.of("pinyin_edge_ngram", edgeNgram));
        analysis.put("analyzer", Map.of(
                "product_pinyin_index", indexAnalyzer,
                "product_pinyin_search", searchAnalyzer));
        return analysis;
    }

    private Map<String, Object> toSource(ProductSearchDocument doc) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("id", doc.id());
        source.put("name", doc.name());
        source.put("spec", doc.spec());
        source.put("category", doc.category());
        source.put("description", doc.description());
        source.put("detail", doc.detail());
        source.put("price", doc.price());
        source.put("sales", doc.sales());
        source.put("stock", doc.stock());
        return source;
    }

    private HttpRequest.Builder builder(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofMillis(Math.max(100, properties.getRequestTimeoutMs())));
        if (!basicAuth.isEmpty()) {
            builder.header("Authorization", basicAuth);
        }
        return builder;
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            markUnavailable();
            throw new ProductSearchUnavailableException("ES 请求被中断", e);
        } catch (IOException e) {
            markUnavailable();
            throw new ProductSearchUnavailableException("ES 请求失败: " + e.getMessage(), e);
        }
    }

    private ProductSearchUnavailableException failure(String action, HttpResponse<String> response) {
        markUnavailable();
        String message = "ES " + action + " 失败 status=" + response.statusCode()
                + " body=" + truncate(response.body(), 500);
        log.warn(message);
        return new ProductSearchUnavailableException(message);
    }

    private ProductSearchUnavailableException unavailable(String action, Exception cause) {
        markUnavailable();
        String message = "ES " + action + " 异常: " + cause.getMessage();
        log.warn(message, cause);
        return new ProductSearchUnavailableException(message, cause);
    }

    private void markUnavailable() {
        indexReady = false;
        unavailableUntilMillis = System.currentTimeMillis() + Math.max(1, properties.getCooldownSeconds()) * 1000L;
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLength ? value : value.substring(0, maxLength) + "...";
    }

    public record SearchHits(List<Long> ids, long total) {
    }
}
