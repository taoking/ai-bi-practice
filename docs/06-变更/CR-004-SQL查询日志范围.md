# CR-004 收窄 SQL 查询日志范围（停止记录 SQL 原文）

| 项 | 内容 |
|---|---|
| issue | #315（`type:cr`，`P1`，`v1.1`） |
| 提出 | 2026-12-19 审查项 L4 指出 SQL 数据集内嵌字面量会随 SQL 文本进入应用日志；产品负责人按[项目章程](../00-项目章程.md) §9 决定开 CR 做影响分析 |
| 起草 | architect，2026-12-19，基于 main `1be0b99` |
| 状态 | **已完成**，2026-12-22 G3 验收通过（2026-12-19 CR-004 关口接受：方案 A + 透传 `chartId`/`dashboardId` + 无盐 16 位 `sqlSha256`，排入 v1.1 Sprint 2，子单 #319～#324） |
| 结论先看 | **已采纳方案 A + 透传 `chartId`/`dashboardId`**：全部 9 个查询出口的 `query.executed` / `query.failed` 统一停止记录 SQL 原文（不设运行时开关），保留结构化指标、错误码/SQLSTATE、`sourceKind`、`datasetId`、`chartId`、`dashboardId`、`sqlLength` 与无盐 16 位 `sqlSha256`；同步消除 `SqlGuard` 解析失败挂带 `JSQLParserException` cause 的 DEBUG 泄露面与 9 类持有 SQL 原文对象的 `toString()` 明文输出。不改契约、前端与元数据库结构，合计约 **2.0 当量**，拆 6 单（#319～#324，后端严格一 PR 一模块） |

## 1. 背景与诉求

当前系统把用户查询参数（图表筛选、仪表盘筛选、字段搜索词 `q`）全部通过 `PreparedStatement` 绑定，且 `Param.toString()` 不输出值，避免了绑定参数进入日志。但 [PRD](../03-设计/PRD.md) §2.9 明确要求 `query.executed`（INFO）与 `query.failed`（WARN）**记录 SQL 文本和参数个数**，[架构](../03-设计/架构.md) §2.6.2 第 7 步据此说明 SQL 数据集的子查询文本（含原文中的字面量）包含在 `sql=` 字段中，试运行与字段推导亦遵循同一规则。

随着 SQL 数据集（US-19、US-33、US-34）落地，这一设计暴露出三类问题：

1. **敏感字面量进入应用日志**：管理员编写的 SQL 数据集或试运行语句中若包含业务条件字面量（如客户手机号、邮箱、内部账号、密钥标记或受限业务规则），会在每次预览、试运行、字段推导、图表查询与仪表盘刷新时原样写入 INFO / WARN 级别应用日志，并流向无角色隔离的日志采集系统。
2. **跨角色越级可见的次生风险**：PRD US-33 明确规定 EDITOR 与 VIEWER 不可见 SQL 数据集原文（详情接口对 EDITOR 不返回 `sql`）；若运维或开发日志访问权限宽于管理员，应用日志即成为 SQL 原文的旁路泄露渠道。
3. **单行日志膨胀**：SQL 数据集上限为 20,000 字符（`SqlGuard.MAX_SQL_LENGTH`），叠加外层子查询包装与 JSON 转义，单条 ECS 日志可达 20 KB 以上，拖累日志采集与检索。

本 CR 目标：评估停止记录用户 SQL 原文、保留执行指标与关联标识的可选方案，核清全仓所有可能写 SQL 文本的日志与异常路径，为产品负责人提供决策材料与可直接落地的开发规格。

## 2. 全仓现状核实

逐行检索 `backend/src/main/` 全部 72 处 `log.*` 调用（71 处 `log.info/warn/error/debug` + `DatasourceService.java:288` 的 `log.atInfo()`）、全部 `toString()` 覆写、异常处理器与 `backend/src/test/`、`e2e/`、`frontend/` 及 `docs/`，确认结果如下（零遗漏基线：`1be0b99`）。

### 2.1 直接输出 SQL 原文的日志位置（1 个文件、4 处调用）

全仓仅有 `backend/src/main/java/org/aibi/query/QueryService.java` 直接将 SQL 文本写入日志：

| 文件与行号 | 方法与覆盖出口 | 事件名 | 日志级别 | 当前日志字段 | 暴露内容 |
|---|---|---|---|---|---|
| `QueryService.java:423` | `run(...)`：`CHART_PREVIEW`、`CHART_DATA`、`DASHBOARD_CHART_DATA`、`DATASET_PREVIEW`、`TABLE_PREVIEW`、`FIELD_VALUES`、`DASHBOARD_FILTER_VALUES` | `query.executed` | `INFO` | `entry`、`datasourceId`、`durationMs`、`rowCount`、`truncated`、`paramCount`、`sql` | `RenderedSql.sql()`；SQL 数据集时含完整用户 SQL 原文及内嵌字面量 |
| `QueryService.java:428` | `run(...)` 第 4～6 步异常（同上 7 出口） | `query.failed` | `WARN` | `entry`、`datasourceId`、`durationMs`、`error`、`sqlState`、`paramCount`、`sql` | `sql == null ? "" : sql.sql()`；同上 |
| `QueryService.java:448` | `runDynamic(...)`：`SQL_DRY_RUN`、`SQL_FIELD_INFERENCE` | `query.executed` | `INFO` | 同 L423 | `SELECT * FROM (<user_sql>) AS "t" LIMIT ...`（PG 为 `AS "t"`，MySQL 为 ``AS `t` ``，别名见 `IrToAst.SUBQUERY_ALIAS = "t"`），含未保存的试运行 / 待保存 SQL 原文 |
| `QueryService.java:453` | `runDynamic(...)` 第 4～6 步异常（同上 2 出口） | `query.failed` | `WARN` | 同 L428 | `sql == null ? "" : sql.sql()`；同上 |

