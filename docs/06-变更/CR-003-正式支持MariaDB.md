# CR-003 正式支持 MariaDB 数据源

| 项 | 内容 |
|---|---|
| issue | #314（type:cr，P1，v1.1） |
| 来源 | [CR-002](CR-002-MariaDB连接测试与保存.md)（#288）关口决策：2026-12-19 产品负责人拒绝方案 A（识别后拒绝），选定方案 C 另立项评估正式支持 MariaDB 并立即推进，完成后再统一决定发布或下一轮 v1.1 需求（统筹者按章程 §10 记入[关口记录](../07-工作流/关口记录.md)） |
| 起草 | architect，2026-12-19，基于 main `1be0b99`；2026-12-20 #325 回写状态与 §7 核实结论 |
| 状态 | **已完成（2026-12-19 CR-003 关口接受，排入 v1.1 Sprint 2，子单 #325～#333 全部合入，2026-12-22 G3 验收通过）**；采纳方案 **1A + 2A + 3A + M1 + T3（受控回退）+ E1**，见[关口记录](../07-工作流/关口记录.md)与 [v1.1 Sprint 2 计划](../05-迭代/v1.1-Sprint-2.md) |
| 结论先看 | 推荐新增独立数据源类型 `MARIADB` + 引入 Spring Boot 4.1.3 BOM 托管的 `mariadb-java-client 3.5.11`（凭据独立 setter 不入 URL，显式锁 `permitRedirect=false` 防 SSRF）；会话初始化用全版本通用的 `SET SESSION TRANSACTION READ ONLY`，超时改用 `SET SESSION max_statement_time`（错误号 `1969`）；新增 `MariaDbDialect` 规避 MariaDB 无 `ANY_VALUE()` 缺陷；角色展开改用反引号转义后的 `SET ROLE` + `SHOW GRANTS` 并剥离多插件凭据；不自动改写存量误按 `MYSQL` 保存的记录。总计约 **12.5 当量**（`size:L`），拆分为 9 张 `size:S/M` 单项，保证每单独立过全量必过 CI 且后端业务单严格一 PR 一模块，建议排入 1 个完整 Sprint（如 v1.1 Sprint 2） |

## 1. 背景与目标

在 [CR-002](CR-002-MariaDB连接测试与保存.md) 中，管理员按 `MYSQL` 类型接入 MariaDB 10.6.27 时，系统在连接测试中跳过会话初始化并返回 `UNKNOWN`，确认风险后可保存，但后续元数据同步、表预览与 SQL 试运行均因连接池执行 MySQL 8 专有变量而失败。产品负责人在 2026-12-19 关口选择方案 C：不只做“拒绝”，而是正式评估将 MariaDB 纳入受支持的数据源类型。

本单目标：在**不降低 [ADR-006](../04-决策/ADR-006-只读检测与查询安全护栏.md) 安全基线**与 **[PRD](../03-设计/PRD.md) US-24 / [ADR-007](../04-决策/ADR-007-MySQL的AVG与除法精度.md) 跨库口径一致**的前提下，给出 MariaDB 正式支持的完整技术方案、影响面、模块级拆单与当量，供产品负责人关口拍板。

## 2. 现状核实（代码只读核对 + MariaDB 10.6.27 隔离只读探测）

### 2.1 代码中与 `MYSQL` 绑定、穷举枚举或阻断 MariaDB 的落点

只读核对 `main`（`1be0b99`），全仓与数据源类型、失败原因枚举及 MySQL 方言直接相关的关键位置如下：

| 模块 / 层 | 关键文件 | 现状与阻断点 |
|---|---|---|
| 元库迁移 & 契约 | `V2__create_datasource.sql`、[openapi.yaml](../03-设计/openapi.yaml) `DatasourceType` / `ConnectionFailureReason` | `ck_datasource_type` 与 OpenAPI 枚举仅允许 `POSTGRESQL`、`MYSQL`；无厂商错配失败原因 |
| `datasource.api` | `DatabaseKind`、`ConnectionFailureReason` | `DatabaseKind` 仅 `POSTGRESQL(5432)`、`MYSQL(3306)` |
| `datasource.connect`（含 2 处穷举 `switch`） | `DriverDataSourceFactory.java:38`、`SessionInitializingDataSource.java:61` | 均为无 `default` 的 `DatabaseKind` 穷举 `switch`；只构造 `MysqlDataSource`（Connector/J 26.10.0）；`MYSQL_INIT` 执行 `SET SESSION transaction_read_only = ON, ...`，MariaDB 10.6 / 10.11 报 1193 |
| `datasource.session` | `ReadOnlySession`、`ConnectionErrors` | `beginMysql` 执行 `SET SESSION max_execution_time = <ms>`，MariaDB 报 1193；超时仅识别 `3024` / `1317`，未含 MariaDB `1969`；`ConnectionErrors.sanitize` 账号正则仅匹配单引号 `'user'@'host'` |
| `datasource.test`（含 1 处穷举 `switch`） | `ConnectionTester.java:130,258` | 第 258 行 `message` 为无 `default` 的 `ConnectionFailureReason` 穷举 `switch`；第 130 行仅 `inspect && kind == MYSQL` 走版本探测（`checkTimeZone` 跳过探测直接初始化），且 `probeMysqlVersion` 带 MySQL 专有 `/*+ MAX_EXECUTION_TIME(...) */` hint；`needsTimeZoneTables` 仅判断 `MYSQL` |
| `datasource.privilege` | `MysqlPrivilegeInspector`、`MysqlGrant` | 识别 MariaDB 直接报 `VERSION_UNSUPPORTED`；`MysqlGrant` 仅支持反引号账号与 `user@host` 角色，不支持 MariaDB 单引号 `PROXY`、无 `@host` 角色、末尾 `IDENTIFIED BY PASSWORD` / 多插件 `IDENTIFIED VIA ... OR ...` 子句及 `WITH ADMIN OPTION` 分级；角色展开用 `SHOW GRANTS FOR CURRENT_USER() USING ...` |
| `datasource.metadata` | `SourceMetadataReader`、`TypeMapper`、`SyncFailures` | `SourceMetadataReader` 以 `kind == MYSQL` 分支（其余走 PG）；`TypeMapper.mysql` 未考虑 MariaDB `JSON` 别名及原生 `UUID`/`INET4`/`INET6`；`SyncFailures.java:56` 对 `ConnectionFailureReason` 有 `default` 分支，但需补 `VENDOR_MISMATCH` 明确提示 |
| `query`（含 5 处穷举 `switch` + 2 处 `.values()` 单测） | `Dialect.java:23`、`MysqlDialect`、`ResultSetTypeMapper.java:47`、`ExecutionErrors.java:112`、`FunctionWhitelist.java:95`、`NodeWhitelist.java:462`、`JdbcResultMapper`、`SqlLexer`；测试 `DialectContainsTest.java:34`、`JdbcResultMapperTest.java:162` | 上述 5 处为无 `default` 的 `DatabaseKind` 穷举 `switch`；`DialectContainsTest.java:34` 遍历 `DatabaseKind.values()` 调用 `Dialect.forKind` 并执行 `renderContainsIgnoreCase`/`likeEscape`/`containsPattern`（`JdbcResultMapperTest.java:162` 亦遍历 `DatabaseKind.values()`）；**`MysqlDialect.renderGroupedNullsLast` 生成 `ANY_VALUE(...)`**；`SqlLexer` / `NodeWhitelist` / `FunctionWhitelist` / `ExecutionErrors` 多处写死 `== DatabaseKind.MYSQL` |
| `dataset` | `SqlFieldAlignment.java:59`；测试 `backend/src/test/java/org/aibi/dataset/SqlDatasetIT.java` | 第 59 行列名大小写不敏感去重写死 `kind == DatabaseKind.MYSQL`；SQL 数据集端到端集成测试 `SqlDatasetIT` 位于 `dataset` 模块 |
| `frontend`（含 3 处穷举 `Record`） | `schema.d.ts`、`labels.ts:27,44`（`DATASOURCE_TYPE_LABELS`、`FAILURE_REASON_LABELS`）、`SqlWorkbench.vue:20`（`DIALECT_LABELS`）、`DatasourceFormView.vue`、`DatasourceDetailView.vue`、`SqlEditor.vue`、`sqlInsert.ts` | `.github/workflows/ci.yml` 必过检查 `frontend` 会跑 `npm run gen:api` 一致性校验及 `npm run typecheck`，上述 3 处穷举 `Record` 会在 `openapi.yaml` 新增枚举值后立刻要求同步 |
| 依赖、示例数据与 CI | `backend/pom.xml`、`sample-data/`、`docker-compose*.yml`、`.github/workflows/ci.yml` | Spring Boot 4.1.3 BOM 已托管 `org.mariadb.jdbc:mariadb-java-client:3.5.11`，Testcontainers 2.0.5 BOM 已托管 `org.testcontainers:testcontainers-mariadb`（已在本地 `~/.m2` POM 核实）；`docs` CI 运行 `python3 sample-data/generate.py --check`；`contract` job（非分支保护必过检查）对比 `openapi.yaml` 与后端 `OpenApiExportIT` 导出枚举 |

### 2.2 本机 `mariadb:10.6.27` 隔离只读探测结果

在本地既有镜像 `mariadb:10.6`（`10.6.27-MariaDB-ubu2204`）上通过一次性 `--rm` 容器验证并立即清理，实测结论如下（其余版本 10.11 / 11.4 行为标**待核实**）：

