# CR-005 审计日志（AC-08）与查看 SQL（QE-08）

| 项 | 内容 |
|---|---|
| issue | #352（`type:cr`，`P1`） |
| 提出 | 2026-12-22 产品负责人选定 AC-08、QE-08 为 v1.1.0 发布之后的下一轮迭代主题，见[版本规划](../02-规划/版本规划.md) |
| 起草 | architect，2026-12-22，基于 main `30456b1` |
| 状态 | **待决定**。接受前不开发，不改契约、PRD 和其他设计文档 |
| 结论先看 | 两项互不依赖，建议**都接受，排进同一个 Sprint**，合计约 **12.5 当量**。<br>**审计日志**（8.75 当量，12 单）：元数据库新增只增不改的 `audit_log` 表，覆盖登录、登出和全部元数据写操作；写操作的审计与业务同一事务；只有 ADMIN 能查；默认保留 365 天；**不存 SQL 原文**。<br>**查看 SQL**（3.75 当量，6 单）：在图表编辑器、图表查看页、仪表盘卡片上显示系统生成的 SQL 和参数值，**只生成、不执行**；ADMIN 全部可看，EDITOR 只能看单表数据集的，VIEWER 不能看。 |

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

逐个核对控制器，全仓共 **27 个非 GET 接口**。其中 22 个会改变元数据或会话状态，本方案全部纳入审计；另外 5 个不改业务数据，排除并写明原因。

| 模块 | 接口（省略 `/api`） | 现有应用日志 | 事务现状 |
|---|---|---|---|
| auth | `POST /auth/login`、`/auth/logout` | `auth.login_succeeded`、`auth.login_failed`、`auth.login_rate_limited`、`auth.logout`；失败日志只有原因和 IP，没有用户名 | 无事务，不写元数据库 |
| user | `POST /users`、`PUT`、`DELETE /users/{id}`、`reset-password`、`enable`、`disable` | 都有；但**修改用户时只有角色变了才记**，只改显示名没有日志 | 类级 `@Transactional` |
| datasource | `POST /datasources`、`PUT`、`DELETE /datasources/{id}` | 新建、删除、改连接、`datasource.write_risk_acknowledged`；**只改名称、描述、时区没有日志** | 修改、删除用 `TransactionTemplate`；**新建没有外层事务** |
| dataset | `POST /datasets`、`POST /datasets/sql`、`PUT`、`DELETE /datasets/{id}`、`PUT /datasets/{id}/sql` | 都有 | `@Transactional` 或 `TransactionTemplate` |
| chart | `POST /charts`、`PUT`、`DELETE /charts/{id}` | 都有 | `@Transactional` |
| dashboard | `POST /dashboards`、`PUT`、`DELETE /dashboards/{id}` | 都有 | `@Transactional` |
| 排除的 5 个 | `POST /datasources/connection-test`、`/datasources/{id}/sync`、`/datasets/sql/dry-run`、`/charts/preview`、`/dashboards/{id}/charts/{chartId}/data` | 连接测试、同步、查询各有日志 | 连接测试、试运行和取数不写元数据库；同步只写系统状态，PRD §2.7 规定不算修改，`datasource_sync` 表已有结果 |

另有一个不走接口的写操作：首次启动时 `AdminBootstrap` 创建初始管理员，也纳入审计。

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
| 缺点 | 6 个业务模块都要改 | 不在业务事务里，可能漏记或多记；拿不到旧值和对象名称；一次请求两件事（保存并确认风险）难表达 | 产品内查不到；没有权限控制和保留策略；日志可能丢 |
| 成本 | 8.75 当量 | 约 6.5 当量 | 约 1.5 当量 |
| 风险 | 新接口可能忘记接入，用覆盖测试兜底（§3.7） | 记录不可靠，事后难补 | 不能关闭 PRD §12.2 第 2 条 |

**推荐 A**：审计的价值在于可信，A 是唯一能保证“改了就有记录、没改成就没有记录”的方案。数据库触发器没有列入，因为触发器拿不到当前登录用户。

参考产品：Metabase 开源代码里有 `audit_log` 表和按天数清理的任务（默认 720 天，最小 30 天，0 为永久；`src/metabase/audit_app/`）；Superset 用 `logs` 表记录操作（`superset/models/core.py`）。

### 3.2 事件清单

