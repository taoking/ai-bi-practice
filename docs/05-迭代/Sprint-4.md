# Sprint 4：仪表盘、全局筛选器、SQL 数据集与 v1.0 发布准备

依据：《[取舍与版本方案](../01-方案探索/取舍与版本方案.md)》§4.1 Sprint 4 行，[PRD](../03-设计/PRD.md) 中标 Sprint 4 的用户故事，[Sprint-3.md](Sprint-3.md) §2.3 / §6.4 移入条目与 G3 决定（[关口记录](../07-工作流/关口记录.md) 2026-12-06：累计 R = 1.0 不砍线，保留标准版全部 63 项进入 Sprint 4；容量维持 10 当量 / agent，允许前后端进度不均时借调空闲开发名额给较重一端）。Milestone `v1.0`。计划工作项 #178。

## 1. 目标与 G3 / G4 验收

- **主链路 E2E（PG / MySQL 各跑一遍）**：示例库 → 同步元数据 → 单表与 SQL 数据集 → 图表（含柱状图与饼/环图）→ 仪表盘（放入两张同数据集图表、12 列栅格拖动与缩放保存后重开断言坐标一致）→ 全局筛选器（选择「华东」后两张图表数值均严格对齐 `sample-data/expected/expected.json`，重置恢复全量）（#190）。等待只用 `data-render-state`，无固定 sleep。
- **SQL 安全对抗验收**：词法白名单、单语句只读 `SELECT`、禁用子句（`INTO` / `FOR UPDATE` 等）、系统 schema、PG 表名 schema 前缀、函数白名单全部通过单元测试与 E2E 对抗用例；有写权限账号经由 SQL 数据集尝试写入被只读事务拒绝（US-14 / US-19 / ADR-006）。
- **删除引用保护（US-72）**：数据源 ← 数据集、数据集 ← 图表/仪表盘筛选器、字段 ← 图表/仪表盘筛选器、图表 ← 仪表盘、用户 ← 名下资源，删除时返回 409 `RESOURCE_IN_USE`（或改 SQL 删字段返回 422 `DATASET_FIELD_IN_USE`）并附 `details.references` 与 `details.total`，前端弹窗列出且可点击跳转。
- **全量越权覆盖（AC-01 / DoD）**：Sprint 4 新增全部 11 个接口（SQL 数据集 3、字段取值 1、仪表盘 7）均覆盖未登录 401、无 CSRF 403、角色越权 403、非所有者 403，及 VIEWER 传非本仪表盘 `filterId` → 400。
- **契约全量零差异**：`CONTRACT_SPRINT=4` 下（#179），后端收官后 CI `contract` 检查全部 **47 / 47 操作 0 差异、0 未实现**。
- **G4 发布准备**：完成用户手册 `OP-14`（#192，含主链路截图）与发布制品 `OP-10`（#193，镜像 `v1.0.0`、`docker-compose`、`CHANGELOG.md` 含已知问题与 G1 第 10 题约束），Sprint 4 G3 通过后进入 **G4 发布 v1.0**。

## 2. 范围说明

### 2.1 容量与并行借调说明

- 按《取舍与版本方案》§0.2 中值口径逐项核算（与 [Sprint-3.md](Sprint-3.md) §6.1 一致）：
  - **后端计划当量 = 7.625**（低于容量 10，余量 2.375）。
  - **前端计划当量 = 10.125**（微超容量 10 仅 0.125，约 1.25%）。
- 依据 Sprint 3 G3 决定（3A，[关口记录](../07-工作流/关口记录.md)）：允许前后端进度不均时把空闲开发名额借调给较重一端（总开发 agent 上限仍为 2）。前端按模块拆为两条**业务目录隔离、共享文件按合并顺序错峰**的并行线——**图表与 SQL 数据集线**（#185 → #186 → #187）与**仪表盘线**（#184 Spike → #188 → #189）——后端收官后（或进入串行等待时）可借调空闲名额并行推进，确保一个 Sprint 收官 v1.0（总计 4 个 Sprint，低于 G1 上限 6 个）。

### 2.2 从前序 Sprint 移入与待落项

| 来源 | 条目 | 落到 |
|---|---|---|
| Sprint-3.md §2.3 | US-72 删除被引用资源返回引用详情列表（`details.references`） | 后端 #182、#183；前端 #185 |
| Sprint-3.md §2.3 | US-52 图表编辑器字符串 `IN` / `NOT_IN` 候选值下拉（随 DT-08） | 后端 #182；前端 #185（真栈联调在 #187 / #189） |
| Sprint-3.md §2.3 | US-32 SQL 数据集预览（随 DT-02） | 后端 #181；前端 #187 |
| Sprint-3.md §2.3 | US-50 切到饼图的迁移规则（随 CH-08） | 前端 #185 |
| Sprint-2.md §2.1 | US-21 把 SQL 数据集包成子查询 | 后端 #181 |
| PRD US-14 | 有写权限账号经由 SQL 数据集执行写入被只读事务拒绝 | 后端 #181 |
| Sprint-3 后端代码 | `QueryService` 放开 `ChartType.PIE` + `pie-region.json` 跨库对齐 `expected.json` | 后端 #182 |
| [ADR-001](../04-决策/ADR-001-组件版本锁定.md) 后续动作 3 | DB-02 开工前栅格组件 Spike（`grid-layout-plus` vs `gridstack`），回写 ADR-001 | 前端 #184（计划外，0 当量） |

