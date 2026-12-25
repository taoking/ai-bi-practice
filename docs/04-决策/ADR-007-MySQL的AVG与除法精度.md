# ADR-007 MySQL 的 AVG 与除法精度

- 状态：已接受（2026-12-01，PR #65 评审通过；2026-12-20 #325 / CR-003 扩展覆盖 MariaDB）。不改 PRD 的验收标准（US-24 仍是相对误差 1e-9），只改 MySQL / MariaDB 连接初始化和测试要求
- 日期：2026-12-01（2026-12-02 #64 回写：状态改为已接受；按 PR #65 评审的建议改 T1 的验证方法、注明 T3 的 MONTH 一组依赖 US-23、规则 4 补结果数值按 plain 输出；MySQL 8.0 能否设置该变量已由评审在 8.0.46 实测）；2026-12-04 #104 回写："验证方法"补 T1～T6 的实际落点和"去掉初始化后必然失败"的本地结果（#93、#95、#97 已全部做完）；2026-12-20 #325 回写（CR-003）：将连接初始化规则与验证方法同步扩展至 MariaDB（`>= 10.6.0`，CI 锚定 `11.4.14`），三库跨库对比沿用 1e-9 口径；2026-12-25 #530 回写（CR-008）：规则 4 加报表和 Excel 导出最多 8 位小数的例外，跨库比较的口径加对应的允许差
- 关联：issue #47（qa 在 #25 / PR #46 发现）、#325；[CR-003](../06-变更/CR-003-正式支持MariaDB.md)；[PRD](../03-设计/PRD.md) US-22、US-24；[ADR-003](ADR-003-SQL生成用自研小构造器.md)；[ADR-006](ADR-006-只读检测与查询安全护栏.md) 第二节第 3 条；[架构](../03-设计/架构.md) §2.7.1、§2.8.4；功能 QE-03、QE-19

## 背景

PRD US-24 要求同样的数据在 PG 和 MySQL 上算出同样的数字，跨库对比时数值按相对误差 1e-9 比较；US-22 的跨库集成测试按这个口径判定。

MySQL 对精确数值（整数、`DECIMAL`）做 `/` 和 `AVG` 时，结果的小数位 = 参数小数位 + 系统变量 `div_precision_increment`（默认 4，范围 0～30），总小数位不超过 30。所以整数列的 AVG 只有 4 位小数，`decimal(p,2)` 列只有 6 位。PG 的 `avg(numeric)` / `avg(integer)` 返回 `numeric`，至少 16 位有效数字。

在示例库上实测（`mysql:8.4.13`、`postgres:18.7`，`bi_reader` 账号，`sample.sales_orders` 按 `region` 分组，取 5 组里相对误差最大的一组）：

| 列（类型，均值量级） | MySQL 默认（4） vs PG | MySQL 设为 30 vs PG | 两边都转 `DOUBLE` | MySQL `DOUBLE` vs PG `numeric` |
|---|---|---|---|---|
| `quantity`（`integer`，约 3.4） | **1.4e-5** | 8.8e-18 | 0 | 5.9e-17 |
| `amount`（`numeric(12,2)`，约 710） | 6.2e-10 | 4.8e-20 | 0 | 1.3e-15 |
| `unit_price`（`numeric(10,2)`，约 210） | **1.6e-9** | 2.0e-19 | 0 | 1.5e-14 |
| `discount`（`numeric(10,2)`，可空，约 11） | **4.2e-8** | 4.2e-18 | 0 | 1.2e-16 |

加粗的超过 1e-9。默认设置下只有均值较大的 `amount` 勉强过线。

不只是测试的问题：
- **排序和截断**：按 AVG 排序再取前 N 行时，MySQL 只保留 4 位小数，两组均值在第 5 位才分得开时会变成并列，前 N 行可能和 PG 不同。
- **页面显示**：页面按两位小数显示，MySQL 先四舍五入到 4 位，真实值落在进位边界附近时（如 `0.12499996` 先变成 `0.1250`，再显示成 `0.13`，PG 显示 `0.12`）两库显示不同。
- **接口返回值**：同一张图表换数据源后，返回的数字前几位就不同，不符合 US-24"同样的数字"。

