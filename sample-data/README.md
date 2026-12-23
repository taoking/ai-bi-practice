# 示例库（sample-data）

PRD US-18 的内置示例数据源：`sample-pg`（`postgres:18.7`）和 `sample-mysql`（`mysql:8.4.13`）随默认环境启动。E2E 通过 [Compose 覆盖文件](../docker-compose.e2e.yml) 额外启动 `sample-mariadb`（`mariadb:11.4.14`），仅接入内部数据网络。三库共享数据和期望值。E2E 和后端集成测试的断言值从期望值文件读，不在测试里手写数字。维护人：qa（[架构](../docs/03-设计/架构.md) §5.4）。

## 目录

| 路径 | 内容 | 是否生成 |
|---|---|---|
| `generate.py` | 数据生成脚本，只用 Python 标准库 | — |
| `pg/10-schema-and-data.sql` | PG：schema `sample`、表、数据、慢视图 | 生成 |
| `pg/20-accounts.sh` | PG：建 `bi_reader`、`bi_writer` | 手写 |
| `mysql/00-timezone.sh` | MySQL：断言时区表已加载，没有就用 `mysql_tzinfo_to_sql` 加载 | 手写 |
| `mysql/10-schema-and-data.sql` | MySQL：库 `sample`、表、数据、慢视图 | 生成 |
| `mysql/20-accounts.sh` | MySQL：建 `bi_reader`、`bi_writer` | 手写 |
| `mariadb/00-timezone.sh` | MariaDB 时区表为空时用 `mariadb-tzinfo-to-sql` 加载，并核对上海时区换算 | 手写 |
| `mariadb/10-schema-and-data.sql` | MariaDB 的库 `sample`、表、数据、慢视图 | 生成 |
| `mariadb/20-accounts.sh` | MariaDB 建 `bi_reader`、`bi_writer` | 手写 |
| `expected/expected.json` | 期望值 | 生成 |
| `verify.py` | 用 `docker run` 起三个库并逐项核对 | — |

**生成产物提交进仓库。** compose 和 Testcontainers 直接挂载 `pg/`、`mysql/`、`mariadb/`，起库不需要宿主机装 Python 或任何别的东西；只有改数据时才需要 Python 3.10+。改数据的流程：改 `generate.py` → `python3 sample-data/generate.py` → `python3 sample-data/verify.py` → 四个生成文件和 `generate.py` 一起提交。`python3 sample-data/generate.py --check` 在生成文件过期时返回 1，可以放进 CI。

生成结果只取决于 `generate.py` 里的种子和数据定义：不读当前日期、环境变量，不用 Python 的 `random`（它除 `random()` 以外的方法在不同版本间可能变），用的是脚本里自带的 SplitMix64。

## 表

PG 在库（`POSTGRES_DB`，compose 建议 `sample`）里的 schema `sample` 下；MySQL 和 MariaDB 在库 `sample` 里。三库表名、列名、列顺序相同。

| 表 | 行数 | 说明 |
|---|---|---|
| `regions` | 5 | 区域维表 |
| `products` | 12 | 商品维表；`spec_json`（PG `jsonb` / MySQL `json`）两边都映射成 `UNKNOWN`，用来测"[不支持的类型]"（US-17）。MariaDB 的 JSON 别名在元数据中为 `longtext`，按 `systemTypeByEngine.mariadb` 期望 `STRING` |
| `sales_orders` | 10952 | 事实表，2024-07-01～2026-06-30 每天 10～20 单 |
| `feedback` | 2 | `bi_writer` 唯一能 INSERT 的表 |
| `slow_view` | 1 | 慢视图，固定睡约 5 秒（US-26）；PG 用 `pg_sleep`，MySQL 和 MariaDB 用 `SLEEP` |

`sales_orders` 的列：`order_id`、`order_date`（DATE）、`order_time`（不带时区的 DATETIME）、`paid_at`（带时区：PG `timestamptz` / MySQL 和 MariaDB `TIMESTAMP`，按 UTC 存储）、`region`、`city`、`channel`、`customer_name`、`product_code`、`product_name`、`category`、`quantity`、`unit_price`、`discount`、`amount`、`is_paid`、`备注 note`。完整列表和系统类型见 `expected.json` 的 `tables`。

