-- 开放画像属性 + 每用户条目上限配套迁移（本机已执行）。
-- 说明：属性由 Agent 根据用户语义动态生成，普通属性自动生效，不存在 pending 审核；
-- 服务端仅做证据/敏感信息/结构校验，属性注册表用于自动规范化与标签展示。
USE saleswithagent;

ALTER TABLE user_profile_entry
    ADD COLUMN attribute_label VARCHAR(100) NULL COMMENT '画像属性中文展示标签（动态属性由属性注册表提供）' AFTER attribute;

CREATE TABLE IF NOT EXISTS user_profile_attribute (
    attribute_key   VARCHAR(64) NOT NULL COMMENT '规范化属性 key（snake_case/attr_<hash>）',
    attribute_label VARCHAR(100) NOT NULL COMMENT '中文展示标签，例如 宠物/过敏源/喜欢的颜色',
    value_type      VARCHAR(16) NOT NULL DEFAULT 'string' COMMENT 'string/number/boolean/list',
    cardinality     VARCHAR(16) NOT NULL DEFAULT 'multi' COMMENT 'single=新值覆盖 / multi=多值累积',
    sensitivity     VARCHAR(16) NOT NULL DEFAULT 'normal' COMMENT 'normal/restricted/forbidden',
    source          VARCHAR(16) NOT NULL DEFAULT 'llm' COMMENT 'seed/llm/behavior',
    created_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (attribute_key),
    UNIQUE KEY uk_profile_attribute_label (attribute_label)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='用户画像开放属性注册表（自动生效，无 pending 审核）';

INSERT IGNORE INTO user_profile_attribute
    (attribute_key, attribute_label, value_type, cardinality, sensitivity, source)
VALUES
    ('category', '偏好品类', 'string', 'multi', 'normal', 'seed'),
    ('brand', '偏好品牌', 'string', 'multi', 'normal', 'seed'),
    ('flavor', '口味/风味', 'string', 'multi', 'normal', 'seed'),
    ('size', '尺码', 'string', 'single', 'normal', 'seed'),
    ('scene', '常用场景', 'string', 'single', 'normal', 'seed'),
    ('recipient', '常用对象', 'string', 'single', 'normal', 'seed'),
    ('budget_max', '最高预算', 'string', 'single', 'normal', 'seed'),
    ('budget_min', '最低预算', 'string', 'single', 'normal', 'seed'),
    ('avoid', '避开/忌口', 'string', 'multi', 'normal', 'seed'),
    ('style', '风格', 'string', 'multi', 'normal', 'seed'),
    ('other', '其他偏好', 'string', 'multi', 'normal', 'seed'),
    ('name', '称呼/姓名', 'string', 'single', 'normal', 'seed'),
    ('hobby', '兴趣爱好', 'string', 'multi', 'normal', 'seed'),
    ('interest', '兴趣', 'string', 'multi', 'normal', 'seed'),
    ('pet', '宠物', 'string', 'multi', 'normal', 'seed'),
    ('category_interest', '行为偏好品类', 'string', 'multi', 'normal', 'seed');

UPDATE user_profile_entry e
    JOIN user_profile_attribute a ON a.attribute_key = e.attribute
SET e.attribute_label = a.attribute_label
WHERE e.attribute_label IS NULL;