> 说明：上述 4 行日志的 ECS JSON 顶层还会自动携带 MDC 的 `requestId`（`RequestIdFilter.java:48`）与 `userId`（`UserReloadFilter.java:76`）。两处**空结果短路例外**（无列表预览 `QueryService.java:238-243`、全隐藏数据集预览 `QueryService.java:267-269`）以及步骤 1～3 失败（规格校验、SQL 校验、Policy 异常、数据源 404）不触发 `query.executed` / `query.failed`。

### 2.2 异常链、DEBUG 日志与 `toString()` 审计（发现 2 处隐蔽泄露面）

除上述 4 处主日志外，全仓审计另识别出 2 处潜在 SQL 文本泄露点与其余模块的洁净状态：

| 位置 | 机制与现状 | 风险判断 |
|---|---|---|
| **`query/sqlguard/SqlGuard.java:135-141`** + **`common/error/GlobalExceptionHandler.java:71`** | 解析失败（422 `SQL_PARSE_ERROR`）时，`SqlGuard.parseStatements` 提取 `line`/`column` 后，仍将原始 `JSQLParserException ex` 作为 `cause` 传入 `ApiException`（`L140`）。`GlobalExceptionHandler` 对 4xx 按 `DEBUG` 级别记录 `LogSafeExceptions.redact(ex)`。而 **`LogSafeExceptions.touchesDatabase`（`LogSafeExceptions.java:45`）仅识别 `SQLException` 和 `DataAccessException`，不识别 `JSQLParserException`**，因此 `redact(ex)` 原样返回！ | **中（高隐蔽性）**：运维开启 `BI_LOG_LEVEL=DEBUG` 排障时，`JSQLParserException` 内部的 `ParseException` / `TokenMgrException` 消息会直接打印出错附近的 SQL 词元与字面量片段。经查全仓无任何业务代码或测试读取 `SQL_PARSE_ERROR` 的 `getCause()`，可直接移除该 `cause`。 |
| **`query/sql/render/RenderedSql.java:26-28`** 及持有 SQL 的 record | `ValidatedSql.toString()`（`ValidatedSql.java:55`）和 `Param.toString()`（`Param.java:28`）已隐藏原文/值；但 `RenderedSql.toString()` 仍输出 `"RenderedSql[sql=" + sql + ", params=" + params.size() + "]"`。另外 `InferredSql`、`SqlDryRunQuery`、`SqlFieldInferenceQuery`、`SqlLocationContext`、`DatasetLookup.Dataset`、`Dataset`、`DatasetRequests.CreateSql/SqlDryRun/UpdateSql`、`DatasetResponse` 为默认 record `toString()`，包含完整 SQL 字段。 | **低～中（防御纵深）**：目前无生产日志直接打印这些对象（`Dataset` 实体若出现在元数据库异常消息中会被 `LogSafeExceptions` 脱敏），但未来若误用于日志或异常消息会绕过脱敏。已纳入 §4.3 清单同步收紧 `toString()`。 |
| **`ExecutionErrors.java` + `GlobalExceptionHandler.java:69` + `LogSafeExceptions.java`** | 执行期数据库报错（502 `QUERY_FAILED`、504 `QUERY_TIMEOUT`、502 `DATASOURCE_UNAVAILABLE`、503 `QUERY_BUSY`）均将 `SQLException` 保留为 `cause`；`GlobalExceptionHandler` 以 `ERROR` 级别记录并经过 `LogSafeExceptions.redact(ex)`。因链含 `SQLException`，整条异常链的主消息与 detail 被清空，仅留类名、SQLSTATE、PG 结构名与堆栈。 | **已防护**：ERROR 日志不泄露驱动错误文本中的 SQL 片段或字面量（保留 #82 / #254 机制）。 |
| **`SqlLexer` / `NodeWhitelist` / `FunctionWhitelist`**（422 `SQL_NOT_ALLOWED`） | 均构造无 `cause` 的 `ApiException`，`message` 与 `details` 仅含固定中文、行列号、原因码或规范化函数名，不含 SQL 原文或参数字面量。 | **洁净**。 |
| **其余全部模块**（`auth`、`user`、`datasource`、`dataset`、`chart`、`dashboard`、`common`） | `ConnectionTester`、`MetadataSyncService`、`DatasourceService`、`*PrivilegeInspector`、`ReadOnlySession`、`DatasetService`、`SqlDatasetService`、`ChartService`、`DashboardService` 均只记录资源 ID、计数、耗时、状态码或 SQLSTATE，**零处输出 SQL 原文**。`e2e/` 与 `frontend/` 均不读取或断言后端查询日志。 | **洁净**。 |

> 顺带备注（非本 CR 范围）：[架构](../03-设计/架构.md) §2.10 所列结构化事件名中写有 `datasource.sync_finished`，代码实际输出为 `metadata.sync started/succeeded/failed/already running`（`MetadataSyncService.java:106-160`），属既有文档命名偏差，不在本 CR 扩大改动范围。

### 2.3 受影响的现有测试清单