覆盖 US-18 的要求：
- 日期跨周、跨月、跨季、跨年，2025-12-29～2026-01-04 这一周每天都有订单；每月 1 日有一单在 `00:00:00`，每月最后一天有一单在 `23:59:59`。
- `NULL`：`paid_at`（未付款）、`city`、`channel`、`discount`、`备注 note`、`regions.manager`、`products.launched_on`。
- 字符串含中文、空格、连续空格、单引号、双引号、`%`、`_`、反斜杠。为"包含"转义准备了对照值：`50% 折扣券` 和 `500G 移动硬盘`、`snake_case 贴纸` 和 `snake-case 胶带`。
- 列名含空格和中文：`备注 note`（`products`、`sales_orders`）。
- 分析用的列只用 `varchar`、`integer`、`numeric`/`decimal`、`date`、`timestamp`/`datetime`、`timestamptz`/`TIMESTAMP`、`boolean`，三库映射成同一系统类型（[数据模型](../docs/03-设计/数据模型.md) §4）。不用枚举、`uuid`、`time`、`json`（`spec_json` 例外，只在明细里看）。
- 同一列里没有只差大小写或重音的值，也没有首尾空格（MySQL 默认排序规则 `utf8mb4_0900_ai_ci` 不区分大小写和重音，PG 区分；US-22）。生成脚本会检查。
- `paid_at` 的业务含义：下单后 0～3 小时付款，按北京时间算再转成 UTC 存，所以按 UTC 和按 `Asia/Shanghai` 截断到天的结果不同，期望值两种都给。

已知差异（测试里不要断言）：中文字符串的排序三库不保证一致（PG 用库的 locale，MySQL 用 `utf8mb4_0900_ai_ci`，MariaDB 用 `utf8mb4_unicode_ci`）。需要断言顺序时按日期或 ASCII 编码列（`product_code` 等）排。

## 账号

| 账号 | PG | MySQL / MariaDB | 权限 | 只读检测应得（ADR-006） |
|---|---|---|---|---|
| 超级用户 | `$POSTGRES_USER`（compose 用 `postgres`） | `root` | 全部 | `SUPERUSER` |
| `bi_reader` | ✓ | ✓（`'bi_reader'@'%'`） | schema/库 `sample` 下所有表和视图的 SELECT | `READ_ONLY` |
| `bi_writer` | ✓ | ✓（`'bi_writer'@'%'`） | 同上，另加 `sample.feedback` 的 INSERT | `WRITABLE`，发现项 1 条 |

示例库里没有序列（主键不用 `serial`），PG 的 `bi_reader` 在 ADR-006 第一节的各项检查下都是空的。

密码从容器的环境变量读，不写在脚本里：

| 容器 | 环境变量 | 对应 `.env`（[架构](../docs/03-设计/架构.md) §4.2） |
|---|---|---|
| `sample-pg` | `POSTGRES_PASSWORD` | `SAMPLE_PG_SUPERUSER_PASSWORD` |
| | `SAMPLE_PG_READER_PASSWORD` | 同名 |
| | `SAMPLE_PG_WRITER_PASSWORD` | 同名 |
| `sample-mysql` | `MYSQL_ROOT_PASSWORD` | `SAMPLE_MYSQL_ROOT_PASSWORD` |
| | `SAMPLE_MYSQL_READER_PASSWORD` | 同名 |
| | `SAMPLE_MYSQL_WRITER_PASSWORD` | 同名 |
| `sample-mariadb` | `MARIADB_ROOT_PASSWORD` | `SAMPLE_MARIADB_ROOT_PASSWORD`（仅 E2E） |
| | `SAMPLE_MARIADB_READER_PASSWORD` | 同名 |
| | `SAMPLE_MARIADB_WRITER_PASSWORD` | 同名 |

缺任何一个，初始化脚本报错退出，容器起不来。密码里可以有引号、反斜杠、`$`、空格（`verify.py` 就用这类密码测），不能有换行。

初始化时密码不进命令行参数（`ps`、`/proc/<pid>/cmdline` 看不到）：PG 脚本里 psql 用 `\getenv` 从环境变量读密码；MySQL 和 MariaDB 脚本通过标准输入将建账号 SQL 传给各自的客户端，root 密码走 `MYSQL_PWD`。

`*.sh`、`*.sql` 由根目录 `.gitattributes` 固定为 LF（Windows 检出也不会变 CRLF，否则容器里脚本跑不起来）；三个 `10-schema-and-data.sql` 标了 `linguist-generated`，GitHub 的 diff 里默认折叠。

## compose 怎么挂（给 #26）