共 24 个动作。**一次成功的写请求记一行**，唯一的例外是保存数据源时确认了写权限风险，另加一行。没改任何内容的保存也记（`version` 会加 1），`changedFields` 为空数组。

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
| `DATASET_CREATED` | 新建单表或 SQL 数据集 | `kind`、`datasourceId`；单表加 `schema`、`table`；SQL 加 `sqlLength`、`datasetSqlSha256` |
| `DATASET_UPDATED` | 改名、描述、字段元数据 | `changedFields`、`changedFieldCount` |
| `DATASET_SQL_UPDATED` | 改 SQL | `sqlLengthFrom` / `To`、`datasetSqlSha256From` / `To`、`fieldsAdded`、`fieldsRemoved`（个数） |
| `DATASET_DELETED` | 删除数据集 | `kind`、`datasourceId` |
| `CHART_CREATED`、`CHART_UPDATED`、`CHART_DELETED` | 图表 | `chartType`、`datasetId`；修改时加 `changedFields`（`name`、`description`、`spec`） |
| `DASHBOARD_CREATED`、`DASHBOARD_UPDATED`、`DASHBOARD_DELETED` | 仪表盘 | `chartCount`、`filterCount`；修改时加 `changedFields`（`name`、`description`、`layout`、`filters`） |

有意不记的：

- **被限流的登录（429）**：不逐条落库，否则未登录的人可以不停发请求撑大表。应用日志的 `auth.login_rate_limited` 保留。密码错误受限流约束，同一 IP 每 15 分钟最多约 20 行（默认配置）。
- **已禁用账号的重复登录**：密码正确但账号禁用时，现有限流不计数。为防止刷表，同一用户和 IP 在一个限流窗口内只记一行（计数放内存，由 A-10 实现）。
- **被拒绝的写操作（403、409、422）**：没有改变数据，且容易产生大量噪音。以后需要“越权尝试”告警时再单独加。
- **查看类操作**：包括查看审计日志和查看 SQL。PRD §2.2 规定 GET 不产生写操作。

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
| 成本 | 已含在 8.75 里 | +0.5 当量（页面对比展示、脱敏测试） |
| 风险 | 低。指纹无盐，猜测边界同 CR-004，且只有 ADMIN 可见 | 中。审计本应不可改，发现敏感值后很难单独清除 |

**推荐 S1**。如果以后需要“看旧版本、恢复旧版本”，应单独做数据集 SQL 版本功能，带自己的删除规则，不借用审计表。

注意：`datasetSqlSha256` 是用户所写 SQL 的指纹，查询日志里的 `sqlSha256` 是外层包装后完整 SQL 的指纹，**两者不能直接比对**，所以用不同的名字。

### 3.5 写入时机与失败处理

| 场景 | 写入方式 | 审计写入失败时 |
|---|---|---|
| 元数据写操作（21 个动作、20 个接口） | 与业务**同一事务**，同步插入 | 整个操作回滚，返回 500 `INTERNAL_ERROR` |
| 首次启动建管理员 | 同一事务 | 启动失败，下次启动重试 |
| 登录成功、登录失败、登出 | 独立事务，同步插入 | **不影响登录登出**，记一条 ERROR 日志 `audit.write_failed action=... actorId=...` |

- 写操作选同事务：审计表和业务表在同一个库，多一次插入几乎不增加失败概率，换来的是不丢不多。异步队列在进程退出时会丢记录；事务外箱（outbox）用于跨系统投递，这里没有第二个系统。
- 登录类选“失败放行”：磁盘写满时数据库往往还能读不能写，如果登录也跟着失败，管理员就进不去系统处理问题。代价是这种时候登录记录可能缺失，但有 ERROR 日志。
- `DatasourceService.create` 目前没有外层事务，要把“插入数据源 + 写审计”包进 `TransactionTemplate`。后台首次同步必须仍在**提交之后**触发，否则后台线程读不到新数据源。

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
| `target_type` | `USER`、`DATASOURCE`、`DATASET`、`CHART`、`DASHBOARD`；登录成功和登出为空 |
| `target_name` | 用户记用户名，其他记资源名称；改名时记**改后**的名称 |
| 登录失败 | `actor_type = ANONYMOUS`，匹配到的用户写在 `target_*` |
| 只增不改 | 没有 `version`；应用里只有插入和到期清理，没有修改、删除接口 |

**模块划分**（沿用 `ReferenceProvider` 的做法，避免循环依赖）：

- `common.audit`：接口 `AuditRecorder`、`AuditEvent`、`AuditAction`、`AuditTargetType`。各业务模块只依赖它。
- 新的一级模块 `org.aibi.audit`：实现写入、查询接口和清理任务，可依赖 `common`、`user.api`，其他模块不能依赖它。ArchUnit 的依赖规则、夹具和[架构](../03-设计/架构.md) §2.2～2.4 要同步增加。