| 测试文件 | 测试方法与行号 | 当前断言与影响说明 |
|---|---|---|
| `backend/src/test/java/org/aibi/query/QueryServiceTest.java` | `logsOneQueryExecutedLineWithoutParameterValues`（L233-242） | **直接破坏**：断言 `query.executed` 包含 `"sql=" + SQL.sql()`。需改断言新字段且不含 SQL 原文。 |
| `backend/src/test/java/org/aibi/query/QueryServiceTest.java` | `aFailedQueryLogsTheCodeAndSqlStateButNoValues`（L245-260）、`selfReferencingSqlExceptionDoesNotContributeSqlState`（L263-273）、`unsupportedIrShapesFailBeforeExecution`（L276-283） | **兼容但需补强**：未断言 `sql=`，保留既有 `sqlState=`（空串与正常值）断言，并补充 `sourceKind`/`datasetId`/`sqlLength`/`sqlSha256` 及不含 SQL 原文的断言；另补充 `runDynamic`（`SQL_DRY_RUN`/`SQL_FIELD_INFERENCE`）成功与失败日志单测（当前缺失）。 |
| `backend/src/test/java/org/aibi/query/QueryPipelineIT.java` | `filterValuesAreBoundNotSpliced`（L207-221） | **直接破坏**：L218 断言 `query.executed` 包含 `"WHERE"`（来自旧 `sql=`）。需改为断言新摘要字段、不含 `WHERE` 及不含注入值。 |
| `backend/src/test/java/org/aibi/dataset/TablePreviewIT.java` | `unknownColumnsAreNullAndThePreviewIsNotSorted`（L155-169） | **直接破坏（跨模块！）**：L166 用 `l.contains("query.executed") && l.contains(UNKNOWN_FIRST)` 筛选日志并断言 `contains("entry=TABLE_PREVIEW").doesNotContain("ORDER BY")`。移除 `sql=` 后 `UNKNOWN_FIRST` 不再出现在日志中，筛选返回空串导致断言失败。注：“表预览不排序”已由单测 `QueryServiceTest.aTablePreviewSelectsEverySyncedColumnUnsortedWithOneHundredRows` 验证 `QueryIr.sorts()` 为空。 |
| `backend/src/test/java/org/aibi/dataset/DatasetPreviewIT.java` | `previewReturnsOnlyVisibleFieldsWithDisplayNamesAndFieldIds`（L165-167） | **断言退化**：`doesNotContain("ORDER BY")` 在无 `sql=` 后退化为恒真；需改为验证 `entry=DATASET_PREVIEW`、`sourceKind=TABLE`、`datasetId=<id>` 且不含 SQL 原文（不排序由 `QueryServiceTest` 验证 `QueryIr.sorts()` 为空保证）。 |
| `backend/src/test/java/org/aibi/query/sql/render/RenderedSqlTest.java` | `toStringLeavesTheValuesOut`（L40-43） | **随 `toString()` 收紧调整**：L42 断言 `toString()` 含 `"SELECT ?"`；若收紧 `RenderedSql.toString()`，需同步更新为不含 SQL 原文、只含长度与参数个数。 |
| `backend/src/test/java/org/aibi/query/ChartSpecQueryIT.java` | `nonexistentAndInjectedFieldIdsReturn422WithoutExecutingSql`（L348-378） | **无影响**：仅断言不含 `query.executed` / `query.failed`。 |
| `backend/src/test/java/org/aibi/dataset/SqlDatasetIT.java` | （当前无 `CapturedOutput` 日志断言） | **测试缺口**：建议补齐 SQL 数据集试运行、创建推导、预览、图表查询、解析失败与执行失败的端到端日志脱敏回归。 |

## 3. 方案选项对比与推荐

| 维度 | **方案 A：统一停止记录所有查询 SQL 原文（推荐）** | 方案 B：仅 SQL 数据集与试运行省略原文，单表保留构造 SQL | 方案 C：默认停止记录，提供显式排障开关（`BI_QUERY_LOG_SQL`） |
|---|---|---|---|
| **说明** | 全部 9 个 `QueryEntry` 出口的 `query.executed` / `query.failed` 一律移除 `sql=`，改为结构化指标 + 关联标识（`sourceKind`、`datasetId` 等）+ `sqlLength` + `sqlSha256`；同步消除 `SqlGuard` `JSQLParserException` cause 与 `RenderedSql` 等 `toString()` 原文输出。不提供开关。 | 按 `QueryIr.source()` 分流：`Source.SqlDataset`（含 SQL 数据集查询、试运行、字段推导）不记 `sql=`；`Source.Table`（单表数据集与表预览）仍保留 `sql=`。 | 在方案 A 基础上新增 `bi.query.log-sql`（环境变量 `BI_QUERY_LOG_SQL`，默认 `false`）；开启时启动打印 WARN 并在查询日志追加 `sql=`（仍不记参数值）。 |
| **优点** | ① 彻底堵死所有查询路径与异常路径的 SQL 字面量泄露；② 9 个出口日志 schema 统一，单行体积极小且稳定；③ 零新增配置项，无运维误开风险；④ 保留完整排障与聚合线索（`requestId`、`userId`、`datasourceId`、`datasetId`、`sqlSha256`、`sqlLength`、`paramCount`、`durationMs`、`error`、`sqlState`）。 | ① 单表查询和表预览可直接从日志复制构造 SQL 排障；② `TablePreviewIT` / `DatasetPreviewIT` / `QueryPipelineIT` 的单表日志断言改动较少。 | ① 默认态具备方案 A 的安全收益；② 测试/预发环境排查复杂 SQL 时可临时打开开关，无需重新发版。 |
| **缺点** | ① 排查单表 SQL 生成或慢查询时无法直接从日志复制完整 SQL，需借助 `datasetId`、golden 快照或数据库慢查询日志；② 需更新 3～4 处依赖 `sql=` 的后端测试。 | ① 同一事件 `query.executed`/`query.failed` 出现两套字段结构，增加日志解析复杂度；② 单表表名/列名也可能含敏感语义，且未来引入行级权限或计算字段若含常量字面量，单表路径会静默退化泄露；③ 仍须修复 `SqlGuard` 与 `toString()`，省下的工作量极小。 | ① 新增环境变量、配置校验、`application.yml`、`.env.example`、架构 §4.1、用户手册及双模式测试；② **高治理风险**：生产环境排障打开开关后极易忘记关闭，导致敏感字面量长期落盘。 |
| **成本（当量）** | **S～M，约 1.5 当量**（文档 0.25 + 后端 1.25；若另加 `chartId`/`dashboardId` 透传则 +0.5） | **S～M，约 1.5 当量**（双分支逻辑与测试，几乎不省成本） | **M，约 2.0～2.5 当量**（多配置面、启动告警、运维文档与双分支回归） |
| **风险** | **低**：仅内部日志格式变化，不改 HTTP 契约、前端和元数据库；需在发布说明提醒依赖旧 `sql=` 的外部日志规则同步调整。 | **中**：双轨规则在后续 CR（行级权限、计算字段）中易被绕过或回归；PRD §2.9 须写例外分支。 | **中**：引入安全降级开关，违背本项目“默认安全且不留易误用后门”的原则。 |

