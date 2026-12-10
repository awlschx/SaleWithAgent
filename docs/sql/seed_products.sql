-- ============================================================
-- products 批量种子数据：2000 条，分 20 批（每批 100）
-- 依据：2026-12-04 实际 SHOW CREATE TABLE products
--   * 类目真实值：家居 / 服饰 / 数码 / 美妆 / 食品 / 运动（注意是"食品"，不是"咖啡"）
--   * 名称风格对齐现有数据："品类 + 卖点短语"，末尾加 4 位编号保证唯一
--   * hue 必须给值（前端用它生成占位图颜色），范围 0~360
--   * spec 统一 "默认"（与现有 16 条一致）
--   * 不写 flash_*，避免这批商品被当成秒杀
--   * created_at / updated_at 用表默认值，不显式插入
-- ============================================================

SET @seed_time = NOW();

DROP PROCEDURE IF EXISTS seed_products;
DELIMITER $$
CREATE PROCEDURE seed_products(IN p_start INT, IN p_count INT)
BEGIN
    INSERT INTO products (name, spec, category, price, original_price, sales, stock, hue)
    WITH RECURSIVE seq AS (
        SELECT p_start AS n
        UNION ALL
        SELECT n + 1 FROM seq WHERE n < p_start + p_count - 1
    )
    SELECT
        /* ---- 名称：36 个基础品名 + 4 位编号，保证唯一且风格一致 ---- */
        CONCAT(
            CASE MOD(seq.n - 1, 6)
                WHEN 0 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1,
                    '全棉四件套 亲肤磨毛', '北欧风落地台灯', '记忆棉护颈枕 慢回弹',
                    '不锈钢保温杯 316内胆', '折叠收纳箱 加厚', '香薰蜡烛 大豆蜡')
                WHEN 1 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1,
                    '纯棉宽松短袖T恤 男女同款', '防风连帽冲锋衣 秋冬加厚', '轻薄羽绒服 90白鸭绒',
                    '羊毛针织开衫 慵懒风', '工装直筒裤 复古水洗', '帆布休闲鞋 百搭款')
                WHEN 2 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1,
                    '无线蓝牙耳机 主动降噪', '智能手环 心率血氧监测', '机械键盘 87键热插拔',
                    '65W 氮化镓快充套装', '便携蓝牙音箱 重低音', '磁吸无线充电支架')
                WHEN 3 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1,
                    '氨基酸洁面乳 温和清洁', '保湿玻尿酸精华 补水', '温和卸妆水 眼唇可用',
                    '防晒隔离乳 SPF50+', '润唇膏 修护干裂', '舒缓保湿面膜 10片装')
                WHEN 4 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1,
                    '挂耳咖啡 中深烘 10包', '意式浓缩咖啡豆 500g', '冷萃咖啡液 6瓶装',
                    '椰香燕麦拿铁粉', '手冲滤杯套装 玻璃', '冻干水果茶 混合装')
                ELSE ELT(MOD((seq.n - 1) DIV 6, 6) + 1,
                    '轻量减震跑鞋 男女款', '速干运动T恤 透气', '专业跑步耳机 防汗',
                    '防滑瑜伽垫 加厚', '轻量跳绳 计数款', '运动水壶 大容量')
            END,
            ' ', LPAD(seq.n, 4, '0')
        ),
        '默认',
        /* ---- 类目 ---- */
        ELT(MOD(seq.n - 1, 6) + 1, '家居', '服饰', '数码', '美妆', '食品', '运动'),
        /* ---- 售价：类目基础价 + 变化量（对齐现有 49.9 ~ 499 的量级） ---- */
        ELT(MOD(seq.n - 1, 6) + 1, 129, 99, 199, 89, 39, 119) + MOD(seq.n * 17, 300),
        /* ---- 划线价：1.2 / 1.3 / 1.4 / 1.5 倍循环，不用固定比例 ---- */
        ROUND((ELT(MOD(seq.n - 1, 6) + 1, 129, 99, 199, 89, 39, 119) + MOD(seq.n * 17, 300))
              * (1.2 + MOD(seq.n, 4) * 0.1), 2),
        /* ---- 已售：对齐现有 780 ~ 4200 的量级 ---- */
        MOD(seq.n * 137, 4000) + 80,
        /* ---- 库存：对齐现有 60 ~ 500 ---- */
        MOD(seq.n * 53, 480) + 20,
        /* ---- hue：占位图色相，0~360 ---- */
        MOD(seq.n * 47, 360)
    FROM seq;

    SELECT ROW_COUNT() AS inserted_rows;
END$$
DELIMITER ;