| 验证项 | 实测结果（`mariadb:10.6.27`） | 架构影响 |
|---|---|---|
| `SET SESSION TRANSACTION READ ONLY`（`bi_writer`） | 成功，置 `@@SESSION.tx_read_only = 1`；自动提交下及 `ROLLBACK` 后执行 `INSERT` 均报 **1792 / SQLSTATE 25006** | 全版本通用的 SQL 标准语句，规避 `transaction_read_only`（11.1.1+ 才有）与 `tx_read_only`（11.1.1+ 已弃用）的分歧 |
| `SET SESSION sql_mode = '<ADR-006固定值>', SESSION div_precision_increment = 30`（`bi_reader`） | 成功；`AVG(q)` 与 `7/2` 均输出 30 位小数 | 满足 [ADR-007](../04-决策/ADR-007-MySQL的AVG与除法精度.md) 与 US-24 1e-9 口径 |
| `SET SESSION max_statement_time = 0.5; SELECT SLEEP(2)`（`bi_reader`） | 成功触发超时，报 **ERROR 1969 (70100)**：`Query execution was interrupted (max_statement_time exceeded)` | `ReadOnlySession` 需按秒设置 `max_statement_time`，`ConnectionErrors` 需把 `1969` 映射为 `QUERY_TIMEOUT` |
| `START TRANSACTION READ ONLY` 下 `INSERT`（`bi_writer`） | 报 **ERROR 1792 (25006)** | 与 MySQL 错误号和 SQLSTATE 完全一致 |
| `ORDER BY ANY_VALUE(DATE(d)) IS NULL`（`bi_reader`） | **失败**（`ERROR 1370`，普通用户报无例程执行权；root 报函数不存在） | MariaDB 直到 13.2.1 才引入 `ANY_VALUE()`（MDEV-10426），**绝对不能直接复用 `MysqlDialect.renderGroupedNullsLast`** |
| `ONLY_FULL_GROUP_BY` 下 `ORDER BY DATE(d) IS NULL, DATE(d) ASC` | **成功执行** | MariaDB 不需要 `ANY_VALUE()` 即可通过分组时间桶空值排序，`MariaDbDialect` 沿用默认 `renderNullsLast` 即可 |
| 角色展开：`SHOW GRANTS FOR CURRENT_USER() USING r` / `SHOW GRANTS FOR r`（普通用户） | 前者报 **1064 语法错误**；后者报 **1044 无权访问 `mysql` 库** | 不能沿用 MySQL 的 `USING` 展开方式 |
| 角色展开：`START TRANSACTION READ ONLY` 内执行 `SET ROLE r_outer; SHOW GRANTS;`（普通用户） | **成功**，展开直接与嵌套子角色全部授权行（`r_outer` → `r_writer` → `GRANT INSERT ON testdb.t TO r_writer`） | 可在不依赖 `mysql` 库权限的前提下完成 fail-closed 角色展开 |
| `SHOW GRANTS` 格式特征 | 普通账号含 `IDENTIFIED BY PASSWORD '*...'`；`GRANT PROXY ON ''@'%' TO 'root'@'%'` 用**单引号**；角色行无 `@host`（`GRANT \`r_outer\` TO \`u_role\`@\`%\``、权限行 `TO \`r_writer\``） | 必须独立/扩展 Grant 解析器，丢弃认证子句防哈希泄露 |
| `information_schema.TABLES / COLUMNS` | `ORDER BY CAST(TABLE_NAME AS BINARY)` 正常；`BOOLEAN` → `tinyint(1)`，`TINYINT(1) UNSIGNED` → `tinyint(1) unsigned`，**`JSON` → `DATA_TYPE = longtext`** | `JSON` 列在 MariaDB 中会按 `longtext` 映射为 `STRING`（与 MySQL `UNKNOWN` 不同） |
| 官方镜像时区表 | `mariadb:10.6` 默认含 1793 条时区名，`CONVERT_TZ('2000-01-01 00:00:00', '+00:00', 'Asia/Shanghai')` 返回 `2000-01-01 08:00:00` | 自建实例仍可能缺失，沿用保存/测试时区表检测 |

> 附注：首次探测中以 `bi_reader` 将 `SET SESSION tx_read_only = ON` 与 `sql_mode`、`div_precision_increment` 合并为单条 `SET` 后执行 `SELECT @@SESSION.tx_read_only, ..., AVG(q) FROM t` 曾观察到 `@@SESSION.tx_read_only` 显示为 `0`，而拆分为独立 `SET SESSION TRANSACTION READ ONLY` 与随后单变量测试均为 `1` 并稳定拒绝写入。因此下文方案明确将 `SET SESSION TRANSACTION READ ONLY` 作为独立首条初始化语句，并在集成测试中以 `bi_writer` 实测写拒绝作为强断言。

## 3. 核心设计方案对比与推荐

### 3.1 数据源类型建模：新增独立 `MARIADB` vs 复用 `MYSQL`

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| **1A. 新增独立 `MARIADB` 类型（推荐）** | `DatasourceType` / `DatabaseKind` 新增 `MARIADB`（默认端口 3306）；元库 `V7` 放开 `ck_datasource_type`；全链路按 `DatabaseKind` 静态分发 | 与架构现有设计完全一致：`DriverDataSourceFactory`、`ReadOnlySession`、`Dialect`、`SqlGuard`、`SqlFieldAlignment`、前端均基于 `DatabaseKind` 决策，无需运行时再探测或增加隐藏 `vendor` 列；产品语义清晰（与开源 BI 如 DataEase 内置 `mariadb` 枚举、Superset 独立 `MariaDBEngineSpec` 一致）；可明确拦截选错类型 | 需改 OpenAPI 枚举与 Flyway `V7`；前端及第三方客户端需兼容新枚举值；需处理历史误按 `MYSQL` 保存的 MariaDB 记录 | M（增量契约 + 迁移 + 枚举分支） | 低：枚举变更按章程 §8 契约先行，前端类型自动生成检查 |
| 1B. 复用 `MYSQL` 类型 + 隐藏厂商字段或运行时探测 | 表单仍只选 `MYSQL`，连库时读 `VERSION()` 辨别并写入元库新列（或每次建池/校验探测） | OpenAPI `DatasourceType` 枚举不变 | 破坏 `DatabaseKind` 单一事实来源：`SqlGuard`、`Dialect`、`SqlFieldAlignment`、前端 SQL 编辑器在不连库时无法仅凭 `DatasourceType` 判别，仍需新增并透传 `vendor` 字段，复杂度反高于 1A；用户界面无法直观区分 MySQL 与 MariaDB，违背最小惊讶原则 | M～L（需新增字段并贯穿全链路） | 中：两套类型标识易不同步，维护成本长期更高 |

**推荐 1A**。当前后端所有模块都围绕 `DatabaseKind` 静态分发，引入 `MARIADB` 最契合既有架构，且用户心智、权限矩阵、错误提示与文档边界都最清晰。

### 3.2 JDBC 驱动选型、安全参数与 TLS 策略

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| **2A. 引入 `org.mariadb.jdbc:mariadb-java-client`（推荐）** | 引入 Spring Boot 4.1.3 BOM 托管的 `3.5.11`（`compile` 范围，`pom.xml` 不写版本，符合 [ADR-001](../04-决策/ADR-001-组件版本锁定.md)）；`MYSQL` 继续用 Connector/J，`MARIADB` 用 MariaDB 驱动 | 原生支持 MariaDB 协议、认证插件（含 `ed25519`）、`max_statement_time`、`KILL QUERY` 及未来版本演化；与 DataEase 等 Java BI 选型一致；与 Connector/J 可共存且 URI 前缀隔离（`jdbc:mariadb://` vs `jdbc:mysql://`） | 后端包增加 1 个驱动依赖；`MariaDbDataSource` 3.5 的配置入口、安全参数与 `SslMode` 语义均不同于 `MysqlDataSource`，需专门封装、核对 JAR 并写强单测 | S～M（驱动封装 + 属性核实与单测） | 低～中：需在单 1 前轻量核实 3.5.11 的 `SslMode`、时区属性与 `Configuration` API |
| 2B. 复用 `com.mysql:mysql-connector-j:26.10.0` | 继续用现有 MySQL 驱动连 MariaDB | 零新增 Maven 依赖 | Oracle 官方明确不支持 MariaDB；Connector/J 9/26 系列持续面向 MySQL 协议演进，认证插件、TLS、`ResultSetMetaData` 与取消查询均无 MariaDB 兼容保证；升级补丁随时可能破坏 MariaDB | S（短期） | **高**：生产兼容性不可控，违背“正式支持”承诺 |

**推荐 2A**。连接构造与安全护栏须严格守住 [ADR-006](../04-决策/ADR-006-只读检测与查询安全护栏.md) §二 并补齐 MariaDB 3.x 特有风险点：

1. **凭据严禁拼入 JDBC URL（防参数注入与绕过 `TargetGuard`）**：
   - `MariaDbDataSource` 3.5 内部基于 `Configuration.Builder`，不提供 `setServerName`/`setPortNumber`/`setDatabaseName`，需要 `setUrl(...)` 或 `Configuration`。
   - **硬性约束**：`username` 与 `password` **必须**经 `MariaDbDataSource.setUser(spec.username())` / `setPassword(spec.password())`（或独立凭据字段）传入，**严禁**拼入 `jdbc:mariadb://...` URL。项目允许数据源密码含 `@`、`?`、`&`、`/`、`;`、`#` 等字符，一旦拼入 URL，含 `@` 的密码即可篡改目标主机绕过 `TargetGuard`、含 `?`/`&` 的密码即可注入恶意参数。
   - 基础地址仅允许由经 `ConnectionSpec` 白名单正则校验过的 `host`（`^[A-Za-z0-9.-]{1,253}$`）、`port`（1～65535）、`database`（`^[A-Za-z0-9_$-]{1,64}$`）拼接为 `jdbc:mariadb://<host>:<port>/<database>`，不接受任何用户输入参数。
   - `DriverDataSourceFactoryTest` 必须构造含 `@;?&=/#` 等特殊字符的密码断言：解析后的 `Configuration` 目标主机/端口/库名与 `spec` 完全一致、URL 中不出现密码与任何非固定参数。
