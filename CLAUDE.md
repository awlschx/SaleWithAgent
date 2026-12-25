# CLAUDE.md

本仓库的完整 AI 接手规范、命令速查与架构知识库统一维护在：

- **主入口（必读）**：[AGENTS.md](AGENTS.md)
- **深度知识库总索引**：[docs/knowledge-base/INDEX.md](docs/knowledge-base/INDEX.md)

请勿在 `CLAUDE.md` 中重复维护长篇细节，避免与 `AGENTS.md` 漂移。接手前牢记 5 条核心红线：

1. **禁止破坏工作区改动**：当前仓库含未提交的业务稳定性改造与 P0 修复，未经明确授权严禁执行 `git reset` / `git checkout --` / `git restore` / `git clean`，也不要擅自 `git commit` 或 `git push`。
2. **禁止硬编码任何真实密钥/口令**：仅使用环境变量名或占位符（模板见 `.env.example` 与 `agent-service/.env.example`）。
3. **跨服务契约与写安全**：Python 不直连 MySQL；所有写操作必须走显式意图门禁 + 只读 evidence 门禁（Tier B 经 HITL 二次确认）→ Java `POST /internal/agent/writes/{action}`；内部双向调用强制 `X-Internal-Token` fail-closed 与 `X-User-Id` 会话归属校验。
4. **只改现役多 Agent 图**：在线主链路位于 `agent-service/app/graph1/`（勿误改仅服务遗留同步路由的 `agent-service/app/graph.py`）；修改售后政策须同步三方版本并过 `agent-service/scripts/ci_policy_gate.py`。
5. **Milvus Lite 文件锁**：运行 `eval.py`、建库脚本或 `policy_release.py --build-index` 前，必须先停掉占用 `agent-service/data/milvus.db` 的 `uvicorn` 进程。
