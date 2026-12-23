-- 商品搜索升级前置迁移：商品描述/详情字段 + product_search_doc 投影扩展 + 存量内容回填
-- 幂等：可重复执行；对应 Elasticsearch 商品搜索索引的文档来源。
-- 注意：本脚本不创建 Elasticsearch 索引；索引由 Java 启动/管理接口按实际 ES 环境创建。

-- 1) 商品主数据新增 description / detail
SET @schema = DATABASE();
SET @sql = (
    SELECT IF(COUNT(*) = 0,
              'ALTER TABLE products ADD COLUMN description VARCHAR(1000) NULL COMMENT ''商品描述/卖点'' AFTER spec',
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @schema AND TABLE_NAME = 'products' AND COLUMN_NAME = 'description'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(COUNT(*) = 0,
              'ALTER TABLE products ADD COLUMN detail TEXT NULL COMMENT ''商品详情'' AFTER description',
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @schema AND TABLE_NAME = 'products' AND COLUMN_NAME = 'detail'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 2) 搜索投影扩展（兼容旧 consumer/DB 查询；Elasticsearch 文档也从同一主数据生成）
SET @sql = (
    SELECT IF(COUNT(*) = 0,
              'ALTER TABLE product_search_doc ADD COLUMN spec VARCHAR(50) NULL COMMENT ''规格'' AFTER category',
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @schema AND TABLE_NAME = 'product_search_doc' AND COLUMN_NAME = 'spec'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(COUNT(*) = 0,
              'ALTER TABLE product_search_doc ADD COLUMN description VARCHAR(1000) NULL COMMENT ''商品描述/卖点'' AFTER spec',
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @schema AND TABLE_NAME = 'product_search_doc' AND COLUMN_NAME = 'description'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @sql = (
    SELECT IF(COUNT(*) = 0,
              'ALTER TABLE product_search_doc ADD COLUMN detail TEXT NULL COMMENT ''商品详情'' AFTER description',
              'SELECT 1')
    FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = @schema AND TABLE_NAME = 'product_search_doc' AND COLUMN_NAME = 'detail'
);
PREPARE stmt FROM @sql; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 3) 存量商品内容回填（只填空值，不覆盖后台已维护的内容）
-- 基础回填是可检索的结构化描述，不含营销承诺；后续由运营在商品管理补充真实文案。
UPDATE products
SET description = CONCAT(name, '｜', category, '｜规格：', spec)
WHERE description IS NULL OR TRIM(description) = '';

UPDATE products
SET detail = CONCAT(
        '商品名称：', name, CHAR(10),
        '商品分类：', category, CHAR(10),
        '商品规格：', spec, CHAR(10),
        '商品说明：拾光百货在售商品，价格、库存与活动信息以页面展示为准。'
    )
WHERE detail IS NULL OR TRIM(detail) = '';

-- 4) 同步 DB 搜索投影到最新字段，供旧查询/后续重建使用
INSERT INTO product_search_doc
    (product_id, name, category, spec, description, detail, price, sales, stock, updated_at)
SELECT id, name, category, spec, description, detail, price, sales, stock, NOW()
FROM products
ON DUPLICATE KEY UPDATE
    name = VALUES(name), category = VALUES(category), spec = VALUES(spec),
    description = VALUES(description), detail = VALUES(detail),
    price = VALUES(price), sales = VALUES(sales), stock = VALUES(stock), updated_at = NOW();

SELECT 'PRODUCT_SEARCH_ES_SCHEMA_OK' AS result;
