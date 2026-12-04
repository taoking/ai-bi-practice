# Sprint 2：查询链路（两种方言）+ 图表渲染

依据：《[取舍与版本方案](../01-方案探索/取舍与版本方案.md)》§4.1 Sprint 2 行，[PRD](../03-设计/PRD.md) 中标 Sprint 2 的用户故事。Milestone `v1.0`。计划工作项 #91。

## 1. 目标与 G3 验收

- 后端集成测试：同一组 IR 在 `sample-pg` 和 `sample-mysql` 上返回同一组示例数字（含周、月、年粒度），与 `sample-data/expected/expected.json` 一致。
- 前端：用固定数据渲染表格、柱状图、折线图、指标卡 4 种图表，每个容器都发出渲染完成信号（`data-render-state="ready"`）。核对方式：#101 的组件测试挂载样例页，断言 4 个容器都到 `ready`（ECharts 在 jsdom 里用 mock 触发 `finished`）；G3 前 QA 在 `npm run dev:fixtures` 下打开样例页 `/dev/charts`（`views/dev/ChartSamplesView.vue`，《架构》§3.1）用浏览器实测一次并截图，写进 §7（不进 E2E 套件，E2E 跑的是生产构建，看不到样例页）。
- MySQL 数据源可以新建、连接测试、保存（US-15）。
- 本 Sprint 不做主链路 E2E。
- **砍线决策点**：G3 取 Sprint 1～2 的累计 R，按《取舍与版本方案》§3.2 决定是否砍第 1 档（DT-02、DT-14、DS-16、CH-08）。

## 2. 产品决定（2026-12-03，计划时）

后端原计划约 12.6，超出容量 10。产品负责人选了推荐方案：
- **不计 AC-01**：契约里没有 `x-sprint: 2` 的操作，本 Sprint 不新增写接口。MySQL 类型的越权用例沿用已有写接口，算在 #93、#103 里。−0.75。
- **规格 → IR 的转换与校验移到 Sprint 3**：`ChartSpecParser`、`SpecValidator`（R1～R18）要查数据集字段，数据集在 Sprint 3 才有；它和 Sprint 3 的"CH-03 后端校验"是同一件事，合并做。Sprint 2 的 G3 本来就是"同一组 IR"，测试直接构造 IR。−1.25，Sprint 3 后端从约 8 增至约 9.25。
- DS-04 在 Sprint 1（#33）已按全量 0.75 计，方言部分随 #95 做，不另计。

记录见[关口记录](../07-工作流/关口记录.md)。PRD US-20、US-21 的 Sprint 标注和 §11 覆盖表已同步改。

### 2.1 标 Sprint 2 的故事里，不在本 Sprint 做的条目

| 条目 | 去处 | 原因 |
|---|---|---|
| US-20 规格 → IR 的转换与校验（422 `CHART_SPEC_INVALID`、`details.path`） | Sprint 3，随 CH-03 后端校验 | 产品决定，见上 |
| US-21 规格里引用不存在的字段（如 `1;DROP`）→ 422 | Sprint 3，同上 | 属于规格校验 |
| US-21 把 SQL 数据集包成子查询 | Sprint 4，随 DT-02（砍线第 1 档；被砍则不做） | SQL 数据集在 Sprint 4；#94 只把 IR 的数据来源类型留好 |
| US-42 编辑器里点列头改规格排序、重新取数 | Sprint 3，随 CH-02b / CH-02c 编辑器 | 编辑器取数在 Sprint 3；#100 只做查看页的前端排序 |
| US-15 MySQL 元数据同步只同步数据源配置的库 | Sprint 3，随 DS-09 | 元数据同步在 Sprint 3 |
| US-48 字段区接真实数据集接口、挂到编辑器路由 | Sprint 3，随 CH-02b / CH-01 | 本 Sprint 按契约用固定数据 |

## 3. 工作项

当量按《取舍与版本方案》§0.2 中值：S 0.75、M 2.5，"前后"项两边各半。

### 3.1 后端（backend-dev）