### 推荐与理由

**推荐方案 A**。理由如下：

1. **与项目既有日志安全原则一致**：`LogSafeExceptions`（#82）与 `logServerErrorDetail=false` 已确立“宁可在应用日志中放弃数据库主消息和 SQL 文本，也不留敏感数据泄露窗口”（[架构](../03-设计/架构.md) §2.10），查询日志收窄应采用同等无例外、无降级开关的基线。
2. **排障需求有更安全的承载方式**：日常运维可通过 `requestId` + `userId` + `datasourceId` + `datasetId` + `sqlSha256` + `sqlLength` + `durationMs` + `error` + `sqlState` 完成慢查询归因、故障统计与请求追踪；SQL 数据集原文已存元数据库（仅 ADMIN 可在界面查看）；未来如需让有权限的用户查看生成的 SQL，应走[取舍与版本方案](../01-方案探索/取舍与版本方案.md)中规划的独立功能 `QE-08 查看 SQL`（经权限校验按需返回），而非写入所有运维共享的应用日志。
3. **成本最低、规则最清晰**：全路径一套字段规格，测试与评审一目了然。

## 4. 采纳方案（方案 A + 透传 `chartId`/`dashboardId`）详细规格

### 4.1 精确日志字段规格

日志格式继续沿用 Spring Boot ECS 结构化日志（`logging.structured.format.console=ecs`，[架构](../03-设计/架构.md) §2.10）及 `QueryService` 现有的 `key=value` 消息格式（不设运行时开关）：

- **成功（`INFO`）**：
  ```text
  query.executed entry={} datasourceId={} sourceKind={} datasetId={} chartId={} dashboardId={} durationMs={} rowCount={} truncated={} paramCount={} sqlLength={} sqlSha256={}
  ```
- **失败（`WARN`）**：
  ```text
  query.failed entry={} datasourceId={} sourceKind={} datasetId={} chartId={} dashboardId={} durationMs={} error={} sqlState={} paramCount={} sqlLength={} sqlSha256={}
  ```

逐字段定义与边界值：

