# ADR-003 SQL 生成用自研小构造器

- 状态：已接受（G2，2026-11-30，见[关口记录](../07-工作流/关口记录.md)）
- 日期：2026-11-30（第 2 版：按 PR #13 第 1 轮评审补 `ValidatedSql` 的方言绑定与占位符规则、明细投影）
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

### 结构（包名示意，以 #12 为准）

| 部分 | 职责 |
|---|---|
| `sql.ast` | 不可变的 AST 节点：`Select`（投影、来源、过滤、分组、排序、limit；投影可以是聚合，也可以是不分组的明细列，对应 ADR-002 第 4 条）、来源 `TableSource`（schema + 表）/ `SubquerySource`（`ValidatedSql` + 别名）、表达式 `Column`、`Aggregate`、`TimeBucket`、`Param`（绑定值）、谓词 `Compare`、`In`、`Between`、`Contains`、`IsNull`、`And`、`Or`、`Not`、排序 `OrderItem`（方向 + 空值在后） |
| `sql.dialect.Dialect` | 方言接口：`quoteIdentifier`、`renderLimit`、`renderTimeBucket(expr, grain)`、`renderContainsIgnoreCase`、`renderNullsLast`、`renderBoolean`、`mapError(SQLException)`、`capabilities()` |
| `sql.dialect.PostgresDialect`、`MySqlDialect` | 两个实现 |
| `sql.render.SqlRenderer` | AST + 方言 → `RenderedSql { String sql; List<Object> params }` |
| `query.IrToAst` | IR → AST 的转换（ADR-002 的流程中"SQL 生成"一步） |

### 规则（评审逐条检查）

1. **只有 `Param` 能携带用户给的值**，渲染成 `?`，执行时用 `JdbcClient` / `PreparedStatement` 绑定。不存在"把值渲染成字面量"的 API。
2. **标识符只来自元数据**：`Column`、`TableSource` 的名字来自元数据库里同步来的元数据（ADR-002 第 5 条），由 `Dialect.quoteIdentifier` 加引号并转义（PG 双引号内的 `"` 写成 `""`，MySQL 反引号内的 `` ` `` 写成 ``` `` ```）。
3. **SQL 数据集是唯一的原始 SQL 入口**：`SubquerySource` 只接受 `ValidatedSql` 类型；`ValidatedSql` 的构造器是包私有的，只有 SQL 校验器（[ADR-006](ADR-006-只读检测与查询安全护栏.md)）能产生它。用 ArchUnit 规则保证没有别的地方能 new 它。`ValidatedSql` 带方言，渲染时方言不一致直接抛错；它不会被持久化，每次查询都从元数据库读出原文重新校验得到（ADR-006 第四节第 9 条）。校验器保证用户 SQL 里没有 `?`（ADR-006 第四节第 2 条），所以子查询原文放进外层 SQL 后，`RenderedSql.params` 与 `?` 的位置一一对应；渲染器在输出前再断言一次"`?` 的个数 = 参数个数"。
4. **方言类里允许出现固定的 SQL 片段**（如 `date_trunc('month', ...)`），但片段里不能拼接任何来自 IR 的字符串，只能拼接已渲染的子表达式。时间粒度这类枚举值在方言里用 `switch` 映射成固定写法。
5. **"包含"运算**：`Contains` 的值在绑定前转义 `%`、`_` 和转义符，渲染时带 `ESCAPE` 子句；两种方言都写成 `LOWER(列) LIKE LOWER(?) ESCAPE '!'`（转义符由方言定）。
6. **空值排序**：PG 用 `NULLS LAST`；MySQL 用 `列 IS NULL, 列`（升序）和 `列 IS NULL, 列 DESC`（降序），保证两种库都是空值在最后。
7. **时间截断**（周一为一周开始，返回区间第一天）：
   - PG：`date_trunc('week' | 'month' | 'quarter' | 'year' | 'day', 列)::date`，ISO 周本身就从周一开始。
   - MySQL：日 `DATE(列)`；周 `DATE_SUB(DATE(列), INTERVAL WEEKDAY(列) DAY)`；月 `DATE_FORMAT(列, '%Y-%m-01')` 再转 DATE；季 `MAKEDATE(YEAR(列), 1) + INTERVAL (QUARTER(列) - 1) QUARTER`；年 `MAKEDATE(YEAR(列), 1)`。
   - 带时区的时间戳先按 PRD US-24 换算到数据源时区再截断（MySQL 的换算方式由 #12 定，**待核实**时区表依赖）。
   - 以上写法要用 PRD US-23 的边界日期在真实数据库上测过才算数。
8. **子查询一律带别名**（PG 15 及以前要求子查询有别名）。
9. **不生成多条语句**，渲染结果里不含分号。

### 测试要求

- 每个 AST 节点、每个方言方法有单测。
- 快照测试：一组代表性 IR（每种图表、每种过滤运算、每个时间粒度、SQL 数据集子查询），在两种方言下的 SQL 文本和参数列表存成 golden 文件，提交进仓库。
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
