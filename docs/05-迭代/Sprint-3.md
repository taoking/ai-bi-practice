# Sprint 3：元数据、数据集、图表编辑器

依据：《[取舍与版本方案](../01-方案探索/取舍与版本方案.md)》§4.1 Sprint 3 行，[PRD](../03-设计/PRD.md) 中标 Sprint 3 的用户故事，[Sprint-2.md](Sprint-2.md) §2.1 移过来的条目和 §6.5 的待落项。Milestone `v1.0`。计划工作项 #136。

## 1. 目标与 G3 验收

- **E2E**：示例库 → 同步元数据 → 单表数据集 → 柱状图，保存后能从列表重开，编辑器和查看页的数字与 `sample-data/expected/expected.json` 一致；`sample-pg`、`sample-mysql` 各跑一遍（#149）。等待只用 `data-render-state`。
- E2E：两个浏览器上下文同时编辑同一张图表，后保存的一方看到冲突对话框（US-73，本 Sprint 起）。
- 越权：本 Sprint 新增的写接口（同步、数据集、图表）和只对 ADMIN、EDITOR 开放的取数接口，都有越权用例（AC-01 / DoD）。
- 后端集成测试：`spec-samples/valid/` 里能在示例库上跑的规格，经规格入口在两库结果相同并等于 `expected.json`（#142）。
- **E2E 从本 Sprint 起是必过检查**（PRD §13 第 3 题，#137）。
- **砍线复核**：G3 取 Sprint 1～3 的累计 R，按《取舍与版本方案》§3.2 复核（只能比上次多砍，不能加回）。

## 2. 范围说明

本 Sprint 当量都在容量 10 以内（§3），没有需要产品负责人取舍的超量。

### 2.1 从 Sprint 2 移入的条目（Sprint-2.md §2.1）

| 条目 | 落到 |
|---|---|
| US-20 规格 → IR 的转换与校验（422 `CHART_SPEC_INVALID`、`details.path`） | #142 |
| US-21 规格里引用不存在的字段（如 `1;DROP`）→ 422 | #142 |
| US-42 编辑器里点列头改规格排序、重新取数 | #147 |
| US-15 MySQL 元数据同步只同步数据源配置的库 | #139 |
| US-48 字段区接真实数据集接口、挂到编辑器路由 | #146 |
| US-21 把 SQL 数据集包成子查询 | 仍在 Sprint 4，随 DT-02（砍线第 1 档） |

### 2.2 Sprint-2.md §6.5 的待落项

- `DataType` 移到 `common.type`：单开 #138，排在后端最前面合入，免得 #139（datasource）和 #142（query）同时改 import。
- `SpecValidator` 的验收加 `spec-samples/invalid/` 新样例（缺 `specVersion`、字符串 `"1"`、数组为 `null`、`2026-02-30`、TABLE 通道个数的报错顺序），先加样例再实现：写进 #142。样例属于契约（spec-samples/README.md），由 architect 在 #142 开工前用契约 PR 加，backend-dev 不改样例。年份 `0000` 的样例随前端修正一起加（#126 评论），免得前端测试先红。
- #19（明细排序跳过 `UNKNOWN` 列、禁止按 `UNKNOWN` 列排序）：architect 已交 PR #154，新增规则 R19 和非法样例。前端测试读 `invalid/` 目录，前端校验没有 R19 时 `frontend` 必过检查会红，所以 frontend-dev 在 PR #154 上补前端（`validate.ts` 加 R19、`UNKNOWN` 列头不提供排序），整单一起评审、合入。前端这部分计划外，不计当量。#19 须在 #140、#142 开工前合入。

### 2.3 标 Sprint 3 的故事里，不在本 Sprint 做的条目

| 条目 | 去处 | 原因 |
|---|---|---|
| US-72 删除被引用资源时返回引用列表（`details.references`） | Sprint 4，随 UX-09 | PRD US-72 原文：Sprint 3 只加外键，撞外键时先返回不带列表的 409 `RESOURCE_IN_USE` |
| US-52 字符串 `IN` 的候选值下拉 | Sprint 4，随 DT-08 / US-35（砍线第 2 档；被砍则保持手动输入） | 字段取值接口在 Sprint 4；本 Sprint 用逗号分隔手动输入（PRD US-52 已写明） |
| US-32 SQL 数据集的预览 | Sprint 4，随 DT-02 | SQL 数据集在 Sprint 4 |
| US-50 切到饼图的迁移规则 | Sprint 4，随 CH-08（砍线第 1 档） | 饼图在 Sprint 4 |

## 3. 工作项