2. **MariaDB 3.x 特有安全与 SSRF 护栏（全部由代码显式锁定并单测断言）**：
   - **`permitRedirect=false`（必锁，防 SSRF 绕过 `TargetGuard`）**：MariaDB Connector/J 3.x 默认 `permitRedirect=true`，恶意服务端可借 `redirect_url` 令驱动静默重连到元数据库（`metadb:5432`）或链路本地元数据地址，完全绕过 `TargetGuard`；必须显式关闭。
   - **`allowLocalInfile=false`**（禁止客户端本地文件读取）。
   - **`allowMultiQueries=false`**（禁止分号多语句）。
   - **`transactionReplay=false`**（禁止连接中断后自动重连重放，确保不跳过 `SessionInitializingDataSource` 会话初始化，对齐 MySQL `autoReconnect=false` 与 [ADR-007](../04-决策/ADR-007-MySQL的AVG与除法精度.md) 规则 2）。
   - **`permitMysqlScheme=false`**（坚持 `jdbc:mariadb://` 专属前缀，防与 MySQL 驱动路由混淆）。
   - **显式禁用/不设置并断言为空**：`localSocket`、`pipe`（禁止经本地 Unix 套接字或命名管道访问宿主机服务）、`sessionVariables`、`initSql`（会话初始化统一收口在 `SessionInitializingDataSource`）。
   - 固定 `connectTimeout`（ms）、`socketTimeout`（ms）与客户端程序名属性（如 `connectionAttributes=program_name:bi`，3.5.11 确切属性名**待核实**）。
3. **与 MySQL Connector/J 明确区分的属性（禁止照搬 MySQL 常量）**：
   - **时区属性**：MariaDB 3.x 历史上使用 `timezone`，3.4+/3.5 引入 `connectionTimeZone` / `preserveInstants` / `forceConnectionTimeZoneToSession` 语义演进。具体在 `mariadb-java-client 3.5.11` 中的确切参数名、setter 与默认值**待核实**（须在单 1 前 / 单 4 开工前核对 3.5.11 JAR 源码并按 [架构](../03-设计/架构.md) §2.8.2 做非 UTC JVM 实测矩阵，保证驱动不改会话 `time_zone`、读写 `LocalDate`/`LocalDateTime` 不做额外时区平移）。
   - **TLS / `sslMode` 策略对比（回应无 `PREFERRED` 模式风险）**：MySQL Connector/J 的 `sslMode=PREFERRED` 支持“优先 TLS、无 TLS 回退明文”；而 MariaDB Connector/J 3.5.x 标准 `SslMode` 为 `DISABLE`、`TRUST`、`VERIFY_CA`、`VERIFY_FULL`（3.5.11 是否含等效优先协商模式**待核实**）。同时官方 `mariadb:10.6` 镜像默认 `have_ssl=DISABLED`，而 `mariadb:11.4+` 引入零配置 TLS 默认 `have_ssl=ENABLED`。若 3.5.11 确认无原生 `PREFERRED` 模式，备选策略如下：

| TLS 策略 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| **T1. 优先确认 3.5.11 是否有原生协商；若无则默认 `TRUST`（要求 TLS、允许自签证书）** | 固定 `sslMode=TRUST`（匹配 MariaDB 11.4+ 零配置 TLS 与 `REQUIRE SSL` 账号） | 默认传输加密，无静默降级攻击面；契约与表单零改动 | 未配置 TLS 的 MariaDB 10.6 / 10.11 实例将无法直连（需数据库开启 TLS） | 0 | 中：若用户 10.6 环境未开 TLS，会直接阻断接入 |
| **T2. 默认 `DISABLE`（明文连接）** | 固定 `sslMode=DISABLE` | 兼容无 TLS 的 10.6 / 10.11 实例，契约零改动 | 降级传输加密；无法连接强制 `REQUIRE SSL` 的 MariaDB 实例（含启用强制 TLS 的托管库） | 0 | 中：违背与 MySQL `PREFERRED` / PG `prefer` 对齐的加密基线 |
| **T3. 表单/契约显式增加可选 `tlsMode`（或受控两段协商：先 `TRUST`，仅明确报“服务端不支持 SSL”时回退 `DISABLE`）（推荐按实测二选一）** | 若选“受控两段协商”：对齐 MySQL `PREFERRED` / PG `prefer` 语义，仅当服务端明确返回不支持 SSL 时回退，绝不对网络或证书错误降级；若选“表单可选开关”：默认 `TRUST`，允许管理员为无 TLS 内网 10.6 显式选 `DISABLE` | 兼顾 10.6 无 TLS 与 11.4+ 零配置 / `REQUIRE SSL` 实例；若用表单开关则完全无降级攻击面 | 受控回退多一次建连试探且带与 MySQL `PREFERRED` 同级的降级面；表单开关需扩契约字段与 UI | S（受控回退 ~0.25 当量；表单开关 ~0.75 当量） | 低～中 |

   **建议**：在单 1 开工前先做 10 分钟轻量核实（查验 `mariadb-java-client 3.5.11` JAR 的 `SslMode` 枚举）。若 3.5.11 确无等效 `PREFERRED`：当产品选择仅支持 11.4+ 时选 **T1（`TRUST`）**；当产品选择兼容 10.6+ 时推荐 **T3**（优先确认是否接受与 MySQL `PREFERRED` 对等的受控回退，或加表单开关，纳入 §6 关口拍板）。

### 3.3 支持版本矩阵与最低版本下限

参考 MariaDB Foundation 官方维护周期（2026-12 核对）：
- **MariaDB 10.6 LTS**：2021-07-06 GA，社区维护已于 **2026-07-06 结束（EOL）**（但 CR-002 实测即 10.6.27，且存量生产环境仍较常见）。
- **MariaDB 10.11 LTS**：2023-02-16 GA，社区维护至 **2028-02-16**。
- **MariaDB 11.4 LTS**：2024-05-29 GA，社区维护至 **2029-05-29**（11.4.5+ 起还支持 `utf8mb4_0900_ai_ci` 别名，且默认启用零配置 SSL）。
- **MariaDB 11.8 LTS**：2025-06-04 GA，维护至 **2028-06-04**；**12.3 LTS**：2026-05-28 GA，维护至 **2029-06-12**。

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| **3A. 运行时下限 10.6+，CI / 示例库锚定 11.4.x LTS（推荐）** | 权限与版本检测接受 `>= 10.6.0`；连接初始化与方言只用 10.6～12.x 均支持的语法（`SET SESSION TRANSACTION READ ONLY`、`max_statement_time`、无 `ANY_VALUE`）；CI 与示例库锁 `mariadb:11.4.x` 最新补丁（写入 ADR-001），文档注明 10.6 已过社区 EOL 仅做兼容 | 覆盖现有 10.6 实测环境及所有活跃 LTS（10.11 / 11.4 / 11.8 / 12.x）；无需为 10.6 写额外 SQL 分叉逻辑；CI 基准寿命长至 2029-05 | 10.6 已 EOL，不进入常驻 CI 矩阵（仅发版前或本地按需核验），且需配合 §3.2 TLS 策略兼容 10.6 默认无 SSL 场景 | S（无额外 SQL 分支） | 低：关键差异已在 10.6.27 实测规避 |
| 3B. 运行时下限 10.11+，CI 锚定 11.4.x LTS | 仅支持仍在官方社区维护期内的版本（`>= 10.11.0`）；10.6 报 `VERSION_UNSUPPORTED`（`UNKNOWN`） | 严格对齐官方支持周期，不背负 EOL 版本包袱 | CR-002 中用户的 MariaDB 10.6.27 仍会被判 `VERSION_UNSUPPORTED` | S | 低～中：可能与提出本 CR 的实际环境不匹配 |
| 3C. 运行时下限 11.4+ | 仅支持 11.4+ | 可默认 `sslMode=TRUST`、原生支持 `transaction_read_only` 与 `utf8mb4_0900_ai_ci` | 挡掉仍在维护期内的 10.11 LTS 与存量 10.6 用户，覆盖面过窄 | S | 中：产品可用性不足 |

**推荐 3A**（并将 3A vs 3B 及对应 TLS 策略作为关口待拍板问题提交产品负责人）。注意版本比较须沿用 `major * 10000 + minor * 100 + patch`（如 `10.6.0` → `100600`），且**必须同时校验版本标识含 `MariaDB`**（不能仅靠数字大于 10.6 放行未来 MySQL 10+）。

### 3.4 只读会话、查询超时护栏与连接测试统一探测顺序

**硬性原则**：绝不通过“跳过会话只读或超时变量”来兼容 MariaDB；必须与 [ADR-006](../04-决策/ADR-006-只读检测与查询安全护栏.md) 保持同等四层防线。

