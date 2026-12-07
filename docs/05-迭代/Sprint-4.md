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

时间：2026-12-06 ～ 2026-12-07。Sprint 4 已合并 PR **23** 个：`#194`～`#206`、`#208`、`#209`、`#211`、`#212`、`#214`、`#215`、`#219`～`#221`、`#223`。加上本收尾 PR 共 **24** 个。[agent 调度日志](../07-工作流/agent调度日志.md)记 Sprint 4 共 39 行。其中 13 行是会话中断后按 PR 评审记录补记的，每行合并了该 PR 的开发和评审。

### 6.1 完成当量与砍线复核（G3 口径，§5）

| 端 | 计划 | 完成（已合并且 QA 验收） | R | 未完成 |
|---|---|---|---|---|
| 后端 | 7.625（`#180`～`#183`） | 7.625 | 1.0 | 无 |
| 前端 | 10.125（`#185`～`#189`，Spike `#184` 记 0） | 10.125 | 1.0 | 无 |
| **本 Sprint 合计** | **17.75** | **17.75** | **1.0** | — |
| **v1.0 累计（Sprint 1～4）** | **73.25** | **73.25** | **1.0** | — |

- 标准版 63 项全部交付，用了 4 个 Sprint，没有超过 G1 定的 6 个上限，全程没有砍线。
- QA 验收依据见 §7：基线 `6d9d7eb` 全量 E2E 163 / 163；`f4677cc`（含 #215）上又跑了一轮全量 163 / 163 并重拍截图（#218）。

### 6.2 计划外工作（不计当量）

- **缺陷修复**：
  - #207 / PR #209：SQL 数据集多字段引用重复计数。QA 前置核查时发现。
  - #210 / PR #211：仪表盘手动刷新时没同步图表规格。#208 的自动评审提出。
  - #213 / PR #215：半宽饼图标签被截断。QA 发现，修复时一并调整了 E2E 取样半径。
- **新增 P2 后续项**：#216 饼图标签 HTML 转义；#217 按容器宽度切换饼图半径。
- **基础设施与文档**：
  - #126 / PR #206：契约比对时展平纯对象 `allOf`。
  - #191 / PR #212：设计回写，PRD 第 13 版、架构第 10 版、数据模型第 4 版、ADR-001/003/006。
  - #218 / PR #221：截图重拍，并处理 #214 评审的跟进项。
- **发布准备**：
  - #192 / PR #220：用户手册。
  - #222 / PR #223：工程版本号升到 `1.0.0`。发布核对时发现后端日志还显示 `0.1.0-SNAPSHOT`。
  - #193 / PR #219：`CHANGELOG`、`docker-compose.release.yml`、发布冒烟用例。最终 `v1.0.0` 镜像在本机构建自 `c39396f`，日志 `service.version` 为 `1.0.0`。发布冒烟共跑五次。统筹者跑了三次，最后一次在最终镜像 `c39396f` 上，登录耗时 22.5 秒。#219 的两轮评审各独立跑了一次，用的是 #223 之前的镜像（后端 `fe106cb`、前端 `f4677cc`），登录耗时分别为 18.9 秒和 19.8 秒。各次空卷启动到全部服务健康约 17 秒，到浏览器登录 18.9～22.5 秒，10 个查看会话并发取数都是 10/10 精确对齐。

### 6.3 评审统计

- 首轮 PASS 共 15 个：`#194`～`#196`、`#198`～`#204`、`#209`、`#211`、`#214`、`#221`、`#223`。
- 首轮打回、次轮通过共 7 个：
  - `#197`：SQL 安全校验。
  - `#205`：仪表盘后端。
  - `#206`：契约脚本。
  - `#208`：仪表盘前端。
  - `#212`：ADR-001 标题结构被改坏，另有对已合入 PR 的保留说法。
  - `#219`：CHANGELOG 链接到尚未合入的手册（另有建议：冒烟用例要校验空卷）。
  - `#220`：运算符文案和界面不符，没写非只读检查结果下怎么处理。