| 字段 | 所在位置 / 事件 | 类型与来源 | 边界 / 缺失取值 | 安全与语义约定 |
|---|---|---|---|---|
| `requestId` | ECS 顶层（MDC） | `RequestIdFilter`（1～64 位 `[A-Za-z0-9-]`） | 单测直调无此键 | 与响应头 `X-Request-Id` 一致 |
| `userId` | ECS 顶层（MDC） | `UserReloadFilter`（当前用户数值 ID） | 未登录 / 单测直调无此键 | 仅数值 ID，不含用户名 |
| `entry` | `executed` / `failed` | `QueryContext.entry()`（9 个 `QueryEntry` 枚举名） | 必填 | 固定枚举 |
| `datasourceId` | `executed` / `failed` | `DatasourceHandle.id()`（`long`） | 必填 | 仅数值 ID |
| `sourceKind` | `executed` / `failed` | `policed.source()`：`Source.Table` → `TABLE`；`Source.SqlDataset` → `SQL` | 必填（步骤 3 `applyPolicy` 后即可判定） | 固定枚举，不暴露表名或 SQL |
| `datasetId` | `executed` / `failed` | `CHART_PREVIEW` / `CHART_DATA` / `DASHBOARD_CHART_DATA` 取 `resolved.dataset().id()`；`DATASET_PREVIEW` / `FIELD_VALUES` / `DASHBOARD_FILTER_VALUES` 取 `request.datasetId()` | `TABLE_PREVIEW`、`SQL_DRY_RUN`、`SQL_FIELD_INFERENCE` 及直接调包私有 `run(QueryIr, QueryContext)` 时固定为 `-` | 仅数值 ID 或 `-` |
| `chartId` | `executed` / `failed` | `QueryContext.chartId()`（`Long`）：`CHART_DATA`（`ChartService.getData`）与 `DASHBOARD_CHART_DATA`（`DashboardService.getChartData`）传入已保存图表 ID | `CHART_PREVIEW`（未保存规格预览）、`DASHBOARD_FILTER_VALUES`、其余 5 个出口及使用 3 参兼容构造器时固定为 `-` | 仅数值 ID 或 `-` |
| `dashboardId` | `executed` / `failed` | `QueryContext.dashboardId()`（`Long`）：`DASHBOARD_CHART_DATA`（`DashboardService.getChartData`）与 `DASHBOARD_FILTER_VALUES`（`DashboardService.listFilterValues`）传入仪表盘 ID | 其余 7 个出口及使用 3 参兼容构造器时固定为 `-` | 仅数值 ID 或 `-` |
| `durationMs` | `executed` / `failed` | `TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)` | 必填（`>= 0`） | 涵盖步骤 3～6（与现状一致） |
| `rowCount` | `executed` | 返回客户端的行数（`SQL_FIELD_INFERENCE` 恒为 `0`） | 必填（`>= 0`） | 数量指标 |
| `truncated` | `executed` | `boolean`（是否超过 `limit` 触发截断） | 必填 | 布尔指标 |
| `error` | `failed` | `ApiException` 取 `code().name()`；其他 `RuntimeException` 取 `getClass().getSimpleName()` | 必填 | 不含异常消息文本 |
| `sqlState` | `failed` | `CauseChain.first` 取首个非自引用 `SQLException.getSQLState()`（保留 #269 / #308 约定） | 无 `SQLException`、自引用或 `null` 时固定为空串 `""` | 仅 5 位 SQLSTATE，不含驱动原文 |
| `paramCount` | `executed` / `failed` | `sql.params().size()` | 步骤 4 生成 SQL 失败（`sql == null`）时为 `0` | 只记个数，绝不记值 |
| `sqlLength` | `executed` / `failed` | `sql.sql().length()`（UTF-16 字符数，与 `SqlGuard.MAX_SQL_LENGTH` 口径一致） | `sql == null` 时为 `0` | 仅整数长度 |
| `sqlSha256` | `executed` / `failed` | `MessageDigest.getInstance("SHA-256")` 对 `sql.sql().getBytes(StandardCharsets.UTF_8)` 计算摘要，取**前 8 字节（16 位小写十六进制）**（`HexFormat.of().formatHex(digest, 0, 8)`） | `sql == null` 时为 `-` | 无盐 16 位指纹，用于跨重启关联同一条渲染 SQL 的反复慢查/报错；**安全提示**：对“已知精确 SQL 模板 + 低熵单字面量（如手机号）”理论上存在离线字典猜测边界（2026-12-19 关口明确接受） |

> **`chartId` / `dashboardId` 跨模块透传设计（已拍板，子单 #321 / #323 / #324）**：在 `query.request.QueryContext` 扩展为 5 参主构造器 `QueryContext(long userId, Role role, QueryEntry entry, Long chartId, Long dashboardId)`，并保留既有 3 参构造器 `QueryContext(userId, role, entry)` 将 `chartId` / `dashboardId` 置为 `null`（日志输出 `-`）。由此满足“后端一 PR 一模块”：#321（`query`）先行扩展 `QueryContext` 并在 `QueryService` 输出这两个字段，随后 #323（`chart`）与 #324（`dashboard`）各自传入对应 ID 即可，无需改动 ArchUnit 依赖规则（`query.request` 本即对外开放）。

### 4.2 全路径异常与脱敏边界

开发与评审逐条核对以下全部路径，确保 INFO / WARN / ERROR / DEBUG 四个级别均不泄露用户 SQL 原文与绑定参数值：

