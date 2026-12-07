# ADR-003 SQL 生成用自研小构造器

- 状态：已接受（G2，2026-11-30，见[关口记录](../07-工作流/关口记录.md)）
- 日期：2026-11-30（第 2 版：按 PR #13 第 1 轮评审补 `ValidatedSql` 的方言绑定与占位符规则、明细投影）；2026-12-04 第 3 版（#104：按 Sprint 2 的实现回写结构表、规则 5～7，新增规则 10、11；决策不变）；2026-12-07 第 4 版（#191：根据 #181、#182 同步 SQL 子查询和候选值搜索实现）
- 关联：issue #11；G1 第 8 题（已选"自研小构造器，jOOQ 备选"）；[方案选项对比](../01-方案探索/方案选项对比.md) §6.3；[PRD](../03-设计/PRD.md) US-21、US-22、US-23、US-33；功能 QE-02、QE-03、QE-04

## 背景

G1 已经选了"自研小构造器"。本篇把它落成开发 agent 能照着做的约束：结构怎么分、哪些写法禁止、怎么测、什么情况下换成 jOOQ。

v1 要生成的 SQL 形态有限：SELECT 投影和聚合、WHERE（等于、比较、范围、IN、包含、为空）、GROUP BY、ORDER BY（含空值排序）、LIMIT、时间截断，加上把 SQL 数据集包成子查询；方言只有 PostgreSQL 和 MySQL。

