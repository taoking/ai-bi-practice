# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.3 Sprint 1 开发中**。CR-006（图表联动 + 透视表，#427）2026-12-23 接受，14.5 当量、16 张子单，Milestone `v1.3`，计划见 [v1.3 Sprint 1](docs/05-迭代/v1.3-Sprint-1.md)，决定见[关口记录](docs/07-工作流/关口记录.md)。已合并子单 8 / 16。
- **v1.2.0 于 2026-12-23 发布**（提交 `cdf229e`，tag + [GitHub Release](https://github.com/taoking/ai-bi-practice/releases/tag/v1.2.0)，不推镜像）：审计日志、查看 SQL（CR-005 #352）和 SQL 数据集报错脱敏（#355）。#352 和 Milestone `v1.2` 已关闭。内容见 [CHANGELOG](CHANGELOG.md)，过程、整体评审和发布验证见 [v1.2 Sprint 1](docs/05-迭代/v1.2-Sprint-1.md) §6 和附录，G3、G4 决定见[关口记录](docs/07-工作流/关口记录.md)。
- **规则刚调整**（2026-12-22～23，#395、#401、#418、#431）：会话只看上下文，每合完一个 PR 或做完一个批次查一次，不到 32 万 token 就继续下一批，达到就不再派新子进程，做完预计 3 万以内的活后收尾，总量尽量不超过 35 万；涉及行为、安全、测试缺口的 `[建议]` 当场修；文档类 PR 送审前自查；G3 前加 Sprint 整体评审。细则见 [CLAUDE.md](CLAUDE.md)，决定见[关口记录](docs/07-工作流/关口记录.md)。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）2026-12-23 升到 v1.2.0，45 组图表结果和 12 张业务表前后一致。升级前的元数据库和 `.env`（含 `BI_ENCRYPTION_KEY`）备份在仓库外的 `../backups/aibi-20261223-pre-v1.2.0/`，已验证可恢复；v1.1.0 升级前的备份 `aibi-20261222-pre-v1.1.0/` 也还在。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`；演示数据由 `scripts/seed_demo.py` 建立，见[用户手册](docs/08-用户手册.md) §10。

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 ✅（G3 2026-12-04）；Sprint 3 ✅（G3 2026-12-06）；Sprint 4 ✅（G3 2026-12-07） |
| G4 / E | 发布 v1.0 | ✅ 2026-12-07（tag `v1.0.0` + GitHub Release，不推镜像） |
| F | 变更与演进 | 🔄 CR-001 ✅；v1.1 Sprint 1、Sprint 2 G3 ✅；v1.1.0 已发布 ✅ 2026-12-22；v1.2 Sprint 1 G3 ✅、v1.2.0 已发布 ✅ 2026-12-23；CR-006 ✅ 已接受，v1.3 Sprint 1 🔄 |

## 下一步
1. **第 1 批 ✅ 全部合并**：#434 / PR #450（`9dbfe6c`，含 #380 的契约和 PRD 口径），#413 / PR #447（Maven 下载失败最多试 12 次；`e2e` 构建镜像没有缓存发行包，限流更久时仍会失败，再出现时看日志里的状态码）。
   **第 2 批 ✅ 全部合并**：#380 / PR #453、#435 / PR #455、#436 / PR #457（`4d69031`），#416 / PR #452、#386 / PR #454、#442 / PR #456（`d2665ed`）。
   **第 3 批进行中**，两条线各自串行，派单前先读 issue 评论里的提醒：
   - 后端：**#437 / PR #461 第 1 轮打回，返工中**（分支 `feat/437-pivot-exec`，worktree `.claude/worktrees/agent-a22415e7e760af732`）→ #438。
   - 前端：**#439 / PR #460 第 1 轮打回，返工中**（分支 `feat/439-pivot-type`，worktree `.claude/worktrees/agent-a45d8ca0b44004fec`）→ #440（#438 合并后才能合并）。
   - 本进度分支 `docs/v1.3-batch-3-progress`（worktree `.claude/worktrees/session-stop-rule`）：随第 3 批最后一起开 PR 送审。改到迭代计划或手册时，标题要关联 issue（用 `(#427)`），不能用 `(no issue)`。
2. **安全升级（不计入 Sprint 当量）**：
   - #429 / PR #432 ✅ 已合并：Spring Boot 4.1.4、Tomcat 11.0.30、PostgreSQL 驱动 42.7.15。影响 v1.2.0 的 26 条 Tomcat 和 18 条 Spring 公告都判为不影响本项目。
   - #449：Jackson 3.1.9 受 CVE-2026-142547（medium）影响。产品负责人定**等下一个带 3.1.10 的 Spring Boot 4.1.x**，不单独指定版本；v1.3.0 的 G4 前查一次，还没有就写进已知限制。
   - #448 核对完：v1.2.0 的 PostgreSQL 驱动 8 个 CVE，按仓库自带的配置都不影响本项目（自己在 `BI_DB_URL` 写过 `ssl=require` 之类值的除外，见下）；另有 3 条没有 CVE 编号的公告影响数据源连接，要控制数据源服务器或网络才能触发，后果是多占后端 CPU。`main` 已带修复版。
   - 产品负责人 2026-12-23 定：**不发 v1.2.1**，随 v1.3.0 修。
   - v1.3.0 升级说明要写明：自己在 `BI_DB_URL` 写过 `ssl=require` 之类值的部署，v1.2.0 及更早版本实际没有强制 TLS，也不校验证书（CVE-2026-134845）；驱动 42.7.15 起 `ssl` 只接受 `true`、`false` 或空值，写其他值的升级后会连不上元数据库。两种情况都改用 `sslmode=verify-full`。
3. 第 3 批全部合并后派第 4 批：#441、#443（#441 合并后 #443 才能合并）；第 5 批 #444 → #445。**透视表不砍**（产品负责人 2026-12-23 定，接受整体任务大一些）。关口 6C（逐级小计改为默认关）看两次实测：#437 的完整取数、#444 含页面的耗时，任一处 P95 达不到 2 秒就启用。
4. 顺带小事：`recordBestEffort` 的 Javadoc 补 3 秒上限（PR #422 评审建议，后移）。它在 `backend/src/main/java/org/aibi/common/audit/AuditRecorder.java`，下次改 `common` 模块时做。
5. 带进度的 PR 的评审发生在提交之后，评审行容易漏记，合并后按 GitHub 评审记录补到调度日志。
6. 派后端单时，按包过滤单测写 `-Dtest='org/aibi/<模块>/**/*Test,!*IT'`，原因见 `backend-dev.md`。

## 统筹者代做的决策（待向产品负责人报告）
产品负责人 2026-12-23 授权统筹者在本次会话决定全部事项，会话结束交接时报告；决定不了的列在“待产品负责人决定”。
- 点折线的线段中间或面积也算点中最近的 X 轴分类，比 CR 写的“数据点”宽：接受（评审在浏览器里没有点出错值）。
- 汇总表每个可点单元格各是一个 Tab 停靠点（最多约 300 个）：第一版接受，不做方向键导航。
- 联动停用的图保持 ECharts 默认手型，不另外处理（写进 #443）。
- 后端 `ResultColumn` 返回 null 与契约不一致：另开 #458（P2），不计入 v1.3 当量。
- MariaDB 长文本排序只看前 1024 字节，透视表会静默显示错的值或缺格子：#437 里定为 MariaDB 上维度值超过 256 个字符就报错，不看是否真的冲突（会误报，但不会给错的结果）；PG、MySQL 不受影响；不改数据库会话参数。
- SQL 数据集带 `LIMIT`、又没有唯一确定顺序的 `ORDER BY` 时，透视表小计可能对不上格子，且不一定报错：不解决，写进《架构》（#437）和手册（#444）。
- 长文本维度报错用单独的提示语，并补进契约 `QueryFailedDetails` 的说明（#437 评审定下提示语后另提契约 PR）。
- 透视表里两个不同分组显示成同一个值时，由后端按编号查出来并报错（在 #437 的 PR 里加），不只靠前端：前端没有编号，两组没有共同的列又没有总计可对照时会静默合并成一行。
- 关口 6C 的第一次实测（#437，完整取数，不含 HTTP）最慢 P95 267 ms，不启用；#444 再测含页面的耗时。

待产品负责人决定：（暂无）

## 未决与遗留
- **#411（P2，无 Milestone）**：部分并发集成测试用公共线程池，CPU 少时有失败隐患；CI 的 `backend` 没设超时。来自 PR #409。
- **#423（P2，无 Milestone）**：元数据库连接没有设 `socketTimeout`，数据库整体失联时请求可能一直占着连接。旧问题，读配置得出，未实测。来自 PR #422。
- **#430（P2，无 Milestone）**：MySQL、MariaDB 上带系列的图表可能把大小写不同的同一分组画成两类。未在页面复现。来自 PR #428。
- **#458（P2，无 Milestone）**：`ResultColumn` 的 `timeGrain`、`aggregation` 没有值时返回 null，契约只允许省略。来自 PR #456。
- **待核实**：#355 的开发 agent 报告，PG 的 SQL 数据集里不加引号写 `FROM sample.xxx` 会被判解析失败，加双引号正常，推测与解析器关键字有关。未查证，确认是缺陷再开 issue。
- **旧版本回退**：v1.1.0 后端能在已执行 V8 的库上启动（PR #384 实测，只测了后端 jar 加一次性 PostgreSQL，元数据库用超级用户账号，没有测 compose 和前端）。
- **暂缓评估项**：独立评审身份、管理员保护需另行配置（现在评审与开发共用一个 GitHub 账号）；其余暂缓项见本地 `审查评估-20261219.md`“需要决策或暂缓的事项”。
- **以设计文档为准**：`docs/03-设计/` 比 CR-005 正文新，两者不同时以前者为准，差异列在 PR #379 描述里。例如仪表盘查看 SQL 要传全部有值的筛选器，`ignoredFilterIds` 不触发重拉。
- **GitHub Actions 起不来**：全部工作流 `startup_failure`、0 秒时，先看运行网页上的提示。2026-12-23 遇到过一次，原因是账号邮箱要重新验证，产品负责人验证后关闭再重新打开 PR 就恢复了，不用推新提交。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`、`审查评估-20261219.md` 和本地会话报告 `session-report-20261208-1424.html`（均未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（对管理员未生效，靠规则约束：不直推、不用 `--admin`）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate` / `commit-emails`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