| # | 路径 / 场景 | 改造要求与验收边界 |
|---|---|---|
| 1 | 图表查询（`CHART_PREVIEW`、`CHART_DATA`、`DASHBOARD_CHART_DATA`） | 单表与 SQL 数据集统一经 `QueryService.run` 输出新字段（含对应 `datasetId`、`chartId`、`dashboardId`），绝不出现 `sql=`、SQL 关键字片段或 SQL 数据集内嵌字面量 |
| 2 | 数据集预览（`DATASET_PREVIEW`）与字段取值（`FIELD_VALUES`、`DASHBOARD_FILTER_VALUES`） | 同上（`DASHBOARD_FILTER_VALUES` 透传 `dashboardId`、`chartId=-`）；全隐藏数据集预览仍保持空结果短路（不写 `query.executed` / `query.failed`） |
| 3 | 数据源表预览（`TABLE_PREVIEW`） | 同上，`sourceKind=TABLE`、`datasetId=-`、`chartId=-`、`dashboardId=-`；无列表预览仍保持空结果短路 |
| 4 | SQL 试运行（`SQL_DRY_RUN`）与字段推导（`SQL_FIELD_INFERENCE`） | 经 `QueryService.runDynamic` 输出新字段，`sourceKind=SQL`、`datasetId=-`、`chartId=-`、`dashboardId=-`，不输出任何试运行或待保存 SQL 原文 |
| 5 | SQL 校验失败：`SQL_NOT_ALLOWED`（422） | 仍不写 `query.failed`；`SqlLexer` / `NodeWhitelist` / `FunctionWhitelist` 构造无 `cause` 的 `ApiException`，仅返回行列号、原因码或规范化函数名，不含 SQL 原文/字面量 |
| 6 | **SQL 解析失败：`SQL_PARSE_ERROR`（422）** | **`SqlGuard.parseStatements`（`SqlGuard.java:140`）改为不附带 `JSQLParserException` 作为 `cause`**（改为 `new ApiException(ErrorCode.SQL_PARSE_ERROR, message, details)`），且 `message` 仅含固定中文与行列号、不含 SQL 片段。客户端仍收到 `details.line`/`column`；即使开启 `BI_LOG_LEVEL=DEBUG`，`GlobalExceptionHandler:71` 也不会打印带 SQL 片段的 `ParseException` / `TokenMgrException` 消息 |
| 7 | 执行期数据库报错（502 `QUERY_FAILED`、504 `QUERY_TIMEOUT`、502 `DATASOURCE_UNAVAILABLE`、503 `QUERY_BUSY`） | ① `QueryService` 记录 `WARN query.failed`（无 `sql=`）；② `GlobalExceptionHandler:69` 记录 `ERROR` 并继续经 `LogSafeExceptions.redact(ex)` 清空异常链主消息与 detail（保留 SQLSTATE、PG 结构名与堆栈）；③ HTTP 响应体保持 PRD §2.4 与 [架构](../03-设计/架构.md) §2.6.3 不变（ADMIN/EDITOR 仍获去敏报错，VIEWER 仍获固定提示） |
| 8 | 步骤 1～3 失败（规格 422、Policy 异常、数据源 404）与凭据解密失败（500） | 步骤 1～3 仍不写 `query.failed`；步骤 5 凭据解密失败写 `query.failed`（无 `sql=`）并由 `GlobalExceptionHandler:202` 记录 `ex.getMessage()`（不含密钥/SQL） |
| 9 | **`toString()` 防御纵深** | 全部 9 类持有 SQL 原文的实体 / DTO / record 按 **§4.3 清单** 覆写 `toString()`，用长度替代 SQL 原文（与 `ValidatedSql.toString()` 一致） |
| 10 | **明确的非本 CR 范围边界** | ① `GlobalExceptionHandler:82`（`HttpMessageNotReadableException` 在 `DEBUG` 级别可能记录损坏 JSON 请求体片段）；② Tomcat `StandardWrapperValve` 对 Servlet 过滤器未捕获异常的直出（[架构](../03-设计/架构.md) §2.10 已约定过滤器不写库）；③ 外部用户数据库自身审计/慢查询日志（`pg_stat_activity`、`log_min_duration_statement`、MySQL `general_log`/`slow_query_log`）归用户 DBA 管控；④ 元数据库 Spring JDBC `TRACE` 参数日志 |

### 4.3 持有 SQL 原文的实体 / DTO / record `toString()` 脱敏清单

以下全部 9 类持有 SQL 原文的对象须覆写 `toString()`，一律用长度替代 SQL 原文（为 `null` 时输出 `null`，绝不打印 SQL 片段或字面量），并与既有已脱敏的 `ValidatedSql`、`Param` 保持同一风格：

| # | 模块 | 类 / Record | 持有 SQL 的字段 | 脱敏要求与归属子单 |
|---|---|---|---|---|
| 1 | `query` | `RenderedSql` | `sql`、`params` | 输出 `"RenderedSql[length=" + sql.length() + ", params=" + params.size() + "]"`（同时隐藏 SQL 原文与参数值）；归 #321 |
| 2 | `query` | `InferredSql` | `normalizedSql` | 用 `normalizedSql.length()` 替代原文，保留 `kind` 与列数等非敏感信息；归 #321 |
| 3 | `query` | `SqlDryRunQuery` | `sql` | 用 `sql.length()` 替代原文，保留 `datasourceId`；归 #321 |
| 4 | `query` | `SqlFieldInferenceQuery` | `sql` | 用 `sql.length()` 替代原文，保留 `datasourceId`；归 #321 |
| 5 | `query` | `SqlLocationContext` | `rawSql`、`trimmedSql` | 用长度替代 `rawSql` 与 `trimmedSql` 原文，保留 `subqueryStartInWrapped`；归 #321 |
| 6 | `query` | `DatasetLookup.Dataset` | `sql` | `sql != null` 时输出长度（`null` 输出 `null`），其余非敏感字段照常；归 #321 |
| 7 | `dataset` | `Dataset` | `sqlText` | `sqlText != null` 时输出长度（`null` 输出 `null`），其余字段照常；归 #320 |
| 8 | `dataset` | `DatasetRequests`（`CreateSql`、`SqlDryRun`、`UpdateSql`） | `sql` | `sql != null` 时输出长度（`null` 输出 `null`），其余字段照常；归 #320 |
| 9 | `dataset` | `DatasetResponse` | `sql` | `sql != null` 时输出长度（`null` 输出 `null`），其余字段照常；**不影响 Jackson 通过 record 组件访问器向 ADMIN 序列化 `sql`**（US-33）；归 #320 |

## 5. 涉及改动清单

### 5.1 设计与文档（须先于代码合入，#319）