## 3. 工作项

当量按《取舍与版本方案》§0.2 中值：S 0.75、M 2.5，"前后"项两边各半；`AC-01` 每端 0.75 分摊到写接口 / 角色守卫 issue 中。全部开发 issue 均满足 `size:S`（≤ 1）或 `size:M`（1～3），无 `size:L`。

### 3.1 后端（backend-dev）

| issue | 内容 | 功能项 | 当量 | 共享文件 | 依赖 |
|---|---|---|---|---|---|
| #180 | SQL 安全校验（`query.sqlguard`：词法白名单、JSqlParser 5.4 AST/子句/系统 schema/PG schema 前缀/函数白名单、`ValidatedSql`） | DS-16 | 2.5 | `backend/pom.xml`（引入 JSqlParser 5.4） | main |
| #181 | SQL 数据集后端（`SqlDryRunQuery`、`SqlFieldInferenceQuery`、`Source.SqlDataset`、`SubquerySource`、创建/修改/试运行、字段对齐与 `DATASET_FIELD_IN_USE`、有写权限只读事务拦截、越权） | DT-02（后端 1.25）、AC-01（一半 0.375） | 1.625 | 无新增迁移（复用 V4 列） | #180 |
| #182 | 字段取值枚举（`FieldValuesQuery`、`GET /api/datasets/{id}/fields/{fieldId}/values`、`UNKNOWN` 字段 400）、启用 `ChartType.PIE` 与 `pie-region.json` 跨库集成测试、既有模块引用提供者（`dataset.references`、`chart.references`）与 `chart.api.ChartDirectory` | DT-08（0.75）、UX-09（后端 0.25） | 1.0 | `application.yml`、`.env.example`（`BI_FIELD_VALUES_LIMIT`） | #181 |
| #183 | 仪表盘全量后端（迁移 `V6__create_dashboard.sql`、CRUD/列表/布局与筛选器校验、`dashboard_chart`/`dashboard_filter_usage`、图表取数 `ExtraFilter` 接线、筛选器取值、`dashboard.references`、越权） | DB-01（0.375）、DB-03（0.375）、DB-04（1.25）、UX-09（0.125）、AC-01（一半 0.375） | 2.5 | `V6__create_dashboard.sql` | #182 |
| | **合计** | | **7.625** | | |

- 后端余量 2.375：#183 收官后优先按 G3 3A 借调空闲名额给前端并行推进；两端均收官且有余力时再穿插处理 P2 后端小项 `#89`、`#85`（不计当量）。

### 3.2 前端（frontend-dev）

| issue | 内容 | 功能项 | 当量 | 共享文件 | 依赖 |
|---|---|---|---|---|---|
| #184 | 仪表盘栅格组件 Spike（`grid-layout-plus` vs `gridstack`），结论回写 ADR-001 | —（计划外） | 0 | `docs/04-决策/ADR-001-组件版本锁定.md` | main |
| #185 | 饼/环图注册渲染与迁移（`charts/pie/`）、删除引用详情列表弹窗（覆盖用户/数据源/数据集/图表）、图表编辑器字符串 `IN`/`NOT_IN` 候选值下拉 | CH-08（0.75）、UX-09（前端 0.375） | 1.125 | `charts/index.ts`、`stores/ui.ts`、`App.vue` | main（联调等 #182） |
| #186 | SQL 编辑器组件（CodeMirror 6 + PG/MySQL 方言、`SchemaTree` 字段点击插入、`Ctrl/Cmd+Enter` 试运行、行号高亮、未保存离开提示） | DT-14 | 2.5 | `frontend/package.json` + `package-lock.json`（CodeMirror 6） | #185（独立目录可衔接；`package.json` 严禁与 #188 并行改） |
| #187 | SQL 数据集新建页（`/datasets/new-sql`）与详情编辑/预览页（SQL 标签仅 `ADMIN` 可见，`EDITOR` 不展示 SQL）、字段引用冲突与乐观锁、角色守卫 | DT-02（前端 1.25）、AC-01（一半 0.375） | 1.625 | `router/routes.ts`（复用既有 `auth.can('dataset.sql')`） | #186（联调等 #181、#182） |
| #188 | 仪表盘 12 列栅格布局组件（按 Spike 结论封装 `DashboardGrid`，最小 2×2、编辑/查看态切换、resize 自适应） | DB-02 | 2.5 | `frontend/package.json` + `package-lock.json`（栅格库） | #184（且待 #186 涉及 `package.json` 合入后改） |
| #189 | 仪表盘列表、查看/编辑页、放入图表（含跳转新建自动保存）、全局筛选器（`FilterBar`、`FilterConfigDialog`、`ignoredFilterIds`）、角色控制与全量真栈联调 | DB-01（0.375）、DB-03（0.375）、DB-04（1.25）、AC-01（一半 0.375） | 2.375 | `router/routes.ts`、`ChartEditorView.vue`（复用既有 `auth.can('dashboard.*')`） | #188、#183（且待 #187 涉及 `router/routes.ts` 合入后改；提审前完成真栈联调） |
| | **合计（计划内）** | | **10.125** | | |

