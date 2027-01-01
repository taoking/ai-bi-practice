# E2E（Playwright）

PRD US-84 的 E2E 基线。维护人：qa。环境隔离的规则见《[架构](../docs/03-设计/架构.md)》§1.2"E2E 环境隔离"。

## 跑

只需要 Docker 和 Node 24。

```sh
cd e2e
npm ci
npx playwright install --only-shell chromium   # 首次；网络慢时加 PLAYWRIGHT_DOWNLOAD_CONNECTION_TIMEOUT=300000
npm test                                       # 重置环境 → 跑全部用例 → 删掉环境
```

`npm test` 做三件事（`scripts/run.sh`）：`scripts/env.sh up` 用空卷起一套独立的 compose 项目 → `playwright test` → `scripts/env.sh down` 删除该测试项目的容器、卷和临时构建的前后端镜像（`--rmi local`）。开发项目和共享的 PostgreSQL、MySQL、MariaDB 镜像保留。元数据库是空卷，后端首次启动只建初始管理员，正好是 US-84 要的初始状态。示例库随项目一起重建。E2E 额外启动 `sample-mariadb:3306`（库名 `sample`），账号和字段差异见[示例库文档](../sample-data/README.md)。

| 变量 | 默认 | 说明 |
|---|---|---|
| `E2E_PROJECT` | `aibi-e2e-local` | compose 项目名，必须匹配 `^aibi-e2e-[a-z0-9-]{1,40}$`；CI 用 `aibi-e2e-ci-<run id>` |
| `E2E_HTTP_PORT` | `18080` | Nginx 发布到宿主机的端口，和开发环境的 8080 错开 |
| `E2E_KEEP=1` | — | 跑完不删环境，方便排查；调试完取消该变量，再运行 `npm run env:down` 清理环境和镜像 |
| `E2E_PULL` | `missing` | `up --pull` 策略；镜像都在本地、网络慢时用 `never` |

环境已经起着时只跑用例：`npm run test:only -- tests/users.spec.ts`。

同一个工作目录里不要同时跑两次 Playwright，即使 `E2E_PROJECT` 不同：它们共用 `test-results/`，后启动的会清掉前一个的 trace，用例会报 `ENOENT ... .playwright-artifacts`。

## 用户手册截图

用户手册（#192 / OP-14）引用的 7 张图存放在仓库的 `docs/08-用户手册-img/`，由 PG 仪表盘主链用例在独立栈里重新生成：

```sh
E2E_PROJECT=aibi-e2e-qa190v1 E2E_HTTP_PORT=18190 E2E_PULL=never \
  E2E_MANUAL_SCREENSHOTS="$(cd .. && pwd)/docs/08-用户手册-img" \
  npm test -- tests/dashboard-flow.spec.ts --grep sample-pg
```

`E2E_MANUAL_SCREENSHOTS` 必须是绝对路径；不设时用例照常跑，不出图。用例通过后目录里有 `01-login.png` 到 `07-dashboard-filter.png` 和 `metadata.json`（生成时的提交、用例名与每张图对应的步骤）。截图来自真实示例库和已保存的仪表盘，视口 1280 × 960；截图名固定，手册直接引用，改名要同步改手册。

截图模式下数据源、数据集、图表、仪表盘用固定名字（不加随机后缀），只能在刚重置的环境上跑。要用上面的 `npm test`（先重置环境），不要用 `test:only` 在已有数据的环境上生成截图。

## 演示数据种子脚本（`seed-demo`）

