# CR-005 审计日志（AC-08）与查看 SQL（QE-08）

| 项 | 内容 |
|---|---|
| issue | #352（`type:cr`，`P1`） |
| 提出 | 2026-12-22 产品负责人选定 AC-08、QE-08 为 v1.1.0 发布之后的下一轮迭代主题，见[版本规划](../02-规划/版本规划.md) |
| 起草 | architect，2026-12-22，基于 main `30456b1`；按 PR #354 第 1 轮评审修订 |
| 状态 | **已接受**（2026-12-22 CR-005 关口：1A、2A、3A、4A，14.25 当量），见[关口记录](../07-工作流/关口记录.md)。已拆单，排进 [v1.2 Sprint 1](../05-迭代/v1.2-Sprint-1.md)，随 v1.2.0 发布 |
| 结论先看 | 两项互不依赖，建议**都接受，排进同一个 Sprint**，合计约 **14.25 当量**。<br>**审计日志**（10.5 当量，14 单）：元数据库新增只增不改的 `audit_log` 表，覆盖登录、登出、同步元数据和其他全部元数据写操作；写操作的审计与业务同一事务，审计写不进去时写操作也失败；只有 ADMIN 能查；默认保留 365 天；**不存 SQL 原文**。<br>**查看 SQL**（3.75 当量，6 单）：在图表编辑器、图表查看页、仪表盘卡片上显示系统生成的 SQL 和参数值，**只生成、不执行**；ADMIN 全部可看，EDITOR 只能看单表数据集的，VIEWER 不能看。 |