参考产品（Metabase、Superset、DataEase、Cube）都直接生成 `AVG(x)`，没有处理这个变量，它们也不承诺跨库结果一致（在 `bi-src` 里搜不到 `div_precision_increment`）。

## 选项

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| 1. 连接初始化设 `div_precision_increment = 30` | 在 ADR-006 第二节第 3 条的 MySQL 初始化语句里加 `SESSION div_precision_increment = 30` | 一处改动，生成的 SQL 不变（golden 文件不变）；结果仍是 `DECIMAL`，与 PG 的差异降到 1e-17 以下；排序、前 N 行、SQL 数据集里的 `AVG` 和 `/` 一起修好；实测 `bi_reader`（只有 SELECT）能设，`ROLLBACK` 后仍保留 | MySQL 上所有 `/` 和 `AVG` 的结果都带 30 位小数，接口 JSON 里的数字变长（显示不受影响）；多一个依赖会话状态的设置 | 约 0.2 人天（一行代码 + 测试，随 US-22 做） | 低：托管版 MySQL 若限制设置该变量，连接初始化会失败，连接测试时就能发现（v1 只支持官方 MySQL 8.0+） |
| 2. 方言把 AVG 生成为浮点 | MySQL `AVG(CAST(x AS DOUBLE))`，PG `AVG(x::float8)` | 两边都是双精度，差异在 1e-15 量级；不依赖会话变量 | 结果从精确小数变成浮点，`DECIMAL` 列的均值也带浮点误差（如 `701.3158823529421`）；大于 2^53 的整数均值丢精度；只修了构造器生成的 AVG，SQL 数据集里的 AVG 和 `/` 仍是 4 位；`ResultMapper` 要多处理 `Double`；`CAST(... AS DOUBLE)` 要 MySQL 8.0.17 起（据官方文档，**待核实**），ADR-006 写的支持下限是 8.0 | S（方言 + golden 文件 + 结果映射，约 0.5 人天） | 低～中：两库的求和顺序不同时浮点结果也会有微小差异（本次实测为 0，不能保证） |
| 3. 放宽 US-24 的口径 | AVG 按"相对误差 1e-9 或绝对误差 1e-4 取宽"比较，用户手册写明 MySQL 的 AVG 只保留 4 位小数 | 不改代码 | 改产品验收标准，要产品负责人拍板；不解决上面说的排序、进位边界、接口返回值三个问题；用户故事"同样的数字"实际上做不到 | S（只改文档） | 中：跨库不一致变成"设计如此"，以后的缺陷不好界定 |
| 4. MySQL 方言把参数转成高精度小数 | `AVG(CAST(x AS DECIMAL(65,30)))`，只对 `INTEGER`、`DECIMAL` 字段 | 不依赖会话变量；结果仍是 `DECIMAL` | `DECIMAL(65,30)` 只剩 35 位整数位，超出时 MySQL 在 SELECT 里截成最大值并只给警告，结果悄悄出错；方言要按字段类型分支；SQL 数据集里的 AVG 和 `/` 不受益；golden 文件变化 | S | 中：溢出时结果错而不报错 |
| 5. 在 Java 里算平均 | SQL 里取 `SUM(x)` 和 `COUNT(x)`，`ResultMapper` 用 `BigDecimal` 相除 | 两库结果逐位相同 | 投影列数和规格对不上，AST、结果映射都要改；按 AVG 排序时 SQL 里仍要写除法，又回到选项 1 的问题 | M～L | 中：改动面大 |

## 决策（建议）

**选 1。** 理由：
1. 它保持 US-24 的口径不变，不需要改产品验收标准；
2. 改动最小，生成的 SQL 和 golden 文件不变，`AVG` 的结果类型仍是 `DECIMAL`（openapi.yaml `ResultColumn` 的描述不用改）；
3. 同时修好了排序、前 N 行、SQL 数据集里的 `AVG` 和 `/`，选项 2、4 只修了构造器生成的那一处；
4. 已在 `mysql:8.4.13` 上用 `bi_reader` 实测可行；PR #65 评审又在 `mysql:8.0.46` 上用只有 `SELECT` 权限的账号复核：整条初始化语句执行成功，`ROLLBACK` 后仍是 30（`div_precision_increment` 不在 8.0 需要 `SESSION_VARIABLES_ADMIN` 的受限会话变量之列）。

