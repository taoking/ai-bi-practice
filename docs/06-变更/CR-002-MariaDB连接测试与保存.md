# CR-002 MariaDB 连接测试与保存行为一致

| 项 | 内容 |
|---|---|
| issue | #288（type:cr，P1，v1.1） |
| 提出 | #288 要求核实连接、保存和后续使用，明确支持边界 |
| 起草 | architect，2026-12-19，基于 main `04a4939` |
| 状态 | **已决定**（2026-12-19 产品负责人拒绝方案 A，选择方案 C 转 [CR-003](CR-003-正式支持MariaDB.md) #314，见[关口记录](../07-工作流/关口记录.md)） |
| 结论先看 | 推荐 A，识别到 MariaDB 即明确拒绝接入。保留已有记录和引用，允许管理员修正目标。约 2.5 当量，建议排入下一 Sprint |

## 1. 背景与诉求

[PRD](../03-设计/PRD.md) US-10～12、US-15、US-16 要求保存前检查连接和权限，新建后自动同步。[架构](../03-设计/架构.md) §2.7.1 对 MariaDB 特判，探测到版本标识就跳过会话初始化、时区检查，返回权限未知。管理员确认写入风险后能保存，却无法建立后续查询所需的会话。确认权限风险无法解决数据库兼容性问题。

## 2. 现状核实

本地隔离 Compose 项目使用空元库、当前提交离线构建的后端 JAR 和本机 MariaDB 10.6.27，按 MYSQL 类型、普通账号、UTC 调用 API。下表为实测，接口省略 `/api/datasources` 前缀。

| 操作 | 实际结果 |
|---|---|
| POST /connection-test，UTC 及 Asia/Shanghai | 200，`success=true`，`UNKNOWN`，发现项 `VERSION_UNSUPPORTED` |
| POST 新建，先不确认，再传 `acknowledgeWriteRisk=true` | 422 `DATASOURCE_WRITE_RISK_UNACKNOWLEDGED`，随后 201，初始同步状态 NEVER |
| GET /{id} 等待首次同步 | FAILED，无法设置 `transaction_read_only` |
| GET /{id}/table-preview，指定未同步的表 | 404 `NOT_FOUND`，`resourceType=TABLE`，在元数据检查处结束 |
| POST `/api/datasets/sql/dry-run`，执行 `SELECT 1 AS n` | 502 `DATASOURCE_UNAVAILABLE`，无需先有表元数据即可验证取连接失败 |
| PUT /{id} 重填密码，先不确认再确认 | 同新建的风险错误，确认后 200，version 从 0 升到 1，原同步失败状态保留 |
| 留空密码改名并改到 Asia/Shanghai，再仅改名 | 前者 422 `DATASOURCE_CONNECTION_FAILED`，reason 为 OTHER，后者 200，version 升到 2 |

原因与覆盖范围：

- `ConnectionTester.connectAndRun` 在完整测试时直连，`VERSION()` 或 `@@version_comment` 任一包含 MariaDB（忽略大小写）即提前返回。`MysqlPrivilegeInspector` 给出 UNKNOWN。`DatasourceService.create/update` 重做相同检查，故跳过页面也能确认保存。只改非 UTC 时区走 `checkTimeZone`，不探测版本，直接初始化。
- 连接池的 `SessionInitializingDataSource` 需要 `transaction_read_only`，`ReadOnlySession` 还要设置 `max_execution_time`。在同版本独立容器分别执行 `SET SESSION transaction_read_only=ON` 与 `SET SESSION max_execution_time=10000`，均报 1193 / HY000。实际路径在第一处就失败。已有非空列元数据时，表预览也要走查询连接池，预计同样无法取数（代码推断）。
- 当前 `ConnectionTesterTest`、`MysqlPrivilegeInspectorTest`、`DatasourceServiceTest` 本地共 60 项通过。前两者覆盖提前返回和版本识别，现有成功断言需随决策调整。实测只覆盖上述服务端版本，不能外推所有发行版。

## 3. 方案与推荐