| issue | 内容 | 功能项 | 当量 | 依赖 |
|---|---|---|---|---|
| #92 | 查询链路骨架：IR、唯一入口、权限改写点、执行与日志、ArchUnit | QE-01（一半） | 1.25 | main |
| #93 | MySQL 连接器、安全参数、只读检测、时区表检查、ADR-007 初始化语句 | DS-05 | 0.75 | main |
| #94 | SQL 构造器、方言接口、PG 方言、golden、注入测试 | QE-02 | 2.5 | #92 |
| #95 | MySQL 方言、错误映射、`CrossDbAssert`、跨库一致性（ADR-007 T3～T6） | QE-03 | 2.5 | #93、#94 |
| #96 | 时区与日期口径、`ResultMapper` 序列化 | QE-19 | 2.5 | #95 |
| #97 | 时间粒度；合入即满足 G3 后端验收 | QE-04 | 0.75 | #96 |
| | **合计** | | **10.25** | |

- 本 Sprint **不加 Flyway 迁移**，不加 HTTP 接口。
- #85、#89（Sprint 1 遗留小项，P2）不计当量，#97 之后有余力再做，否则带入 Sprint 3。

### 3.2 前端（frontend-dev）

| issue | 内容 | 功能项 | 当量 | 依赖 |
|---|---|---|---|---|
| #98 | 数据源表单去掉 MySQL 的"暂未开放" | DS-05 前端配套 | 0 | main（联调等 #93） |
| #99 | 规格类型与前端校验、图表类型注册表、格式化工具、加 ECharts | CH-03（前端一半）、CH-04 | 2.0 | main |
| #100 | 图表容器与渲染完成信号、明细表 | CH-23、CH-05 | 1.5 | #99 |
| #101 | 柱状图、折线图、指标卡、`dev:fixtures` 样例页（G3 演示） | CH-06、CH-07、CH-09 | 2.25 | #100 |
| #102 | 图表编辑器字段区（固定数据） | CH-02a | 2.5 | #99 |
| | **合计** | | **8.25** | |

前端：§4.1 原计划约 9（CH-03 一半 1.25、CH-02a 2.5、其余 6 项各 0.75，加 AC-01 0.75），不计 AC-01 后 8.25。#98 的选项、默认端口、编辑时类型不可改在 Sprint 1 已做（#35），只剩去掉"暂未开放"，记 0。

### 3.3 统筹者、QA、architect（不计入开发当量）

| issue | 负责人 | 内容 | 时点 |
|---|---|---|---|
| #91 | 统筹者 | 本计划 | 立即 |
| #37 | 统筹者 | 契约差异检查：先在 ADR-001 锁 oasdiff 版本，再写 `scripts/contract_scope.py`，CI `env` 新增 `CONTRACT_SPRINT=2`、`CONTRACT_CUT_TIER=0`（《架构》§5.2）；Ajv 样例校验、docs job 固定 Node / Python、E2E 失败留日志 | **第一批** |
| #45 | 统筹者 | review-gate 用基线分支的脚本和工作流；单测补反方向；章程写明 PASS 后改判要同时改标签 | 第一批 |
| #103 | qa | 期望值核对、MySQL 数据源 E2E、G3 报告 | E2E 在 #93、#98 后；报告在 G3 前 |
| #104 | 统筹者记、architect 写 | 设计回写 | 随 PR 记录，Sprint 末做 |
| #19 | architect | 明细排序跳过 UNKNOWN 列 | Sprint 3 开工前 |

## 4. 顺序

```
后端：#92 ─→ #94 ─┐
      #93 ────────┴─→ #95 ─→ #96 ─→ #97 ─→（余力）#85、#89
前端：#99 ─┬─→ #100 ─→ #101
           └─→ #102
      #98（随时，短）
统筹者：#37、#45 第一批；QA：#103 跟进；G3
```

