package com.chx.saleswithagent.Search;

/**
 * Elasticsearch 暂不可用或响应异常：由搜索服务捕获并降级到 MySQL。
 */
public class ProductSearchUnavailableException extends RuntimeException {
    public ProductSearchUnavailableException(String message) {
        super(message);
    }

    public ProductSearchUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