`tests/seed-demo.spec.ts`（#229，[CR-001](../docs/06-变更/CR-001-演示数据.md) §4.4）用 `python3` 实跑 `scripts/seed_demo.py`，依次检查：`--dry-run` 不写入 → 首次运行建好清单 40 项（逐项比对用户、数据源、数据集字段、图表规格、仪表盘布局和筛选器、报表模板和可见范围）→ 22 张图表取数，数值对 `expected.json` → `demo-viewer` 打开 3 个仪表盘，图表都到 `ready` → 4 张报表的数值对契约样例和 SQL，条件格式按值生效，页面能打开，指定给 `demo-viewer` 的那张别的编辑者看不到（#680）→ 再运行一次全部"已做完"、不写入 → 收紧一张图表和一个仪表盘后重跑，只报告偏离、不改回公开（#645）→ 改报表的内容和可见范围后重跑，不覆盖、不公开；删掉 4 张报表（等于旧演示数据）后重跑，只补建报表；改掉 D4 的 SQL 或 S1 的时区后重跑，不在它上面新建，改回后补建（#680）→ 删掉 C21 后重跑只补建 C21 → 收回 `demo-editor` 的授权后重跑只补这一处。需要 Python 3.9+（CI 用 `ubuntu-latest` 自带的）。

- 脚本建的是**固定清单**，所以这个 spec 是"名字带随机后缀"约定的例外，只能在刚重置、还没有演示数据的环境上跑；跑脚本前先检查，环境里已有 `demo-` 开头的用户或 `演示-` 开头的数据源、数据集、图表、仪表盘、报表就直接失败。
- 各类资源数量按 CR §2、§7.5 写死在 spec 里（4 用户、2 数据源、5 数据集、22 图表、3 仪表盘、9 筛选器、4 报表），作为和脚本清单无关的对照；改清单规模要先改 CR，再同步改 spec 里的 `CR_COUNTS`。
- 它在单独的 Playwright project `seed-demo` 里，`chromium` 用 `testIgnore` 排除它。执行顺序：`chromium` → `seed-demo` → `rate-limit`。
- `seed-demo` 依赖 `chromium`：`chromium` 里任何一个用例失败，`seed-demo` 都会被跳过（显示为 did not run），脚本本身的问题可能被别的失败遮住。单独排查：`npm test -- --project seed-demo --no-deps`（`npm test` 会先重置环境）。
- 演示用户的密码是 `.env.e2e` 里的假密码 `DEMO_USER_PASSWORD`，经进程环境变量传给脚本，同时用 `--env-file .env.e2e`，不读开发者的 `.env`。
- `support/seed-demo.ts` 负责跑脚本（`runSeedDemo`）和从脚本里读出清单（`loadManifest`），用例不另存一份清单。

## 透视表与耗时记录（`pivot`）

`tests/pivot.spec.ts`（#444）在编辑器、图表页和仪表盘上读页面的单元格，和 `expected.json` 的 `sales_orders.pivots` 逐格比对，三种数据库各跑一遍。`support/pivot.ts` 的 `readPivotTable()` 读当前页并展开合并的表头，`expectedPivotTable()` 生成期望的整张表，`filterFirstRow()`、`filterColumn()` 得到筛选后的期望值。

每个数据库另有一条用例记录 8 条查询的透视表从打开图表页到画完的耗时（PRD §12.1），日志里以 `PIVOT-TIMING` 开头。平时每种配置只取 3 个样本，只记录，不判定。要判定 P95 小于 2 秒时单独跑，本机不要有别的负载：

```sh
E2E_PIVOT_SAMPLES=40 npm test -- --project=chromium tests/pivot.spec.ts --grep "12.1"
```

设了 `E2E_PIVOT_SAMPLES`，P95 达到 2 秒用例就失败。每种配置先预热 3 次，不计入样本。

## 图表联动和点击画布（`cross-filter`）

`tests/cross-filter.spec.ts`（#445）用真实鼠标点画布上的柱、折线、饼和汇总表单元格，再读其他图表的数值，和 `expected.json` 的 `pivots`、`by_product`、`paid_at` 比对。`support/crossFilter.ts` 提供：