| 文件 | 具体改动 |
|---|---|
| [docs/03-设计/PRD.md](../03-设计/PRD.md) | 更新 **§2.9**：将“用户 SQL 原文（含内嵌字面量与解析器异常片段）”加入禁止进日志清单；`query.executed` / `query.failed` 全部 9 个出口停止记录 SQL 原文（不设开关），统一记录 `sourceKind`、`datasourceId`、`datasetId`、`chartId`、`dashboardId`、执行指标、错误码/SQLSTATE、`paramCount`、`sqlLength` 与无盐 16 位 `sqlSha256`，并写明 `SQL_PARSE_ERROR` 去 cause 与 `toString()` 脱敏要求；文末追加 CR-004 修订记录。 |
| [docs/03-设计/架构.md](../03-设计/架构.md) | ① **§2.6.2 第 7 步**：更新 `query.executed` / `query.failed` 字段模板、9 出口关联标识取值表、`QueryContext` 兼容构造器与 `sql == null` 边界说明，删除“SQL 数据集子查询文本包含在 `sql=` 中”的表述；② **§2.10**：在禁止进日志清单补入用户 SQL 原文与解析器异常片段，写明 `SqlGuard` 不挂带 `JSQLParserException` cause 与 9 类 `toString()` 脱敏要求；③ **§2.2**：更新 `QueryContext`、`RenderedSql`、`InferredSql`、`SqlGuard`、`Dataset`、`DatasetRequests`、`DatasetResponse` 等包清单描述；④ 文末追加 CR-004 修订记录。 |
| `CHANGELOG.md`（发布前） | 在 `v1.1` 变更条目注明 `query.executed` / `query.failed` 移除 `sql=`、新增 `sourceKind`/`datasetId`/`chartId`/`dashboardId`/`sqlLength`/`sqlSha256`，提醒已有外部日志采集规则调整。 |
| 无需改动（已核实） | [docs/03-设计/openapi.yaml](../03-设计/openapi.yaml)、[docs/04-决策/ADR-006-只读检测与查询安全护栏.md](../04-决策/ADR-006-只读检测与查询安全护栏.md)、`docs/03-设计/数据模型.md`、`docs/08-用户手册.md`、`frontend/`、`e2e/`、`db/migration/`。 |

### 5.2 后端代码与测试

- **`dataset` 模块（`org.aibi.dataset`，#320 与 #322）**：
  - 生产代码（防御纵深，#320）：`Dataset.java`、`DatasetRequests.java`（`CreateSql` / `SqlDryRun` / `UpdateSql`）、`DatasetResponse.java` 覆写 `toString()` 屏蔽 SQL 原文并补单测。
  - 先行解耦测试（#320）：
    - `TablePreviewIT.java`（L155-169）：解除对 `sql=` 中表名 `UNKNOWN_FIRST` 和 `"ORDER BY"` 的依赖，改为按 `entry=TABLE_PREVIEW` 与 `datasourceId=` 匹配日志（新旧格式双兼容，确保 #321 合入前 CI 绿）；
    - `DatasetPreviewIT.java`（L165-167）：解除退化的 `doesNotContain("ORDER BY")` 依赖，改为兼容验证 `entry=DATASET_PREVIEW`。
  - 后置端到端回归测试（#322，待 #321 合入后）：
    - `SqlDatasetIT.java`：补端到端 `CapturedOutput` 脱敏回归（试运行、创建推导、修改 SQL 推导、预览、图表取数、解析失败、执行失败，断言含 `sourceKind=SQL`、`sqlSha256=`、`sqlLength=` 且特征敏感字面量不出现在任何日志行）；并在真实 HTTP 路径临时将 `GlobalExceptionHandler` 日志调至 `DEBUG`（测完恢复）验证 SQL 解析失败在 DEBUG 级别下不泄露 SQL 片段；
    - `DatasetPreviewIT.java` / `TablePreviewIT.java`：补强断言新日志字段（`sourceKind`、`datasetId`、`sqlSha256`）且不含 SQL 原文。
- **`query` 模块（`org.aibi.query`，#321）**：
  - 生产代码：
    - `QueryContext.java`：扩展为 5 参主构造器（追加 `Long chartId, Long dashboardId`），保留 3 参兼容构造器（置为 `null`）；
    - `QueryService.java`（L185-458）：`run` / `runDynamic` 接收 `Long datasetId`，从 `QueryContext` 读取 `chartId` / `dashboardId`，抽取统一辅助方法计算 `sourceKind`、`sqlLength`、无盐 16 位 `sqlSha256` 并输出新格式 `query.executed`（INFO）与 `query.failed`（WARN）；
    - `SqlGuard.java`（L140）：`SQL_PARSE_ERROR` 构造 `ApiException` 时去掉 `JSQLParserException` cause 且消息不含 SQL 片段；
    - `RenderedSql.java`（L26-28）、`InferredSql.java`、`SqlDryRunQuery.java`、`SqlFieldInferenceQuery.java`、`SqlLocationContext.java`、`DatasetLookup.java`（`Dataset` record）：覆写 `toString()` 屏蔽 SQL 原文。
  - 测试代码：
    - `QueryServiceTest.java`：更新 `logsOneQueryExecutedLineWithoutParameterValues`、`aFailedQueryLogsTheCodeAndSqlStateButNoValues`、`unsupportedIrShapesFailBeforeExecution`，新增 `runDynamic`（`SQL_DRY_RUN` / `SQL_FIELD_INFERENCE`）成功与失败日志单测、`chartId`/`dashboardId` 输出与缺失 `-` 断言、SQL 摘要一致性与 `sql == null` 边界单测；
    - `QueryPipelineIT.java`（L207-221）：移除 `"WHERE"` 断言，改为断言新字段且日志不含 SQL 关键字与敏感字面量；
    - `SqlGuardTest.java`：新增断言 `SQL_PARSE_ERROR` 异常 `getCause()` 为 `null` 且 `getMessage()` 不含原始 SQL 字面量（真实 HTTP 路径的 `GlobalExceptionHandler` DEBUG 级别验证归入 #322 `SqlDatasetIT`）；
    - `RenderedSqlTest.java`：更新 `toStringLeavesTheValuesOut`，并补充 `InferredSql` / `SqlDryRunQuery` / `SqlFieldInferenceQuery` / `SqlLocationContext` / `DatasetLookup.Dataset` 的 `toString()` 脱敏断言。