当量按《取舍与版本方案》§0.2 中值：S 0.75、M 2.5，"前后"项两边各半。AC-01 每端 0.75，分到有写接口的 issue 里。

### 3.1 后端（backend-dev）

| issue | 内容 | 功能项 | 当量 | 依赖 |
|---|---|---|---|---|
| #138 | `DataType` 移到 `common.type`（纯移动） | — | 0 | main |
| #139 | 元数据同步、表结构接口、新建后自动同步；迁移 V3 | DS-09（后端） | 1.25 | #138 |
| #140 | 行数上限与截断、查询超时（数据库侧取消）、表预览接口 | QE-05（后端）、QE-06、DS-10（后端） | 1.5 | #139、#19 |
| #141 | 单表数据集增删改查、字段编辑、数据集预览、`DatasetLookup`；迁移 V4；外键按约束名区分（#89 第 4 条后端部分） | DT-01、DT-04、DT-07（后端）、AC-01（一半） | 1.5 | #139、#140 |
| #142 | 规格解析、语义校验 R1～R18 + #19 新规则、规格 → IR、规格入口；筛选与默认排序 | QE-01（剩余一半）、CH-03（后端）、CH-15、CH-16（后端） | 3.25 | #141、#19 |
| #143 | 图表增删改查、`chart_field_usage`、`/preview` 与 `/data`；迁移 V5 | CH-01（后端）、CH-02b（后端）、AC-01（一半） | 2.0 | #142 |
| | **合计** | | **9.5** | |

- 迁移按 V3（#139）→ V4（#141）→ V5（#143）的顺序合并，串行线天然满足（《数据模型》§7.2）。
- 余量约 0.5：#89、#85（P2，不计当量）有余力在 #143 之后做，否则带入 Sprint 4。
- 核对：§4.1 原写"约 8"，按中值逐项算 §4.1 的各项是 8.25（CH-02b 是"前后"项，后端一半是 #143 的 `/preview`、`/data`）；加上 Sprint 2 移入的 QE-01 一半 1.25，共 9.5。

### 3.2 前端（frontend-dev）

| issue | 内容 | 功能项 | 当量 | 依赖 |
|---|---|---|---|---|
| #144 | 同步按钮与状态、`SchemaTree`、表预览、通用截断提示 | DS-09（前端）、DS-10（前端）、QE-05（前端） | 2.0 | main（联调等 #139、#140） |
| #145 | 数据集列表、新建、详情与字段编辑、预览标签 | DT-01、DT-04、DT-07（前端）、AC-01（一半） | 1.5 | #144 |
| #146 | 编辑器页、字段区接真实数据集、配置面板（类型切换与丢弃提示、样式、保存禁用原因） | CH-02c | 2.5 | #145 |
| #147 | 编辑器取数与预览（防抖、取消旧请求、缺通道提示）、编辑器列头排序 | CH-02b（前端） | 1.25 | #146 |
| #148 | 保存与重开、图表列表、查看页、筛选区、排序与 `limit` | CH-01、CH-15、CH-16（前端）、AC-01（一半） | 1.5 | #147 |
| | **合计** | | **8.75** | |

- 余量约 1.25：#126 的前端两项（字段区焦点、拒绝 0000 年及样例）、#89 的前端文案一项，不计当量。
- **联调规则**：前端单按契约用固定数据开发，按固定数据通过评审就合入、计完成当量；接真实接口的联调写进**下一单**的验收：#144 → #145，#145 → #146，#147 和 #148 → #148（#148 开工前 #143 应已合入，没合入时 #148 不提评审）。按 §3 的当量推，#144、#145、#147 做完时它们依赖的后端多半还没合入。联调发现的问题在当前单修，算当前单的工作。

### 3.3 统筹者、QA、architect（不计入开发当量）

| issue | 负责人 | 内容 | 时点 |
|---|---|---|---|
| #136 | 统筹者 | 本计划 | 立即 |
| #137 | 统筹者 | CI `CONTRACT_SPRINT=3`；章程 §5 和 reviewer.md 的必过 / 防冒充清单加 `e2e`（PR #152）；合入后分支保护把 `e2e` 加进必过检查 | 第一个开发 PR 合并前 |
| #19 | architect（前端部分 frontend-dev，同一 PR #154） | 明细排序跳过 `UNKNOWN` 列、禁止按 `UNKNOWN` 列排序 | 立即，#140、#142 开工前合入 |
| #142 前置 | architect | `spec-samples/invalid/` 补 5 个非法样例（§2.2） | #142 开工前 |
| #149 | qa | 同步与表预览 E2E、主线 E2E（两库）、并发编辑、越权、期望值核对、G3 报告 | 同步部分在 #139、#140、#144 后；主线在 #143、#148 后 |
| #150 | 统筹者记、architect 写 | 设计回写，按文档拆两单 | 随 PR 记录，Sprint 末做 |
| #126、#131 | 统筹者（#126 前端两项给 frontend-dev） | 契约检查退出码、关卡文档收尾 | 穿插 |
| #8、#9 | 统筹者 | 提交邮箱检查、仓库外链接提示（P2） | 有空再做 |