- `#215` 首轮 PASS，之后 CI 的 e2e 抓到取样半径问题，修复后复审再 PASS。
- `review:pass` 一律由 reviewer 本人打标；统筹者自己写的 `#219`、`#220` 同样走独立评审。

### 6.4 未完成与遗留

- 计划内：无。
- P2 遗留 9 项，都不影响 v1.0 功能，列入下个版本：
  - CI 与流程：`#155`、`#131`、`#126` 余项、`#9`、`#8`。
  - 后端：`#89`、`#85`。
  - 前端：`#216`、`#217`。

## 7. QA 报告

#190，2026-12-07，基线 `main` `6d9d7eb`（Sprint 4 计划内后端 #180～#183、前端 #184～#189 全部合入，另含 bug 修复 #207（PR #209）、#210（PR #211））。分两批：第一批 PR #204（SQL 数据集、安全对抗、饼/环图、删除引用保护、SQL 数据集越权），第二批即本 PR（两库主链路、栅格持久化、全局筛选器、仪表盘越权、截图、本报告）。本机：Docker 29.4.2，JDK 21.0.10，Node 26.10.0（项目要求 24，CI 用 24），Python 3.14.6。

**#218 跟进（2026-12-07，基线 `main` `f4677cc`，含 #213 修复 PR #215）**：按 PR #214 评审建议补了非所有者 EDITOR 调 `GET /api/dashboards` 列表的断言、`dashboard-references.spec.ts` 用户删除用例的会话释放；重新生成了全部手册截图；本节 §7.1、§7.4、§7.7～§7.9 随之更新。

### 7.1 结果总览