- 同时最多 2 个开发 agent（1 后端 + 1 前端）+ 1 个评审。qa、architect 不占开发名额。
- 后端是一条串行线，由同一时刻的一个 backend-dev 做；#93 可在 #92 评审期间开工，#92 被打回时先回去返工。
- 前端：#99 先做；#98 很短，可插在 #99 评审期间。
- 每个开发 issue 新开 agent；评审 agent 约 20 万 token 换（Sprint 1 复盘）。
- 任务说明写明：每完成一块就提交并推送；已推送分支不 rebase；开工先验证《架构》§7 与自己相关的"待核实"项（#93：MySQL 驱动三个时区参数的语义；#99：ECharts 6 与 5 的差异）。
- 合并后确认 PR 状态是 MERGED，再清理 worktree、派下游。

## 5. G3 计量

- 完成当量：已合并（CI 绿 + `VERDICT: PASS`）且 QA 验收通过的 issue 当量之和。
- 计划当量合计 18.5（后端 10.25 + 前端 8.25），即本 Sprint R 的分母。
- 砍线按《取舍与版本方案》§3.2 用 **Sprint 1～2 的累计 R**：分母 37.25（Sprint 1 的 18.75 + 本 Sprint 18.5）。
- 同时报告后端、前端各自的计划 / 完成 / 剩余当量，并按较慢一端预测完工 Sprint 数。

## 6. 实际

时间：2026-12-03 ～ 2026-12-04。合并 PR 25 个：#105～#133 中已合并的 24 个，加本 PR #135；其中计划 PR #105，记录 PR #121、#129、#135；[调度日志](../07-工作流/agent调度日志.md)记 Sprint 2 派活或续用 48 次。

### 6.1 完成当量（G3 口径，§5）

| 端 | 计划 | 完成（已合并 + QA 验收） | R | 未完成 |
|---|---|---|---|---|
| 后端 | 10.25（#92～#97） | 10.25 | 1.0 | 无 |
| 前端 | 8.25（#98～#102） | 8.25 | 1.0 | 无 |
| 合计 | 18.5 | 18.5 | **1.0** | — |

- QA 验收依据：§7。后端 verify（单元 680、集成 640，含跨库 `TimeGrainQueryIT` / `TimeZoneQueryIT` / `CrossDbQueryIT`）、E2E 101、前端 705、`verify.py` 93、隔离 21，全部通过；样例页 4 种图表都到 `ready`。
- **Sprint 1～2 累计 R = 37.25 / 37.25 = 1.0**（§5 的分母）。按《取舍与版本方案》§3.2，R ≥ 0.8 不砍线。
- 剩余与预测（按较重的后端一端，§3.2 口径）：标准版后端计划约 39，已完成 20.375（Sprint 1 10.125 + Sprint 2 10.25），剩余约 18.6；÷（10 × 1.0）≈ 1.9，预测还要 2 个 Sprint，共约 4 个，未超 G1 上限 6 个。

### 6.2 计划外工作（不计当量）

- 来自评审的新 issue 并在本 Sprint 完成：#107 契约差异检查报出的 Sprint 1 差异（状态码、health 返回体、sync 字段）、#115 MySQL 只读检测拒绝 MariaDB 并不引用授权原文、#118 字段区键盘排序后的焦点。
- 统筹者：#37 契约差异检查与 CI 加严（PR #108、#125）；#45 关卡改从基线提交取脚本（PR #109 探针、PR #130）。探针因 GitHub 默认禁止公开仓库用 `pull_request_target` 一直启动失败，产品负责人决定不用该触发器（[关口记录](../07-工作流/关口记录.md)）。
- QA：#103 期望值核对、MySQL 数据源 E2E 与越权（PR #122，新增 21 条），G3 报告（PR #132）。
- architect：#104 设计回写（PR #133）：#104 评论 13 条加各 PR 点名的回写点，《架构》末尾有 20 行回写记录；PRD 第 10 版。

### 6.3 评审

- 后端开发 PR 6 个（#111、#113、#116、#123、#127、#128），全部一轮通过；建议多转到下游 issue 或 #89。
- 前端开发 PR 5 个（#106、#110、#112、#114、#120），首轮打回 2 个，都是渲染完成信号的真问题：视图重挂后没画完就报 `ready`（#112）；指标卡同值重新取数停在 `loading`（#120）。
- 计划 PR #105 首轮打回（必须 3 条：移出条目没登记去处、#95 与 #96 依赖倒挂、#93 漏了只改时区的路径）；记录 PR #121、#129 各打回 1 次，都是 PROGRESS 与实际状态不一致。
- 评审 agent 用到约 15 万～21 万 token 就换新；一个 agent 同时审 2 个小 PR 效果正常。