## 4. 顺序

```
architect：#19 ─────────────────┐
后端：#138 ─→ #139 ─→ #140 ─→ #141 ─→ #142 ─→ #143 ─→（余力）#89、#85
                                          ↑ architect 先补样例
                 （#140、#142 都要等 #19）
前端：#144 ─→ #145 ─→ #146 ─→ #147 ─→ #148 ─→（余力）#126 前端、#89 前端
QA：#149 同步部分（#139、#140、#144 后）→ 主线（#143、#148 后）→ G3 报告
统筹者：#136 → #137；#150 随 PR 记录
```

- 同时最多 2 个开发 agent（1 后端 + 1 前端）+ 1 个评审。qa、architect 不占开发名额。
- 后端是一条串行线，下一单可在上一单评审期间开工；被打回时先回去返工。
- 前端也是串行线，联调按 §3.2 的联调规则放在下一单。
- 每个开发 issue 新开 agent；评审一单一换（Sprint 2 复盘）。
- 任务说明写明：每完成一块就提交并推送；已推送分支不 rebase；开工先看《架构》§7、《数据模型》§8 里与自己相关的"待核实"项（#139：MySQL `tinyint(1)` 显示宽度）。
- 合并后确认 PR 状态是 MERGED，再清理 worktree、派下游。
- 换主会话前在 PROGRESS 写清哪些 agent 还在跑、怎么判断它已停（远端分支、worktree 最后改动时间）。

## 5. G3 计量

- 完成当量：已合并（CI 绿 + `VERDICT: PASS`）且 QA 验收通过的 issue 当量之和。
- 计划当量合计 18.25（后端 9.5 + 前端 8.75），即本 Sprint R 的分母。
- 砍线复核按《取舍与版本方案》§3.2 用 **Sprint 1～3 的累计 R**：分母 55.5（Sprint 1 的 18.75 + Sprint 2 的 18.5 + 本 Sprint 18.25）。
- 同时报告后端、前端各自的计划 / 完成 / 剩余当量，并按较慢一端预测完工 Sprint 数。注意：按 Sprint-2.md §6.1 的口径（标准版后端约 39），本 Sprint 全部完成后后端剩约 9.1（39 − 20.375 − 9.5），而 §4.1 的 Sprint 4 后端逐项约 8；G3 时按逐项数字重算剩余，说明差别。

## 6. 实际

（Sprint 末填写。）

## 7. QA 报告

#149，2026-12-06，基线 `main` `182c001`（Sprint 3 计划内后端 #138～#143、前端 #144～#148 及前置 #19、#137、#126 全部合入；最后合入的是 PR #171（#143）和 PR #172（#148））。本机：Docker 29.4.2，JDK 21.0.10，Node 26.10.0（项目要求 24，本机只有 26；CI 用 24），Python 3.14.6。

### 7.1 结果总览