要拍板的 4 个问题在 [§6](#6-待产品负责人决定的问题)。

## 1. 背景与范围

- [PRD](../03-设计/PRD.md) §12.2 第 2 条把“没有审计日志”列为已知限制。目前谁改了什么只能翻应用日志，日志没有查询界面，也不受产品内的角色控制。
- [CR-004](CR-004-SQL查询日志范围.md) 之后，应用日志只留 SQL 的长度和指纹。排查取数口径时，需要一个受权限控制的地方看到实际生成的 SQL。CR-004 §3 已指明这个需求走 QE-08。

两条既有约束不变：

1. 应用日志不记录 SQL 原文，没有开关（CR-004）。
2. SQL 数据集的 SQL 只有 ADMIN 能看（PRD US-33）。

**不在范围内**：

| 项 | 说明 |
|---|---|
| 查询历史（[全量功能清单](../01-方案探索/全量功能清单.md) QE-14） | 每次取数都落库，量级和用途都与操作审计不同，且清单里的“记 SQL”与 CR-004 冲突。知识库《权限体系》§六建议审计查询的最终 SQL 和生效的行级条件，等行级权限（AC-04）立项时再一起评估 |
| 导出审计 | AC-08 提到导出，但系统目前没有导出功能（CH-21 未做）。以后做导出时由那张单补事件 |
| 执行计划（`EXPLAIN`）、在线改写 SQL | 不属于“查看” |
| 审计外发（SIEM、Webhook）、审计导出 CSV | 没有需求 |

## 2. 现状核实

### 2.1 写接口与现有日志

逐个核对控制器，全仓共 **27 个非 GET 接口**。其中 23 个会改变元数据库或会话状态，本方案全部纳入审计；另外 4 个只读，不写元数据库，排除。

| 模块 | 接口（省略 `/api`） | 现有应用日志 | 事务现状 |
|---|---|---|---|
| auth | `POST /auth/login`、`/auth/logout` | `auth.login_succeeded`、`auth.login_failed`、`auth.login_rate_limited`、`auth.logout`；失败日志只有原因和 IP，没有用户名 | 无事务，不写元数据库 |
| user | `POST /users`、`PUT`、`DELETE /users/{id}`、`reset-password`、`enable`、`disable` | 都有；但**修改用户时只有角色变了才记**，只改显示名没有日志 | 类级 `@Transactional` |
| datasource | `POST /datasources`、`PUT`、`DELETE /datasources/{id}` | 新建、删除、改连接、`datasource.write_risk_acknowledged`；**只改名称、描述、时区没有日志** | 修改、删除用 `TransactionTemplate`；**新建没有外层事务** |
| datasource（同步） | `POST /datasources/{id}/sync` | `metadata.sync started / succeeded / failed`；操作者只在 MDC 里 | 分段执行，**没有覆盖全程的事务**：抢占和失败回写各是一条独立提交的语句，成功回写用 `TransactionTemplate`，中间读源库（默认最长 120 秒）不占元数据库事务 |
| dataset | `POST /datasets`、`POST /datasets/sql`、`PUT`、`DELETE /datasets/{id}`、`PUT /datasets/{id}/sql` | 都有 | `@Transactional` 或 `TransactionTemplate` |
| chart | `POST /charts`、`PUT`、`DELETE /charts/{id}` | 都有 | `@Transactional` |
| dashboard | `POST /dashboards`、`PUT`、`DELETE /dashboards/{id}` | 都有 | `@Transactional` |
| 排除的 4 个 | `POST /datasources/connection-test`、`/datasets/sql/dry-run`、`/charts/preview`、`/dashboards/{id}/charts/{chartId}/data` | 连接测试、查询各有日志 | 不写元数据库 |

同步会整体替换 `source_table`、`source_column` 并更新 `datasource_sync`，属于写操作。PRD §2.7 只规定它不加 `version`；`datasource_sync` 每个数据源只有一行，每次覆盖，也没有操作人，所以不能代替审计。

另有两个不走接口的写操作也纳入审计：首次启动时 `AdminBootstrap` 创建初始管理员；新建数据源后在后台自动执行的首次同步。

现有日志不能直接当审计用：操作者只在 MDC 里有用户 ID；删除日志只有对象 ID，删掉后查不到名称；日志与业务不在同一事务，也没有权限控制和保留策略。**这些日志事件全部保留，不改格式。**

> 顺带发现：[架构](../03-设计/架构.md) §2.10 列的事件名 `datasource.sync_finished` 在代码里不存在，实际是 `metadata.sync started/succeeded/failed`（CR-004 §2 已备注）。接受本 CR 后，在契约与文档单里一并改正。

### 2.2 SQL 的生成与可见范围

- 所有取数都经 `QueryService`。[架构](../03-设计/架构.md) §2.6.2 的第 1～4 步（解析规格、构造 IR、经过权限改写点、生成 SQL）不需要连接数据源，第 5 步才借连接。所以**可以只生成 SQL 而不执行**。
- 生成结果是 `RenderedSql(sql, params)`：取值全部是 `?` 占位符，参数值单独存放。
- 单表数据集的来源 schema、表名、字段的物理列名，EDITOR 本来就能从数据集详情看到；过滤值在图表规格里，EDITOR 也能看到。所以给 EDITOR 看单表数据集生成的 SQL **不会多暴露信息**。
- SQL 数据集的 SQL 会整段作为子查询出现在生成结果里，必须按 US-33 限制。
- VIEWER 不能访问数据集接口，看不到表名和物理列名，生成的 SQL 对他是新增信息。

## 3. 审计日志（AC-08）

### 3.1 方案对比

| | **A. 服务层显式记录，与业务同事务写表（推荐）** | B. 拦截器 / AOP 按接口统一记录 | C. 只加强应用日志，外部系统采集 |
|---|---|---|---|
| 说明 | 各服务在写操作的事务里调用 `AuditRecorder` | 请求结束后按路径和状态码写表 | 补齐日志字段，不建表、不做页面 |
| 优点 | 审计与业务一起成功或一起回滚；能拿到删除前的名称和变更的字段 | 改动集中，业务模块基本不动 | 成本最低 |
| 缺点 | 6 个业务模块都要改 | 不在业务事务里，可能漏记或多记；拿不到旧值和对象名称；一次请求两件事（保存并确认风险）和后台同步难表达 | 产品内查不到；没有权限控制和保留策略；日志可能丢 |
| 成本 | 10.5 当量 | 约 7 当量（粗估） | 约 1.5 当量 |
| 风险 | 新接口可能忘记接入，用真实发请求的覆盖测试兜底（§3.7） | 记录不可靠，事后难补 | 不能关闭 PRD §12.2 第 2 条 |

**推荐 A**：审计的价值在于可信，A 是唯一能保证“改了就有记录、没改成就没有记录”的方案。数据库触发器没有列入，因为触发器拿不到当前登录用户。

参考产品：Metabase 开源代码里有 `audit_log` 表和按天数清理的任务（默认 720 天，最小 30 天，0 为永久；`src/metabase/audit_app/`）；Superset 用 `logs` 表记录操作（`superset/models/core.py`）。

### 3.2 事件清单

共 27 个动作：登录登出 3 个，元数据写操作 23 个（对应 21 个接口），清理 1 个。**一次成功的写请求记一行**，例外有两个：保存数据源时确认了写权限风险，另加一行；同步耗时长，开始和结束各记一行（新建数据源触发的首次同步也是）。没改任何内容的保存也记（`version` 会加 1），`changedFields` 为空数组。

`details` 是白名单：只写下表列出的键，不把请求体或实体直接序列化进去。

| 动作 | 触发 | `details` |
|---|---|---|
| `LOGIN_SUCCEEDED` | 登录成功 | 无 |
| `LOGIN_FAILED` | 密码错误、用户不存在、账号已禁用 | `reason`：`BAD_CREDENTIALS` / `ACCOUNT_DISABLED`；`userKnown` |
| `LOGOUT` | 主动登出（会话过期不记） | 无 |
| `USER_CREATED` | 新建用户；首次启动建管理员 | `role`；首次启动时加 `bootstrap: true` |
| `USER_UPDATED` | 改显示名，角色没变 | `changedFields` |
| `USER_ROLE_CHANGED` | 改了角色（同时改显示名也只记这一行） | `changedFields`、`roleFrom`、`roleTo` |
| `USER_PASSWORD_RESET`、`USER_ENABLED`、`USER_DISABLED`、`USER_DELETED` | 对应动作 | 无 |
| `DATASOURCE_CREATED` | 新建数据源 | `type`、`host`、`port`、`database`、`username`、`privilegeLevel` |
| `DATASOURCE_UPDATED` | 修改数据源 | `changedFields`；`host`、`port`、`database`、`username`、`timezone` 变了的记 `from` / `to`；重新填了密码时 `changedFields` 含 `password`，**不记值** |
| `DATASOURCE_WRITE_RISK_ACKNOWLEDGED` | 保存时确认写权限风险 | `privilegeLevel`、`findingCount` |
| `DATASOURCE_DELETED` | 删除数据源 | `type` |
| `DATASOURCE_SYNC_STARTED` | 同步真正开始（抢占成功） | `trigger`：`MANUAL`（调接口）/ `AUTO`（新建后首次同步）；`runId` |
| `DATASOURCE_SYNC_FINISHED` | 同步结束，成功或失败 | `trigger`、`runId`、`result`：`SUCCEEDED` / `FAILED`；成功时加 `tableCount`、`columnCount`、`truncated`；失败时加 `cause`，取值与现有日志 `metadata.sync failed` 的 `cause` 相同（SQLSTATE、固定值 `credential` 或异常类名，以 `openapi.yaml` 为准），**不写数据库报错原文** |
| `DATASET_CREATED` | 新建单表或 SQL 数据集 | `kind`、`datasourceId`；单表加 `schema`、`table`；SQL 加 `sqlLength`、`datasetSqlSha256` |
| `DATASET_UPDATED` | 改名、描述、字段元数据 | `changedFields`、`changedFieldCount` |
| `DATASET_SQL_UPDATED` | 改 SQL | `sqlLengthFrom` / `To`、`datasetSqlSha256From` / `To`、`fieldsAdded`、`fieldsRemoved`（个数） |
| `DATASET_DELETED` | 删除数据集 | `kind`、`datasourceId` |
| `CHART_CREATED`、`CHART_UPDATED`、`CHART_DELETED` | 图表 | `chartType`、`datasetId`；修改时加 `changedFields`（`name`、`description`、`spec`） |
| `DASHBOARD_CREATED`、`DASHBOARD_UPDATED`、`DASHBOARD_DELETED` | 仪表盘 | `chartCount`、`filterCount`；修改时加 `changedFields`（`name`、`description`、`layout`、`filters`） |
| `AUDIT_PURGED` | 到期清理确实有数据要删（操作者类型 `SYSTEM`） | `retentionDays`、`cutoff`、`rowCount`（开始清理时到期的行数） |

有意不记的：

- **被限流的登录（429）**：不逐条落库，否则未登录的人可以不停发请求撑大表。应用日志的 `auth.login_rate_limited` 保留。密码错误受限流约束，同一 IP 每 15 分钟最多约 20 行（默认配置）。
- **已禁用账号的重复登录**：密码正确但账号禁用时，现有限流不计数。为防止刷表，同一用户和 IP 在一个限流窗口内只记一行（计数放内存，由 A-10 实现）。
- **没有开始的同步**：同一数据源已有同步在跑时，接口直接返回当前状态，什么也没改，不记；后台队列满而丢弃的首次同步也不记，仍有现有的 WARN 日志。
- **被拒绝的写操作（403、404、409、422 等，含越权尝试）**：没有改变数据，且容易产生大量噪音。以后需要“越权尝试”告警时再单独加。
- **查看类操作**：包括查看审计日志和查看 SQL。PRD §2.2 规定 GET 不产生写操作。查看 SQL 另有应用日志（§4.4）。

接受的边界：**成功登录和登出没有次数限制**，任何有效账号（含 VIEWER）反复登录登出都会增加行数。不做去重，因为每次成功登录都是有意义的记录；操作者可以直接查到，管理员可以禁用账号，行数靠保留期清理控制。

### 3.3 脱敏

| 内容 | 处理 |
|---|---|
| 用户密码、密码哈希、数据源密码与密文、会话 ID、CSRF Token、加密密钥 | 任何情况下都不写，连长度也不写 |
| **登录失败时提交的用户名** | 只有匹配到真实用户才记（写进操作对象），否则只记 `userKnown: false`。原因：用户常把密码误填进用户名框，原样保存等于明文存密码 |
| SQL 数据集的 SQL | 推荐只记长度和指纹，见 §3.4 |
| 图表过滤值、仪表盘筛选器默认值 | 不写，只记“`spec` 变了”这一层 |
| 描述、字段说明等自由文本 | 不写内容，只写字段名 |

`AuditEvent` 要覆写 `toString()`，不输出 `details`；记录失败时的异常日志照常经过 `LogSafeExceptions`。

登录失败要能区分“用户存在但密码错”：`LoginCheck.BadCredentials` 和 `Disabled` 增加一个可空的用户信息，只给审计用。返回给客户端的错误码和文案**不变**；用户存在与否都插入一行，不产生可用来枚举用户名的耗时差异（US-04）。

### 3.4 取舍：审计表是否保存 SQL 原文

CR-004 只约束应用日志，没有约束审计表，所以这里单独列出（§6 问题 3）。

| | **S1. 只存长度和指纹（推荐）** | S2. 存改动前后的 SQL 原文 |
|---|---|---|
| 能回答 | 谁、何时改了哪个数据集的 SQL；是否改回过旧版本 | 另外能看到具体改了什么 |
| 优点 | 敏感字面量不会多留一份；每行小且稳定 | 可以当 SQL 的修改历史用 |
| 缺点 | 看不到旧 SQL 的内容 | 管理员从 SQL 里删掉敏感值后，审计表和备份里还会保留到清理为止；一行最多约 40,000 字符；多一处要按 US-33 控制权限的数据 |
| 成本 | 已含在 10.5 里 | +0.5 当量（页面对比展示、脱敏测试） |
| 风险 | 低。指纹无盐，猜测边界同 CR-004，且只有 ADMIN 可见 | 中。审计本应不可改，发现敏感值后很难单独清除 |

**推荐 S1**。如果以后需要“看旧版本、恢复旧版本”，应单独做数据集 SQL 版本功能，带自己的删除规则，不借用审计表。

注意：`datasetSqlSha256` 是用户所写 SQL 的指纹，查询日志里的 `sqlSha256` 是外层包装后完整 SQL 的指纹，**两者不能直接比对**，所以用不同的名字。

### 3.5 写入时机与失败处理

| 场景 | 写入方式 | 审计写入失败时 |
|---|---|---|
| 元数据写操作（不含同步：21 个动作、20 个接口） | 与业务**同一事务**，同步插入 | 整个操作回滚，返回 500 `INTERNAL_ERROR` |
| 同步开始 | 与抢占（`claim`）同一事务 | 抢占回滚，**本次同步不开始**；手动同步返回 500，后台首次同步记 WARN，状态保持不变 |
| 同步成功结束 | 与成功回写（`replace`）同一事务 | 表结构替换一起回滚，按现有逻辑转为失败回写，手动同步返回 500 |
| 同步失败结束 | 先提交失败回写（`fail`），再用独立事务插入 | 不影响同步状态，记 ERROR `audit.write_failed`。否则状态会卡在 `RUNNING` |
| 首次启动建管理员 | 同一事务 | 启动失败，下次启动重试 |
| 到期清理 | **先**用一个事务插入 `AUDIT_PURGED`，再分批删除 | 本次不删，记 WARN，下次再试 |
| 登录成功、登录失败、登出 | 独立事务，同步插入 | **不影响登录登出**，记一条 ERROR 日志 `audit.write_failed action=... actorId=...` |

- 写操作选同事务：审计表和业务表在同一个库，多一次插入几乎不增加失败概率，换来的是不丢不多。异步队列在进程退出时会丢记录；事务外箱（outbox）用于跨系统投递，这里没有第二个系统。
- 登录类选“失败放行”：磁盘写满时数据库往往还能读不能写，如果登录也跟着失败，管理员就进不去系统处理问题。代价是这种时候登录记录可能缺失，但有 ERROR 日志。
- `DatasourceService.create` 目前没有外层事务，要把“插入数据源 + 写审计”包进 `TransactionTemplate`。后台首次同步必须仍在**提交之后**触发，否则后台线程读不到新数据源。
- `AdminBootstrap` 同样没有外层事务（直接 `users.save`），也要用 `TransactionTemplate` 包起来。漏掉的话 `record` 会因为没有事务而抛错，**全新安装启动失败**，所以 A-5 必须有一条空库首次启动的集成测试。
- 登出要在执行 `logoutHandlers` **之前**取出操作者：它们会清掉安全上下文，之后再取就是空的。

**同步的补充说明**：

- 不能用一个事务包住整个同步，否则读源库的几分钟里会一直占着元数据库连接，所以拆成“开始”“结束”两行，用 `runId` 对应。
- 有开始行、没有结束行，表示这一轮没有正常收尾：进程中断、被下一轮接管、同步期间数据源被删除，或失败结束行没写进去（有 ERROR 日志）。操作人在开始行里，不会丢。
- `fail` 返回“不是本轮”（已被接管或数据源已删）时没有改状态，不写结束行。
- 现有代码把 `claim` 的外键异常转成 404。包进事务后，这个转换只能针对 `claim` 这一句，不能把审计插入的约束异常也当成“数据源不存在”。
- 后台线程只复制了 MDC，没有登录信息和 IP。操作者、IP、请求 ID 要在请求线程取好，显式传给 `sync` 和 `syncInBackground`；首次同步的操作者就是新建数据源的人。

### 3.6 存储与模块设计

**表结构**（`V8__create_audit_log.sql`，序号由统筹者开单时确认）：

```sql
CREATE TABLE audit_log (
    id             bigint GENERATED ALWAYS AS IDENTITY,
    occurred_at    timestamptz NOT NULL,
    action         varchar(40) NOT NULL,
    actor_type     varchar(16) NOT NULL,
    actor_id       bigint,
    actor_username varchar(32),
    actor_role     varchar(16),
    target_type    varchar(16),
    target_id      bigint,
    target_name    varchar(64),
    client_ip      varchar(64),
    request_id     varchar(64),
    details        jsonb       NOT NULL,
    CONSTRAINT pk_audit_log PRIMARY KEY (id),
    CONSTRAINT ck_audit_log_action CHECK (action ~ '^[A-Z][A-Z_]{2,39}$'),
    CONSTRAINT ck_audit_log_actor_type CHECK (actor_type IN ('USER', 'SYSTEM', 'ANONYMOUS')),
    CONSTRAINT ck_audit_log_actor CHECK ((actor_type = 'USER') = (actor_id IS NOT NULL))
);
CREATE INDEX ix_audit_log_occurred_at ON audit_log (occurred_at);
CREATE INDEX ix_audit_log_target ON audit_log (target_type, target_id);
```

| 设计点 | 说明 |
|---|---|
| 不建外键 | 用户和资源删除后审计必须留下，也不能因为有审计记录而挡住删除。操作者和对象的名称按当时的值存一份 |
| `action` 不枚举进 `CHECK` | 与《数据模型》§2 第 5 条的惯例不同：审计动作会随功能增加，每加一个就要一次迁移。合法值由 Java 枚举保证 |
| `details` 用 JSONB | 与《数据模型》§2 第 10 条（JSONB 只用于列出的四处）也不同：各动作的字段不一样，拆成列会有大量空列，而且不按它筛选。A-1 要把审计表加进第 5、10 条的例外 |
| `target_type` | `USER`、`DATASOURCE`、`DATASET`、`CHART`、`DASHBOARD`；登录成功、登出和清理为空 |
| `target_name` | 用户记用户名，其他记资源名称；改名时记**改后**的名称 |
| 登录失败 | `actor_type = ANONYMOUS`，匹配到的用户写在 `target_*` |
| 只增不改 | 没有 `version`；应用里只有插入和到期清理，没有修改、删除接口；清理本身也留一行 |

**模块划分**（沿用 `ReferenceProvider` 的做法，避免循环依赖）：

- `common.audit`：接口 `AuditRecorder`、`AuditEvent`、`AuditAction`、`AuditTargetType`。各业务模块只依赖它。
- 新的一级模块 `org.aibi.audit`：实现写入、查询接口和清理任务，可依赖 `common`、`user.api`，其他模块不能依赖它。ArchUnit 的依赖规则、夹具和[架构](../03-设计/架构.md) §2.2～2.4 要同步增加。

```java
public interface AuditRecorder {
    /** Joins the caller's transaction (Propagation.MANDATORY); a failure rolls the operation back. */
    void record(AuditEvent event);
    /** Own transaction; a failure is logged as audit.write_failed and swallowed. Auth events and failed syncs only. */
    void recordBestEffort(AuditEvent event);
    /** Actor, client IP and request ID of the current request, to hand over to a background thread. */
    AuditOrigin captureOrigin();
}
```

`MANDATORY` 让忘记开事务的调用在测试里直接报错。操作者默认取 `CurrentUsers.find()`；登录成功、登出和同步由调用方显式传入；用户名经 `UserDirectory.findProfile` 取；请求 ID 取 MDC；IP 取 `request.getRemoteAddr()`，与登录限流同一来源（ADR-004 第 13 条），不在请求线程里时为空。每次写操作多一次主键查询和一次插入。

**保留与清理**：

- 新增 `BI_AUDIT_RETENTION_DAYS`，默认 **365**；`0` 表示永久保留；其他值须在 30～3650，否则启动失败。
- 应用启动 10 分钟后首次执行，之后每 24 小时一次；有到期数据时先写一行 `AUDIT_PURGED`，再每批删 5,000 行，每批一个事务；完成后记 `audit.purged rows=...`，失败记 WARN，下次再试。这会引入仓库里第一个 `@Scheduled` 任务，单实例部署不需要分布式锁。
- **调小保留天数不可恢复**：例如从 365 改成 30，重启 10 分钟后就会永久删除 30 天以前的记录。用户手册和 `.env.example` 都要写明，并提醒先备份；事后可从 `AUDIT_PURGED` 看到截止时间、行数和当时的天数。
- 容量估算（估算，非实测）：每行连索引约 0.5 KB，每天 200 次写操作，一年约 7.3 万行、40 MB 以内，不需要分区。

**防篡改的边界**：应用账号就是元数据库的表所有者（Flyway 也用它），能直接登录元数据库的人可以改审计表。本方案只保证**通过产品界面和接口改不了**，这一点写进用户手册。

### 3.7 查询接口与页面

**接口**：`GET /api/audit-logs`，`x-roles: [ADMIN]`，无所有者校验。EDITOR、VIEWER → 403。

| 参数 | 规则 |
|---|---|
| `page`、`size` | 同 PRD §2.6 |
| `sort` | 只允许 `occurredAt`，默认 `occurredAt,desc` |
| `q` | 匹配操作者用户名或对象名称，规则同 PRD §2.6 |
| `action`、`targetType` | 可选，单值；不认识的值 → 400 `BAD_REQUEST` |
| `targetId` | 可选，必须同时传 `targetType`，否则 400 `VALIDATION_FAILED` |
| `from`、`to` | 可选，ISO 8601 UTC，区间含 `from`、不含 `to`；`from >= to` → 400 `VALIDATION_FAILED`；格式错 → 400 `BAD_REQUEST` |

响应为统一分页结构，每项含 `id`、`occurredAt`、`action`、`actor {type, id, username, role}`、`target {type, id, name}`（可空）、`clientIp`、`requestId`、`details`（对象）。不新增错误码。

**页面**：`/audit-logs`，菜单“审计日志”排在“用户管理”之后，仅 ADMIN 可见。表格列出时间、操作者、动作（中文名）、对象、IP，展开行显示 `details` 和可复制的请求 ID；筛选条件为时间范围、动作、对象类型和搜索框。对象可能已删除，所以只显示名称，不做跳转。前端遇到不认识的动作或 `details` 键时原样显示，不报错。

**覆盖测试**（A-14）：证明每个写接口**真的写入了审计**，不只是登记过。

1. 枚举所有非 GET 接口，每个都必须在登记表里（请求样例 + 预期动作），或在豁免清单里写明原因。两边都没有，测试失败。
2. 对登记的 23 个接口逐个发真实请求，按响应的请求 ID 查 `audit_log`，断言写入的动作与登记的完全一致。登记了却没调用 `AuditRecorder`，测试失败。
3. 新建数据源会在后台触发首次同步，测试里替换 `metadataSyncExecutor`，让它同步执行，避免结果不稳定。

所以以后新增写接口漏接审计，CI 会失败。它的边界是只走每个接口的一条成功路径；`details` 的字段、失败回滚和角色变更等分支动作仍由各模块自己的集成测试保证。

### 3.8 升级影响

- V8 只新建一张空表，不锁、不改现有表，升级时自动执行。
- 历史操作**不回填**，审计从升级后开始。升级前的写权限确认仍可在数据源详情里看到。
- 回退到旧版本：Flyway 12.4.0 默认忽略比本地更新的迁移（`ignoreMigrationPatterns = *:future`，已在依赖包中核对默认值），旧版本能启动，期间的操作没有审计。已实测，范围见 §5.3。
- `MigrationAsNonSuperuserIT` 精确断言 12 张表，要改为 13 张。
- `BI_AUDIT_RETENTION_DAYS` 要同时加进 `application.yml`、`docker-compose.yml` 和 `.env.example`；只加前者，在 compose 部署里设置不会生效。
- `actor_username` 和 IP 属于个人信息，用户删除后仍会保留到清理为止，要写进用户手册。

### 3.9 拆单与当量

| 序号 | 角色 | 模块 | 内容 | 当量 | 依赖 |
|---|---|---|---|---:|---|
| A-1 | architect | 文档 | 契约、`schema.d.ts`；PRD 新增 US-93，改 §1、§12.2、US-06、US-12；架构、数据模型（含 §2 第 5、10 条的例外） | 0.75 | CR 接受 |
| A-2 | backend-dev | `common` | `common.audit` 接口与类型、SQL 指纹工具、单测 | 0.5 | A-1 |
| A-3 | backend-dev | `audit` | V8、写入实现、两种失败语义、ArchUnit 规则与夹具、迁移测试 | 1.25 | A-2 |
| A-4 | backend-dev | `audit` | 查询接口与越权测试、保留配置、清理任务与 `AUDIT_PURGED` | 1.25 | A-3 |
| A-5 | backend-dev | `user` | 7 个用户动作；初始管理员包进事务，加空库启动测试；`LoginCheck` 带出用户信息，**保留 `BAD_CREDENTIALS`、`DISABLED` 常量**（`auth` 的 `LoginConcurrencyTest` 在用，删掉会编译失败） | 0.75 | A-3 |
| A-6 | backend-dev | `datasource` | 新建、修改、确认风险、删除 4 个动作；新建改为事务内写入；密码不落库断言 | 0.75 | A-3 |
| A-7 | backend-dev | `dataset` | 4 个动作、SQL 只记指纹的断言 | 0.5 | A-3 |
| A-8 | backend-dev | `chart` | 3 个动作，修改时比对字段 | 0.5 | A-3 |
| A-9 | backend-dev | `dashboard` | 3 个动作，修改时比对字段 | 0.5 | A-3 |
| A-10 | backend-dev | `auth` | 3 个动作、失败放行、登出先取操作者、禁用账号去重 | 0.5 | A-5 |
| A-11 | frontend-dev | 前端 | 审计日志页面、菜单、单测 | 1.25 | A-1；联调依赖 A-4 |
| A-12 | qa（compose 由统筹者改） | E2E、文档 | 核心流程与越权 E2E、菜单用例、用户手册、CHANGELOG、compose 与 `.env.example` | 0.75 | A-4、A-10、A-11、A-13 |
| A-13 | backend-dev | `datasource`（`metadata`） | 同步的 2 个动作、三段写入时机、操作者传到后台线程；测成功、失败、已在跑、被接管、审计写入失败 | 0.75 | A-6 |
| A-14 | backend-dev | 仅测试（`org.aibi` 根包） | 写接口覆盖测试（§3.7） | 0.5 | A-5～A-10、A-13 |
| | | | **合计**（后端 7.75、前端 1.25、文档与 QA 1.5） | **10.5** | |

每个业务模块的单都要测：成功后行数和字段正确（除 §3.2 的例外，恰好一行）；业务失败或审计写入失败时，两边都没有数据。同步按 §3.5 的分段规则另测。A-8、A-9 因此各按 0.5 估，不能与上个 Sprint 只透传 ID 的 0.25 当量单相比。

**精简版**：先不做页面，只提供接口（去掉 A-11，A-12 减 0.25），约 **9.0 当量**。缺点是管理员要自己调接口，基本等于没有交付给用户。

## 4. 查看 SQL（QE-08）

### 4.1 入口

| 入口 | 价值 | 是否纳入 | 说明 |
|---|---|---|---|
| 图表编辑器（未保存的规格） | 高 | **是** | 调整字段和筛选时直接核对口径 |
| 图表查看页（已保存） | 高 | **是** | 与查询日志按图表 ID、指纹对照 |
| 仪表盘卡片（带当前筛选值） | 高 | **是** | 能看到筛选器实际生成的条件和绑定的值。取数响应的 `ignoredFilterIds` 只能说明哪些筛选器没作用到这张图表 |
| 数据集预览 | 低 | 否 | 单表是固定的“列出可见字段，取前 100 行”；SQL 数据集的 SQL，管理员在详情页就能看到。以后要加约 0.75 当量 |
| 表预览、SQL 试运行、字段取值 | 低 | 否 | 语句固定，或 SQL 就在编辑器里 |

### 4.2 接口方案

| | **A. 每个入口一个独立接口（推荐）** | B. 在取数结果 `QueryResult` 里加 `sql` 字段 | C. 一个统一的 `/api/queries/sql` |
|---|---|---|---|
| 优点 | 取数接口不变；权限单独声明；不执行查询；查询失败时也能看 SQL | 不加接口 | 只有一个接口 |
| 缺点 | 多 3 个接口 | VIEWER 也调这个接口，漏判一次就泄露；查询超时或报错时反而看不到；每次取数都多传 SQL | 请求体要兼容三种来源；图表和仪表盘的归属校验要挪出原模块，违反依赖方向 |
| 成本 | 3.75 当量 | 约 3 当量 | 约 4 当量 |
| 风险 | 低 | 高 | 中 |

**推荐 A**。Metabase（`POST /api/dataset/native`）、Cube（`/v1/sql`）和 Superset（`result_type=query`）也都有不执行、只返回语句的路径。

| 接口 | 请求体 | 角色 |
|---|---|---|
| `POST /api/charts/preview/sql` | 同 `/api/charts/preview` | ADMIN、EDITOR |
| `GET /api/charts/{id}/sql` | — | ADMIN、EDITOR |
| `POST /api/dashboards/{id}/charts/{chartId}/sql` | 同仪表盘图表取数（`filterValues`） | ADMIN、EDITOR |

两个 POST 只是因为规格和筛选值放在请求体里，不写数据，但照常要 CSRF Token。响应 `GeneratedSql`：

| 字段 | 类型 | 说明 |
|---|---|---|
| `sql` | string | 参数化 SQL，取值处为 `?` |
| `params` | array | 按占位符顺序，每项 `{index, type, value}`；`index` 从 1 开始，`type` 用现有 `DataType` |
| `datasourceType` | `DatasourceType` | 用于显示方言 |
| `timezone` | string | 数据源时区；在其他客户端执行时，会话时区不同会影响日期结果 |
| `limit` | integer | 规格的行数上限。SQL 里的 `LIMIT` 是它加 1，用来判断是否截断 |
| `sqlSha256` | string | 与 `query.executed` / `query.failed` 日志同一算法，用来确认日志里的语句与这条相同；**不含参数值**，不能确认是同一次查询（§4.5） |
| `ignoredFilterIds` | array | 只在仪表盘入口返回，含义同取数响应。弹窗据此说明“这些筛选器不作用于本图表”，避免用户只看到 SQL 里少了条件 |

`params[].value` 一律是**字符串**：大整数和高精度小数按 JSON 数字传给浏览器会丢精度。

错误：不新增错误码。因为不连接数据源，不会出现 502、503、504 和 `CREDENTIAL_DECRYPT_FAILED`。

### 4.3 谁能看

| | **P1. 按数据集类型区分（推荐）** | P2. 只有 ADMIN 能看 | P3. EDITOR 也能看 SQL 数据集的外层，内层用占位文字代替 |
|---|---|---|---|
| ADMIN | 全部 | 全部 | 全部 |
| EDITOR | 单表数据集；SQL 数据集 → 403 | 不能看 | 单表完整；SQL 数据集只看外层 |
| VIEWER | 不能看 | 不能看 | 不能看 |
| 优点 | 做图的人能自查口径；规则是一刀切的，好测 | 最保守 | EDITOR 能看到自己加的筛选和聚合 |
| 缺点 | EDITOR 在 SQL 数据集的图表上用不了 | EDITOR 每次都要找管理员 | 隐藏逻辑一旦有遗漏就泄露原文 |
| 成本 | 3.75 当量 | 3.5 当量 | 4.25 当量 |
| 风险 | 低 | 低 | 中 |

**推荐 P1**。§2.2 已核实它不给 EDITOR 增加新信息，也不绕开 US-33。实现要求：

- 判断放在 `QueryService` 里，三个入口共用；**只有明确是单表数据集，或者角色是 ADMIN 才放行**，其他情况一律 403 `FORBIDDEN`，文案“SQL 数据集的查询语句只有管理员能查看”。控制器的角色注解挡 VIEWER，服务里再拒绝一次。
- 判断在 `SqlGuard` 校验之前，被拒绝时不返回任何 SQL 长度、指纹或解析错误。
- 校验顺序（与现有取数代码一致，只插入第 6 步；没有筛选值的入口跳过第 4、8 步）：
  1. 400：路径参数、请求体格式
  2. 403：角色
  3. 404：图表或仪表盘不存在、图表不在仪表盘上
  4. 400：筛选器不属于该仪表盘、重复传值，以及作用于本图表的筛选值个数或 JSON 形态不对（`FilterValueResolver`）
  5. 422 `CHART_SPEC_INVALID`
  6. 403：EDITOR 且为 SQL 数据集
  7. 422 `SQL_PARSE_ERROR` / `SQL_NOT_ALLOWED`（`SqlGuard`）
  8. 400：筛选值与字段类型不匹配（`SpecToIr` 抛出，仪表盘模块转换）
- 规格要先解析才知道用的是哪种数据集，所以第 6 步的 403 排在规格校验之后，与 PRD §2.5 的一般顺序不同，要在契约里写明。
- EDITOR 可以看别人单表图表的 SQL，与“能读别人的图表和规格”一致，不做所有者校验。

### 4.4 参数值与执行

**参数值**：SQL 保留 `?`，参数在下方单独列表显示序号、类型和值。值来自图表规格和本人提交的筛选值，能看 SQL 的角色本来就能看到。**不提供“把值拼进 SQL”的版本**：三种方言的转义规则不同，自己拼字面量违反 [ADR-003](../04-决策/ADR-003-SQL生成用自研小构造器.md) 规则 1，拼错会让人得出错误结论。显示的是实际绑定的值，例如“包含 50%”会显示为 `%50!%%`。

**不执行**：走 [架构](../03-设计/架构.md) §2.6.2 的第 1～4 步后返回，不借连接，不占连接池，源库宕机时也能用。必须同样经过 `QueryPolicy` 恰好一次，保证看到的就是会执行的。

**日志**：成功时记一条 INFO `query.sql_viewed`，字段为入口、各资源 ID、`paramCount`、`sqlLength`、`sqlSha256`，**不含 SQL 原文和参数值**。`GeneratedSql` 覆写 `toString()`，只输出长度和参数个数。

**界面**：按钮“查看 SQL”放在编辑器头部、图表查看页头部和仪表盘卡片的操作区，VIEWER 不显示。弹窗用纯文本显示，不用 `v-html`，提供复制 SQL 按钮。编辑器知道数据集类型，EDITOR 用 SQL 数据集时直接禁用按钮并说明原因；另两处不知道类型，点开后在弹窗里显示 403 的说明。编辑态中尚未保存到仪表盘的卡片，走图表自己的接口，与现有取数一致。

### 4.5 局限

- 显示的是**按当前配置现在会生成的 SQL**，不是历史某次执行的 SQL。图表、数据集或行数上限改过之后，指纹会与旧日志对不上。
- **指纹不含参数值**：同一图表只换筛选值（`IN` 的个数不变）时指纹相同。指纹一致只说明语句相同，要定位某一次查询，还得结合日志的请求 ID、时间和图表 ID。
- 按时间粒度分组时 SQL 较长（PG 的按月分组会重复三遍较长的 `CASE`）。本期只自动换行，不引入格式化库。
- 行级权限（AC-04）上线后，生成的 SQL 会带上权限条件。到时要决定这部分是否给 EDITOR 看，由那张 CR 处理。

### 4.6 拆单与当量

| 序号 | 角色 | 模块 | 内容 | 当量 | 依赖 |
|---|---|---|---|---:|---|
| B-1 | architect | 文档 | 契约、`schema.d.ts`；PRD 新增 US-94，改 §1；架构 §2.6、§2.10 | 0.5 | CR 接受 |
| B-2 | backend-dev | `query` | 只生成不执行的入口、权限判断、`GeneratedSql`、日志与单测 | 0.75 | B-1 |
| B-3 | backend-dev | `chart` | 两个接口、越权与 SQL 数据集不泄露的集成测试 | 0.5 | B-2 |
| B-4 | backend-dev | `dashboard` | 一个接口、筛选值合并、`ignoredFilterIds`、越权测试 | 0.5 | B-2 |
| B-5 | frontend-dev | 前端 | 弹窗、三个入口、权限矩阵、单测 | 1.0 | B-1；联调依赖 B-3、B-4 |
| B-6 | qa | E2E、文档 | 三种角色 × 两种数据集的 E2E、指纹与日志一致、用户手册 | 0.5 | B-3～B-5 |
| | | | **合计**（后端 1.75、前端 1.0、文档与 QA 1.0） | **3.75** | |

**精简版**：不做仪表盘入口（去掉 B-4，B-5 减 0.25），约 **3.0 当量**。放弃的是查看仪表盘筛选器实际生成的条件和值的能力。

功能清单里 QE-08 标的是 S，这里按三个入口、三种角色和完整的越权测试重新估算，所以更高。

## 5. 排期与风险

### 5.1 两项的独立性与排期

- 两项可以分别接受、推迟或拒绝，业务代码互不依赖。只有三处文件会先后修改：契约与 PRD、`chart` 模块、`dashboard` 模块，由统筹者排先后。
- **唯一的交叉点是审计覆盖测试**（A-14）：查看 SQL 新增两个 POST，它们不写数据，要进豁免清单，否则 CI 会失败。

  | 接受情况 | 处理 |
  |---|---|
  | 两项都接受 | 按下表批次，A-14 在 B-3、B-4 之后，由 A-14 登记豁免 |
  | 先做审计，查看 SQL 以后做 | B-3、B-4 各自在本 PR 里给自己的 POST 加豁免 |
  | 先做查看 SQL，审计以后做 | B-3、B-4 不受影响，以后由 A-14 登记豁免 |
  | 只接受其中一项 | 只接受审计时没有这两个 POST；只接受查看 SQL 时没有这个测试 |
- 都接受时，A-1 和 B-1 改的是同一批文件，建议合成一个契约 PR（1.25 当量）。
- 合计 14.25 当量（后端 9.5、前端 2.25、文档与 QA 2.5），与上个 Sprint 的 14.5 基本持平，一个 Sprint 能放下，但余量很小。

| 批次 | 并行内容（最多 2 个开发 agent） |
|---|---|
| 1 | 契约与文档（A-1 + B-1） |
| 2 | A-2 → A-3；B-2 |
| 3 | B-3、B-4；A-4、A-5、A-6；前端 B-5 |
| 4 | A-7、A-8、A-9、A-10、A-13 → A-14；前端 A-11 |
| 5 | A-12、B-6 和全量回归 |

A-8 与 B-3 同改 `chart`，A-9 与 B-4 同改 `dashboard`，A-13 与 A-6 同改 `datasource`，都按批次串行。如果容量紧张，先交付查看 SQL：它更小，能尽快补上 CR-004 留下的排障缺口。

契约先行期间，新接口的 `x-sprint` 填 4（现有做法：不按 v1.1 的小迭代重置），契约差异检查会把它们列为“本期未实现”，不会失败。

### 5.2 风险

| 风险 | 级别 | 应对 |
|---|---|---|
| 查看 SQL 绕过 US-33 泄露 SQL 数据集原文 | 高 | 权限判断集中在 `QueryService` 并默认拒绝；三个接口都用含特征字面量的 SQL 数据集断言 EDITOR 的响应里没有它 |
| SQL 原文或参数值经新代码重新进入应用日志 | 高 | 覆写 `toString()`；沿用 CR-004 的日志断言，覆盖新接口的成功和失败路径 |
| 审计写入故障导致所有写操作失败 | 中 | 有意的取舍（§3.5），已列入 §6 问题 1；与业务同库，正常情况下不会单独失败 |
| 同步的审计分段写入改坏现有同步流程（状态卡住、占用事务） | 中 | 单独一单（A-13）；读源库期间不开事务；失败回写先提交；现有同步测试全部保留 |
| 审计 `details` 混入敏感内容 | 中 | 白名单；数据源、用户、数据集三个模块各有“敏感值不在整行里”的断言 |
| 新增写接口漏记审计 | 中 | 覆盖测试对每个写接口发真实请求并查审计行（§3.7） |

既有边界，本 CR 不处理：查询执行报错时，EDITOR 会看到数据库返回的错误文本（PRD §2.4），SQL 数据集的报错文本可能带出 SQL 片段或字面量。已另开 #355 核实和处理。查看 SQL 的接口不执行查询，不会新增这条路径。

### 5.3 待核实

1. 旧版本在已执行 V8 的库上能否正常启动（A-3 实测）。**已实测（2026-12-22，PR #384）：能启动。** v1.1.0 后端健康检查、登录、新建用户正常，Flyway 只记一条“库版本 8 比可用迁移 7 新”的 WARN；再换回新版本，V8 不重复执行。范围是后端 jar 加一次性 PostgreSQL，元数据库用超级用户账号，没有跑 compose 和前端。
2. springdoc 对 `details` 这种开放对象的导出能否与契约对齐（A-4 实测；不能时调整契约写法）。 **已实测（2026-12-22，PR #398）：** 导出为 `additionalProperties: {}`，与 `true` 语义相同，但 oasdiff 判为差异，契约已改成 `{}`，前端生成的类型不变。

## 6. 待产品负责人决定的问题

| # | 问题 | 选项 | 推荐 | 理由 |
|---|---|---|---|---|
| 1 | 审计日志是否接受 | A 接受标准版，10.5 当量<br>B 接受精简版，不做页面，9.0 当量<br>C 推迟<br>D 拒绝 | **A** | 关闭 PRD §12.2 第 2 条；没有页面的审计很难真正用起来。默认带 365 天保留，不同意可在此一并指定天数。**接受 A 或 B 会同时接受表下列出的三项取舍** |
| 2 | 查看 SQL 是否接受 | A 接受三个入口，3.75 当量<br>B 接受精简版，不含仪表盘，3.0 当量<br>C 推迟<br>D 拒绝 | **A** | 补上 CR-004 之后的排障途径；仪表盘筛选器实际生成的条件和值，只有这个入口能看到 |
| 3 | 审计表是否保存 SQL 原文（§3.4） | A 不存，只记长度和指纹<br>B 存改动前后的原文，+0.5 当量 | **A** | 避免敏感字面量在审计表和备份里再留一份且难以清除；要看历史版本应单独做版本功能 |
| 4 | EDITOR 能否查看生成的 SQL（§4.3） | A 单表数据集可看，SQL 数据集不可看<br>B 都不可看，仅 ADMIN<br>C SQL 数据集可看隐藏内层后的外层，+0.5 当量 | **A** | 单表 SQL 不含 EDITOR 看不到的信息；SQL 数据集一律拒绝，规则简单，不会绕开 US-33 |

**问题 1 接受 A 或 B，即同时接受以下取舍**（不同意哪一条，拍板时指出即可）：

1. **审计写不进去时，操作也不算数。** 新建、修改、删除会回滚并返回 500；同步不会开始，或本次结果不保存。登录登出例外，照常放行，此时登录记录可能缺失，只有 ERROR 日志。
   - 另一种做法：写操作也放行，只记 ERROR 日志。好处是审计故障不影响使用；**不推荐**，因为会出现“改了却查不到是谁改的”，而审计表与业务表同库，单独写不进去的情况很少。
2. **以下行为不进审计**：被拒绝的操作（含越权尝试）、查看 SQL、查看审计日志和其他查看类操作、连接测试、SQL 试运行和取数、被限流的登录。登录失败时，如果用户名不存在，只记“用户不存在”，不记输入的内容（可能是误填的密码）。
3. **用户删除后，审计里的用户名和 IP 仍保留**，到期清理时才删除。保留天数默认 365，设为 `0` 就是永久保留；调小天数会永久删除更早的记录。

问题 3 只在问题 1 接受时有效，问题 4 只在问题 2 接受时有效。四题都选推荐项时，合计 **14.25 当量、20 张单**（A-1 与 B-1 合并后为 19 张），建议排进一个 Sprint。发布版本号在 G4 时再定。