| 护栏环节 | MySQL 8.x 现状 | MariaDB 正式方案 | 实测 / 待核实状态 |
|---|---|---|---|
| 连接测试与改时区前置探测（`ConnectionTester`） | 仅 `inspect && kind == MYSQL` 跳过初始化先探测，用 MySQL 专有 hint `/*+ MAX_EXECUTION_TIME(...) */` | **`MYSQL` 与 `MARIADB` 统一前置探测（无论 `test()` 还是 `checkTimeZone()`）**：建连后先不执行 `SessionInitializingDataSource.initialize()`，在只读事务内执行通用 `SELECT VERSION(), @@version_comment`（**去掉** MySQL 专有 hint，改由驱动 `Statement.setQueryTimeout` + `socketTimeout` + `BoundedCalls` 共享 10 秒总预算控时）；命中错配（`MYSQL` 连 MariaDB 或 `MARIADB` 连 MySQL）立即返回 `VENDOR_MISMATCH`；匹配后再执行 `initialize()` → `CONVERT_TZ`（非 UTC）→ 权限检测（仅 `inspect=true`） | 探测 SQL 在 10.6.27 已实测；11.4.x 与 `mariadb-java-client 3.5.11` 控时行为**待核实** |
| 连接初始化（`SessionInitializingDataSource`，`autoCommit=true` 时执行） | 单条：`SET SESSION transaction_read_only = ON, SESSION sql_mode = '<固定值>', SESSION div_precision_increment = 30` | 两条语句（同 PG 列表模式）：<br>1. `SET SESSION TRANSACTION READ ONLY`<br>2. `SET SESSION sql_mode = '<同ADR-006固定值>', SESSION div_precision_increment = 30` | 10.6.27 已实测通过；11.4.x **待核实** |
| 每次查询超时（`ReadOnlySession`） | `SET SESSION max_execution_time = <ms>`（仅 SELECT） | `SET SESSION max_statement_time = <秒，保留 3 位小数，如 30.000>`（MariaDB 单位为秒、支持小数，对所有语句生效，护栏更严） | 10.6.27 已实测 `bi_reader` 可设且生效；11.4.x **待核实** |
| 每次查询时区与只读事务 | `SET time_zone = ?`（UTC 用 `'+00:00'`）；`START TRANSACTION READ ONLY`；结束 `ROLLBACK` | 完全一致 | 10.6.27 已实测 `bi_writer` 写拒报 `1792 / 25006` |
| 客户端兜底与取消 | `setQueryTimeout(timeout + 2s)` + `setMaxRows(limit + 1)` + `setFetchSize(500)`；Connector/J 另开连接 `KILL QUERY` | 同左；须核实 `mariadb-java-client` 3.5 `setQueryTimeout` 与 `SET SESSION max_statement_time` 叠加行为及慢查询取消后 `PROCESSLIST` 清零 | `mariadb-java-client` 3.5.11 实际行为**待核实**（列为 `MariaDbExecutionGuardIT` 必测项） |
| 错误码映射与脱敏（`ConnectionErrors`、`ExecutionErrors`、`SyncFailures`） | 超时：`3024`、`1317`、`SQLTimeoutException`；只读拒绝：`1792`；认证：`1045`；库不存在：`1049`；库无权：`1044`；断连：`08xxx`；脱敏仅匹配单引号 `'user'@'host'` | **超时新增 `1969`（`ER_STATEMENT_TIMEOUT`）**，保留 `1317` 与 `SQLTimeoutException`；其余与 MySQL 一致；`SyncFailures` 补 `VENDOR_MISMATCH` 文案；**`ConnectionErrors.sanitize` 须复核 MariaDB 3.5.11 异常中的账号格式（含反引号 `` `user`@`host` `` 与 `mariadb://` 串）并补脱敏单测** | `1969` 与 `1792` 已在 10.6.27 实测；3.5.11 异常文本与断连链**待核实** |

### 3.5 权限检测与角色展开（`MariaDbPrivilegeInspector` + `MariaDbGrant`）

MariaDB 的 `SHOW GRANTS` 与 MySQL 8 存在**结构性差异**（§2.2 已实测），建议新增独立 `MariaDbPrivilegeInspector`（`kind() == DatabaseKind.MARIADB`）与 `MariaDbGrant`（或与 `MysqlGrant` 共享公共结果模型），严格遵守 fail-closed 与白名单原则：

1. **多插件认证与资源子句安全剥离**：
   - 解析 `TO <account>` 后，显式识别并彻底丢弃可选的 `IDENTIFIED BY PASSWORD '...'`、**MariaDB 10.4+ 多插件语法 `IDENTIFIED VIA <plugin> [USING '...'] [OR <plugin2> [USING '...']]...`**、`REQUIRE ...`、`WITH MAX_...` 等子句；
   - 解析器不保留任何密码哈希或插件凭据；遇到未知子句抛出异常，由检测器仅按行号报 `GRANT_UNPARSEABLE`（绝不引用原文，杜绝哈希或凭据落库、进响应或进日志）。
2. **账号与角色语法适配及 `WITH ADMIN OPTION` 分级**：
   - 支持反引号 `` `u`@`h` `` 与单引号 `'u'@'h'`（解决 `GRANT PROXY ON ''@'%' TO 'root'@'%'`）；
   - 支持无 `@host` 的角色名（`GRANT \`r\` TO \`u\`@\`%\``、权限行 `TO \`r\``、角色嵌套 `GRANT \`r2\` TO \`r1\``）；
   - **`WITH ADMIN OPTION` 显式判 `WRITABLE`**：角色授权行携带 `WITH ADMIN OPTION` 时允许该账号向其他用户授予/撤回该角色，**不得**当作纯角色行忽略，必须记录 `WRITABLE` 发现项（如“账号对角色 `<role>` 拥有 `WITH ADMIN OPTION` 授权管理权限”），同时继续展开该角色自身权限（若含超管权限则整体升为 `SUPERUSER`）；
   - `TO PUBLIC` 或 `GRANT ... TO PUBLIC`（MariaDB 10.x+）若出现且可解析则一并检查，否则 fail-closed。
