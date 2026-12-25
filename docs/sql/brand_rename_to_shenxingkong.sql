-- 品牌更名迁移：旧品牌名统一替换为“深星空”（幂等，可重复执行）
-- 覆盖商品主数据、搜索投影、客服会话及消息内容；ES 商品索引需在应用重启后重建（默认 products_search_v3）。

UPDATE products
SET name = REPLACE(name, '拾光百货', '深星空'),
    category = REPLACE(category, '拾光百货', '深星空'),
    spec = REPLACE(spec, '拾光百货', '深星空'),
    description = REPLACE(description, '拾光百货', '深星空'),
    detail = REPLACE(detail, '拾光百货', '深星空')
WHERE name LIKE '%拾光百货%'
   OR category LIKE '%拾光百货%'
   OR spec LIKE '%拾光百货%'
   OR description LIKE '%拾光百货%'
   OR detail LIKE '%拾光百货%';

UPDATE product_search_doc
SET name = REPLACE(name, '拾光百货', '深星空'),
    category = REPLACE(category, '拾光百货', '深星空'),
    spec = REPLACE(spec, '拾光百货', '深星空'),
    description = REPLACE(description, '拾光百货', '深星空'),
    detail = REPLACE(detail, '拾光百货', '深星空')
WHERE name LIKE '%拾光百货%'
   OR category LIKE '%拾光百货%'
   OR spec LIKE '%拾光百货%'
   OR description LIKE '%拾光百货%'
   OR detail LIKE '%拾光百货%';

UPDATE agent_messages
SET content = REPLACE(content, '拾光百货', '深星空')
WHERE content LIKE '%拾光百货%';

UPDATE agent_conversations
SET title = REPLACE(title, '拾光百货', '深星空'),
    last_message = REPLACE(last_message, '拾光百货', '深星空')
WHERE title LIKE '%拾光百货%'
   OR last_message LIKE '%拾光百货%';