### 6.4 中断与环境

- 用量上限打断 agent 多次。QA 和 architect 在上一个主会话里各停了两次，本会话重派后完成。
- GitHub Actions 有过延迟：加标签后 review-gate 晚几分钟才创建运行；一个 PR 起初没触发任何检查，关闭重开才出现。

### 6.5 未完成，带入 Sprint 3

- #126 契约检查与样例校验的退出码收尾、字段区焦点小项；#131 review-gate 收尾（第 1 条绑定来源已按 G3 决定 4A 执行，剩文档部分）；#8、#9（P2）。
- #85、#89（P2 小项，#89 已积累多条评审建议）；#19 明细排序跳过 UNKNOWN 列（Sprint 3 开工前，architect）。
- §2.1 表里移到 Sprint 3、4 的条目。
- PR #133 评审提出、Sprint 3 计划时要落到 issue 的：`DataType` 移到 `common.type` 单独开小 issue 放 Sprint 3 开头，免得两个开发 agent 并行时都改 import；`SpecValidator` issue 的验收标准加 `spec-samples/invalid/` 新样例；`Condition` javadoc 已记进 #89，前端放行 0000 年已记进 #126。

## 7. QA 报告

#103，2026-12-04，main `e55d032`（Sprint 2 计划内开发 issue 全部合入；最后合入的是 PR #128（#97）和 PR #130（#45））。本机：Docker 29.4.2，JDK 21.0.10，Node 26.10.0（项目要求 24，本机只有 26；CI 用 24）。

### 7.1 结果总览