```java
public interface AuditRecorder {
    /** Joins the caller's transaction (Propagation.MANDATORY); a failure rolls the operation back. */
    void record(AuditEvent event);
    /** Own transaction; a failure is logged as audit.write_failed and swallowed. Auth events only. */
    void recordBestEffort(AuditEvent event);
}
```

`MANDATORY` 让忘记开事务的调用在测试里直接报错。操作者默认取 `CurrentUsers.find()`，登录成功时由调用方显式传入；用户名经 `UserDirectory.findProfile` 取；请求 ID 取 MDC；IP 取 `request.getRemoteAddr()`，与登录限流同一来源（ADR-004 第 13 条），不在请求线程里时为空。每次写操作多一次主键查询和一次插入。

**保留与清理**：

- 新增 `BI_AUDIT_RETENTION_DAYS`，默认 **365**；`0` 表示永久保留；其他值须在 30～3650，否则启动失败。
- 应用启动 10 分钟后首次执行，之后每 24 小时一次；每批删 5,000 行，每批一个事务；完成后记 `audit.purged rows=...`，失败记 WARN，下次再试。这会引入仓库里第一个 `@Scheduled` 任务，单实例部署不需要分布式锁。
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

**覆盖测试**：新增一个测试，枚举所有非 GET 接口，要求每个接口要么登记了对应动作，要么在豁免清单里写明原因。以后新增写接口漏接审计，CI 会失败。

### 3.8 升级影响

- V8 只新建一张空表，不锁、不改现有表，升级时自动执行。
- 历史操作**不回填**，审计从升级后开始。升级前的写权限确认仍可在数据源详情里看到。
- 回退到旧版本：Flyway 12.4.0 默认忽略比本地更新的迁移（`ignoreMigrationPatterns = *:future`，已在依赖包中核对默认值），旧版本应能启动，期间的操作没有审计。**实际回退启动待实现时验证。**
- `MigrationAsNonSuperuserIT` 精确断言 12 张表，要改为 13 张。
- `BI_AUDIT_RETENTION_DAYS` 要同时加进 `application.yml`、`docker-compose.yml` 和 `.env.example`；只加前者，在 compose 部署里设置不会生效。
- `actor_username` 和 IP 属于个人信息，用户删除后仍会保留到清理为止，要写进用户手册。

### 3.9 拆单与当量

| 序号 | 角色 | 模块 | 内容 | 当量 | 依赖 |
|---|---|---|---|---:|---|
| A-1 | architect | 文档 | 契约、`schema.d.ts`；PRD 新增 US-93，改 §1、§12.2、US-06、US-12；架构、数据模型 | 0.75 | CR 接受 |
| A-2 | backend-dev | `common` | `common.audit` 接口与类型、SQL 指纹工具、单测 | 0.5 | A-1 |
| A-3 | backend-dev | `audit` | V8、写入实现、两种失败语义、ArchUnit 规则与夹具、迁移测试 | 1.25 | A-2 |
| A-4 | backend-dev | `audit` | 查询接口与越权测试、保留配置、清理任务 | 1.25 | A-3 |
| A-5 | backend-dev | `user` | 7 个用户动作、初始管理员、`LoginCheck` 带出用户信息 | 0.75 | A-3 |
| A-6 | backend-dev | `datasource` | 4 个动作、新建改为事务内写入、密码不落库断言 | 0.75 | A-3 |
| A-7 | backend-dev | `dataset` | 4 个动作、SQL 只记指纹的断言 | 0.5 | A-3 |
| A-8 | backend-dev | `chart` | 3 个动作 | 0.25 | A-3 |
| A-9 | backend-dev | `dashboard` | 3 个动作 | 0.25 | A-3 |
| A-10 | backend-dev | `auth` | 3 个动作、失败放行、禁用账号去重、写接口覆盖测试 | 0.5 | A-5～A-9 |
| A-11 | frontend-dev | 前端 | 审计日志页面、菜单、单测 | 1.25 | A-1；联调依赖 A-4 |
| A-12 | qa（compose 由统筹者改） | E2E、文档 | 核心流程与越权 E2E、菜单用例、用户手册、CHANGELOG、compose 与 `.env.example` | 0.75 | A-4、A-10、A-11 |
| | | | **合计**（后端 6.0、前端 1.25、文档与 QA 1.5） | **8.75** | |

每个业务模块的单都要测两件事：成功后恰好一行且字段正确；业务失败或审计写入失败时，两边都没有数据。

**精简版**：先不做页面，只提供接口（去掉 A-11，A-12 减 0.25），约 **7.25 当量**。缺点是管理员要自己调接口，基本等于没有交付给用户。