## 选项

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| A. 字符串模板拼接 | 用模板引擎或 `StringBuilder` 拼 SQL（DataEase 用 StringTemplate） | 写得最快 | 注入、括号、引号问题反复出现；评审很难看出漏洞 | 0 | 高：安全 |
| B. jOOQ 开源版 | IR → jOOQ DSL → 方言 SQL | 类型安全，默认绑定参数；窗口函数、CTE 现成 | 开源版只支持各数据库的最新版本（[jOOQ 下载页](https://www.jooq.org/download/) 原话 "Latest DB versions only"）；商业库要付费；和持久层成了两套 SQL 库；当前 3.21.10 | +S | 中：许可和数据库版本边界 |
| C. Calcite RelBuilder | 先构造关系代数再输出方言 SQL | 方言最全，许可宽松 | 重；API 学习成本高；agent 不熟 | +M～L | 中：排查困难 |
| D. 自研小构造器 | 一组小的 SQL AST 类 + 方言接口 + 渲染器，取值一律绑定 | 正好覆盖 v1；无许可边界；和持久层共用 Spring JDBC；每个类可单测 | 以后要窗口函数、CTE 得自己加；边界情况靠测试兜 | 基线（QE-02 + QE-03 约 4～6 人天） | 低～中：复杂 SQL 时成本上升 |

## 决策（建议）

**选 D，jOOQ 作为备选。** 结构和规则如下。

### 结构（包名以[架构](../03-设计/架构.md) §2.2 为准，下表按已合入实现更新）

| 部分 | 职责 |
|---|---|
| `query.sql.ast` | 不可变的 AST 节点：`Select`（投影、来源、过滤、分组、排序、limit；投影可以是聚合，也可以是不分组的明细列，对应 ADR-002 第 4 条）、来源 `FromItem`（sealed）：`TableSource`（schema + 表）/ `SubquerySource`（`ValidatedSql` + 别名）、表达式 `Expr`：`Column`、`Aggregate`、`TimeBucket`、`AllColumns`、`AsText`、`Param`（绑定值）、谓词 `Predicate`：`Compare`、`In`（含 NOT IN）、`Between`、`Contains`、`IsNull`、`And`、`Or`、`Not`、排序 `OrderItem`（方向 + 空值在后） |
| `query.sql.dialect.Dialect` | 方言接口：`kind()`、`quoteIdentifier`、`renderLimit`、`renderTimeBucket(expr, grain)`、`likeEscape()`、`renderContainsIgnoreCase` 与 `containsPattern`（接口默认方法，规则 5）、`renderNullsLast`、`renderGroupedNullsLast`（接口默认方法，规则 6）、`renderBoolean`、`mapError(SQLException)`、`capabilities()`；`Dialect.forKind(DatabaseKind)` 取实现 |
| `query.sql.dialect.PostgresDialect`、`MysqlDialect` | 两个实现 |
| `query.sql.render.SqlRenderer` | AST + 方言 → `RenderedSql { String sql; List<Object> params }` |
| `query.sql.SqlGenerator` | 接口：`generate(QueryIr, DatabaseKind) → RenderedSql`，`QueryService` 只依赖它 |
| `query.plan.IrToAst`、`query.plan.AstSqlGenerator` | IR → AST 的转换（ADR-002 的流程中"SQL 生成"一步）；`AstSqlGenerator` 实现 `SqlGenerator`（IrToAst + SqlRenderer），放在 `plan` 是为了不让 `sql` 和 `plan` 互相依赖（#94） |

### 规则（评审逐条检查）

1. **只有 `Param` 能携带用户给的值**，渲染成 `?`，执行时用 `JdbcClient` / `PreparedStatement` 绑定。不存在"把值渲染成字面量"的 API。
2. **标识符只来自元数据**：`Column`、`TableSource` 的名字来自元数据库里同步来的元数据（ADR-002 第 5 条），由 `Dialect.quoteIdentifier` 加引号并转义（PG 双引号内的 `"` 写成 `""`，MySQL 反引号内的 `` ` `` 写成 ``` `` ```）。
3. **SQL 数据集是唯一的原始 SQL 入口**：`SubquerySource` 只接受 `ValidatedSql` 类型；`ValidatedSql` 的构造器是包私有的，只有 SQL 校验器（[ADR-006](ADR-006-只读检测与查询安全护栏.md)）能产生它。用 ArchUnit 规则保证没有别的地方能 new 它。`ValidatedSql` 带方言，渲染时方言不一致直接抛错；它不会被持久化，每次查询都从元数据库读出原文重新校验得到（ADR-006 第四节第 9 条）。校验器保证用户 SQL 里没有 `?`（ADR-006 第四节第 2 条），所以子查询原文放进外层 SQL 后，`RenderedSql.params` 与 `?` 的位置一一对应；渲染器在输出前再断言一次"`?` 的个数 = 参数个数"。
4. **方言类里允许出现固定的 SQL 片段**（如 `date_trunc('month', ...)`），但片段里不能拼接任何来自 IR 的字符串，只能拼接已渲染的子表达式。时间粒度这类枚举值在方言里用 `switch` 映射成固定写法。
5. **"包含"运算**：`Contains` 的值在绑定前转义 `%`、`_` 和转义符，渲染时带 `ESCAPE` 子句；两种方言都写成 `LOWER(列) LIKE LOWER(?) ESCAPE '!'`。**转义符由方言的 `likeEscape()` 定**（现在两种方言都是 `!`）；`renderContainsIgnoreCase`（渲染）和 `containsPattern`（转义绑定值）是接口默认方法，都从 `likeEscape()` 取转义符，所以两者必然配对，方言不能各写一套（#95）。转义符不能是 `'`、`\`、`%`、`_`、NUL 或有大小写之分的字符（两边都套了 `LOWER`），否则抛错。候选值搜索沿用同一套包含匹配和转义，非字符串字段由 `AsText` 按方言转为文本后匹配，返回值仍保留原字段类型（PR #203）。`DialectContainsTest` 按方言从渲染出的 `ESCAPE '…'` 读回转义符、按 LIKE 语义解释绑定值，断言每个文本只匹配它自己。
6. **空值排序**：PG 用 `NULLS LAST`；MySQL 用 `列 IS NULL, 列`（升序）和 `列 IS NULL, 列 DESC`（降序），保证两种库都是空值在最后。
   - **排序键是 GROUP BY 里的表达式、又不是普通列时**（现在只有时间桶），MySQL 改写成 `ANY_VALUE(表达式) IS NULL, 表达式 ASC|DESC`（#97）：`sql_mode` 含 `ONLY_FULL_GROUP_BY`（ADR-006 第二节第 3 条固定开着），`ORDER BY DATE(x) IS NULL` 里的 `x` 没有分组，会报 1055；`ANY_VALUE` 只跳过这项检查，不做聚合（`mysql:8.4.13` 实测）。方言方法是 `Dialect.renderGroupedNullsLast`，PG 的实现与 `renderNullsLast` 相同；`SqlRenderer` 只在上述情况调用它，普通列的写法和 golden 文件不变。
   - **限制**（PR #128 评审）：判断"是不是 GROUP BY 里的表达式"靠 `Expr` 的结构相等。分组表达式一旦带绑定参数 `?`（以后的计算字段等），`ONLY_FULL_GROUP_BY` 本来就认不出两处 `?` 是同一个表达式，参数还要在 SELECT、GROUP BY、ORDER BY 里重复绑定 3 次；到时改成按输出列别名或序号排序（要改渲染器"重复表达式、不用别名"的约定，规则 11），不要沿用 `ANY_VALUE`。
7. **时间截断**（周一为一周开始，返回区间第一天）：
   - PG：`date_trunc('week' | 'month' | 'quarter' | 'year' | 'day', 列)::date`，ISO 周本身就从周一开始。
   - MySQL：日 `DATE(列)`；周 `DATE_SUB(DATE(列), INTERVAL WEEKDAY(列) DAY)`；月 `CAST(DATE_FORMAT(列, '%Y-%m-01') AS DATE)`；季 `DATE_ADD(MAKEDATE(YEAR(列), 1), INTERVAL (QUARTER(列) - 1) QUARTER)`（`MAKEDATE(...) + INTERVAL ...` 的函数写法，放进排序键这类更大的表达式里不会有优先级问题，#97）；年 `MAKEDATE(YEAR(列), 1)`。
   - 带时区的时间戳先按 PRD US-24 换算到数据源时区再截断。做法：每次查询把会话时区设成数据源时区（PG `set_config('TimeZone', ?, true)`，MySQL `SET time_zone = ?`，非 UTC 要求时区表、保存数据源时检查，见[架构](../03-设计/架构.md) §2.7.2、§2.8），SQL 里不做时区换算。`TimeGrainQueryIT` 已验证 `paid_at`（PG `timestamptz` / MySQL `TIMESTAMP`）在 `UTC`、`Asia/Shanghai` 下按天、按月截断两库一致（#97）。
   - 以上写法已用 PRD US-23 的边界日期在 `postgres:18.7`、`mysql:8.4.13` 上测过（`TimeGrainQueryIT`，#97）。
   - **已知问题（修复在 #89）**：PG 对 `date` 列用 `date_trunc` 时选的是 `date_trunc(text, timestamptz)`，会先按会话时区把 `date` 转成 `timestamptz`，在跳过一整天的时区里会偏移一天（`Pacific/Apia` 下 `date_trunc('day', DATE '2011-12-30')::date` 得到 `2011-12-31`，PR #128 评审实测）。常见时区（含 `Asia/Shanghai`）不受影响；负偏移时区还没专门测。
8. **子查询一律带别名**（PG 15 及以前要求子查询有别名）。
9. **不生成多条语句**，渲染结果里不含分号（渲染器输出前断言引号外没有 `;`）。
10. **`LIMIT` 用整数字面量**（如 `LIMIT 101`），不用 `?`：它来自 IR 的 `int`，不是用户字符串，方言的 `renderLimit(int)` 只拼整数（#94）。实际取 `limit + 1` 行，多出的一行只用来判断 `truncated`；执行器另设 `setMaxRows(limit + 1)` 兜底（ADR-006 第三节）。
11. **GROUP BY、ORDER BY 重复所选的表达式**，不用输出列别名或序号（#94）。`Select` 只校验"GROUP BY 的表达式都在投影里"，"非聚合投影都在 GROUP BY 里"由 `IrToAst` 保证。

### 测试要求

- 每个 AST 节点、每个方言方法有单测。
- 快照测试：一组代表性 IR（每种图表、每种过滤运算、每个时间粒度、SQL 数据集子查询），在两种方言下的 SQL 文本和参数列表存成 golden 文件，提交进仓库。位置：样例 IR `backend/src/test/resources/ir-samples/<用例>.json`（两种方言共用），golden `backend/src/test/resources/sql-golden/<方言>/<用例>.sql` 和同名 `.params.json`（参数带 Java 类型）。改生成逻辑后用 `cd backend && ./mvnw -B test -Dtest=GoldenSqlTest -Dgolden.update=true` 重新生成，评审看 golden 的 diff（#94）。PR #202 已增加 `sql-dataset-subquery`、`sql-dataset-preview`、`sql-dataset-dry-run` 的双库快照。
- Testcontainers 集成测试：同一组 IR 在 `sample-pg`、`sample-mysql` 上执行，结果与期望值文件一致（PRD US-22）。
- 注入测试：PRD US-21 列出的恶意取值和字段名。

### 什么时候换成 jOOQ

出现下列任意一种需求，就开一篇新 ADR 评估"只把 `sql.render` 换成 jOOQ，IR 和 AST 之上不动"：窗口函数或 CTE 生成；第三种方言（如 ClickHouse）的工作量超过 3 人天；SQL 渲染相关的缺陷在一个 Sprint 内超过 3 个。

## 后果

**正面**
- 生成 SQL 的每一步都显式、可单测；注入面只剩"值绑定"和"标识符引号"两处，评审容易盯。
- 不受 jOOQ 开源版"只支持最新数据库版本"的限制；全项目只用 Spring JDBC 一套数据库访问方式。

**负面**
- 方言细节（时间截断、空值排序、大小写）要自己写、自己测，QE-03、QE-19 的成本主要在这里。
- 以后需要更复杂的 SQL 时要扩展 AST，或者按上面的条件换 jOOQ。

**后续动作**
- #12：在架构文档里写 `sql` 包的位置和依赖方向；golden 文件和样例 IR 的存放目录。
- Sprint 2：QE-02、QE-03 的 issue 拆分建议：先 AST + 渲染器 + PG 方言（含快照测试），再 MySQL 方言 + 跨库集成测试。