| 项 | 命令 / 方式 | 结果 |
|---|---|---|
| 后端单元测试 | `cd backend && ./mvnw -B verify`（surefire） | 1405 条，失败 0，跳过 0 |
| 后端集成测试（含跨库） | 同上（failsafe，Testcontainers） | 788 条，失败 0，跳过 0；`BUILD SUCCESS`，耗时 2 分 28 秒 |
| 前端 | `cd frontend && npm ci && npm run gen:api`（生成物无差异）`&& npm run typecheck && npm run lint && npm run build && npm run check:dist && npm test` | 全部通过；单元 / 组件测试 97 个文件 1294 条 |
| E2E 类型检查 | `cd e2e && npm run typecheck` | 通过 |
| E2E 全量 | `cd e2e && E2E_PROJECT=aibi-e2e-qa190v1 E2E_HTTP_PORT=18190 E2E_PULL=never npm test`（空卷起隔离环境 → 跑 → 删） | **163 条，通过 163，失败 0，跳过 0，无 fixme / flaky**，耗时 3.4 分钟；跑完项目已删，本机 `aibi` 演示环境未受影响 |
| 期望值核对 | `python3 sample-data/generate.py --check` + `python3 sample-data/verify.py` | 生成文件无漂移；独立核对 93 / 93（27 秒） |
| 文档链接检查 | `python3 scripts/check_links.py` | 通过（202 条相对链接） |
| CI（对照） | `main` `6d9d7eb` 的 CI 运行 [47810250611](https://github.com/taoking/ai-bi-practice/actions/runs/47810250611)（Node 24，`CONTRACT_SPRINT=4`） | `backend`、`frontend`、`e2e`、`contract`、`docs` 全绿 |

**#215 合入后回归（#218）**：`main` `f4677cc` 上 `E2E_PROJECT=aibi-e2e-qa218 E2E_HTTP_PORT=18218 E2E_PULL=never npm test` 全量 **163 条，通过 163，失败 0，跳过 0，无 fixme / flaky**（3.3 分钟，含本次补的断言）；`main` `f4677cc` 的 CI 运行 [47817132474](https://github.com/taoking/ai-bi-practice/actions/runs/47817132474) 全绿；截图模式（`E2E_MANUAL_SCREENSHOTS`，PG 主链路）单独跑 1 / 1 通过，重新生成的 `06-dashboard.png` 中饼图 5 个外侧标签（区域名 + 百分比）完整显示，无省略号。

同一套用例在 `47e9169`（#211 合入前）上也跑过一轮全量 162 / 162 通过；新增的 #210 回归用例在 `47e9169` 上失败（卡片刷新不重新读取图表规格），在 `6d9d7eb` 上通过，说明它能拦住这个缺陷。

### 7.2 主链路 E2E（两库，`e2e/tests/dashboard-flow.spec.ts`）

`sample-pg`、`sample-mysql` 各跑一遍，全程用浏览器操作，ADMIN 登录：

1. 新建数据源（只读账号）→ 连接测试提示「连接成功，账号只读」→ 保存 → 自动同步成功 → 表结构树展开 `sales_orders`。
2. 新建单表数据集（`sales_orders`），字段与 `expected.json` 的列清单一致，预览行数与截断状态与 `expected.json` 一致。
3. 新建 SQL 数据集（`SELECT order_id, region, amount FROM …`），试运行返回 3 列并推断字段，保存。
4. 图表：PG 用 SQL 数据集、MySQL 用单表数据集，各建柱状图与饼图（`region` × `SUM(amount)`）；编辑器预览接口结果对齐 `sales_orders.by_region`，柱图查看页逐柱读 tooltip 对齐。
5. 仪表盘：新建 → 放入两张同数据集图表（重复添加被拦截并提示）→ **真实鼠标拖动**饼图卡片到 `x=6, y=0`、**拖右边缘缩放**到 `w=5` → 配置「区域」筛选器（作用于两张图）→ 保存（`PUT` 200，`version + 1`，`layout` 与栅格 `data-x/y/w/h` 一致）→ 回列表搜索后重开，栅格坐标与保存值、`GET /api/dashboards/{id}` 三者一致。
6. 全局筛选器：打开时两张图的取数请求体为 `{"filterValues": []}`，结果为 5 个区域全量；选「华东」后两张图各发一次请求，请求体带该筛选器与 `["华东"]`，接口结果与画布 tooltip 都只剩 `华东 2357311.4`（`expected.json` `sales_orders.by_region` 中华东的 `amount`）；点「重置」后恢复 5 个区域全量，重置按钮变为不可用。
7. 数值断言同时校验接口返回与 ECharts 渲染（柱图逐柱 tooltip、饼图逐扇区 tooltip），两库结果完全一致。等待只用 `data-render-state="ready"` 与响应 / DOM 条件，无固定 sleep。

### 7.3 仪表盘其他场景

- **过期筛选器恢复（`dashboard-recovery.spec.ts`，US-63，2 条）**：VIEWER 已打开仪表盘并选「华东」，管理员随后把筛选器移出该图作用范围或删除。卡片刷新时服务端分别返回 200 + `ignoredFilterIds` 和 400 `VALIDATION_FAILED`（`filterValues[0].filterId` / `NOT_FOUND`）；页面提示「筛选配置已变化，正在刷新仪表盘」，重新拉配置并以空筛选重新取数，渲染 5 个区域全量。
- **手动刷新同步图表规格（`dashboard-recovery.spec.ts`，#210，1 条）**：仪表盘打开期间把图表从柱图改为饼图并保存，点卡片「刷新」后重新读取 `GET /api/charts/{id}` 并按饼图渲染；再改回柱图，点整页「刷新」后按柱图渲染。
- **删除引用保护（`dashboard-references.spec.ts`，US-72，3 条）**：被仪表盘布局引用的图表、被仪表盘筛选器引用的 SQL 数据集、只拥有仪表盘的用户，删除均返回 409 `RESOURCE_IN_USE`，`details.total = 1`、`details.references` 指向该仪表盘，弹窗点击可跳转到仪表盘查看页；改 SQL 去掉被筛选器引用的 `region` 字段返回 422 `DATASET_FIELD_IN_USE`，弹窗列出受影响字段并可跳转，数据集未被修改；从仪表盘移除图表后图表可删除。
- 第一批（PR #204）已覆盖：SQL 数据集两库新建 / 试运行 / 编辑 / 乐观锁 / 删字段 422（`sql-dataset.spec.ts`），SQL 安全对抗两库（多语句、`INSERT` / `DROP`、注释、系统 schema、黑名单函数、PG 缺 schema 均 422 `SQL_NOT_ALLOWED`），EDITOR 看不到 SQL 数据集入口与 SQL 文本；饼 / 环图、负值报错、字符串 `IN` 候选值下拉、数据源 / 数据集 / 用户删除引用弹窗（`pie-and-refs.spec.ts`）。

### 7.4 越权用例覆盖（Sprint 4 全部 11 个新增端点）

请求均带合法 CSRF Token（缺 CSRF 的用例除外）与合法请求体，写类用例在请求前后核对服务端快照不变。

| 端点 | 未登录 401 | 缺 CSRF 403 | 角色越权 403 | 非所有者 EDITOR 403 | 允许的访问 |
|---|---|---|---|---|---|
| `POST /api/datasets/sql`、`POST /api/datasets/sql/dry-run`、`PUT /api/datasets/{id}/sql` | 有 | 有 | VIEWER、EDITOR（仅 ADMIN 可用） | 由角色覆盖 | — |
| `GET /api/datasets/{id}/fields/{fieldId}/values` | 有 | 不适用（GET） | VIEWER | — | 非所有者 EDITOR 200 |
| `GET /api/dashboards`、`GET /api/dashboards/{id}` | 有 | 不适用 | — | — | VIEWER 200、非所有者 EDITOR 200 |
| `POST /api/dashboards` | 有 | 有 | VIEWER | — | EDITOR 可用别人的图表建自己的仪表盘 |
| `PUT`、`DELETE /api/dashboards/{id}` | 有 | 有 | VIEWER | 有 | — |
| `POST /api/dashboards/{id}/charts/{chartId}/data` | 有 | 有 | — | — | VIEWER 200 且结果对齐 `expected.json`；传另一仪表盘的 `filterId` → 400 `VALIDATION_FAILED`（`NOT_FOUND`） |
| `GET /api/dashboards/{id}/filters/{filterId}/values` | 有 | 不适用 | — | — | VIEWER 200，候选值为 5 个区域；别的仪表盘的 `filterId` → 404 |

SQL 数据集与字段取值在 `access-control.spec.ts`（第一批 +9 条），仪表盘在 `dashboard-access.spec.ts`（本批 5 条）。非所有者 EDITOR 调 `GET /api/dashboards` 列表 200 的断言由 #218 补进「非所有者 EDITOR 改删仪表盘」用例（按名字搜索，`total = 1`，返回别人的仪表盘），用例条数不变。

### 7.5 期望值核对

本 Sprint 主链路、筛选与越权用例只用 `sample-data/expected/expected.json` 中已有的 `tables.sales_orders` 与 `sales_orders.by_region`（华东 `2357311.40`、全量 5 个区域），未改示例数据、未引入新数字。

### 7.6 本 Sprint 新增 E2E 用例统计

| 文件 | Sprint 4 新增 | 现有条数 |
|---|---|---|
| `sql-dataset.spec.ts` | PR #204：两库 SQL 数据集主流程与安全对抗、EDITOR 隔离 | 0 → 5 |
| `pie-and-refs.spec.ts` | PR #204：饼 / 环图、负值、`IN` 候选值、删除引用弹窗 | 0 → 5 |
| `access-control.spec.ts` | PR #204：SQL 数据集与字段取值越权 +9 | 55 → 64 |
| `dashboard-flow.spec.ts` | 本 PR：PG / MySQL 主链路 | 0 → 2 |
| `dashboard-access.spec.ts` | 本 PR：仪表盘 7 个端点越权 | 0 → 5 |
| `dashboard-recovery.spec.ts` | 本 PR：过期筛选器恢复 2 条、#210 刷新同步规格 1 条 | 0 → 3 |
| `dashboard-references.spec.ts` | 本 PR：仪表盘相关删除引用保护 | 0 → 3 |
| 其余 11 个文件 | 无新增（回归全绿；`datasource.spec.ts` 只把表单填写函数挪到 `support/`） | 76 |
| **合计** | **+32**（PR #204 +19，本 PR +13） | **163** |

### 7.7 用户手册截图（供 #192）

`docs/08-用户手册-img/` 下 7 张 PNG（1280 × 960，单张 13～164 KB）：`01-login`、`02-datasource`、`03-table-dataset`、`04-sql-dataset`、`05-chart`、`06-dashboard`、`07-dashboard-filter`，另有 `metadata.json` 记录生成时的提交和每张图对应的步骤。#213 修复后由 #218 在 `f4677cc` 上全部重新生成（`metadata.json` 提交号随之更新）；06 的饼图标签已完整显示。全部由 PG 主链路用例在真实示例库上生成，截图前确认无消息提示与多余 tooltip（07 保留饼图 tooltip，显示华东金额）；未出现密码等敏感信息。重新生成方法见 [e2e/README.md](../../e2e/README.md)「用户手册截图」。

### 7.8 发现的问题

| issue | 级别 | 现象 | 状态 |
|---|---|---|---|
| #210 | P2 | 仪表盘手动刷新时没有同步已保存的图表规格（#208 评审提出） | PR #211 已修复，本轮 E2E 回归通过 |
| #207 | P2 | SQL 数据集同时移除多个字段时引用总数重复计入 | PR #209 已修复，本轮全量回归通过 |
| [#213](https://github.com/taoking/ai-bi-practice/issues/213) | P2 | 仪表盘中半宽饼图的百分比标签被截成省略号（1280 宽时 5 个标签有 3 个只剩 `华...` / `...`） | PR #215 已修复；#218 在 `f4677cc` 上全量回归通过，手册截图已重新生成 |
| [#216](https://github.com/taoking/ai-bi-practice/issues/216) | P2 | 饼图扇区标签对维度值多做了一次 HTML 转义，含 `<`、`&` 时显示为 `&lt;`、`&amp;`（tooltip 正常；#215 开发时发现） | 未修；v1.0 之后的后续项，不阻塞发布 |
| [#217](https://github.com/taoking/ai-bi-practice/issues/217) | P2（feature） | 饼 / 环图按容器宽度切换半径（宽容器 70%、窄容器 55%） | 未做；v1.0 之后的后续项，不阻塞发布 |

无 P0 / P1 未决 bug；未决的只有 #216、#217 两个 P2 后续项。

### 7.9 未覆盖 / 人工与 G3 / G4 结论

- 本机 Node 为 26.10.0；CI 用 Node 24 跑全量（运行 47810250611 全绿）。
- 未覆盖：拖动 / 缩放只验了一张卡片向右上移动与右边缘缩窄，未覆盖下边缘 / 角缩放、碰撞挤压和最小 2×2 限制（这些在前端组件测试里有）；全局筛选器只验了单选「华东」，多选与默认值走接口层和前端单测；只在 Chromium 上跑。
- **G3 结论建议**：#190 前五条验收标准满足（主链路两库、SQL 安全对抗、删除引用保护、11 个端点越权、截图产出）。第六条（全量跑通、出报告、0 未决产品 bug）：全量跑通、报告已出；本 Sprint 发现的产品 bug #207、#210、#213 均已修复（#213 由 PR #215 修复，#218 回归通过）；剩余 #216（P2 bug）、#217（P2 feature）由统筹定为 v1.0 之后的后续项，不阻塞，待 G3 确认。§1 中 E2E、SQL 安全、US-72、越权、契约（CI `contract` 绿）各项达成。**建议通过 G3**，#216、#217 作为已知问题写入 `CHANGELOG.md`。
- **G4 发布风险**：
  1. #213 已修复，手册截图已在 `f4677cc` 上重新生成。#216（维度值含 `<`、`&` 时饼图扇区标签显示 `&lt;`、`&amp;`）只在维度值含这类字符时出现，示例数据不受影响，需写入 `CHANGELOG.md` 已知问题。
  2. #192（用户手册）、#193（发布制品）尚未完成；#193 的 `v1.0.0` 镜像需在发布前用 `E2E_PULL=never` 对发布镜像再跑一次全量 E2E。
  3. Sprint 3 遗留 7 个 P2 小项（#155、#131、#126、#89、#85、#9、#8）都是 CI / 测试收尾，不影响功能，建议列入已知问题或下个版本。
- **统筹者注（2026-12-07 收尾时的状态，以此为准）**：
  - 第六条「0 未决产品 bug」严格说不满足：#216（P2，维度值含 `<`、`&` 时饼图扇区标签显示转义字符）未修。统筹者建议豁免，请 G3 确认。#217 是功能增强，不算 bug。
  - #216 已写进 `CHANGELOG.md` 已知限制第 16 条。#217 不进 CHANGELOG，列入下个版本。
  - #192（PR #220）、#193（PR #219）、#222（PR #223，工程版本号升到 `1.0.0`）都已合入。镜像已从 `c39396f` 重建，日志 `service.version` 为 `1.0.0`，发布冒烟通过（见 #222 评论）。
  - 发布镜像的验证方式：发布镜像上跑的是发布冒烟（空卷启动、健康检查、登录耗时、10 个会话并发查看），共跑五次，只有统筹者最后一次用的是最终镜像 `c39396f`，详见 §6.2。全量 E2E 163 / 163 跑在 `f4677cc` 的源码构建上（#218）。它和 `c39396f` 的区别只有 #223 改的 `pom.xml`、`package.json` 和 `package-lock.json` 版本号，CI 已在 `c39396f` 上跑过全量 E2E 并全绿（运行 [47825966146](https://github.com/taoking/ai-bi-practice/actions/runs/47825966146)）。发布镜像上没有单独再跑全量 E2E。

## 8. 复盘

G3、G4 于 2026-12-07 通过，决定见[关口记录](../07-工作流/关口记录.md)。

**做得好的**
- 前后端拆成两条并行线，空闲名额可以借调。前端 10.125 当量在一个 Sprint 内完成，v1.0 用了 4 个 Sprint，没有超过 6 个的上限。
- 多道独立检查各抓到了问题：
  - QA 前置核查发现 #207。
  - #208 的自动评审发现 #210。
  - QA 截图发现 #213。
  - CI e2e 发现 #215 的饼图半径改动破坏了 E2E 取样。
  - 发布核对发现版本号没升（#222）。
- 统筹者自己写的 #219、#220 也走独立评审，被打回两次，都是真问题：链接依赖尚未合入的 PR，手册文案和界面不一致。

**要改进的**
- 会话中断两次。调度日志漏记了 13 行，只能按 PR 评审记录补记。以后每次派活或合并后立刻写日志，收尾 PR 尽早开草稿。
- 发布清单少了「工程版本号」一项，到最后核对才发现。以后发布 issue 的验收标准里要写上 pom 和 package 的版本号。
- 改图表几何参数（半径、边距）时，要同时搜 `e2e/` 里依赖这些参数的取样代码。
- 互相依赖的文档 PR（CHANGELOG 链手册）要先定合并顺序，再开 PR。
- 更新分支时用 merge main，不用 rebase 加 force push。