3. **基于 `SET ROLE` 的安全角色展开与防 SQL 注入转义**：
   - 临时连接上先在只读事务内执行 `SHOW GRANTS`，收集直接授予的角色列表；
   - **标识符防注入硬性规则**：`SET ROLE` 无法使用 `?` 参数绑定，而角色名来自目标库输出（按外部不可信输入对待）。拼接 `SET ROLE` 前必须校验角色名非空且不含 NUL（`\0`；含 NUL 立即 fail-closed 报 `ROLE_EXPANSION_FAILED` → `UNKNOWN`），再以反引号包裹并将角色名内每个反引号双写转义（`` ` `` → ``` `` ```），形式为 ``SET ROLE `<escaped_role>` ``；叠加 `allowMultiQueries=false` 双重防线。单测必须覆盖含反引号、空格、分号、单引号及 NUL 的恶意角色名。
   - 逐个执行 ``SET ROLE `<escaped_role>` `` 后再 `SHOW GRANTS`（上限 20 个直接角色，参照 `PostgresPrivilegeInspector.MAX_SET_ROLE_CHECKS`；超出则补一条 `CHECK_FAILED` / `UNKNOWN`），即可获取该角色及全部嵌套子角色的完整授权行；汇总后执行 `SET ROLE NONE` 并关闭临时连接。
   - 任一 `SET ROLE` 或二次 `SHOW GRANTS` 失败 → 记录 `ROLE_EXPANSION_FAILED` 判 `UNKNOWN`（fail-closed）。
   - 需核实项（**待核实**）：`information_schema.APPLICABLE_ROLES` 中若存在默认激活角色或 `PUBLIC` 隐式权限，`SHOW GRANTS` 是否已完整包含；MariaDB 11.4 中 `SET ROLE` 在 `START TRANSACTION READ ONLY` 下是否与 10.6 一致允许执行。
4. **分级规则（白名单）**：
   - `READ_ONLY`：全部权限均在 `USAGE`、`SELECT`、`SHOW VIEW`、`SHOW DATABASES` 之内，且不含 `WITH ADMIN OPTION` / `WITH GRANT OPTION`。
   - `SUPERUSER`：`*.*` 上 `ALL [PRIVILEGES]` 或 `WITH GRANT OPTION`；任意范围的 `SUPER`、`FILE`、`CREATE USER`、`SHUTDOWN`、`RELOAD`、`SET USER`（MariaDB 专有，可以任意用户身份定义 DEFINER 对象实现提权）；任意以 ` ADMIN`（空格+ADMIN，覆盖 MariaDB 10.5+ 细粒度管理权限如 `BINLOG ADMIN`、`CONNECTION ADMIN`、`FEDERATED ADMIN`、`READ_ONLY ADMIN`、`REPLICATION MASTER ADMIN`、`REPLICATION SLAVE ADMIN`）或 `_ADMIN` 结尾的权限。
   - `WRITABLE`：`PROXY`（沿用 ADR-006 MySQL 口径）、角色行 `WITH ADMIN OPTION` 及白名单与 `SUPERUSER` 之外的全部权限（含 `INSERT`/`UPDATE`/`DELETE`/`CREATE`/`DROP`/`ALTER`/`EXECUTE`/`LOCK TABLES`/`PROCESS`/库级 `ALL` 等）。
   - 具体 MariaDB 10.6 / 11.4 完整权限名表在实现时对照官方文档核对并补齐单测样本（**待核实**）。

### 3.6 时区、精度、元数据同步与 SQL 方言 / 校验差异

| 维度 | 与 MySQL 的共同点 | MariaDB 特有差异与处理 |
|---|---|---|
| 时区检查与换算（US-24） | `UTC` 写 `'+00:00'`；非 UTC 走 `SELECT CONVERT_TZ('2000-01-01 00:00:00', '+00:00', ?)` 检查；`TIMESTAMP` 按会话时区转 `LocalDateTime` | `ConnectionTester.needsTimeZoneTables` 覆盖 `MYSQL \|\| MARIADB`；提示文案泛化为“该数据库实例未安装时区表，请安装或改用 UTC”或按类型拼名称；`JdbcResultMapper` 沿用非 PG 路径直接读 `LocalDateTime` |
| AVG 与除法精度（ADR-007） | 会话初始化设 `div_precision_increment = 30`，`BigDecimal` plain 输出 | 已在 10.6.27 验证有效，11.4.x 纳入三库 `CrossDbQueryIT` 验证 1e-9 口径 |
| 元数据同步（`SourceMetadataReader`） | 查 `information_schema.TABLES`/`COLUMNS`、`TABLE_SCHEMA = ?`、`ORDER BY CAST(TABLE_NAME AS BINARY)` | `SourceMetadataReader` 明确区分 `POSTGRESQL` / `MYSQL` / `MARIADB`（后两者可共用读取 SQL） |
| 字段类型映射（`TypeMapper` & `ResultSetTypeMapper`） | `char`/`varchar`/`*text`/`enum`/`set` → `STRING`；整数与 `year` → `INTEGER`；`tinyint(1)` / `bit(1)` → `BOOLEAN`；`decimal`/`float`/`double` → `DECIMAL`；`date`/`datetime`/`timestamp` 映射一致 | 1. **MariaDB `JSON` 为 `LONGTEXT` 别名**，`information_schema` 与 `ResultSetMetaData` 均呈 `longtext`，故映射为 **`STRING`**（与 MySQL 映射为 `UNKNOWN` 不同，须写入《数据模型》§4 与用户手册）；<br>2. MariaDB 10.5+/10.7+/10.10+ 原生 `INET6`、`UUID`、`INET4` 落入 `default` 映射为 `UNKNOWN`（与 PG `uuid`/`inet` 一致）；<br>3. `mariadb-java-client` 3.5 的 `ResultSetMetaData.getColumnTypeName()` 对 `UNSIGNED`、`TINYINT(1)`、`BIT(1)`、`YEAR` 的确切返回格式须实测并写入 `ResultSetTypeMapper` 单测与 IT（**待核实**） |
| SQL 生成方言（`MariaDbDialect`） | 反引号引号、`LIMIT`、5 种时间粒度表达式、`renderAsText`、`renderBoolean`、`likeEscape='!'` 均一致 | **核心差异**：`renderGroupedNullsLast` **不能**生成 `ANY_VALUE(...)`（MariaDB < 13.2.1 无此函数），直接沿用默认 `expression IS NULL, expression ASC\|DESC`（已在 10.6.27 `ONLY_FULL_GROUP_BY` 下验证通过，11.4.x 须覆盖 5 种时间粒度复验）；抽取 `MysqlDialect` 与 `MariaDbDialect` 的共享方法或包私有基类避免代码复制，并新增 `sql-golden/mariadb/` 快照 |
| SQL 安全校验（`SqlGuard`） | 词法白名单、反引号、禁双引号/反斜杠/`?`/注释/前缀字符串、系统 schema 禁止（`mysql`/`information_schema`/`performance_schema`/`sys`）、`group_concat(... SEPARATOR ...)`、函数白名单均与 MySQL 对齐 | `SqlLexer`、`NodeWhitelist`、`FunctionWhitelist` 所有 `kind == MYSQL` 分支扩展覆盖 `MARIADB`；新增 `sql-guard` 的 `MARIADB` allow/deny 测试样本（含 MariaDB 常见高危函数与双引号/注释绕过） |
| SQL 数据集列名对齐与集成测试（`dataset`） | 列名去重不区分大小写 | `SqlFieldAlignment.validateColumns`（第 59 行）扩展 `kind == MYSQL \|\| kind == MARIADB`；`backend/src/test/java/org/aibi/dataset/SqlDatasetIT.java` 同步扩展 MariaDB 回归 |

### 3.7 存量按 `MYSQL` 类型保存的 MariaDB 记录兼容与类型错配处理

按 [CR-002](CR-002-MariaDB连接测试与保存.md) 现状，已有环境中可能存在管理员按 `MYSQL` 类型勾选风险确认后保存的 MariaDB 记录（此前均无法同步或取数）。

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| **M1. 保持 `type` 不可修改 + 错配明确拒绝 + 详情页引导重建（推荐）** | 1. 按 §3.4 统一探测顺序：选 `MYSQL` 连 MariaDB 或选 `MARIADB` 连 MySQL 时（含完整连接测试、新建/修改保存及**仅改非 UTC 时区的 `checkTimeZone`**），连接测试返回 200、`success=false`、失败原因 `VENDOR_MISMATCH`（中文文案如“检测到目标数据库为 MariaDB，请改选 MariaDB 类型” / “检测到目标数据库为 MySQL，请改选 MySQL 类型”），保存与仅改时区返回 422 `DATASOURCE_CONNECTION_FAILED`；<br>2. 存量旧记录不自动改写 `type`；保留离线改名/改描述/改回 UTC 与删除能力；详情页检测到 `type == MYSQL` 且历史 `serverVersion` 含 `MariaDB` 时提示管理员按 `MARIADB` 类型重新创建（或换成 MySQL 目标） | 守住 US-10 `type` 创建后不可改（`IMMUTABLE`）不变式；不绕过只读检测与确认流程；改动集中、行为可预期 | 若存量错误记录下已强行挂了未同步过的数据集（极少见），需管理员先清理再重建 | S | 低 |
| M2. `PUT` 例外放开 `MYSQL → MARIADB` 原地转换 | 允许管理员在编辑已有 `MYSQL` 数据源时切换为 `MARIADB`（强制重填密码、重做完整连接与权限检测、evict 连接池） | 可保留原数据源 ID | 打破 `type` 不可变契约；需同步改造 `DatasourceService`、OpenAPI、前端编辑表单与越权/并发边界用例，收益低（旧记录本就同步失败、无法正常建表数据集） | M（+1.5 当量） | 中：增加状态转移和前端交互复杂度 |
| M3. Flyway 迁移脚本按历史 `server_version` 自动改为 `MARIADB` | 迁移时 `UPDATE datasource SET type='MARIADB' WHERE type='MYSQL' AND server_version ILIKE '%mariadb%'` | 无感转换 | **安全风险高**：存量记录此前跳过了权限检测（含可能是 `SUPERUSER` 账号却仅存 `UNKNOWN`），自动改类型会令原不可用的危险账号立即恢复取数，违反 US-12 | S | **高**：可能放行超管或误判代理改写版本 |

**推荐 M1**。推荐在 `ConnectionFailureReason` 新增 `VENDOR_MISMATCH`（与 [CR-002](CR-002-MariaDB连接测试与保存.md) §4.1 说明一致，需在发布说明提醒第三方客户端兼容新枚举值）。

### 3.8 契约与前端交互影响

- **OpenAPI（[openapi.yaml](../03-设计/openapi.yaml)）**：
  - `DatasourceType`：`enum: [POSTGRESQL, MYSQL, MARIADB]`。
  - `ConnectionFailureReason`：新增 `VENDOR_MISMATCH`（若产品倾向零新增枚举则复用 `OTHER`，本文按推荐新增计入）。
  - `PrivilegeFinding.code` 描述同步标注 MariaDB 共用项；`DatasourceCreateRequest` / `DatasourceUpdateRequest` / `ConnectionTestRequest` 端口默认值说明补 `MARIADB`（3306）。
- **前端改动清单（分单 1 最小类型同步与单 8 完整交互两阶段，确保每单必过 CI 绿灯）**：
  - 单 1（随契约同步）：`frontend/src/api/generated/schema.d.ts`（`npm run gen:api`）+ 3 处穷举 `Record` 最小标签补齐（`labels.ts:27` `DATASOURCE_TYPE_LABELS`、`labels.ts:44` `FAILURE_REASON_LABELS`、`SqlWorkbench.vue:20` `DIALECT_LABELS`），**不改** `DATASOURCE_TYPES`（暂不向表单暴露 MariaDB 选项）；
  - 单 8（完整前端功能）：
    - `frontend/src/views/datasources/labels.ts`：`DATASOURCE_TYPES` 新增 `{ value: 'MARIADB', label: 'MariaDB', defaultPort: 3306 }`；
    - `frontend/src/views/datasources/DatasourceFormView.vue`：类型切换联动 3306 默认端口；
    - `frontend/src/views/datasources/DatasourceDetailView.vue`：对存量 `type === 'MYSQL'` 且 `serverVersion` 含 `MariaDB`（忽略大小写）的记录显示告警条，引导改用 MariaDB 类型重建或更换目标；
    - `frontend/src/components/sql/SqlEditor.vue`：核实 `@codemirror/lang-sql@6.10.0` 是否导出 `MariaSQL`（**待核实**，导出则优先使用，否则映射 `MySQL`）；
    - `frontend/src/components/sql/sqlInsert.ts`：`MARIADB` 使用反引号、不加库名前缀；
    - 同步更新 Vitest 单测（`DatasourceFormView.spec.ts`、`connectionCheck.spec.ts`、`SqlEditor.spec.ts`、`sqlInsert.spec.ts` 等）。

### 3.9 自动化集成测试与 E2E 回归环境策略

- **后端集成测试（必过 `backend` CI）**：
  - `pom.xml` 引入 `org.testcontainers:testcontainers-mariadb`（`test` 范围，Testcontainers 2.0.5 托管，容器类预计 `org.testcontainers.mariadb.MariaDBContainer`，包名实现前按 [ADR-001](../04-决策/ADR-001-组件版本锁定.md) 规则 5 核实，**待核实**），镜像锁定 `mariadb:11.4.x` 精确补丁号。
  - 覆盖完整权限矩阵、会话与超时护栏（含 `1969` 与 `PROCESSLIST` 清零）、元数据同步、三库跨库查询一致性（PG vs MySQL vs MariaDB）、全部 5 种时间粒度、非 UTC 时区与 SQL 数据集安全校验。
- **示例数据脚本兼容**：
  - `sample-data/mysql/10-schema-and-data.sql` 当前指定 `utf8mb4_0900_ai_ci`；MariaDB 11.4.5+ 已原生支持该别名，但为兼容 10.6 / 10.11 及适配 MariaDB 镜像内 CLI 差异（`mariadb` / `mariadb-tzinfo-to-sql` 路径**待核实**），建议扩展 `sample-data/generate.py` 生成 `sample-data/mariadb/`（与 `pg/`、`mysql/` 同源同数，排序规则用 `utf8mb4_unicode_ci` 或 11.4 标准规则，并在 `verify.py` 标明 `products.spec_json` 在 MariaDB 下为 `longtext`），确保 `docs` CI 的 `python3 sample-data/generate.py --check` 通过。
- **Compose 与 E2E 环境策略对比**（下列成本口径与 §4.2 完全对齐：基础设施单 2 约 1.5 当量由后端 IT 与 E2E 共用；E2E 与手册单 9 约 1.5 当量）：

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| **E1. `sample-mariadb` 仅加入 `docker-compose.e2e.yml`（及可选 Compose profile），CI `e2e` 跑核心 MariaDB 端到端用例（推荐）** | 默认本地 `docker compose up` 维持 5 容器不增负；E2E 覆盖文件起 `sample-mariadb:11.4.x`，Playwright 新增核心用例（接入、错配、只读/写确认/超管、同步、预览、SQL 数据集、图表查询含时间粒度排序与 `Asia/Shanghai`）；重型数字矩阵由后端 Testcontainers `*IT` 承担 | 满足 [PRD](../03-设计/PRD.md) §2.11 端到端自动化要求；不增加日常本地开发的常驻内存与启动耗时；CI 时长增量可控（预计 +25～45 秒，远低于 30 分钟上限） | 默认本地演示栈不含第三个示例库（需显式启用 profile） | 共 3.0 当量（单 2 示例与 Compose 基础设施 1.5 + 单 9 E2E 与手册 1.5） | 低 |
| E2. `sample-mariadb` 直接加入默认 `docker-compose.yml` 与全量演示栈 | 与 `sample-pg`、`sample-mysql` 完全平级，默认一键起 6 个容器，同步纳入 `seed_demo.py` | 演示环境开箱即见三库 | 所有开发者和演示环境常驻多 1 个数据库容器（内存与初始化耗时增加）；同时需同步改造 `seed_demo.py` 与 `release-smoke.local.spec.ts` | 共 3.5 当量（在 E1 基础上 +0.5 当量） | 低～中：本地资源占用上升 |
| E3. 不建 E2E `sample-mariadb`，仅后端 Testcontainers + 发布前手工验证 | 仅靠后端 `*IT` 与前端单测 | 成本较低（省去 Compose E2E 与 Playwright 用例，仅需示例数据与手册） | 缺少浏览器到 MariaDB 的自动化回归保护，不符合 PRD §2.11 | 约 1.5～2.0 当量 | 中：前后端联动缺陷易漏 |

**推荐 E1**（并将 E1 vs E2 列入关口问题供产品负责人决定）。

## 4. 详细影响分析与拆单当量

### 4.1 必过 CI 约束与跨模块枚举解耦设计（确保每单独立全绿）

核对 `.github/workflows/ci.yml` 与仓内全部穷举结构，拆单必须避开两处潜在 CI 死锁：

1. **单 1（契约先行 PR）与必过检查 `frontend` / 非必过检查 `contract` 的联动**：
   - `frontend` 是分支保护**必过检查**，会执行 `npm run gen:api` 并断言 `frontend/src/api/generated` 无未提交差异，随后执行 `npm run typecheck`。而前端有 **3 处无默认值的穷举 `Record`**（`frontend/src/views/datasources/labels.ts:27` `DATASOURCE_TYPE_LABELS`、`labels.ts:44` `FAILURE_REASON_LABELS`、`frontend/src/components/sql/SqlWorkbench.vue:20` `DIALECT_LABELS`）。
   - **解法**：单 1 改完 `docs/03-设计/openapi.yaml` 后，**在同一个 PR 内同步执行 `npm run gen:api` 刷新 `schema.d.ts` 并仅在前端上述 3 处穷举 `Record` 补齐最小标签映射**（不修改 `DATASOURCE_TYPES` 数组、不向页面暴露 MariaDB 入口，由单 8 再做完整表单/SQL 交互与单测）。这样单 1 的全部必过检查（`docs`、`backend`、`frontend`、`e2e`、`commit-emails`、`review-gate`）均可 100% 绿灯合入。
   - **关于 `contract` job**：`.github/workflows/ci.yml:66` 明确标注 `contract` 不是分支保护必过检查。在单 1 合入后、单 3 合入前的短暂窗口，`contract` 会如预期提示后端导出尚未包含新枚举 `MARIADB` 与 `VENDOR_MISMATCH`；待单 3 合入后 `OpenApiExportIT` 导出与契约一致，`contract` 立刻恢复全绿。
2. **单 3（枚举与迁移脚手架）与后端 8 处穷举 `switch` + 2 处 `.values()` 单测**：
   - 仓内全部依赖 `datasource.api` 枚举的编译器穷举点（无 `default`）共 **8 处**：
     - `DatabaseKind`（7 处）：`datasource/connect/DriverDataSourceFactory.java:38`、`datasource/connect/SessionInitializingDataSource.java:61`、`query/sql/dialect/Dialect.java:23`、`query/exec/ResultSetTypeMapper.java:47`、`query/exec/ExecutionErrors.java:112`、`query/sqlguard/FunctionWhitelist.java:95`、`query/sqlguard/NodeWhitelist.java:462`；
     - `ConnectionFailureReason`（1 处）：`datasource/test/ConnectionTester.java:258`（`message` 方法）。
   - 遍历 `DatabaseKind.values()` 的既有单测共 **2 处**：
     - `backend/src/test/java/org/aibi/query/sql/dialect/DialectContainsTest.java:34`（调用 `Dialect.forKind(kind)` 并测试 `renderContainsIgnoreCase`、`likeEscape`、`containsPattern`、`kind`）；
     - `backend/src/test/java/org/aibi/query/exec/JdbcResultMapperTest.java:162`（对非 `tzAware` `DATETIME` 读取 `LocalDateTime`，自动兼容 `MARIADB`）。
   - **模块边界依据与解法**：新增共享对外枚举常量天然牵动 `datasource` 与 `query` 的穷举 `switch`，按 `CLAUDE.md`（“集成、冲突处理、脚手架可以自己做”）**单 3 定位为统筹者负责的跨模块机械脚手架 PR**（严格限定仅加迁移 `V7`、枚举常量与机械占位，不含任何业务逻辑；随后所有由 `backend-dev` 实现的业务单 4～7 严格遵守“一 PR 只碰一个一级模块”）：
     - 同时加入 `DatabaseKind.MARIADB` 与 `ConnectionFailureReason.VENDOR_MISMATCH`；
     - `ConnectionTester.java:258` 补 `case VENDOR_MISMATCH -> ...` 固定文案；
     - `DriverDataSourceFactory.java:38`、`SessionInitializingDataSource.java:61`、`ResultSetTypeMapper.java:47`、`ExecutionErrors.java:112`、`FunctionWhitelist.java:95`、`NodeWhitelist.java:462` 补显式 `case MARIADB -> throw new UnsupportedOperationException("MariaDB support pending")`（保留编译器穷举检查，不引入 `default`）；
     - **`Dialect.java:23` 专门处理以过 `DialectContainsTest`**：为 `case MARIADB` 提供包私有最小占位 `MariaDbDialectStub`（仅实现 `kind() == MARIADB` 与 `likeEscape() == '!'`，使 `DialectContainsTest` 调用 `renderContainsIgnoreCase`/`containsPattern` 全部通过；其余 SQL 渲染方法仍抛 `UnsupportedOperationException`，待单 6 替换为正式 `MariaDbDialect`）；
     - 由此保证单 3 自身跑通 `./mvnw -B verify`（含 `DialectContainsTest`、`JdbcResultMapperTest`、`MigrationAsNonSuperuserIT`、`OpenApiExportIT`、`ArchitectureTest`）及全部必过 CI，同时 `contract` 检查同步转绿。

### 4.2 拆单清单与当量估算

总当量约 **12.5 当量**（`size:L`），参照 [项目章程](../00-项目章程.md) §4（`size:L` 必须拆分）与 `CLAUDE.md`（后端开发 agent 一 PR 只碰一模块），拆为 9 张 `size:S` / `size:M` 单项，**单张最大不超过 2.25 当量**：

| 序号 | 建议 issue 主题 | 范围 / 模块 | 规模（当量） | 前置依赖 | 关键交付与验收要点 |
|---|---|---|---:|---|---|
| 1 | 设计与契约先行：OpenAPI / PRD / 架构 / 数据模型 / ADR-001, 006, 007 + 前端生成类型最小同步 | `area:docs`（统筹者/契约负责人同步 `schema.d.ts` 与 3 处穷举 `Record`） | `size:M`（1.5） | CR-003 关口决定 + §7 第 1～2 项轻量核实 | 锁 `mariadb-java-client 3.5.11`、`testcontainers-mariadb 2.0.5`、`mariadb:11.4.x` 与拍板后的 TLS 策略；更新 `DatasourceType`、`VENDOR_MISMATCH`、护栏与权限规则、类型差异；同步 `npm run gen:api` 与前端 3 处穷举 `Record`（不暴露 UI 入口），`docs` 与必过 `frontend` CI 全绿 |
| 2 | 示例数据与测试基础设施：`sample-data/mariadb` + Compose E2E | `area:infra` / `area:e2e` | `size:M`（1.5） | 单 1 | `generate.py` 生成 `sample-data/mariadb/`（含时区表校验、三账号、慢视图）；`python3 sample-data/generate.py --check` 与 `verify.py` 通过；`docker-compose.e2e.yml` 与 `e2e/.env.e2e` 接入 `sample-mariadb` |
| 3 | 后端枚举与迁移脚手架：`V7` + `DatabaseKind.MARIADB` + `VENDOR_MISMATCH` + 穷举占位 | `area:backend`（统筹者机械脚手架，明确界定跨 `datasource`/`query` 仅做占位） | `size:S`（0.5） | 单 1 | Flyway `V7`（`MigrationAsNonSuperuserIT` 绿）、`DatabaseKind.MARIADB`、`ConnectionFailureReason.VENDOR_MISMATCH`、全仓 8 处穷举 `switch` 占位 + `Dialect` 最小占位（`DialectContainsTest` 绿）；`./mvnw -B verify` 与 `contract` 检查全绿 |
| 4 | 后端 `datasource`（上）：MariaDB 驱动安全构造、会话/超时护栏、统一错配探测与元数据同步 | `area:backend`（仅 `datasource` + `pom.xml`） | `size:M`（2.0） | 单 2、单 3 | `pom.xml` 加驱动与 Testcontainers 依赖；`DriverDataSourceFactory`（凭据 `setUser`/`setPassword` 不入 URL、`permitRedirect=false`、`allowLocalInfile=false`、`allowMultiQueries=false`、`transactionReplay=false`、拍板后的 TLS 与 3.5.11 实测时区属性，含 `@;?&=/#` 密码防注入单测）、`SessionInitializingDataSource`（`SET SESSION TRANSACTION READ ONLY` + `sql_mode` + `div_precision_increment=30`）、`ReadOnlySession`（`max_statement_time`）、`ConnectionErrors`（`1969` + MariaDB 异常脱敏复核）、`SyncFailures`（`VENDOR_MISMATCH`）、`ConnectionTester`（`MYSQL`/`MARIADB` 含 `checkTimeZone` 统一前置探测与双向 `VENDOR_MISMATCH`）、`SourceMetadataReader` & `TypeMapper` + `MariaDbConnectionIT` / `MariaDbExecutionGuardIT` / `MariaDbMetadataSyncIT`（含慢视图 `PROCESSLIST` 清零与 `bi_writer` 写拒绝 `1792`）；含临时 fail-closed 检测器占位 |
| 5 | 后端 `datasource`（下）：MariaDB 只读权限检测与 `SET ROLE` 角色展开 | `area:backend`（仅 `datasource`） | `size:M`（1.5） | 单 4 | `MariaDbGrant`（剥离 `IDENTIFIED BY PASSWORD` 与多插件 `IDENTIFIED VIA ... OR ...`、单引号 `PROXY`、无 `@host` 角色、`WITH ADMIN OPTION` 判 `WRITABLE`）+ `MariaDbPrivilegeInspector`（白名单、`ADMIN`/`SET USER` 超管分级、反引号双写转义与禁 NUL 的 `SET ROLE` 角色展开上限 20、fail-closed）+ 全量单测（含恶意角色名转义单测）与 `MariaDbPrivilegeMatrixIT` |
| 6 | 后端 `query`：MariaDB 方言、结果映射、SQL 校验与三库跨库测试 | `area:backend`（仅 `query`） | `size:M`（2.25） | 单 3、单 4 | 替换占位为正式 `MariaDbDialect`（无 `ANY_VALUE`）、`sql-golden/mariadb/`、`ResultSetTypeMapper`、`JdbcResultMapper`、`ExecutionErrors`（`1792`、`at line`）、`SqlLexer` / `NodeWhitelist` / `FunctionWhitelist`（含 `MARIADB` allow/deny 样本）+ 扩展 `CrossDbQueryIT` / `TimeGrainQueryIT` / `TimeZoneQueryIT`（三库 1e-9 一致、5 种时间粒度、UTC & `Asia/Shanghai`） |
| 7 | 后端 `dataset`：`SqlFieldAlignment` 适配与 `SqlDatasetIT` MariaDB 回归 | `area:backend`（仅 `dataset`） | `size:S`（0.75） | 单 4、单 6（注：纯 `SqlFieldAlignment` 单测仅依赖单 3，集成测试 `SqlDatasetIT` 依赖单 4 与单 6） | `SqlFieldAlignment.validateColumns` 覆盖 `MARIADB` 列名大小写不敏感去重 + `SqlFieldAlignmentTest` + `backend/src/test/java/org/aibi/dataset/SqlDatasetIT.java` 扩展 MariaDB 试运行、保存、字段对齐与写账号只读拒绝 |
| 8 | 前端适配：数据源表单/详情引导与 SQL 工作区 MariaDB 支持 | `area:frontend` | `size:S`（1.0） | 单 1（可与后端并行） | `labels.ts` 开放 `DATASOURCE_TYPES` 的 `MARIADB` 选项、`DatasourceFormView`、`DatasourceDetailView`（存量错配告警条）、`SqlEditor` / `sqlInsert` + Vitest 单测 |
| 9 | QA E2E 回归与手册更新 | `area:e2e` / `area:docs` | `size:M`（1.5） | 单 5、单 6、单 7、单 8 | Playwright 新增 MariaDB 核心端到端用例（含权限矩阵、双向错配、同步、预览、SQL 数据集越权、图表时间粒度与时区）+ 原有 PG/MySQL 回归全绿；更新用户手册（MariaDB 章节、版本与 `JSON` 映射说明、TLS 说明、存量处理）与发布说明 |