```yaml
  sample-pg:
    image: postgres:18.7
    environment:
      POSTGRES_USER: postgres
      POSTGRES_DB: sample
      POSTGRES_PASSWORD: ${SAMPLE_PG_SUPERUSER_PASSWORD}
      SAMPLE_PG_READER_PASSWORD: ${SAMPLE_PG_READER_PASSWORD}
      SAMPLE_PG_WRITER_PASSWORD: ${SAMPLE_PG_WRITER_PASSWORD}
    volumes:
      - ./sample-data/pg:/docker-entrypoint-initdb.d:ro
  sample-mysql:
    image: mysql:8.4.13
    environment:
      MYSQL_ROOT_PASSWORD: ${SAMPLE_MYSQL_ROOT_PASSWORD}
      SAMPLE_MYSQL_READER_PASSWORD: ${SAMPLE_MYSQL_READER_PASSWORD}
      SAMPLE_MYSQL_WRITER_PASSWORD: ${SAMPLE_MYSQL_WRITER_PASSWORD}
    volumes:
      - ./sample-data/mysql:/docker-entrypoint-initdb.d:ro
```

- MySQL 不要设 `MYSQL_DATABASE`、`MYSQL_USER`：前者无害（脚本用 `CREATE DATABASE IF NOT EXISTS`），后者会多出一个对 `sample` 有全部权限的账号。也不要设 `MYSQL_INITDB_SKIP_TZINFO`。
- 初始化只在数据目录为空时执行。示例库不挂数据卷（[架构](../docs/03-设计/架构.md) §1.2），每次新建容器都从脚本重建；`bi_writer` 写进 `feedback` 的行在容器重建后消失。
- 初始化要导入约 1.1 万行，起库比空库慢几秒。健康检查要等初始化结束：PG 的初始化阶段只听 unix socket，`pg_isready -h 127.0.0.1` 在正式启动后才返回 0；MySQL 同理用 `mysqladmin ping -h 127.0.0.1`。

## 后端集成测试复用（给 #33）

用 Testcontainers 把 `sample-data/pg`、`sample-data/mysql` 拷进容器的 `/docker-entrypoint-initdb.d`，再从 `sample-data/expected/expected.json` 读期望值。路径相对 `backend/`（Maven 的工作目录）：

```java
static final Path SAMPLE = Path.of("..", "sample-data").toAbsolutePath().normalize();

@Container
static final PostgreSQLContainer SAMPLE_PG = new PostgreSQLContainer("postgres:18.7")
    .withUsername("postgres")          // 超级用户名与 compose 一致（US-12 测试矩阵）
    .withPassword("super-pw")
    .withDatabaseName("sample")
    .withEnv("SAMPLE_PG_READER_PASSWORD", "reader-pw")
    .withEnv("SAMPLE_PG_WRITER_PASSWORD", "writer-pw")
    .withCopyFileToContainer(MountableFile.forHostPath(SAMPLE.resolve("pg")), "/docker-entrypoint-initdb.d/");

@Container
static final MySQLContainer SAMPLE_MYSQL = new MySQLContainer("mysql:8.4.13")
    .withUsername("root")              // 用 root 时 Testcontainers 不再建 MYSQL_USER
    .withPassword("root-pw")           // 同时作为 MYSQL_ROOT_PASSWORD
    .withDatabaseName("sample")
    .withEnv("SAMPLE_MYSQL_READER_PASSWORD", "reader-pw")
    .withEnv("SAMPLE_MYSQL_WRITER_PASSWORD", "writer-pw")
    .withCopyFileToContainer(MountableFile.forHostPath(SAMPLE.resolve("mysql")), "/docker-entrypoint-initdb.d/");
```

- 两个类名按 Testcontainers 2.x（ADR-001：2.0.5）的模块写，具体包名以实际依赖为准。
- 业务连接用 `bi_reader` / `bi_writer`（库 `sample`），表名带 schema：`sample.sales_orders`。
- 初始化导入数据要几秒到十几秒，默认的启动等待够用；不够时调大 `withStartupTimeout`。
- 期望值用 Jackson 读成树，数值按 `BigDecimal` 比较；`avg_*` 按相对误差 1e-9 比较（US-24）。

## 期望值文件（`expected/expected.json`）