- `findBars()`、`findMarks()`、`findOnLine()`、`findSlice()`：在画布上找要点的位置。做法是在页面里发 `mousemove` 事件逐点扫描，看提示框说的是哪一类、鼠标是不是手型，不写死坐标。返回相对图表左上角的位置，页面滚动后仍可用。图表的数据变了要重新找。
- `clickSpot()`：移动真实鼠标，确认是手型后再点。扫描不用真实鼠标，因为开着 trace 时每移动一次约几十毫秒，一条用例要多花一分多钟。
- `colorAt()`：读画布上一点的颜色，用来核对高亮。鼠标刚移开时颜色有过渡，要用 `expect.poll`。
- `seriesAt()`：读出某一点画的是哪个系列、值是多少，做法是拿画布颜色和提示框里各系列圆点的颜色比对。要在没有选择时读。期望的联动条件从这里来，不要从前端发出的请求里取，否则系列对错了用例也会通过。
- `LinkedDashboard.expectRefetch()`：做一个操作，核对**正好**是哪几张图重新取数、各带哪些联动条件。多取、少取都会失败。

表格单元格的高亮看 `aria-pressed`，不比截图。

## 图表导出（`chart-export`）

`tests/chart-export.spec.ts`（#618）下载柱图、截断的明细表和带筛选及联动的透视表。柱图对照 `expected.json`，明细对照页面取数结果，透视表展开合并表头后逐格对照页面和 `expected.json`。检查 `CHART_EXPORTED` 的字段、文件字节数和操作者；除了一次模拟卡片取数超时（HTTP 504），取数和导出均访问真实后端。

## 报表（`report-*`）

| 文件 | 内容 |
|---|---|
| `support/report.ts` | T1 的契约样例、接口建报表、读页面表格、设计页的基本操作（#538） |
| `support/reportCases.ts` | 把 `docs/03-设计/report-samples/` 的模板换成真实数据集和字段 ID（`onDatasets()`），发布、查看、导出接口，以及期望值 |
| `support/reportDesigner.ts` | 参数、交叉表、合并、列宽、数字格式的页面操作，查看页的查询和下载 |
| `support/reportFormulas.ts` | 多来源和公式（#594）：按位置写公式的格子、预览接口、T3 和 T4 的期望值与读表 |
| `support/pdf.ts` | Chromium 在查看页直接生成 PDF，用 `pdfjs-dist` 逐页读回纸张尺寸、文字和左边距（#618）。为兼容没有中文字体的 Linux，打印时临时加载本地的Noto Sans SC 字体，不从外网取字体 |
| `support/xlsx.ts` | 解析导出的 `.xlsx`：直接读里面的 XML，核对样式、打印设置、类型、数字格式、`quotePrefix`、合并区、列宽，文件里有公式、链接或宏就失败 |

- `report-wizard`（#618）在三库从空白搭 T1 和 T2，`report-print` 核对跨页打印和样式。需要验证真实 Excel 或打印机时，另用桌面软件打开下载文件和打印预览，不能由 PDF 或 XML 的断言代替。
- 期望值由 `expectedT1()`、`expectedT2()` 等在 `sample-pg` 里另跑 SQL 得到，不从报表接口取。三库数据相同由 `sample-data/verify.py` 保证，所以 MySQL、MariaDB 的报表也和它比。
- `readT1()`、`readT2()` 把页面表格或文件还原成数据，顺带核对版式（表头、合并、“小计”“总计”的位置、空城市在最后）。中文的排序三库不同，所以按城市、区域的名字比，不比顺序。
- `report-sources-formulas`（页面搭建 T3、T4）、`report-sources`（CR-008 §5.4）、`report-formulas`（§5.5）：正例的期望值另跑 SQL，反例直接用 `report-samples/invalid/`，新增样例要同时加进 `report-formulas.spec.ts` 的 `MISTAKES`，漏加时用例会失败；带条件格式（`CONDITION`）的不算，由 #679 验收。
- 示例库没有的数据（只差大小写、超长文字）用 SQL 数据集的字面量造。排序规则只有真实的列才有，`report-sources.spec.ts` 用 `sampleServerScript()` 在示例库的服务器上另建随机名字的库，不碰 `sample` 库，也不删，随一次性卷清理。
- `.env.e2e` 的 `BI_TIME_ZONE` 故意设为 `Pacific/Kiritimati`（UTC+14），不要改成上海：浏览器默认就是上海（`playwright.config.ts`），页面误用浏览器时区也看不出来。`report-time-zone.spec.ts` 的浏览器再设为 `Pacific/Pago_Pago`（UTC-11），两边任何时刻日期都不同。服务器上的日期用 `support/env.ts` 的 `serverDay()` 算（#582）。误用 UTC 时只有 UTC 10:00～24:00 之间日期不同，其余时间靠前后端单测发现。
- 解析 `.xlsx` 只用 `fflate`（解压）和 `fast-xml-parser`。不用 ExcelJS：它读不出 `quotePrefix`，最近的正式版还是 2023 年的 4.4.0。