选项 3 只在选项 1 被证明不可行（如以后要支持不允许设置该变量的 MySQL 托管服务）时再考虑，那时要产品负责人决定。

### 具体规则

1. **连接初始化**：ADR-006 第二节第 3 条的 MySQL / MariaDB 初始化语句均在 `SessionInitializingDataSource` 里、连接还处于自动提交模式时执行（[架构](../03-设计/架构.md) §2.7.1）：
   - MySQL（一条语句）：
     ```sql
     SET SESSION transaction_read_only = ON,
         SESSION sql_mode = '<ADR-006 的固定值>',
         SESSION div_precision_increment = 30
     ```
   - MariaDB（CR-003，两条独立语句，已在 `mariadb:10.6.27` 上以 `bi_reader` 实测 `AVG(q)` 与 `7/2` 输出 30 位小数）：
     ```sql
     SET SESSION TRANSACTION READ ONLY;
     SET SESSION sql_mode = '<ADR-006 的固定值>',
         SESSION div_precision_increment = 30;
     ```
   池化连接、连接测试和只读检测用的临时连接都执行。值 30 是常量，写在代码里，不可配置。
2. **不在每次查询里重设**：用户 SQL 只能是 SELECT，注释（含 `/*+ SET_VAR(...) */` 优化器提示）被 ADR-006 第四节的词法白名单拒绝，`SET` 语句进不来，所以会话里没有能改它的途径；`ROLLBACK` 不会撤销 `SET SESSION`（实测）。HikariCP 不重置这个变量，MySQL Connector/J 不开 `autoReconnect`（默认关闭），MariaDB Connector/J 显式锁定 `transactionReplay=false`，均不会出现"重连后没执行初始化"的连接。
3. **PG 不用改**：`avg` 和 `numeric` 除法本来就有至少 16 位有效数字。
4. **结果输出不改**：`DECIMAL` 仍按 `BigDecimal` 原样输出（[数据模型](../03-设计/数据模型.md) §4.3），不去掉末尾的 0，不改小数位。MySQL 与 MariaDB 的 AVG 均输出 30 位小数（如 `3.320352905384849406753878916946`），PG 输出约 16～20 位有效数字（如 `3.3203529053848494`），三库按 US-24 的口径相等。不做 `stripTrailingZeros`：它会把 `100` 变成 `1E+2`，Jackson 默认按科学计数法输出。
   **按 plain 输出**（PR #65 评审）：Jackson 默认用 `BigDecimal.toString()`，调整后的指数小于 -6 时输出科学计数法。MySQL 的 AVG 带 30 位小数后，均值很小的列（如 `0.0000001234…`）会输出成 `1.234…E-7`。所以结果数值一律按 plain 写出（`toPlainString()` 的形式；只对取数结果的序列化生效，用 `JsonGenerator` 的 `WRITE_BIGDECIMAL_AS_PLAIN` 或在 `ResultMapper` 里转，由 US-24 的实现定），US-22 / US-24 的测试加一个很小的值作样例，断言输出里没有 `E`。
   **例外：报表结果和 Excel 导出**（CR-008，v2.0 起，含图表导出）最多 8 位小数，超过的按 `HALF_UP` 舍入，再去掉末尾的 0，仍按 plain 写出（`stripTrailingZeros()` 之后必须 `toPlainString()`）。原因：报表要显示和打印，30 位小数没有意义；Excel 也只存 15 位有效数字。只在输出时舍入，中间计算和引用用原值。图表、预览等其他接口不变。
5. **大数不报错**：参数整数位很多时，MySQL 会减少结果的小数位，保证总位数不超过 65，不报错也不给警告（实测：对一个 65 位、一个 64 位整数的 `DECIMAL(65,0)` 求 AVG，结果正确，小数部分为 0）。

### 跨库比较的口径（US-24，写给测试）

