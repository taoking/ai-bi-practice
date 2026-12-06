# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**Sprint 4 已启动（计划与拆单进行中）**。Sprint 4 计划见 [docs/05-迭代/Sprint-4.md](docs/05-迭代/Sprint-4.md)；Sprint 3 记录见 [docs/05-迭代/Sprint-3.md](docs/05-迭代/Sprint-3.md)；关口决策见 [docs/07-工作流/关口记录.md](docs/07-工作流/关口记录.md)
- **G3 结论（Sprint 3，2026-12-06）**：1A 通过；2A 不砍线（Sprint 1～3 累计 R = 55.5 / 55.5 = 1.0，保持标准版全部 63 项进入 Sprint 4）；3A 容量维持 10 当量 / agent（允许前后端进度不均时借调空闲开发名额给较重一端）
- **Sprint 4 拆单完成（#178～#193，Milestone `v1.0`）**：
  - 基础设施/收尾：`#178` 计划、`#179` CI 切 `CONTRACT_SPRINT=4`、`#190` QA 全量 E2E 与 G3/G4 报告、`#191` 设计回写、`#192` 用户手册 `OP-14`、`#193` 发布制品 `OP-10`
  - 后端（7.625）：`#180` DS-16 SQL 安全校验（2.5）→ `#181` DT-02 SQL 数据集（1.625）→ `#182` DT-08 字段取值 + 启用 PIE + 既有引用提供者（1.0）→ `#183` DB-01/03/04 仪表盘全量后端 + V6（2.5）
  - 前端（10.125 + Spike 0）：`#184` 栅格组件 Spike（0）；线 A `#185` CH-08 饼图 + UX-09 引用弹窗 + 字符串 IN 下拉（1.125）→ `#186` DT-14 SQL 编辑器（2.5）→ `#187` DT-02 SQL 数据集页（1.625）；线 B `#188` DB-02 栅格布局（2.5）→ `#189` DB-01/03/04 仪表盘与全局筛选器（2.375）
- **当前看板**：Sprint 4 计划 PR（`#178`）与 CI 切换 PR（`#179`）提审中；另有 7 个 P2 遗留小项（`#155`、`#131`、`#126`、`#89`、`#85`、`#9`、`#8`）
- **演示环境**：本机 `aibi`（`http://localhost:18100`）已基于最新 `main` 重建运行，元数据库卷 `v2 → v5` 升级完成；不用时 `docker compose stop`，**不要** `down -v`

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 ✅（G3 2026-12-04）；Sprint 3 ✅（G3 2026-12-06）；Sprint 4 🔄（进行中） |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步：Sprint 4（v1.0 最后一个开发 Sprint）
依据《[取舍与版本方案](docs/01-方案探索/取舍与版本方案.md)》§4.1 与 Sprint 3 G3 决定（不砍线，保留全部 63 项）：
1. **制订 Sprint 4 计划**（`docs/05-迭代/Sprint-4.md`）并拆开 issue：
   - **后端（逐项约 7.625）**：`DS-16` SQL 安全校验（ADR-006 三层白名单）、`DT-02` SQL 数据集（子查询包裹 + 仅 ADMIN + 试运行/预览）、`DT-08` 字段取值枚举接口、`DB-01/03/04` 仪表盘 CRUD / 放入图表 / 全局筛选器与 `ExtraFilter` 接线、`UX-09` 删除返回引用详情列表 `details.references`、`AC-01` 越权；余力消化 `#89` / `#85`。
   - **前端（逐项约 10.125）**：`CH-08` 饼/环图及类型切换迁移、`DT-14` + `DT-02` SQL 编辑器与 SQL 数据集页、`DB-01/02/03/04` 仪表盘 CRUD / 栅格布局 / 放入图表 / 全局筛选器（含 `DT-08` 字符串 `IN` 候选值下拉）、`UX-09` 删除引用列表提示、`AC-01`。
   - **CI / 统筹**：`CONTRACT_SPRINT=4`（放开剩余 11 个操作至全部 47 个）、`#155` 等基础设施小项。
   - **QA & 发布准备**：主链路全量 E2E（数据源 → 数据集 → 图表 → 仪表盘 → 全局筛选）、SQL 安全对抗用例、G3 报告、操作手册 `OP-14` 与发布制品 `OP-10` → G4 发布 v1.0。
2. 沿用成功经验：前后端进度不一时可借调空闲名额并行推进（总开发 agent ≤ 2）；PR 合并前先本地验 `contract_scope.py`；回写按文档拆单；`review:pass` 严格由 `reviewer` 亲自打标。

## 未决与遗留
- **#89**（后端 P2）：累计评审建议含 MariaDB `@@version_comment`、MySQL 错误原文清洗客户端 IP、PG NaN/Infinity 与超范围年份、PG DATE 截断 Pacific/Apia 偏移、负偏移时区用例、Jackson `USE_BIG_DECIMAL_FOR_FLOATS`、`SpecToIr` `fieldsById()` O(1)、`listSourceColumns` / `previewSourceTable` 注解校验与单语句 `LEFT JOIN`。
- **其余 P2 小项**：`#155`（CI 缺工程文件应失败）、`#131`（review-gate 文档部分）、`#126`（`test_check_spec_samples.py` 等收尾）、`#85`（`LogSafeExceptions` 脱敏单测）、`#9`、`#8`。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`（未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（含管理员）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