| 键 | 含义 |
|---|---|
| `accounts.<pg\|mysql\|mariadb>.<reader\|writer\|superuser>` | 账号名和只读检测（US-12）应得的等级；`findingCount` 是发现项条数，`writableTables` 是写账号能写的表。E2E 连接测试、风险确认用例用（#36） |
| `tables.<表>.rows` / `.columns[]` | 行数；列名（按列顺序）、系统类型、`tzAware`。元数据同步测试（US-16）用 |
| `sales_orders.totals` | 总单数、总数量、总金额，以及 4 个平均值（见下面 `avg_*`） |
| `sales_orders.null_counts` | 各可空列的 NULL 行数 |
| `sales_orders.by_region` / `by_channel` / `by_category` / `by_product` | 按维度分组：`orders`（单数）、`quantity`、`amount`；`by_region` 另有 `avg_*`。`channel` 为 `null` 的组排在最后 |
| `sales_orders.by_year` / `by_quarter` / `by_month` / `by_week` | 按 `order_date`（或 `order_time`，结果相同）截断分组，键是区间第一天 `YYYY-MM-DD`，周从周一开始（US-23）；`by_month` 另有 `avg_*` |
| `avg_quantity` / `avg_unit_price` / `avg_discount` / `avg_amount` | `totals`、`by_region`、`by_month` 里各列的 `AVG`，与 SQL 一样跳过 `NULL`（`discount` 可空，组内全为 `NULL` 时为 `null`）。字符串，10 位小数（四舍六入五成双，误差 ≤ 5e-11），按相对误差 1e-9 比较（US-24、[ADR-007](../docs/04-决策/ADR-007-MySQL的AVG与除法精度.md)） |
| `sales_orders.by_day_focus_week` | 2025-12-29～2026-01-04 每天 |
| `sales_orders.paid_at.by_day` / `by_month` | `paid_at` 按 `UTC` 和 `Asia/Shanghai` 两种会话时区截断的结果；`by_day` 只含 `window` 内的天 |
| `sales_orders.paid_at.filters[]` | `paid_at` 的过滤用例（#96）：`op`、`value` 同 `date_filters`，取值按数据源时区理解，所以 `UTC`、`Asia/Shanghai` 各给一组 `orders`、`quantity`、`amount`。`generate.py` 断言每条在两种时区下的结果不同；但单数可能碰巧相同（`paid_at_between_focus_week` 两边都是 96 单，`quantity`、`amount` 不同），所以使用方要三项一起比，只比单数分不出会话时区设没设对 |
| `sales_orders.filters[]` | 过滤用例：`field`、`op`（`CONTAINS`/`EQ`/`IN`/`BETWEEN`/`IS_NULL`/`IS_NOT_NULL`）、`value`，以及命中的 `orders`、`quantity`、`amount`。`BETWEEN` 两端都包含。日期列只有 `BETWEEN`，其余日期比较在 `date_filters` |
| `sales_orders.date_filters[]` | `order_date`（DATE）、`order_time`（DATETIME，不带时区）的比较（#96）：`op` 为 `EQ`/`GT`/`GTE`/`LT`/`LTE`/`BETWEEN`，结果与会话时区无关。DATETIME 上只给日期的值表示整天（`EQ d` → `[d, d+1)`、`GT d` → `>= d+1`、`LTE d` → `< d+1`、`BETWEEN [a, b]` → `[a, b+1)`），给 `YYYY-MM-DDTHH:mm:ss` 时按字面比较、`BETWEEN` 两端包含（openapi.yaml `Filter`）。和 `filters` 分开放是历史原因：#94 的 `PgSqlGenerationIT` 当时把 `filters` 的值一律按字符串绑定。#96 起两组用例在 `PgSqlGenerationIT`、`CrossDbQueryIT`、`TimeZoneQueryIT` 里走同一个循环，日期值按字段类型绑定 |
| `sales_orders.pivots.<名称>` | 透视表（US-53，#444）：`row_dimensions`、`column_dimensions` 是行、列维度，日期已截断（`order_date` 按年、`order_time` 按季）。`levels[]` 每级一项，`row_dimensions` 为行维度个数，`by_columns` 为是否按列拆分，含最细一级、小计和总计。`rows` 每行依次为行维度、列维度（`by_columns` 为 true 时）、`SUM(amount)`、`COUNT(DISTINCT order_date)`、`AVG(quantity)`、`COUNT(DISTINCT customer_name)`，**每一级都从订单直接算**，不由别的级加总。`region_city_channel` 有空值分组；`product_year_quarter` 的键在三库排序相同，用来测行的顺序、分页和截断；`region_city_year_by_paid_channel` 有 3 个行维度、2 个列维度，用来测两级小计和每一列是否对得上 |
| `sales_orders.boundary_rows` | 2025-12-31 23:59:59 和 2026-01-01 00:00:00 两单：`order_id`、`order_time`、`order_date`；`order_date_trunc` 是 `order_date` 按周 / 月 / 季 / 年截断的结果（US-23，#97）；`paid_at` 是两种会话时区下读出的值 `YYYY-MM-DDTHH:mm:ss`（US-24，#96），未付款为 `null` |

