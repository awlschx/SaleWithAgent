# 售后政策版本治理与发布 Runbook

## 1. 规则来源与版本同步

- **Java 规则元数据（订单级资格的唯一事实源）**：`SalesWithAgent/src/main/resources/after-sale/after-sale-rules.json`
  - 字段：`policy_id / policy_version / timezone / defaults / rules`；
  - 每条规则含 `id / title / priority / enabled / when / decision / reason_code / message`；
  - Java `AfterSaleRuleMetadataService` 加载该文件驱动 `precheck` 与 `apply` 的订单级判定；启动时若与 `app.after-sale.policy-version` 不一致直接失败。
- **Python 政策**：`app/policies/after_sale_policy.yaml`（`policy_version`），保存条款解释、citation、guidance 与同构规则条件。
- **Python 规则运行定位**：`precheck_after_sale` 以 Java `/internal/aftersales/precheck` 返回的 `decision/reason_code/matched_rule_id/order_rule_id` 为资格权威；Python 规则文件只用于：
  - 将 Java 结论映射为 citation/guidance/message 解释；
  - 政策回归金标评测（`scripts/eval_after_sale_policy.py`）；
  - 旧版 Java 缺少结论字段时的兼容回退（`decision_source=python_policy_fallback`）。
- Java 默认版本两处必须与 Python/元数据一致：
  - `src/main/resources/application.yaml`：`app.after-sale.policy-version: ${AFTER_SALE_POLICY_VERSION:<version>}`；
  - `AfterSaleServiceImpl`：`@Value("${app.after-sale.policy-version:<version>}")`。
- 本地检查：
  - 版本同步：`python scripts/check_policy_version_sync.py --java-root ..`
  - Java 规则元数据逐条对齐：`ci_policy_gate.py` 的 `rule_alignment`（也可直接调用 `app.policy_governance.check_rule_metadata_alignment`）。

## 2. 规则冲突/遮蔽分析

```bash
python scripts/analyze_policy_conflicts.py --policy app/policies/after_sale_policy.yaml
```

- 硬失败：`shadowed`（低优先级规则被高优先级完全遮蔽）、`unreachable`（条件不可能满足）、
  `same_priority_overlap`（同优先级依赖文件顺序）、`analysis_skipped`（枚举空间过大）。
- 软警告：`overlap`（部分场景被高优先级抢先命中）；需要确认这是预期的优先级设计。
  `--fail-on-overlap` 可把警告也作为失败用于严格评审。
- 当前 `2026-12-21.2` 基线：`shadowed=0 unreachable=0 same_priority=0 skipped=0`，存在预期内的 `overlap`。

## 3. CI 门禁

- 单仓模式：根仓库 `.github/workflows/policy-governance.yml` 同仓 checkout 后，在 `agent-service` 目录调用 `scripts/ci_policy_gate.py`；gate 内部以子进程调用 `scripts/eval_after_sale_policy.py`。
- 门禁内容：
  1. 版本同步：Python YAML / Java application.yaml / Java @Value 默认值；
  2. Java 规则元数据对齐：Python 规则与 Java `after-sale-rules.json` 逐条比对 id/title/priority/enabled/when/decision/reason_code/message；
  3. 规则冲突/遮蔽分析；
  4. 政策回归 28 例。
- 触发：Java 售后默认版本/元数据/实现变更、Python 政策与治理脚本变更、daily schedule、manual dispatch。
- 单仓后无需跨仓变量/Token（原 `JAVA_REPO_REPOSITORY` / `AGENT_SERVICE_REPOSITORY` 已移除），同仓 checkout 即可运行完整门禁。
- 本地等价门禁（在 `agent-service` 目录下执行）：

```bash
python scripts/ci_policy_gate.py \
  --java-root .. \
  --eval-report data/policy_eval_report.json \
  --json-report data/policy_governance_report.json
```

## 4. 政策变更与发布流水线（强制 RAG 绑定）

发布流程（`scripts/policy_release.py`，由 `app.policy_governance.release_policy` 实现）：

1. 更新 Java 规则元数据 + 两处 Java 默认版本 + Python `after_sale_policy.yaml`，保持三方一致；
2. 执行门禁：版本同步 + 规则元数据逐条对齐 + 冲突分析 + 政策回归；
3. **重建/校验 RAG 索引（发布前强制）**：
   - `--build-index` 调用 `python -m app.create_policy_milvus`，重建成功后写入
     `data/policy_index_receipt.json`（绑定 `policy_version + policy_sha256 + rows + rule_ids`）；
   - 不传 `--build-index` 时只校验已有回执 + 在线 `policies` 集合条款完整性，不回退为“直接发布”；
   - 回执不匹配、索引缺条款、`policy_version` 不一致时，**不归档、不写 manifest、返回非 0**；
4. 归档：`app/policies/archive/after_sale_policy_<version>.yaml`（同版本不同内容拒绝覆盖）；
5. 写入发布 manifest：`data/policy_release_manifest.json`（策略版本、政策 SHA-256、规则集合、门禁结果、索引回执/在线校验摘要、归档路径）；
6. 灰度：少量实例以 `AFTER_SALE_POLICY_FILE=<候选文件>` 启动候选版本，并确认索引包含对应版本；观察 `GET /metrics` 与 `GET /health/alerts` 后全量；
7. 回滚：使用 `app/policies/archive/` 旧版本 YAML + 重建对应索引版本。

命令：

```bash
python scripts/policy_release.py --dry-run
python scripts/policy_release.py --build-index --json-report data/policy_release_report.json
# 已有当前政策哈希对应的 RAG 重建回执且在线索引校验通过时，可不带 --build-index 发布
```

注意：

- `--build-index` 需要先停止占用 `data/milvus.db` 的 Python 服务；脚本不会自动杀进程；
- `--dry-run` 只做门禁与计划输出，不重建索引、不归档、不写 manifest；
- 发布 manifest 是版本发布绑定记录；CI 门禁本身不要求已有 manifest（PR/开发阶段尚未发布）。

## 5. 当前“灰度”边界

当前“灰度”是运维层能力（`AFTER_SALE_POLICY_FILE` 选择政策文件 + 实例级切换 + 指标/告警观察 + 回滚），
不是按用户/会话的流量染色；后者属于产品拍板项，未擅自引入。