| 项 | 命令 / 方式 | 结果 |
|---|---|---|
| 后端单元测试 | `cd backend && ./mvnw -B verify`（surefire） | 925 条，失败 0，跳过 0 |
| 后端集成测试（含跨库） | 同上（failsafe，Testcontainers 起 PG 18.7、MySQL 8.4.13） | 741 条，失败 0，跳过 0；`BUILD SUCCESS`，耗时 2 分 13 秒 |
| 前端单元 / 组件测试 | `cd frontend && npm ci && npm test` | 77 个文件 1073 条，全部通过（10.4 秒） |
| E2E 类型检查 | `cd e2e && npm run typecheck` | 通过，退出码 0 |
| E2E 全量 | `cd e2e && E2E_PROJECT=aibi-e2e-149p2 E2E_PULL=never npm test`（空卷起隔离环境 → 跑 → 删） | **131 条，通过 131，失败 0，跳过 0，无 fixme**，用例耗时约 1.5 分钟；跑完项目已删，本机 `aibi` 演示环境未受影响 |
| 期望值核对 | `python3 sample-data/generate.py --check` + `python3 sample-data/verify.py` | 生成文件无漂移；独立核对 93 / 93（27 秒） |
| 文档链接检查 | `python3 scripts/check_links.py` | 通过，退出码 0 |
| CI（对照） | `main` `182c001` 的 CI 运行 [47564838959](https://github.com/taoking/ai-bi-practice/actions/runs/47564838959)（Node 24） | 全绿 |

### 7.2 主线 E2E（两库）、元数据同步与并发编辑冲突

1. **主线 E2E（`e2e/tests/chart-flow.spec.ts`，`sample-pg`、`sample-mysql` 各跑一遍）**：
   - 自动同步完成的示例数据源 → EDITOR 通过 `/datasets/new` 选 `sales_orders` 建单表数据集 → `/charts/new` 选该数据集并新建柱状图「各区域销售额」（X 轴 `region` + 度量 `SUM(amount)`）→ 实时预览 → 保存 → 返回 `/charts` 列表搜索并重开 `/charts/:id/edit` 编辑器 → 返回列表打开 `/charts/:id` 查看页 → 另起 VIEWER 浏览器上下文打开 `/charts/:id` 查看页（验证无编辑/删除按钮）。
   - **渲染等待**：全程只等待 `[data-testid="chart-container"]` 的 `data-render-state="ready"`，无任何固定 sleep。
   - **数据断言**：全部断言值读自 `sample-data/expected/expected.json` 的 `sales_orders.by_region`，同时校验接口返回（`POST /api/charts/preview`、`GET /api/charts/{id}/data`）与 ECharts 渲染画布/tooltip 的 5 个区域名称与数值，并按 BAR 默认排序（`SUM(amount) DESC`：`华东` → `华北` → `华南` → `华中` → `西部`）逐项一致；PG、MySQL 两库完全一致。
2. **元数据同步与表预览（`e2e/tests/metadata-preview.spec.ts`，PR #166，PG/MySQL 各 2 条共 4 条）**：
   - 自动同步与手动同步后表结构树出现全部示例表与字段类型映射（含中文空格列与 `UNKNOWN` 列），且同步不改动 `version` / `updatedAt`；表预览验证大表 `sales_orders` 前 100 行与截断提示、`products` 的 `UNKNOWN` 列渲染为「`[不支持的类型]`」、`regions` 全量区域与接口契约一致。
3. **并发编辑冲突（`e2e/tests/concurrent-edit.spec.ts`，US-73，1 条）**：
   - 两个独立浏览器上下文（图表所有者 EDITOR 与 ADMIN）同时打开 `/charts/:id/edit` 并等 `data-render-state="ready"`；先保存的一方返回 200（`version + 1`）；后保存的一方触发 409 `VERSION_CONFLICT` 并弹出通用冲突对话框（`[data-test="conflict-dialog"]`）。
   - 点「取消（留在当前页）」关闭对话框、保留本地输入草稿且服务端数据未被覆盖；再次点保存仍触发 409 与对话框；点「重新加载（放弃我的修改）」拉取最新内容并重绘至 `data-render-state="ready"`，随后再次修改并保存成功（`version + 2`）。

### 7.3 越权用例覆盖（`e2e/tests/access-control.spec.ts`）

Sprint 3 共新增 23 条越权用例（PR #166 +7 条，本 PR +16 条；文件总计 55 条），请求均带合法 CSRF Token 与合法请求体，并校验请求前后服务端快照不变：

- **元数据同步与表预览（PR #166，+7）**：VIEWER、EDITOR 调 `POST /api/datasources/{id}/sync`（PG、MySQL）→ 403 且同步状态与表清单不变；VIEWER 调表结构树（`/tables`、`/columns`）与表预览（`/table-preview`）→ 403（EDITOR 可读 → 200）；未登录调同步/树/预览 → 401，无 CSRF 调同步 → 403 `CSRF_INVALID`。
- **VIEWER 对数据集与图表（本 PR，+9）**：
  - 数据集：`POST /api/datasets`、`PUT /api/datasets/{id}`、`DELETE /api/datasets/{id}` → 403 `FORBIDDEN` 且数据不变；`GET /api/datasets`、`GET /api/datasets/{id}`、`GET /api/datasets/{id}/preview` → 403 `FORBIDDEN`。
  - 图表：`POST /api/charts`、`PUT /api/charts/{id}`、`DELETE /api/charts/{id}`、`POST /api/charts/preview` → 403 `FORBIDDEN` 且数据不变。
  - 正向验证：VIEWER 调 `GET /api/charts`、`GET /api/charts/{id}`、`GET /api/charts/{id}/data` → 200，且 `/data` 返回值与 `expected.json` 的 `sales_orders.by_region` 一致。
- **非所有者 EDITOR 对数据集与图表（本 PR，+5）**：对他人创建的数据集与图表调 `PUT`、`DELETE` → 403 `FORBIDDEN` 且数据不变；同时正向验证非所有者 EDITOR 可调 `GET /api/datasets/{id}/preview` 与 `POST /api/charts/preview` → 200。
- **未登录校验（本 PR，+2）**：带有效 CSRF Token 调数据集与图表全部读写接口（共 13 个端点）→ 401 `UNAUTHENTICATED` 且数据不变；不带 CSRF Token 调全部写/POST 接口（共 7 个端点）→ 403 `CSRF_INVALID` 且数据不变。

### 7.4 后端规格入口与 Sprint 3 集成测试基线

本轮在 `main` `182c001` 上全量复跑 `cd backend && ./mvnw -B verify`（单元 925、集成 741）全部通过。Sprint 3 新增集成测试及核心跨库回归如下：

| 测试类 | 条数 | 覆盖 |
|---|---|---|
| `ChartSpecQueryIT` | 5 | `spec-samples/valid/` 4 份样例（`bar-region-amount`、`table-aggregate`、`kpi-target`、`line-month-series`）经规格入口在 `sample-pg`、`sample-mysql` 上跨库对齐 `expected.json`（#142） |
| `MetadataSyncIT` | 37 | PG、MySQL 元数据同步、自动同步、截断与越权（#139） |
| `TablePreviewIT` / `QueryLimitsIT` | 13 / 10 | 行数上限与截断、超时数据库侧取消、表预览与 `UNKNOWN` 列（#140） |
| `DatasetIT` / `DatasetPreviewIT` | 12 / 10 | 单表数据集增删改查、字段元数据编辑、所有者校验与数据集预览（#141） |
| `ChartIT` / `ChartDataLimitIT` | 13 / 1 | 图表增删改查、乐观锁冲突、`chart_field_usage`、`/preview` 与 `/data`、越权（#143） |
| 跨库查询回归（`TimeGrainQueryIT`、`TimeZoneQueryIT`、`CrossDbQueryIT`、`PgSqlGenerationIT`、`QueryPipelineIT`） | 276 | Sprint 2 跨库一致性、时区、时间粒度与唯一入口回归全绿 |

### 7.5 期望值核对

本 Sprint 主线与越权用例直接复用 `sample-data/expected/expected.json` 中已有的 `tables` 与 `sales_orders.by_region`（含 5 个区域名称及精确金额），未引入新数字。本轮复跑 `python3 sample-data/generate.py --check` 确认生成文件无漂移，复跑 `python3 sample-data/verify.py` 93 / 93 全部通过。

### 7.6 本 Sprint 新增 E2E 用例统计

| 文件 | Sprint 3 新增 | 现有条数 |
|---|---|---|
| `metadata-preview.spec.ts` | PR #166：PG / MySQL 元数据同步、表结构树与表预览 | 0 → 4 |
| `chart-flow.spec.ts` | 本 PR：PG / MySQL 主线（数据源 → 数据集 → 柱状图预览保存 → 列表重开编辑器与查看页 + VIEWER 查看） | 0 → 2 |
| `concurrent-edit.spec.ts` | 本 PR：US-73 双上下文并发编辑同一图表冲突对话框与重载恢复 | 0 → 1 |
| `access-control.spec.ts` | PR #166（+7：同步与表预览）；本 PR（+16：VIEWER、非所有者 EDITOR、未登录对数据集与图表全部接口及 VIEWER `/data` 200） | 32 → 55 |
| 其余 8 个文件 | 无变化（回归全绿） | 69 |
| **合计** | **+30**（PR #166 +11，本 PR +19） | **131** |

### 7.7 发现的问题

本轮验收未发现产品 bug，未开 bug issue。全部 131 条 E2E、后端 1666 条（单元 925 + 集成 741）、前端 1073 条及 `verify.py` 93 条均通过。

### 7.8 未覆盖 / 人工与 G3 结论

- 本机 Node 为 26.10.0，本地前端与 E2E 测试在 Node 26 上运行；CI 使用 Node 24（`main` `182c001` 运行 [47564838959](https://github.com/taoking/ai-bi-practice/actions/runs/47564838959) 全绿，本 PR 提交后由 CI 再次以 Node 24 跑全量 `e2e`）。
- §2.3 列出的 4 项（删除被引用返回引用列表、字符串 `IN` 候选值下拉、SQL 数据集预览、饼图迁移）按计划归属 Sprint 4，不在本 Sprint 验收范围。
- **G3 结论**：#149 全部 6 条验收标准与 §1 G3 验收目标均已满足，无阻塞项与未决 bug，**建议通过 G3 验收**。

## 8. 复盘

（G3 后填写。）