金额是字符串形式的两位小数（`"7802233.50"`），避免 JSON 浮点误差；单数和数量是整数。分组数组的顺序不代表数据库的排序，比较时按键匹配。

## 验证

```sh
python3 sample-data/generate.py --check   # 生成文件没过期
python3 sample-data/verify.py             # 起三个库并核对，约 1 分钟；--keep 保留容器
```

`verify.py` 只需要 Python 和 Docker。它建一个网络，起三个数据库容器和三个客户端容器，客户端**经网络**用密码登录（与后端一样走 TCP 和密码认证；容器内本机连接在官方镜像里是 trust，测不出密码），核对：
1. 三个账号能登录、错误密码被拒；`bi_reader` 按 ADR-006 第一节的各项检查都为空，`bi_writer` 只有 `sample.feedback` 一项；真实写入：reader 不能 INSERT / 建表，writer 能 INSERT `feedback`（事务里做完回滚），不能 UPDATE、不能写别的表。
2. MySQL 和 MariaDB 时区表已加载，`bi_reader` 能 `SET time_zone = 'Asia/Shanghai'`。
3. 三库的表、列、系统类型与 `expected.json` 一致。
4. 三库跑同一组查询（行数、特殊字符串、合计、NULL 数、按维度分组、年/季/月/周/天截断、`paid_at` 两种时区、全部过滤用例和日期过滤用例（`paid_at` 的两种时区各跑一次）、边界行及其截断和 `paid_at` 取值、三张透视表的每一级），三库结果相同且等于 `expected.json`。
5. 平均值：`AVG(quantity)`、`AVG(unit_price)`、`AVG(discount)`、`AVG(amount)` 按无分组、`region`、`order_date` 的月分别查，三库之间、各库与 `expected.json` 之间相对误差 ≤ 1e-9。MySQL 和 MariaDB 先 `SET SESSION div_precision_increment = 30`（与后端连接初始化一致，ADR-007），并检查 `bi_reader` 能设置；另有一项反向检查：不设时 MySQL 和 MariaDB 分别与 PG 的差异 > 1e-9（MySQL 默认只多保留 4 位小数，实测约 1.4e-5），保证这个比较能抓住该缺陷。
6. 慢视图约 5 秒返回 1 行。

结束时删掉容器和网络。网络和容器名带每次随机的运行 ID（`bi-sample-verify-<运行ID>-pg` 等），并打标签 `bi-sample-verify=<运行ID>`，所以同时跑两份、或上次被强杀留下残留，都不会撞名。残留要手动清：

```sh
docker rm -f -v $(docker ps -aq --filter label=bi-sample-verify)
docker network rm $(docker network ls -q --filter label=bi-sample-verify)
```

（这两条会连同正在跑的其他运行一起删，确认没有别的 `verify.py` 在跑再执行。）`--pg-image`、`--mysql-image`、`--mariadb-image` 可以换镜像（如以后加 MySQL 9.7 矩阵）。

## MariaDB 时区表与客户端

在 `mariadb:11.4.14` 容器内实测，客户端是 `/usr/bin/mariadb`，时区工具是 `/usr/bin/mariadb-tzinfo-to-sql`。镜像默认会加载时区表。设 `MARIADB_INITDB_SKIP_TZINFO=1` 跳过镜像加载时，`00-timezone.sh` 也能补齐并通过上海时区换算检查。

## MySQL 时区表（[架构](../docs/03-设计/架构.md) §7 待核实项）

结论：**`mysql:8.4.13` 官方镜像初始化时会自动加载时区表**（入口脚本在执行 `/docker-entrypoint-initdb.d` 之前跑 `mysql_tzinfo_to_sql /usr/share/zoneinfo`，除非设了 `MYSQL_INITDB_SKIP_TZINFO`）。实测 `mysql.time_zone_name` 有 1795 行，`CONVERT_TZ(..., 'Asia/Shanghai')` 正常。

`00-timezone.sh` 仍保留断言和兜底：设了 `MYSQL_INITDB_SKIP_TZINFO=1` 时，脚本检测到表为空，自己加载后再断言，实测通过；加载失败则容器初始化失败。

## 实测过的其他情况

- 缺密码环境变量：PG、MySQL 的初始化都报错退出（容器 exit 1），日志写明缺哪个变量。
- Testcontainers 的默认配置：PG 用 `POSTGRES_USER=test`、`POSTGRES_DB=test`，MySQL 设了 `MYSQL_DATABASE=sample`，脚本都能正常建库建账号。