- **`chart` 模块（`org.aibi.chart`，#323）**：
  - `ChartService.getData` 调 `QueryService.run` 时向 `QueryContext` 透传 `chart.id()`（`ChartService.preview` 未保存规格预览维持 `chartId = null` 即 `-`）；补充单测或集成测试验证 `chartId=<id>` 与预览 `chartId=-`。
- **`dashboard` 模块（`org.aibi.dashboard`，#324）**：
  - `DashboardService.getChartData` 透传 `chartId` 与 `dashboardId`；`DashboardService.listFilterValues` 透传 `dashboardId`（`chartId = null` 即 `-`）；补充单测或集成测试验证日志输出。

## 6. 拆单建议、先后依赖与当量估算

严格遵守“先改文档再写代码”与“后端一个 PR 只碰一个一级模块”规则。**关键依赖发现**：`TablePreviewIT` 位于 `dataset` 模块且当前通过日志中的表名过滤 `query.executed`，若先改 `query` 模块会导致 `dataset` 集成测试在 CI 立刻变红。因此必须先合入 `dataset` 测试解耦单（#320），再合入 `query` 核心改动单（#321）：

| 序号 | 子单 | 拆单（模块 / 范围） | 主要内容 | 估算当量 | 依赖 |
|---|---|---|---|---:|---|
| 1 | #319 | 设计文档（`area:docs`） | 更新 PRD §2.9、架构 §2.2 / §2.6.2 / §2.10 及 CR-004 状态栏与规格定稿 | 0.25 | CR-004 关口通过 |
| 2 | #320 | 后端 `dataset` 先行解耦（`area:backend`） | 调整 `TablePreviewIT` / `DatasetPreviewIT` 解除对 `sql=` 文本的依赖（新旧格式双兼容，CI 保持绿）；同步覆写 `Dataset` / `DatasetRequests` / `DatasetResponse` 的 `toString()` 并补单测 | 0.25 | #319 合入 |
| 3 | #321 | 后端 `query` 核心收窄（`area:backend`） | 扩展 `QueryContext` 预留可选 `chartId`/`dashboardId`（含兼容重载）；改 `QueryService` 9 出口日志字段（含 `sourceKind`/`datasetId`/`chartId`/`dashboardId`/`sqlLength`/无盐 16 位 `sqlSha256`）；去 `SqlGuard` 解析异常 `cause`；收紧 `RenderedSql`/`InferredSql`/`SqlDryRunQuery`/`SqlFieldInferenceQuery`/`SqlLocationContext`/`DatasetLookup.Dataset` 的 `toString()`；更新并补全 `QueryServiceTest` / `QueryPipelineIT` / `SqlGuardTest` / `RenderedSqlTest` | 0.75 | #320 合入 |
| 4 | #322 | 后端 `dataset` 端到端回归（`area:backend`，后置） | 在 `SqlDatasetIT` 补齐 SQL 试运行、创建/修改推导、预览、图表取数、解析失败、执行失败的 `CapturedOutput` 脱敏回归，并在真实 HTTP 路径验证 `GlobalExceptionHandler` DEBUG 级别不泄露 SQL 片段；补强 `DatasetPreviewIT` / `TablePreviewIT` 新字段与不含 SQL 原文断言 | 0.25 | #321 合入 |
| 5a | #323 | 后端 `chart` 透传（`area:backend`） | `ChartService.getData` 透传 `chartId`（预览维持 `-`），补日志验证单测/集成测试 | 0.25 | #321 合入 |
| 5b | #324 | 后端 `dashboard` 透传（`area:backend`） | `DashboardService.getChartData` 透传 `chartId` 与 `dashboardId`，`listFilterValues` 透传 `dashboardId`（`chartId` 维持 `-`），补日志验证单测/集成测试 | 0.25 | #321 合入 |

- **合计当量**：已拍板完整范围（#319～#324，共 6 单）合计 **2.0 当量（`size:M`）**。本变更单 `#315` 的 `size:S` 仅计前期影响分析。
- **对当前版本与 Sprint 的影响**：2026-12-19 CR-004 关口已决定排入 **v1.1 Sprint 2**（与 CR-003 统筹排期）。本 CR 不涉及契约、前端和数据库迁移，改动小、风险可控。

## 7. 产品负责人决定（2026-12-19 CR-004 关口）

1. **方案取舍（A / B / C）**：**已决定选方案 A**——全部 9 个查询出口统一停止记录 SQL 原文，不设运行时开关；同步落实 `SqlGuard` 去 cause 与 §4.3 全部 9 类 `toString()` 脱敏。
2. **日志关联标识范围**：**已决定额外跨模块透传 `chartId` 与 `dashboardId`**（无则为 `-`），连同 `sourceKind` 与 `datasetId` 一并纳入正式规格（通过 `QueryContext` 兼容构造器实现，由 #321 / #323 / #324 分模块落地）。
3. **SQL 摘要字段（`sqlSha256`）与排期**：
   - 3a：**已决定保留无盐 16 位 `sqlSha256`**（SHA-256 前 8 字节小写十六进制），接受 §4.1 所述的理论字典猜测边界以换取跨重启聚合排障能力。
   - 3b：**已决定接受并排入 v1.1 Sprint 2**，已按 §6 拆分子单 **#319～#324** 推进（决策已由统筹者记入[关口记录](../07-工作流/关口记录.md)）。