**并行与排期建议**：
- 关键路径：单 1（1.5）→ 单 2（1.5，与单 3 并行）→ 单 4（2.0）→ 单 6（2.25）→ 单 7（0.75）→ 单 9（1.5），关键路径约 **9.5 当量**；单 3、单 5、单 8 可并行穿插（遵守“同时最多 2 个开发 agent + 1 个评审 agent”）。
- 参照 v1.1 Sprint 1 实际吞吐（11.75 当量），本 CR 总计约 **12.5 当量**，正好安排为 **1 个独立 Sprint（如 v1.1 Sprint 2）**；完成后与 CR-004 成果一起再进入 G4 发布决策。
- 注意：#314 本身仅计本单方案分析，正式实现须待关口拍板后按上表建单。

## 5. 风险与缓解

| 风险 | 影响 | 缓解措施 |
|---|---|---|
| `mariadb-java-client 3.5.11` 缺少等效 `PREFERRED` 的 TLS 协商模式，或时区/`ResultSetMetaData` 细节与假设不同 | 若强设 `TRUST` 会阻断无 TLS 的 10.6 实例，若设 `DISABLE` 则降级加密或无法连 `REQUIRE SSL` 实例；时区/类型偏差影响 US-24 | 单 1 前先做轻量 JAR 核实并在关口确认 TLS 策略（T1/T2/T3）；单 4 / 单 6 在 Testcontainers `mariadb:11.4.x` 上跑非 UTC JVM 时区与全类型实测矩阵 |
| MariaDB 3.x 默认 `permitRedirect=true` 或凭据误拼进 JDBC URL | 恶意服务端可借 `redirect_url` 或含 `@` 密码绕过 `TargetGuard` 引发 SSRF | 硬性要求凭据走独立 setter 不入 URL、显式锁定 `permitRedirect=false` / `transactionReplay=false` / 禁用 `localSocket` 与 `pipe`，并用含 `@;?&=/#` 的密码单测强断言 |
| MariaDB 10.6 与 11.4 在 `SHOW GRANTS` 格式（多插件、`WITH ADMIN OPTION`、`PUBLIC`）或系统权限名上存在差异 | 可能导致误判 `UNKNOWN`、凭据泄露或漏判提权权限 | 解析器坚持 fail-closed、剥离全部 `IDENTIFIED VIA ... OR ...` 凭据且报错仅写行号、`WITH ADMIN OPTION` 判 `WRITABLE`、`SET ROLE` 强转义反引号与禁 NUL；单 5 对照 10.6 / 11.4 官方权限清单补全超管表并按需在本地 10.6 复核 |
| MariaDB `JSON` 映射为 `STRING` 与 MySQL 映射为 `UNKNOWN` 不一致 | 跨库对比 `products.spec_json` 时类型不同 | 明确写入《数据模型》§4 与用户手册；示例库及跨库一致性测试将该列作为预期差异项显式处理，不混淆其他分析列 |
| `DatasourceType` 与 `ConnectionFailureReason` 新增枚举影响必过 CI 与既有客户端 | 契约单单独改 `openapi.yaml` 会打红 `frontend` CI；第三方调用方穷举匹配可能报错 | 单 1 同步 `schema.d.ts` 与前端 3 处穷举 `Record` 保证必过 CI 绿灯；单 3 补齐后端全部 8 处穷举 `switch` 与 `Dialect` 最小占位使 `contract` 与 `verify` 绿灯；发布说明提示第三方容忍未知枚举 |