## 4. 查看 SQL（QE-08）

### 4.1 入口

| 入口 | 价值 | 是否纳入 | 说明 |
|---|---|---|---|
| 图表编辑器（未保存的规格） | 高 | **是** | 调整字段和筛选时直接核对口径 |
| 图表查看页（已保存） | 高 | **是** | 与查询日志按图表 ID、指纹对照 |
| 仪表盘卡片（带当前筛选值） | 高 | **是** | 筛选器有没有生效，只有这里看得到 |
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
| `sqlSha256` | string | 与 `query.executed` / `query.failed` 日志同一算法，用来确认日志里的那次查询是不是这条 SQL |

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
- 顺序：400 → 403（角色）→ 404 → 422 `CHART_SPEC_INVALID` → 403（SQL 数据集）→ 422 `SQL_PARSE_ERROR` / `SQL_NOT_ALLOWED`。规格要先解析才知道用的是哪种数据集，所以第二个 403 排在规格校验之后，与 PRD §2.5 的一般顺序不同，要在契约里写明。
- EDITOR 可以看别人单表图表的 SQL，与“能读别人的图表和规格”一致，不做所有者校验。

### 4.4 参数值与执行

**参数值**：SQL 保留 `?`，参数在下方单独列表显示序号、类型和值。值来自图表规格和本人提交的筛选值，能看 SQL 的角色本来就能看到。**不提供“把值拼进 SQL”的版本**：三种方言的转义规则不同，自己拼字面量违反 [ADR-003](../04-决策/ADR-003-SQL生成用自研小构造器.md) 规则 1，拼错会让人得出错误结论。显示的是实际绑定的值，例如“包含 50%”会显示为 `%50!%%`。

**不执行**：走 [架构](../03-设计/架构.md) §2.6.2 的第 1～4 步后返回，不借连接，不占连接池，源库宕机时也能用。必须同样经过 `QueryPolicy` 恰好一次，保证看到的就是会执行的。

**日志**：成功时记一条 INFO `query.sql_viewed`，字段为入口、各资源 ID、`paramCount`、`sqlLength`、`sqlSha256`，**不含 SQL 原文和参数值**。`GeneratedSql` 覆写 `toString()`，只输出长度和参数个数。

**界面**：按钮“查看 SQL”放在编辑器头部、图表查看页头部和仪表盘卡片的操作区，VIEWER 不显示。弹窗用纯文本显示，不用 `v-html`，提供复制 SQL 按钮。编辑器知道数据集类型，EDITOR 用 SQL 数据集时直接禁用按钮并说明原因；另两处不知道类型，点开后在弹窗里显示 403 的说明。编辑态中尚未保存到仪表盘的卡片，走图表自己的接口，与现有取数一致。

### 4.5 局限

- 显示的是**按当前配置现在会生成的 SQL**，不是历史某次执行的 SQL。图表、数据集或行数上限改过之后，指纹会与旧日志对不上。
- 按时间粒度分组时 SQL 较长（PG 的按月分组会重复三遍较长的 `CASE`）。本期只自动换行，不引入格式化库。
- 行级权限（AC-04）上线后，生成的 SQL 会带上权限条件。到时要决定这部分是否给 EDITOR 看，由那张 CR 处理。

### 4.6 拆单与当量

| 序号 | 角色 | 模块 | 内容 | 当量 | 依赖 |
|---|---|---|---|---:|---|
| B-1 | architect | 文档 | 契约、`schema.d.ts`；PRD 新增 US-94，改 §1；架构 §2.6、§2.10 | 0.5 | CR 接受 |
| B-2 | backend-dev | `query` | 只生成不执行的入口、权限判断、`GeneratedSql`、日志与单测 | 0.75 | B-1 |
| B-3 | backend-dev | `chart` | 两个接口、越权与 SQL 数据集不泄露的集成测试 | 0.5 | B-2 |
| B-4 | backend-dev | `dashboard` | 一个接口、筛选值合并、越权测试 | 0.5 | B-2 |
| B-5 | frontend-dev | 前端 | 弹窗、三个入口、权限矩阵、单测 | 1.0 | B-1；联调依赖 B-3、B-4 |
| B-6 | qa | E2E、文档 | 三种角色 × 两种数据集的 E2E、指纹与日志一致、用户手册 | 0.5 | B-3～B-5 |
| | | | **合计**（后端 1.75、前端 1.0、文档与 QA 1.0） | **3.75** | |

**精简版**：不做仪表盘入口（去掉 B-4，B-5 减 0.25），约 **3.0 当量**。放弃的是排查“筛选器是否生效”的能力。