- **联调规则**：沿用 Sprint 3 成功做法——前端按 `openapi.yaml` 用类型化固定数据开发，评审通过即可合入计完成当量；真接口联调落到下游单验收：#185 的字符串 `IN` 下拉与引用弹窗 → #187（待 #181、#182 合入后）；#187 的 SQL 数据集 → #187 或 #189；#189 提评审前必须待 #183 合入并在独立栈完成全部 Sprint 4 真接口联调。
- **共享文件独占（章程 §8）**：同一共享文件同一时间只允许一个 agent 修改（先合后改，绝不并行改锁文件或路由表）。具体约束：#186（加 CodeMirror 6）与 #188（加栅格库）共享 `frontend/package.json` + `package-lock.json`，后单须待前单合入并同步 `origin/main` 后再改；#187 与 #189 共享 `router/routes.ts`，同理先合后改；`stores/auth.ts` 已完整定义 `dataset.sql` 与 `dashboard.*` 动作，两单均直接复用不改该文件。

### 3.3 统筹者、QA、architect（不计入开发当量）

| issue | 负责人 | 内容 | 时点 |
|---|---|---|---|
| #178 | 统筹者 | 本计划与拆单 | 立即 |
| #179 | 统筹者 | CI 切 `CONTRACT_SPRINT=4`（`CONTRACT_CUT_TIER=0`） | 第一个开发 PR 合并前 |
| #190 | qa | 第一批（#181/#182/#185/#187 后）：SQL 数据集、安全对抗、饼图、引用保护 E2E；第二批（#183/#189 后）：两库主链路、栅格持久化、全局筛选器、全量越权、截图采集与 G3/G4 QA 报告 | 分两批推进 |
| #191 | architect | 设计回写（按文档拆单并行：架构/数据模型 vs PRD/契约/ADR） | 随 PR 记录，Sprint 末做 |
| #192 | 统筹者（文档） | 用户手册 `OP-14`（`docs/08-用户手册.md` + E2E 主链路截图 + `README.md` 入口） | #190 截图产出后 |
| #193 | 统筹者 | 发布制品 `OP-10`（`v1.0.0` 镜像标签、Compose 引用、`CHANGELOG.md` 含已知问题） | #190 全绿后，G4 前 |
| #155、#131、#126、#89、#85、#9、#8 | 统筹者 / 对应端 | Sprint 3 遗留 7 个 P2 小项 | 穿插或收尾有余力时处理，不阻塞主链路 |

## 4. 顺序

```
统筹者：#178 → #179 ──────────────────────────────→ #192（手册）→ #193（发布制品）→ G4
后端：  #180 ─→ #181 ─→ #182 ─→ #183 ─→（空出名额借调给前端线 B）
前端线A：       #185 ─→ #186 ─→ #187
前端线B：#184（Spike）───────────────→ #188 ─→ #189（#183 合入后真栈联调）
QA：                            #190 第一批 ──────────→ #190 第二批 + QA 报告
architect：                                                 #191 设计回写（按文档拆单）
```

- 同时最多 2 个开发 agent + 1 个评审 agent；`qa`、`architect` 不占开发名额。
- 第一批先派后端 #180（`DS-16` SQL 安全校验）与前端 #184（栅格组件 Spike，极快完成以解除 #188 依赖），#184 合入后立即接 #185。
- 每个开发 issue 新开 agent；评审一单一换，严格由 `reviewer` 亲自按 `commit_id` 提交评论并打 `review:pass`。
- 任务说明须提醒：按目录精确 `git add`（仓库根有未跟踪的 `plan.md`，绝不 `git add -A`）；合并后端 PR 前本地验 `scripts/contract_scope.py`；已推送分支不 rebase；合并后确认 `MERGED` 再清工作区与派下游。

## 5. G3 / G4 计量

- **完成当量**：已合并（必过检查全绿 + `VERDICT: PASS`）且 QA 验收通过的计划内 issue 当量之和。
- **本 Sprint 计划当量**：17.75（后端 7.625 + 前端 10.125）。
- **v1.0 全周期累计计划当量**：73.25（Sprint 1 的 18.75 + Sprint 2 的 18.5 + Sprint 3 的 18.25 + 本 Sprint 17.75）。
- Sprint 4 G3 验收通过且 #192（用户手册）、#193（发布制品）齐备后，汇总材料交产品负责人拍板 **G4 发布 v1.0**（含确认是否推送镜像到 GHCR）。

## 6. 实际

（待 Sprint 4 完成后补充）

## 7. QA 报告

（待 #190 完成后由 `qa` 补充）

## 8. 复盘

（待 G3 / G4 完成后补充）