## 6. 需产品负责人决定的问题（2026-12-19 关口已拍板）

> **关口决议（2026-12-19，记入[关口记录](../07-工作流/关口记录.md)）**：产品负责人全部采纳推荐方案——**1A + 2A + 3A + M1 + T3（受控回退）+ E1**，排入 [v1.1 Sprint 2](../05-迭代/v1.1-Sprint-2.md)（子单 `#325`～`#333`，合计 12.5 当量）。经 2026-12-20 开工前 JAR 核实，驱动与测试镜像分别锁定 `org.mariadb.jdbc:mariadb-java-client:3.5.11`、`org.testcontainers:testcontainers-mariadb:2.0.5`（`org.testcontainers.mariadb.MariaDBContainer`）与 `mariadb:11.4.14`；TLS 采纳 T3 受控回退（默认 `sslMode=trust`，仅服务端明确报不支持 SSL 时回退一次 `sslMode=disable`）。以下保留原关口提交问题与选项作为历史依据：

1. **数据源类型与驱动选型**：采用 **1A + 2A（推荐）**——新增独立数据源类型 `MARIADB` 并引入 Spring Boot 托管的 `mariadb-java-client 3.5.11`（凭据不入 URL、显式锁 `permitRedirect=false`）；还是尝试 1B / 2B 复用 `MYSQL` 类型或 Connector/J？
2. **支持版本下限与默认 TLS 策略**：采用 **3A（推荐）**——运行时兼容 **MariaDB 10.6+**（兼顾 CR-002 实测环境与存量 10.6），CI 与示例库锚定 **11.4.x LTS**（维护至 2029-05）；还是 **3B** 仅支持维护期 **10.11+**（或 3C 仅 11.4+）？同时，若单 1 前轻量核实确认 `mariadb-java-client 3.5.11` 无类似 MySQL `PREFERRED` 的自动协商模式，倾向 **T3（推荐，兼容 10.6 无 TLS 与 11.4+ 零配置 TLS：采用受控回退或表单可选 TLS 开关）**、**T1（强制 `TRUST`，要求 10.6 用户自行开启 TLS）** 还是 **T2（默认 `DISABLE` 明文）**？
3. **存量误按 `MYSQL` 保存的 MariaDB 记录与错配策略**：采用 **M1（推荐）**——保持 `type` 创建后不可改（`IMMUTABLE`），不自动改写存量数据，MySQL↔MariaDB 双向错配（含仅改非 UTC 时区）统一在初始化前探测并拒绝（新增 `ConnectionFailureReason.VENDOR_MISMATCH`），详情页引导管理员重建或更换目标；还是 **M2** 例外允许编辑接口将 `MYSQL` 原地转为 `MARIADB`？
4. **E2E 示例库策略与排期**：采用 **E1（推荐）**——仅在 `docker-compose.e2e.yml`（及可选 profile）加入 `sample-mariadb` 跑核心端到端 E2E（基础设施单 2 约 1.5 + E2E 与手册单 9 约 1.5），不拖慢默认本地开发栈，并将全部 9 张拆单（约 12.5 当量）排入独立 Sprint（v1.1 Sprint 2），完成后再做 G4 发布决策；还是 **E2** 直接把 `sample-mariadb` 加入默认 `docker-compose.yml` 与全量演示栈（+0.5 当量）？