-- ===== 分批执行：每批 100 条，共 20 批 =====
-- 递归 CTE 默认上限 cte_max_recursion_depth = 1000，所以每批必须 <= 1000
CALL seed_products(   1, 100);   -- 第 1 批
CALL seed_products( 101, 100);   -- 第 2 批
CALL seed_products( 201, 100);   -- 第 3 批
CALL seed_products( 301, 100);   -- 第 4 批
CALL seed_products( 401, 100);   -- 第 5 批
CALL seed_products( 501, 100);   -- 第 6 批
CALL seed_products( 601, 100);   -- 第 7 批
CALL seed_products( 701, 100);   -- 第 8 批
CALL seed_products( 801, 100);   -- 第 9 批
CALL seed_products( 901, 100);   -- 第 10 批
CALL seed_products(1001, 100);   -- 第 11 批
CALL seed_products(1101, 100);   -- 第 12 批
CALL seed_products(1201, 100);   -- 第 13 批
CALL seed_products(1301, 100);   -- 第 14 批
CALL seed_products(1401, 100);   -- 第 15 批
CALL seed_products(1501, 100);   -- 第 16 批
CALL seed_products(1601, 100);   -- 第 17 批
CALL seed_products(1701, 100);   -- 第 18 批
CALL seed_products(1801, 100);   -- 第 19 批
CALL seed_products(1901, 100);   -- 第 20 批

-- ===== 校验 =====
-- SELECT COUNT(*) FROM products;                              -- 16 + 2000 = 2016
-- SELECT category, COUNT(*) FROM products GROUP BY category;   -- 6 个类目各约 336
-- SELECT COUNT(DISTINCT name) FROM products;                   -- 2016（名称唯一）
-- SELECT * FROM products ORDER BY id DESC LIMIT 5;

-- ===== 回滚：只删本次导入 =====
-- DELETE FROM products WHERE created_at >= @seed_time;

-- ===== 补充索引（现有只有 idx_category / idx_flash_time） =====
-- 2000 条还不慢，但排序/价格筛选会走 filesort，先加上
-- CREATE INDEX idx_products_price ON products (price);
-- CREATE INDEX idx_products_sales ON products (sales);

-- ============================================================
-- 备用方案：客户端不支持 DELIMITER 时，用下面这段一次生成 2000 条
-- 必须先把递归上限调大（默认 1000）
-- ============================================================
-- SET SESSION cte_max_recursion_depth = 5000;
--
-- INSERT INTO products (name, spec, category, price, original_price, sales, stock, hue)
-- WITH RECURSIVE seq AS (
--     SELECT 1 AS n UNION ALL SELECT n + 1 FROM seq WHERE n < 2000
-- )
-- SELECT
--     CONCAT(
--         CASE MOD(seq.n - 1, 6)
--             WHEN 0 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1, '全棉四件套 亲肤磨毛', '北欧风落地台灯', '记忆棉护颈枕 慢回弹', '不锈钢保温杯 316内胆', '折叠收纳箱 加厚', '香薰蜡烛 大豆蜡')
--             WHEN 1 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1, '纯棉宽松短袖T恤 男女同款', '防风连帽冲锋衣 秋冬加厚', '轻薄羽绒服 90白鸭绒', '羊毛针织开衫 慵懒风', '工装直筒裤 复古水洗', '帆布休闲鞋 百搭款')
--             WHEN 2 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1, '无线蓝牙耳机 主动降噪', '智能手环 心率血氧监测', '机械键盘 87键热插拔', '65W 氮化镓快充套装', '便携蓝牙音箱 重低音', '磁吸无线充电支架')
--             WHEN 3 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1, '氨基酸洁面乳 温和清洁', '保湿玻尿酸精华 补水', '温和卸妆水 眼唇可用', '防晒隔离乳 SPF50+', '润唇膏 修护干裂', '舒缓保湿面膜 10片装')
--             WHEN 4 THEN ELT(MOD((seq.n - 1) DIV 6, 6) + 1, '挂耳咖啡 中深烘 10包', '意式浓缩咖啡豆 500g', '冷萃咖啡液 6瓶装', '椰香燕麦拿铁粉', '手冲滤杯套装 玻璃', '冻干水果茶 混合装')
--             ELSE     ELT(MOD((seq.n - 1) DIV 6, 6) + 1, '轻量减震跑鞋 男女款', '速干运动T恤 透气', '专业跑步耳机 防汗', '防滑瑜伽垫 加厚', '轻量跳绳 计数款', '运动水壶 大容量')
--         END, ' ', LPAD(seq.n, 4, '0')
--     ),
--     '默认',
--     ELT(MOD(seq.n - 1, 6) + 1, '家居', '服饰', '数码', '美妆', '食品', '运动'),
--     ELT(MOD(seq.n - 1, 6) + 1, 129, 99, 199, 89, 39, 119) + MOD(seq.n * 17, 300),
--     ROUND((ELT(MOD(seq.n - 1, 6) + 1, 129, 99, 199, 89, 39, 119) + MOD(seq.n * 17, 300)) * (1.2 + MOD(seq.n, 4) * 0.1), 2),
--     MOD(seq.n * 137, 4000) + 80,
--     MOD(seq.n * 53, 480) + 20,
--     MOD(seq.n * 47, 360)
-- FROM seq;
