# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.1 Sprint 2 进行中**（计划 [v1.1-Sprint-2.md](docs/05-迭代/v1.1-Sprint-2.md)，#318，纳入 CR-003 #314 与 CR-004 #315，合计 14.5 当量 / 15 张子单）。v1.1 Sprint 1 已于 2026-12-19 通过 G3，12 月 19 日审查修复 15 个 PR 已全部合入；v1.0 已发布（G4 2026-12-07）；CR-001「内置演示数据」已完成（2026-12-08）。
- **规则文件直推**（2026-12-14）：`CLAUDE.md`、`.claude/`、章程、`docs/07-工作流/` 由统筹者直接提交到 main，不走 PR。`.claude/settings.json` 仍禁止 agent 执行 `git push origin main`，所以由产品负责人在会话里执行 `! git push origin main`。推之前先看 `git log origin/main..main`。
- **CR-001**：`scripts/seed_demo.py` 通过 REST API 一键建立演示数据：4 个用户、2 个数据源、5 个数据集、22 张图表、3 个仪表盘、9 个全局筛选器。可以重复执行、中断后补齐，`--purge --yes` 只清理清单内的资源。说明见[用户手册](docs/08-用户手册.md) §10，变更单见 [CR-001](docs/06-变更/CR-001-演示数据.md)（PR #226），PRD 为 US-92。拆成 4 单：#227 / PR #231、#228 / PR #233、#229 / PR #232、#230 / PR #236，设计回写为 PR #234。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）已按 main 重建，并灌入了演示数据（36 项，3 个仪表盘 23 张图全部能渲染）。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`，管理员账号不变。不用时 `docker compose stop`，**不要** `down -v`。
- **本机镜像**（2026-12-18）：只保留开发镜像 `aibi-backend:latest`、`aibi-frontend:latest` 及依赖。已删除 44 个闲置镜像（含 v1.0.0 本地镜像），开发卷保留。发布验证后清掉临时镜像，E2E 自动清理已合入（PR #264）。
- **工作流调整**（#239 / PR #240、#241 / PR #242，2026-12-09）：按 2026-12-08 用量报告压上下文。后端 issue 一个 PR 只碰一个模块，开发中只跑相关测试；复审只看上轮之后的增量（第 2 轮续用 reviewer，第 3 轮起或上下文很长时新开，不跨 PR 续用）；qa 只读失败摘要；**主会话每合完 2 个 PR，写好本文件后停下来，提示产品负责人 `/clear`**。细则见 CLAUDE.md 与各 agent 定义。
- **12 月 19 日审查修复**（Sprint 1 验收之后）：#296 将仪表盘追加改为一次性保存回跳，#300 修复会话恢复重试与路由标题，#303 补编辑器交互测试。#305 统一登录与设置密码的字节上限，#306 验证失败计数、限流并把健康检查移到集成阶段。#307 补图表保存与回读精度，#308 避免 MySQL 重复读取小数。#298 补 main 提交邮箱审计、收紧 Compose 默认许可，#311 防止业务模块规则空跑。
- **连接行为**：#301 给连接池设置有限读超时，单次阻塞读取有界，不保证总执行时间等于读超时。#312 同步目标限制说明和提示。#310 对解析地址复查，连接测试与地址解析共享等待预算。DNS 结果仍可能变化，部署侧需要网络隔离。
- **CR-002 / CR-003 / CR-004 关口结论（2026-12-19，详见[关口记录](docs/07-工作流/关口记录.md)）**：
  - **CR-002（#288 已关闭）**：产品负责人拒绝“识别后拒绝 MariaDB”，决定立项评估正式支持并立即推进。
  - **CR-003（#314，PR #317 已合入；子单 #325～#333）**：[CR-003](docs/06-变更/CR-003-正式支持MariaDB.md) 已接受，选定 **1A+2A+3A+M1、T3+E1**（独立 `MARIADB` + `mariadb-java-client 3.5.11` + 兼容 `10.6+` / CI 锁 `mariadb:11.4.14` + `type` 不可改并用 `VENDOR_MISMATCH` 引导存量重建 + T3 受控 TLS 回退 + `sample-mariadb` 仅入 E2E/profile），共 **12.5 当量（9 单）**。开工前已核实 `SslMode`、Builder 属性与 `MariaDBContainer` 类名（见 Sprint 2 计划 §2）。
  - **CR-004（#315，PR #316 已合入；子单 #319～#324）**：[CR-004](docs/06-变更/CR-004-SQL查询日志范围.md) 已接受，选定 **方案 A + 跨模块透传 `chartId`/`dashboardId` + 无盐 16 位 `sqlSha256`**（9 出口移除 `sql=` 原文、清除 `SqlGuard` 解析 cause、收紧含 SQL 原文 `toString()` 含 `InferredSql`/`DatasetResponse`、补 `DatasetPreviewIT`/DEBUG 不泄露回归），共 **2.0 当量（6 单）**。
- **保留项**：独立评审身份和管理员保护需另行配置；其余暂缓评估项见本地 `审查评估-20261219.md`。
- **核对结论**：现有契约的最大 `x-sprint` 为 4，不按 v1.1 小迭代重置。SQLState 自引用判断影响日志，已补用例。宽矮容器的 8 组 Chromium 饼图、环图验证均未复现裁切。字段列表与表预览对 NUL 的不同响应已有契约约定。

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
| F | 变更与演进 | 🔄 CR-001 ✅；v1.1 Sprint 1 G3 ✅ + 审查修复 15 PR ✅；**v1.1 Sprint 2 进行中**（CR-003 #314 + CR-004 #315，计划 #318） |

## 下一步
1. 合入 #318（Sprint 2 计划 PR）与 #319（CR-004 PRD/架构文档 PR）。
2. #319 合入后并行启动 #325（CR-003 契约与设计先行 + 前端 3 处穷举 Record 最小同步）与 #320（CR-004 `dataset` 先行解耦）。
3. 按 [v1.1-Sprint-2.md](docs/05-迭代/v1.1-Sprint-2.md) §4 顺序推进，完成后由 #333 做全量 E2E 回归并进入 G3 验收，再统一决定 G4 发布。

## 未决与遗留
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md` 和本地会话报告（未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（2026-12-14 起不对管理员生效，只为规则文件直推；其余禁止 `--admin` 合并）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate` / `commit-emails`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