功能清单里 QE-08 标的是 S，这里按三个入口、三种角色和完整的越权测试重新估算，所以更高。

## 5. 排期与风险

### 5.1 两项的独立性与排期

- 两项没有代码依赖，可以分别接受、推迟或拒绝。只有三处文件会先后修改：契约与 PRD、`chart` 模块、`dashboard` 模块，由统筹者排先后。
- 都接受时，A-1 和 B-1 改的是同一批文件，建议合成一个契约 PR（1.25 当量）。
- 合计 12.5 当量（后端 7.75、前端 2.25、文档与 QA 2.5），低于上个 Sprint 的 14.5，一个 Sprint 能放下。

| 批次 | 并行内容（最多 2 个开发 agent） |
|---|---|
| 1 | 契约与文档（A-1 + B-1） |
| 2 | A-2 → A-3；B-2 |
| 3 | B-3、B-4；A-4、A-5、A-6；前端 B-5 |
| 4 | A-7、A-8、A-9 → A-10；前端 A-11 |
| 5 | A-12、B-6 和全量回归 |

A-8 与 B-3 同改 `chart`，A-9 与 B-4 同改 `dashboard`，按批次串行。如果容量紧张，先交付查看 SQL：它更小，能尽快补上 CR-004 留下的排障缺口。

契约先行期间，新接口的 `x-sprint` 填 4（现有做法：不按 v1.1 的小迭代重置），契约差异检查会把它们列为“本期未实现”，不会失败。

### 5.2 风险

| 风险 | 级别 | 应对 |
|---|---|---|
| 查看 SQL 绕过 US-33 泄露 SQL 数据集原文 | 高 | 权限判断集中在 `QueryService` 并默认拒绝；三个接口都用含特征字面量的 SQL 数据集断言 EDITOR 的响应里没有它 |
| SQL 原文或参数值经新代码重新进入应用日志 | 高 | 覆写 `toString()`；沿用 CR-004 的日志断言，覆盖新接口的成功和失败路径 |
| 审计写入故障导致所有写操作失败 | 中 | 有意的取舍（§3.5）；与业务同库，正常情况下不会单独失败 |
| 审计 `details` 混入敏感内容 | 中 | 白名单；数据源、用户、数据集三个模块各有“敏感值不在整行里”的断言 |
| 新增写接口漏记审计 | 中 | 覆盖测试（§3.7） |

既有边界，本 CR 不处理：查询执行报错时，EDITOR 会看到数据库返回的错误文本（PRD §2.4），SQL 数据集的报错文本理论上可能带出 SQL 中的个别字面量。是否需要收紧**待核实**，建议另开 issue。

### 5.3 待核实

1. 旧版本在已执行 V8 的库上能否正常启动（A-3 实测）。
2. springdoc 对 `details` 这种开放对象的导出能否与契约对齐（A-4 实测；不能时调整契约写法）。

## 6. 待产品负责人决定的问题

| # | 问题 | 选项 | 推荐 | 理由 |
|---|---|---|---|---|
| 1 | 审计日志是否接受 | A 接受标准版，8.75 当量<br>B 接受精简版，不做页面，7.25 当量<br>C 推迟<br>D 拒绝 | **A** | 关闭 PRD §12.2 第 2 条；没有页面的审计很难真正用起来。默认带 365 天保留，不同意可在此一并指定天数 |
| 2 | 查看 SQL 是否接受 | A 接受三个入口，3.75 当量<br>B 接受精简版，不含仪表盘，3.0 当量<br>C 推迟<br>D 拒绝 | **A** | 补上 CR-004 之后的排障途径；仪表盘上筛选器是否生效，只有这个入口能查 |
| 3 | 审计表是否保存 SQL 原文（§3.4） | A 不存，只记长度和指纹<br>B 存改动前后的原文，+0.5 当量 | **A** | 避免敏感字面量在审计表和备份里再留一份且难以清除；要看历史版本应单独做版本功能 |
| 4 | EDITOR 能否查看生成的 SQL（§4.3） | A 单表数据集可看，SQL 数据集不可看<br>B 都不可看，仅 ADMIN<br>C SQL 数据集可看隐藏内层后的外层，+0.5 当量 | **A** | 单表 SQL 不含 EDITOR 看不到的信息；SQL 数据集一律拒绝，规则简单，不会绕开 US-33 |

问题 3 只在问题 1 接受时有效，问题 4 只在问题 2 接受时有效。四题都选推荐项时，合计 **12.5 当量、18 张单**（A-1 与 B-1 合并后为 17 张），建议排进一个 Sprint。发布版本号在 G4 时再定。