## 7. 核实追踪清单（已闭环 vs 转后续子单实测）

> 2026-12-20（#325）按开工前 JAR / Docker Hub 核实结果及 PR #334 评审建议拆分为“已闭环核实项”与“转后续子单实测核实项”，清晰区分第 1、3 项整条闭环、第 2 项仅精确补丁号闭环（镜像内工具路径转 `#326` 实测）以及其余待实测项的责任子单。

### 7.1 已闭环核实项（2026-12-20 开工前核实，#325 回写）

| 原序号 | 核实项 | 结论（实证来源） | 落地文档 |
|---|---|---|---|
| 1 | `mariadb-java-client 3.5.11` 的 `SslMode` 枚举、`MariaDbDataSource` / `Configuration` 安全属性名与时区属性名 | **已闭环**（`javap` 核对本地 `mariadb-java-client-3.5.11.jar`）：<br>• `SslMode` 共 5 枚举：`DISABLE`、`TRUST`、`VERIFY_CA`、`VERIFY_FULL`、`ALLOW`；`DefaultTlsSocketPlugin.buildTrust` 仅对 `TRUST` 放行自签证书，`ALLOW` 遇自签证书仍校验 CA → 确认采纳 **T3 受控回退**（默认 `sslMode=trust`，仅服务端明确报不支持 SSL 时回退一次 `sslMode=disable`，绝不对证书/超时/认证/目标错误降级）；<br>• `MariaDbDataSource` 提供 `setUrl` / `setUser` / `setPassword`；<br>• `Configuration.Builder` 精确属性名确认：`permitRedirect`、`allowLocalInfile`、`allowMultiQueries`、`transactionReplay`、`connectTimeout`、`socketTimeout`、`connectionAttributes`、`localSocket`、`pipe`、`sessionVariables`、`initSql`、`connectionTimeZone`、`forceConnectionTimeZoneToSession`、`preserveInstants`、`pureLocalDateTime`（`permitMysqlScheme` 仅属 JDBC `DriverManager` 协议前缀参数，经 `MariaDbDataSource` + `jdbc:mariadb://` 天然隔离）。 | [ADR-001](../04-决策/ADR-001-组件版本锁定.md)、[ADR-006](../04-决策/ADR-006-只读检测与查询安全护栏.md)、[架构](../03-设计/架构.md) §2.7.1 |
| 2（前半段） | `mariadb:11.4.x` 在 Docker Hub 的最新精确补丁号 | **已闭环**（2026-12-20 Docker Hub 核对）：精确补丁标签锁定为 **`mariadb:11.4.14`**。注：原第 2 项后半段（镜像内客户端二进制与 `mariadb-tzinfo-to-sql` 路径）转 `#326` 拉镜实测，不视为已闭环。 | [ADR-001](../04-决策/ADR-001-组件版本锁定.md)、[架构](../03-设计/架构.md) §1.2 |
| 3 | `org.testcontainers:testcontainers-mariadb:2.0.5` 的精确容器类名与包名 | **已闭环**（`javap` 核对本地 `testcontainers-mariadb-2.0.5.jar`）：主容器类确认为 **`org.testcontainers.mariadb.MariaDBContainer`**。 | [ADR-001](../04-决策/ADR-001-组件版本锁定.md)、[架构](../03-设计/架构.md) §2.1 |

### 7.2 转后续子单实测核实项（待各实现子单闭环）

| 归属子单 | 原序号 | 待核实内容 | 验收 / 回写要求 |
|---|---|---|---|
| **#326**（示例数据与 E2E 基础设施） | 2（后半段） | `mariadb:11.4.14` 镜像内客户端二进制名（`mariadb` / `mysql`）与 `mariadb-tzinfo-to-sql` 路径 | 拉取 `mariadb:11.4.14` 实测确认，落地 `sample-data/mariadb/` 初始化与时区表校验脚本、`docker-compose.e2e.yml` 健康检查 |
| **#328**（后端 `datasource` 上） | 4 & 5（会话/超时部分） | 1. `mariadb-java-client 3.5.11` 在非 UTC JVM 下的时区实测矩阵（复核 `connectionTimeZone=SERVER`、`forceConnectionTimeZoneToSession=false`、`preserveInstants=false`、`pureLocalDateTime=true`）；<br>2. `setQueryTimeout` 与 `SET SESSION max_statement_time` 叠加时的取消行为与 `PROCESSLIST` 清理；<br>3. 3.5.11 异常文本中的账号/URL 格式（用于 `ConnectionErrors.sanitize` 复核）；<br>4. `mariadb:11.4.14` 下 `SET SESSION TRANSACTION READ ONLY` 与 `max_statement_time`（`1969`）及 `bi_writer` 写拒绝（`1792`）实测。 | 固化在 `DriverDataSourceFactoryTest`、`ConnectionErrorsTest`、`MariaDbConnectionIT`、`MariaDbExecutionGuardIT` 中 |
| **#329**（后端 `datasource` 下） | 5（权限部分） | MariaDB `11.4.14` 下 `SET ROLE` 在 `START TRANSACTION READ ONLY` 内的行为（含默认激活角色、`PUBLIC` 隐式授权）及 10.6 / 11.4 全部细粒度 `ADMIN` 权限名清单核对 | 固化在 `MariaDbGrantTest` 与 `MariaDbPrivilegeMatrixIT` 中 |
| **#330**（后端 `query`） | 5（方言部分）& 6 | 1. MariaDB `11.4.14` 在 `ONLY_FULL_GROUP_BY` 下全部 5 种时间粒度分组空值排序（无 `ANY_VALUE()`）的实测表现；<br>2. `mariadb-java-client 3.5.11` 的 `ResultSetMetaData.getColumnTypeName()` 与 `getPrecision()` 对 `TINYINT(1)`、`TINYINT(1) UNSIGNED`、`BIT(1)`、`BIGINT UNSIGNED`、`YEAR`、`JSON`/`LONGTEXT`、`UUID`、`INET4`/`INET6` 的确切返回值。 | 固化在 `ResultSetTypeMapper` 单测、`sql-golden/mariadb/`、`CrossDbQueryIT`、`TimeGrainQueryIT`、`TimeZoneQueryIT` 中 |
| **#332**（前端适配） | 7 | `@codemirror/lang-sql@6.10.0` 是否导出 `MariaSQL` 方言对象（导出则优先使用，否则复用 `MySQL` 高亮方言） | 落地 `SqlEditor.vue` 并在 `SqlEditor.spec.ts` 固化断言 |