PRD US-24 的口径是"整数精确相等，小数相对误差 1e-9"。测试按列选比较方式，只在两库确实会有舍入差异的地方用容差，其余比 US-24 更严：
- **相对误差**：`AVG` 度量列，以及来源是浮点列（PG `float4`/`float8`、MySQL / MariaDB `float`/`double`）的 `SUM`。两值都用 `BigDecimal` 表示，都为 0 时相等；否则要求 `|a − b| ≤ 1e-9 × max(|a|, |b|)`（用 `MathContext.DECIMAL128` 计算）。
- **数值相等**（`compareTo == 0`，忽略小数位数不同，如 `7.50` 与 `7.5`）：其他 `DECIMAL` 列（精确小数列的 `SUM`、`MIN`、`MAX`、明细列）。这些两库都是精确计算，用容差反而会漏掉错误：总额在千万以上时，1e-9 的相对误差已经大于 1 分钱。
- **精确相等**：`INTEGER` 列（含 `COUNT`、`COUNT_DISTINCT`、整数列的 `SUM`、`MIN`、`MAX`）、日期、字符串、布尔、`null`。
- **报表结果**（CR-008）：输出已经舍入到 8 位小数，两库原来相差很小的值，舍入后可能在第 8 位上差 1，值很小时相对误差会超过 1e-9。所以上面用相对误差的列，以及以后含除法的公式，改为要求 `|a − b| ≤ max(1e-8, 1e-9 × max(|a|, |b|))`；其他列仍要求相等。只取 1e-8 不行：值在千万以上时，1e-9 的相对误差已经大于 1e-8，会把正常的差异判为错误。
- 行按维度键配对（不依赖数据库的返回顺序，除非用例本身断言排序）。

这个比较器作为后端测试工具类（建议放在 `query` 模块的测试目录，名为 `CrossDbAssert`，列的比较方式由用例显式给出），US-22 的跨库测试和以后的回归都用它。

## 验证方法（Sprint 2，随 US-22 做）

US-22 的跨库集成测试（Testcontainers 起 `sample-pg` 和 `sample-mysql`，按 [sample-data/README.md](../../sample-data/README.md) 的写法，业务连接用 `bi_reader`）加下面几项：

| # | 测试 | 怎么做 | 通过条件 |
|---|---|---|---|
| T1 | 初始化语句生效 | 经 `DatasourcePoolRegistry` 借一个池化连接，先经 `ReadOnlySession` 执行任意查询（结束时会 `ROLLBACK`），再在同一连接上查 `SELECT @@SESSION.div_precision_increment`；测试池 `maximumPoolSize` 设 1，保证是同一个连接。临时连接另查一次：`ConnectionTester` 用完连接就在内部关闭，测试拿不到，所以按它的建法直接 `new SessionInitializingDataSource(factory.create(spec)).getConnection()` 后查（[架构](../03-设计/架构.md) §2.7.1；PR #65 评审） | 都是 30 |
| T2 | 只读账号能设置 | T1 用的就是 `bi_reader`，不另写 | 连接建立不报错 |
| T3 | 跨库 AVG 一致 | 同一组 IR 分别在两库上经 `QueryService` 执行：度量 `AVG(quantity)`（整数列）、`AVG(amount)`、`AVG(unit_price)`、`AVG(discount)`（可空、均值小），分别按无维度、`region`、`order_date` 的 `MONTH` 粒度分组。`MONTH` 一组依赖 US-23（时间粒度）：US-22 先于 US-23 合入时，这一组挂到 US-23 的 issue 上补（PR #65 评审） | 按上面的口径逐行相等 |
| T4 | 与期望值文件一致 | T3 里按 `region` 分组的 `AVG(amount)` 与 `expected.json` 的 `sales_orders.by_region[].avg_amount`、无维度的与 `totals.avg_amount` 比较（期望值是 10 位小数，四舍五入的误差 ≤ 5e-11，相对 1e-9 足够） | 两库都满足 |
| T5 | 按 AVG 排序 | 规格：按 `region` 分组，度量 `AVG(quantity)`，`sorts` 按该度量降序，`limit 3`。示例库 5 个区域的均值互不相等，排序结果是确定的 | 两库的 3 行维度值和顺序完全相同。说明：示例库里没有"只在第 5 位小数才分得开"的两组，T5 只保证排序路径两库一致，不专门构造并列；那种情况由 T1 + T3 间接保证 |
| T6 | 比较器能抓住这个缺陷 | `CrossDbAssert` 的单测。相对误差模式：`3.3204` 对 `3.3203529053848494` 不等；`701.3158823529411765` 对 `701.315882352941176470588235294118` 相等；`0` 对 `0` 相等。数值相等模式：`7.50` 对 `7.5` 相等，`7802233.50` 对 `7802233.51` 不等。各模式下 `null` 对 `null` 相等，`null` 对 `0` 不等 | 符合预期 |