## 安全规则（`scripts/env.sh`）

- 项目名不匹配上面的正则 → 退出码 2，不执行任何 docker 命令。
- 项目里任何容器或**命名卷**没有 `org.aibi.env=e2e` 标签 → 退出码 3，什么都不删。标签由 `docker-compose.e2e.yml` 打；匿名卷打不上标签，跟着已校验的容器一起删。
- docker 列不出容器或卷（daemon 出错、兼容层不支持过滤或格式）→ 退出码 4，不执行任何 compose 命令。"列不出来"不等于"项目不存在"。
- 用例只访问 `http://localhost:<E2E_HTTP_PORT>`，不提供改地址的变量，避免绕过上面的校验指向开发环境。
- `env.sh up` 失败（构建失败、`--wait` 超时）时，`run.sh` 先打印 `compose ps` 和各容器最后 200 行日志，再删环境。
- 脚本内部只用带 `-p` 的 `docker compose down -v`；人和 agent 清理环境用 `npm run env:down`，agent 直接执行 `docker compose … down` 会被 `.claude/settings.json` 拒绝（#498）。不按名字删卷、不 prune、不对数据库执行 `TRUNCATE` / `DROP`。
- 用例里需要 docker 时（重启后端、查元数据库）一律经 `env.sh compose ...`，同样先过这两道校验。

隔离验收（两个临时项目互不影响、`E2E_PROJECT=aibi` 退出码 2、不带覆盖文件的项目退出码 3、docker 列表失败时不调 compose）：`bash scripts/verify-isolation.sh`。改了 `env.sh`、compose 文件或覆盖文件后重跑一次，结果贴进 PR。

## 约定

