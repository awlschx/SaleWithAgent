-- ============================================================
-- 深星空（SalesWithAgent）空库测试种子数据（仅限本地开发 / 测试环境！）
--
-- ⚠️ 安全提示：
--   本文件仅用于本地空库演示与回归验证，严禁在生产环境执行！
--   测试顾客账号：13800138000 / test123456（BCrypt cost=10）
--   （管理员账号 admin / admin123456 由 docs/sql/admin_account.sql 创建）
--
-- 说明：
--   - 全部幂等，可安全重复执行；
--   - 不写死 USE <db>，请通过 scripts/init-db.ps1 -WithSeed 或 init-db.sh --with-seed 执行；
--   - 若需要 2000 条大商品目录，请额外传 -WithBulkProducts / --with-bulk-products。
-- ============================================================

-- 1) 开发测试顾客账号
INSERT INTO users (phone, password, nickname)
SELECT '13800138000',
       '$2a$10$y8483Cg4/Oe5.PzlUzMSpO/CnERdOCwauughcWw6Lj2.MdUTGjvBG',
       '深星空测试用户'
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM users WHERE phone = '13800138000');

-- 2) 测试用户的默认收货地址（保障登录后可直接下单）
SET @test_user_id := (SELECT id FROM users WHERE phone = '13800138000' LIMIT 1);
INSERT INTO addresses (user_id, name, phone, region, detail, is_default)
SELECT @test_user_id, '测试收货人', '13800138000', '上海市浦东新区', '张江高科示范路 88 号', 1
FROM DUAL
WHERE @test_user_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM addresses WHERE user_id = @test_user_id);

-- 3) 覆盖 6 大类目的 12 件代表性测试商品（含 description / detail）
INSERT INTO products (name, spec, category, description, detail, price, original_price, sales, stock, hue)
SELECT s.name, s.spec, s.category, s.description, s.detail, s.price, s.original_price, s.sales, s.stock, s.hue
FROM (
    SELECT '北欧风落地台灯 测试款' AS name, '默认' AS spec, '家居' AS category,
           '简约金属灯杆｜三档调光护眼' AS description,
           '深星空测试商品，用于本地空库初始化与下单/售后预检流程验证。' AS detail,
           199.00 AS price, 259.00 AS original_price, 320 AS sales, 100 AS stock, 35 AS hue
    UNION ALL SELECT '全棉四件套 亲肤磨毛 测试款', '1.8m床', '家居',
           '100%全棉面料｜四季通用', '深星空测试商品，柔软透气，支持常规售后预检验证。',
           249.00, 329.00, 510, 80, 210
    UNION ALL SELECT '纯棉宽松短袖T恤 测试款', 'L码', '服饰',
           '重磅纯棉｜透气不透肉', '深星空测试商品，百搭基础款，库存充足。',
           89.00, 129.00, 860, 150, 180
    UNION ALL SELECT '防风连帽冲锋衣 测试款', 'XL码', '服饰',
           '三防面料｜户外通勤两用', '深星空测试商品，轻量化防风防水涂层。',
           299.00, 399.00, 240, 60, 145
    UNION ALL SELECT '无线蓝牙耳机 主动降噪 测试款', '标准版', '数码',
           '深度主动降噪｜长续航充电仓', '深星空测试商品，蓝牙5.3稳定连接，适合通勤与办公。',
           299.00, 399.00, 1250, 120, 230
    UNION ALL SELECT '机械键盘 87键热插拔 测试款', '茶轴', '数码',
           '热插拔轴座｜多模无线连接', '深星空测试商品，PBT键帽耐磨手感好。',
           269.00, 349.00, 640, 90, 265
    UNION ALL SELECT '氨基酸洁面乳 测试款', '120g', '美妆',
           '温和清洁｜洗后不紧绷', '深星空测试商品，适合日常早晚洁面。',
           79.00, 109.00, 930, 200, 330
    UNION ALL SELECT '保湿玻尿酸精华 测试款', '30ml', '美妆',
           '三重玻尿酸｜深层补水锁水', '深星空测试商品，清爽易吸收。',
           139.00, 189.00, 480, 110, 300
    UNION ALL SELECT '挂耳咖啡 中深烘 测试款', '10包/盒', '食品',
           '新鲜烘焙｜坚果巧克力风味', '深星空测试商品，独立氮气锁鲜包装。',
           49.90, 69.00, 1580, 300, 25
    UNION ALL SELECT '冻干水果茶 混合装 测试款', '12颗/盒', '食品',
           '冷热水即溶｜果香清爽', '深星空测试商品，适合办公室日常饮用。',
           39.90, 59.00, 740, 220, 55
    UNION ALL SELECT '轻量减震跑鞋 测试款', '42码', '运动',
           '回弹中底｜透气网面', '深星空测试商品，适合日常慢跑与通勤。',
           259.00, 349.00, 670, 85, 195
    UNION ALL SELECT '防滑瑜伽垫 加厚 测试款', '10mm', '运动',
           '高密度环保材质｜双面防滑', '深星空测试商品，附收纳绑带。',
           99.00, 139.00, 410, 140, 120
) s
WHERE NOT EXISTS (SELECT 1 FROM products p WHERE p.name = s.name);

-- 同步到 DB 搜索投影表
INSERT INTO product_search_doc
    (product_id, name, category, spec, description, detail, price, sales, stock, updated_at)
SELECT id, name, category, spec, description, detail, price, sales, stock, NOW()
FROM products
ON DUPLICATE KEY UPDATE
    name = VALUES(name), category = VALUES(category), spec = VALUES(spec),
    description = VALUES(description), detail = VALUES(detail),
    price = VALUES(price), sales = VALUES(sales), stock = VALUES(stock), updated_at = NOW();

-- 4) 首页轮播图（2 条）
INSERT INTO banners (title, description, button_text, bg_color, link_type, link_target, sort, enabled)
SELECT b.title, b.description, b.button_text, b.bg_color, b.link_type, b.link_target, b.sort, 1
FROM (
    SELECT '深星空 · 甄选生活好物' AS title,
           '覆盖家居、数码、服饰、美妆、食品、运动 6 大品类' AS description,
           '立即选购' AS button_text, '#1f2937' AS bg_color,
           'category' AS link_type, '数码' AS link_target, 1 AS sort
    UNION ALL SELECT '智能客服 · 一站式订单与售后助手',
           '查订单、算优惠、预检售后资格，实时响应',
           '咨询客服', '#312e81', 'route', 'support', 2
) b
WHERE NOT EXISTS (SELECT 1 FROM banners existing WHERE existing.title = b.title);

-- 5) 可领取优惠券模板（2 张）
INSERT INTO coupon_templates (title, min_amount, off_amount, category, valid_days, total_stock, claimed_count, status)
SELECT c.title, c.min_amount, c.off_amount, c.category, c.valid_days, c.total_stock, 0, 1
FROM (
    SELECT '新人满 100 减 15' AS title, 100.00 AS min_amount, 15.00 AS off_amount,
           NULL AS category, 30 AS valid_days, 1000 AS total_stock
    UNION ALL SELECT '满 200 减 30 全场券', 200.00, 30.00, NULL, 30, 1000
) c
WHERE NOT EXISTS (SELECT 1 FROM coupon_templates existing WHERE existing.title = c.title);

SELECT 'SEED_TEST_DATA_OK' AS result;