实际落点（Sprint 2 已全部完成，#104 回写；MariaDB 扩展由 CR-003 在 v1.1 Sprint 2 补齐）：
- T1、T2：`MysqlExecutionGuardIT`（池化连接，`ROLLBACK` 后仍是 30，`7/2` 有 30 位小数）和 `MysqlConnectionIT`（临时连接），#93；MariaDB 对应 `MariaDbExecutionGuardIT` 与 `MariaDbConnectionIT`（`mariadb:11.4.14`），#328。
- T3、T4、T5：`CrossDbQueryIT`（`backend/src/test/java/org/aibi/query/`，sample-pg + sample-mysql，`bi_reader`，经 `QueryService`），#95；T3 的 `MONTH` 一组在 `TimeGrainQueryIT`，#97；CR-003 在 #330 将两者扩展至三库（新增 `sample-mariadb` `11.4.14`），沿用同一 `CrossDbAssert` 与 `expected.json`。
- T6：比较器 `CrossDbAssert` 在同一测试目录（包 `org.aibi.query`），模式 `EXACT` / `NUMERIC`（`compareTo`，无容差）/ `RELATIVE`（1e-9，DECIMAL128），按维度键配对或按序比较，列出全部差异；单测 `CrossDbAssertTest` 含上表全部样例，#95。

另外：
- T3 如果去掉初始化里的 `div_precision_increment`，`AVG(quantity)` 必然失败（相对误差 1.4e-5），开发 agent 本地验证一次即可，不需要写成常驻测试。**已验证**（PR #123）：把常量临时改成 MySQL 默认值 4，`CrossDbQueryIT` 的 3 个 AVG 用例全部失败，`AVG(quantity)`、`AVG(unit_price)`、`AVG(discount)` 超出 1e-9，`AVG(amount)` 勉强过线，与本篇背景里的实测一致。
- MySQL 与 MariaDB 方言的 golden 文件不受影响；如果 `sql-golden/{mysql,mariadb}/` 里出现 `CAST(... AS DOUBLE)` 或 `DECIMAL(65,30)`，说明实现偏离了本决策，评审打回。

## 后果

**正面**
- US-24 的口径不变，US-22 的跨库测试对 AVG 可以按 1e-9 通过；排序和前 N 行也一致。
- 生成的 SQL 不变，ADR-003 的方言接口不用加方法。

**负面**
- MySQL 上 `AVG` 和 `/` 的结果在接口里带 30 位小数，JSON 变长（每个值多约 25 个字符，1000 行的结果多几十 KB 以内）；页面按两位小数显示，看不出差别。
- 管理员在 MySQL 的 SQL 数据集里写的 `/` 结果小数位也变多（如 `7/2` 从 `3.5000` 变成 `3.500000000000000000000000000000`），数值本身只会更准。写进用户手册"MySQL 数据源"一节〔人工〕。
- 多了一项依赖会话状态的设置；评审 `SessionInitializingDataSource` 时要看到它。

**后续动作**
- 本 PR：ADR-006 第二节第 3 条、架构 §2.7.1 的初始化语句加上这一项；架构新增 §2.8.4；PRD US-22、US-24 写明测试范围和本 ADR 的出处（口径不变）。
- Sprint 2 US-22 的 issue：实现上面的初始化语句和 T1～T6。
- 建议给 QA 开一个 `size:S` 的跟进 issue（不阻塞 Sprint 2）：`sample-data/generate.py` 给 `by_region` 加 `avg_quantity`、`avg_unit_price`、`avg_discount`；`verify.py` 的 AVG 检查在 MySQL 一侧先执行同样的 `SET SESSION div_precision_increment = 30`，把现在的 `info` 输出改成按 1e-9 判定的检查项。
- ~~MySQL 8.0 下普通账号能否设置该变量没有实测~~：已关闭，PR #65 评审在 `mysql:8.0.46` 上实测可以（见决策理由第 4 条）；8.0 更早的小版本没测，这个变量从来不是受限变量，风险可以忽略。