| 项 | 命令 / 方式 | 结果 |
|---|---|---|
| 后端单元测试 | `cd backend && ./mvnw -B verify`（surefire） | 680 条，失败 0，跳过 0 |
| 后端集成测试（含跨库） | 同上（failsafe，Testcontainers 起 PG 18.7、MySQL 8.4.13） | 640 条，失败 0，跳过 0；`BUILD SUCCESS`，退出码 0，约 2 分钟 |
| 前端单元 / 组件测试 | `cd frontend && npm test` | 53 个文件 705 条，全部通过 |
| E2E 全量 | `cd e2e && E2E_PULL=never npm test`（空卷起 `aibi-e2e-local` → 跑 → 删） | **101 条，通过 101，失败 0，无 fixme**，用例耗时约 55 秒；跑完项目已删 |
| 样例页实测 | `dev:fixtures` 下 Chromium 打开 `/dev/charts`，见 7.3 | 4 个容器都到 `ready` |
| 期望值独立核对 | `python3 sample-data/verify.py`（不经后端，两库各写 SQL） | 93 / 93，约 27 秒 |
| 环境隔离验收 | `bash e2e/scripts/verify-isolation.sh`，本机有 `aibi` 项目，见 7.4 | 21 / 21 |
| CI（对照） | main `e55d032` 的 CI 运行 [47278525670](https://github.com/taoking/ai-bi-practice/actions/runs/47278525670)（Node 24） | 全绿，各项条数与上表一致 |

### 7.2 G3 后端验收：同一组 IR 在两库返回相同示例数字

以 PR #128 为准（评审已确认），本轮在 main 上复跑全部通过。相关集成测试都用 `CrossDbAssert` 在 `sample-pg`、`sample-mysql` 上各跑一遍同一个 IR，两库结果相同且等于 `expected.json`：

| 测试类 | 条数 | 覆盖 |
|---|---|---|
| `TimeGrainQueryIT` | 93 | 年 / 季 / 月 / 周 / 天 5 种粒度 × `order_date`、`order_time` × `UTC`、`Asia/Shanghai`（20 组，对 `by_year` / `by_quarter` / `by_month` / `by_week` / `by_day_focus_week`）；边界行落在对的桶；按月 `AVG`；`paid_at` 按会话时区截到天 / 月；NULL 桶 |
| `TimeZoneQueryIT` | 66 | 会话时区就是数据源时区；`paid_at` 两种时区下的读值和过滤（4 条 × 2 库 × 2 时区，单数、数量、金额三项一起比）；日期过滤不随时区变；边界行与 JSON 序列化 |
| `CrossDbQueryIT` | 60 | 合计与 `AVG`（ADR-007）、按维度分组、NULL 数、全部过滤、`CONTAINS` 转义与恶意值、NULL 排序、MySQL 跑全部样例 IR、超时与缺表的错误映射 |
| `PgSqlGenerationIT` | 48 | PG 侧生成的 SQL 实跑 |
| `QueryPipelineIT` | 9 | 唯一入口、执行日志 |

期望值本身另由 `sample-data/verify.py` 独立核对（不经后端、不调 `generate.py` 的谓词，两库各写 SQL 对 JSON），本轮 93 / 93。

### 7.3 样例页实测（`npm run dev:fixtures`，不进 E2E 套件）

临时脚本（Playwright 库 + Chromium headless shell，不入库）：起 `vite --mode fixtures`，打开 `/dev/charts`，逐个等 `[data-testid="chart-container"]` 变成 `data-render-state="ready"`，再整页截图。没起后端。

| 样例 | 容器状态 | 绘制 |
|---|---|---|
| `table-aggregate` 汇总表：各区域金额与平均数量 | `ready` | 表格 4 行，带分页 |
| `bar-region-amount` 柱状图：各区域销售额 | `ready` | 1 个 canvas |
| `line-month-series` 折线图：各区域每月销售额 | `ready` | 1 个 canvas；华南 2026-02 缺数据，按设计断开（`connectNulls: false`），不画成 0 |
| `kpi-target` 指标卡：已付款金额与目标 | `ready` | 86543.21，目标 100000，达成率 86.5% |

- 页面上 `data-render-state` 一共 4 个，全是 `ready`；从打开页面到 4 个都 `ready` 约 2 秒。
- 控制台只有 2 条 502：路由守卫查登录态（`/api/auth/csrf`、`/api/auth/me`），本页说明里已写明"没起后端时提示一次无法连接服务器，不影响本页"。没有页面脚本错误。
- 页面下方的字段区（#102）也正常显示，校验"通过"。
- 截图（WebP，约 50 KB）：

![Sprint 2 样例页：4 种图表](img/sprint-2-g3-chart-samples.webp)

### 7.4 环境隔离验收第 2 条复验（Sprint 1 §7.3 遗留）

本机有演示环境 `aibi` 项目（5 个容器，已停止，命名卷 `aibi_metadb-data`）。跑 `verify-isolation.sh`：

**21 / 21 通过**，退出码 0。4 条全过；第 1 条里对 `aibi-e2e-b` 的完整 `npm test` 也是 101 / 101。

第 2 条：`E2E_PROJECT=aibi` 跑 `env.sh up / down / check / compose down -v` 都退出码 2，假 `docker` 一次都没被调用，前后容器和卷列表一致；跑完 `aibi` 的 5 个容器和 `aibi_metadb-data` 都还在。`aibi` 是停止状态，没有为这次验收启动它（状态字符串会随运行时间变，影响前后对比，而且不该动演示环境）；`env.sh` 在项目名校验阶段就退出、不看容器状态，所以运行中和停止时结果一样。

### 7.5 `paid_at_between_focus_week` 的时区区分（PR #122 评审建议）

这一条在 `UTC`、`Asia/Shanghai` 下单数都是 96，但数量（320 / 327）和金额（53173.90 / 59496.10）不同，所以只要三项一起比就能分出会话时区设没设对。核对现有使用方：`TimeZoneQueryIT` 三项一起比，另有一条断言 4 条过滤在两种时区下结果不同；`verify.py` 也是单数、数量、金额三项一起比。处理（本 PR）：
- 不改区间：这一条验证"只给日期的 `BETWEEN` 表示整天"（`< 2026-01-05 00:00:00`），区间和 `by_day_focus_week`、`order_date` / `order_time` 的焦点周过滤一致，便于对照；时区区分已由数量、金额和另外三条（单数 11/13、7552/7547、2511/2516）保证。
- `generate.py` 加断言：每条 `paid_at` 过滤在两种时区下的结果必须不同，否则生成失败（把两种时区都换成 UTC 实测会报错）；`--check` 通过，生成文件没变。
- `sample-data/README.md` 写明单数可能碰巧相同，使用方要三项一起比。

### 7.6 本 Sprint 新增用例（PR #122，已合入）

| 文件 | 本 Sprint 新增 | 现有条数 |
|---|---|---|
| `datasource.spec.ts` | MySQL：只读账号保存、写账号确认风险后保存、超级用户不能保存、列表类型显示、时区设 `Asia/Shanghai` 能保存、改主机要重填密码、改类型 400 `IMMUTABLE` 等 | 15 → 28 |
| `access-control.spec.ts` | VIEWER、EDITOR × MySQL 数据源的连接测试 / 新建 / 修改 / 删除，403 `FORBIDDEN` 且数据不变 | 24 → 32 |
| 其余 7 个文件 | 无变化（回归） | 41 |
| **合计** | **+21** | **101** |

用例核对：`expected.json` 已覆盖 Sprint 2 跨库测试要用的期望值（`AVG`、粒度、`paid_at` 两种时区、过滤、日期过滤、边界行），缺的在 PR #122 补进 `generate.py`。

### 7.7 发现的问题

没有发现产品 bug，未开 bug issue。本轮所有用例一次通过，没有改用例。

### 7.8 未覆盖 / 人工

- 主链路 E2E 本 Sprint 不做（§1），图表的 E2E 从 Sprint 3 起（`data-render-state`，US-47）。
- 样例页只在 `dev:fixtures` 下实测一次（7.3 截图），生产构建看不到样例页，`check:dist` 保证它不进包。
- 本机 Node 是 26.10.0，前端测试和样例页实测没在 Node 24 上跑；CI 的 frontend 检查用 Node 24，main 上为绿。

## 8. 复盘

**G3（2026-12-04）通过**，进入 Sprint 3；累计 R = 1.0，不砍线；容量保持 10 人天当量 / agent；确认 PRD US-42 在 #104 回写时新增的验收项；`review-gate` 必过检查锁定来源为 GitHub Actions（#131 第 1 条）。见[关口记录](../07-工作流/关口记录.md)。

做得好的：
- 后端串行线 6 个 PR 全部一轮通过，跨库一致性靠 `CrossDbAssert` 一个 IR 两库同跑，G3 后端验收在最后一单（#97）合入时就已满足。
- 评审把"渲染完成信号"当成契约来审，两次打回都是真问题（重挂未画完就 `ready`、同值重新取数卡 `loading`），这正是 Sprint 3 起图表 E2E 要依赖的信号。
- 回写点随 PR 记进 #104，Sprint 末一次做完，architect 一次交回、评审一轮通过。
- 关卡问题先用探针实测再改；探针跑不起来时查清原因（GitHub 默认策略）再由产品负责人定方向，改完在本 PR 上用临时提交实测。

问题与改进：
- **中断与主会话过长**：上一个主会话超过 5 MB 才交接，QA、architect 在旧会话里各停了两次。改进：派出的 agent 交回前主会话不换；换会话时在 PROGRESS 写清哪些 agent 还在跑、怎么判断它已停（远端分支、worktree 最后改动时间）。
- **记录 PR 两次被打回**（#121、#129），都是 PROGRESS 和实际状态对不上。改进：提记录 PR 前用 `gh pr list`、`gh issue list` 逐项对一遍 PROGRESS。
- **评审 agent 普遍 15 万～21 万 token 就要换**，architect 一单约 26 万。改进：评审一单一换；回写类任务按文档拆成两单。
- **GitHub Actions 延迟**两次让检查残留红色。改进：先等、再 `gh run rerun`，不推空提交（已写进 PROGRESS）。