- 用例名以 issue 号开头，并写对应的验收条目，如 `#36 US-05-6 ...`。
- 断言值从 `sample-data/expected/expected.json` 读（`support/env.ts` 的 `EXPECTED`、`samplePg()`、`sampleMysql()`、`sampleMariadb()`），不在用例里手写数字。账号和密码从 `.env.e2e` 读。
- `.env.e2e` 入库，只放假密码（PRD US-80 的例外），不要拿去别处用。
- 每个用例自己建用户、自己登录，名字带随机后缀，不依赖别的用例留下的数据。默认串行（`workers: 1`）只是为了输出好读，正确性不依赖它。例外是 `seed-demo.spec.ts`（见上面"演示数据种子脚本"）；其他用例不要用 `演示-` 前缀或 `demo-` 开头的用户名。
- `rate-limit.spec.ts` 在单独的 Playwright project `rate-limit` 里，靠 `dependencies`（依赖 `seed-demo`）排在其余所有用例之后。它跑前重启一次后端，清零内存里的失败计数，同时也清掉所有会话；跑完宿主机 IP 会被锁 `BI_LOGIN_WINDOW_MINUTES`。如果用 `E2E_KEEP=1` 保留了环境，继续用之前先 `bash scripts/env.sh compose restart backend`。
- 所有用例的失败登录都累计在同一个宿主机 IP 上（成功登录不清零 IP 计数），上限是 `BI_LOGIN_MAX_FAILURES_PER_IP`（20）。现在整套用例在限流 spec 之前只有几次失败登录，以后加失败登录的用例时要算一下总数。
- 每个用例建的数据源各有一个连接池，都连同一组示例库。`.env.e2e` 把空闲连接的保留时间设为 30 秒（默认 10 分钟），否则整套跑到后面会占满 PostgreSQL 的 100 个连接，报 `SQLSTATE 53300`（#444）。
- 等图表只用 `data-render-state`（US-47，Sprint 3 起）。
- 要核对查询日志时用 `support/querylog.ts` 的 `queryLog()`：它读后端容器的 JSON 日志，按事件名和字段（图表 ID、数据集 ID 等）取行。
- 核对审计用 `support/audit.ts`（#377）：`targetLogs()` 按对象、`auditLogs()` 按条件从接口取行；`actionsOfRequest()` 按请求 ID 查元数据库，用来断言"没有记"；`auditRowsContaining()` 在整张 `audit_log` 里搜一段文本，用来断言没有敏感内容，所以其他用例的资源名称里不要出现密码或 `SELECT`。
- 新建的数据源只有管理员能用（US-95），公共步骤负责授权（`support/grants.ts`，#492）：同一个管理员会话里，`seedUser()` 建的编辑者可以用 `createSyncedSampleDatasource()` 建的数据源，先后顺序不限。用别的办法建的数据源，用 `grantDatasource()` 授权。
  - 不要为了让用例通过，把数据源改成“所有编辑者可用”：那样默认值错了也看不出来。`grantDatasource()` 会先检查数据源是“只限指定的编辑者”。
  - 要一个**没有**授权的编辑者时，用 `support/access.ts` 的 `createUngranted()`，或者用另一个管理员会话调 `seedUser()`。收紧、放开、撤销用 `setAccess()`。
  - `support/access.ts` 的 `accessFixture()` 建好一个受限数据源、一套已发布的图表和仪表盘，以及有授权、没有授权的编辑者各一个。新加接口时，要授权的加进 `datasource-access.spec.ts` 的 `requiredCalls()`：同一批请求先在撤销后全部被拒，再在重新授权后全部成功。
  - 授权会让数据源的 `version` 加 1，并多一行审计。要比对前后快照、审计行的用例，先授权再取“之前”的状态。
- 新建的图表、仪表盘要给别人看时，明确公开（`support/visibility.ts`，#645），不要依赖新建时的默认范围：
  - 接口建的用 `createPublicChartApi()`、`createPublicDashboardApi()`；别的办法建的（包括页面上建的），把新建接口的响应交给 `openToAll()`。响应已是 `ALL_USERS` 时什么都不发，否则调一次范围接口，`version` 加 1、多一行审计。后面要用版本号的，用它返回的对象。
  - 先公开图表，再建仪表盘。
  - 只有所有者和管理员用的、测默认值的、测受限的，用 `createChartApi()`、`createDashboardApi()` 原样新建。要指定范围时用 `share()`，它总会写一次。
  - `support/visibilityCases.ts`（#648）用同一组检查核对图表、仪表盘、报表：`expectCanRead()`、`expectCannotRead()` 查列表和每个读接口，`expectHiddenInUi()` 查列表页和直链，`oneOfEach()` 三类各建一个只有所有者能看的。新增读接口时加进对应的 `*Resource()`。
- 新建数据源后会异步自动同步一次元数据（Sprint 3 起，`createDatasource` 第 7 条），`sync.status` 会从 `NEVER` 经 `RUNNING` 变成 `SUCCEEDED` / `FAILED`。要比对数据源详情前后快照的用例，先用 `support/datasource.ts` 的 `waitForSyncSettled()` 等这次同步结束再取"之前"的快照，`sync` 留在快照里一起比对。
- 依赖还没合入的接口的用例写成 `test.fixme`，标题写明等哪个 issue。