| 方案 | 收益 | 成本、缺点与风险 |
|---|---|---|
| **A 识别后拒绝（推荐）** | 在建立连接时解释原因，防止新增不可用记录，保留现有查询限制 | M，约 2.5 当量。旧客户端要处理新原因值，隐藏版本标识的代理可能漏判 |
| B 暂维持确认保存，手册提示 | S，约 0.25 当量，客户端行为不变 | 仍会误报成功，管理员可能继续创建不可用数据源，无法满足一致性目标 |
| C 正式支持 MariaDB | 可服务明确需要该数据库的用户 | L，超过 3 当量，需另立项评估版本矩阵、驱动、权限、只读与超时、时区、元数据、方言和回归环境。仅跳过变量存在放松查询保护的风险 |

推荐 A。产品已有 MySQL 8.0+ 边界，且已有识别机制。不要把所有 UNKNOWN 或所有 VERSION_UNSUPPORTED 一律拒绝，也不靠版本数字大小推断产品。

## 4. 影响分析与验收草案（方案 A）

### 4.1 契约与行为

建议先单独更新 [OpenAPI](../03-设计/openapi.yaml)、PRD 和架构 §2.7，保留原状态码和响应结构，给 `ConnectionFailureReason` 增加 `MARIADB_UNSUPPORTED`。固定中文提示“暂不支持 MariaDB，请连接 MySQL 8.0 或更高版本”。新增响应枚举会影响穷举匹配，更新生成类型、前端 labels 和发布说明，提醒第三方客户端先兼容未知值。

- [ ] 版本或注释任一命中即在会话初始化前返回失败。测试仍为 200，`success=false`，`failure.reason=MARIADB_UNSUPPORTED`，不返回成功权限结果。前端展示原因，清除旧确认，不给风险确认入口。
- [ ] 新建及修改连接信息（含重填密码）由服务端独立检测，直调、已确认均返回 422 `DATASOURCE_CONNECTION_FAILED`，`details.reason` 同上。不插入、不触发首次同步，更新失败不改变版本、密码、确认记录或连接池。
- [ ] 仅改到非 UTC 时区也先探测版本，同样拒绝 MariaDB，不重做权限检查。正常 MySQL 缺时区表仍报 TIMEZONE_UNSUPPORTED。沿用 10 秒测试预算及现有鉴权、目标保护、密码重填、版本冲突和重名校验顺序。认证失败或探测异常按实际失败分类，避免误判。
- [ ] 保留 PostgreSQL、MySQL 8 的成功、普通 UNKNOWN 可确认、SUPERUSER 禁止等回归。覆盖两种识别字段、混合大小写、编辑复用密码、越权和错误脱敏。隔离复测 §2，另用示例 MySQL 验证同步、表预览与查询成功。

### 4.2 已有数据

无需迁移或批量连库。保留 MYSQL 类型、历史版本文本、权限发现项、确认记录、同步快照和下游引用。详情可依据历史 MariaDB 标识提示管理员重新测试，历史数据不作为新目标的判定依据。只改名称、描述或改回 UTC 仍允许离线保存，不意味着连接可用。已有同步、预览和图表查询保留现有错误路径，不承诺恢复。

管理员可在原 ID 上换成受支持的 MySQL，目标变更须重填密码，成功后手动同步并核对字段、数据集和图表。否则按原引用保护规则清理。不自动删除或改写旧配置。

### 4.3 工作量与排期

| 接受后拆单 | 当量 | 依赖 |
|---|---:|---|
| 设计与契约、兼容性说明 | 0.5 | CR 决策 |
| 后端探测、测试和保存路径、集成测试 | 1 | 契约合入 |
| 前端类型、提示、确认状态与单测 | 0.5 | 契约合入 |
| QA 隔离复测、正常库回归、手册与发布说明 | 0.5 | 前后端完成 |

v1.1 Sprint 1 已通过 G3，建议不改变本轮验收范围。下一 Sprint 预留 2.5 当量，若需插入已满的 Sprint，由统筹者提议移出同等工作量。#288 的 S 仅计本单分析。

## 5. 需产品负责人决定的问题

1. 接受 A、推迟（B）或拒绝本次收紧并另评 C？推荐 A，采用专用失败原因，保留存量记录及离线修改能力。
2. 是否按下一 Sprint 排期？推荐按 §4.3 拆单，决定后由统筹者写入[关口记录](../07-工作流/关口记录.md)。

## 6. 待核实

存量受影响数量未知，升级时由管理员核对。其他 MariaDB 版本、代理隐藏标识及已有元数据下的实际预览响应未实测，不作为支持承诺。
