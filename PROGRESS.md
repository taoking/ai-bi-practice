# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进**。v1.0 已发布（G4 2026-12-07）。CR-001「内置演示数据」已完成（2026-12-08）。
- **CR-001**：`scripts/seed_demo.py` 通过 REST API 一键建立演示数据：4 个用户、2 个数据源、5 个数据集、22 张图表、3 个仪表盘、9 个全局筛选器。可以重复执行、中断后补齐，`--purge --yes` 只清理清单内的资源。说明见[用户手册](docs/08-用户手册.md) §10，变更单见 [CR-001](docs/06-变更/CR-001-演示数据.md)（PR #226），PRD 为 US-92。拆成 4 单：#227 / PR #231、#228 / PR #233、#229 / PR #232、#230 / PR #236，设计回写为 PR #234。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）已按 main 重建，并灌入了演示数据（36 项，3 个仪表盘 23 张图全部能渲染）。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`，管理员账号不变。不用时 `docker compose stop`，**不要** `down -v`。
- **本机镜像**：`aibi-backend:v1.0.0`、`aibi-frontend:v1.0.0`，构建自 `c39396f`。
- **工作流调整**（#239 / PR #240、#241 / PR #242，2026-12-09）：按 2026-12-08 用量报告压上下文。后端 issue 一个 PR 只碰一个模块，开发中只跑相关测试；复审只看上轮之后的增量（第 2 轮续用 reviewer，第 3 轮起或上下文很长时新开，不跨 PR 续用）；qa 只读失败摘要；**主会话每合完 2 个 PR，写好本文件后停下来，提示产品负责人 `/clear`**。细则见 CLAUDE.md 与各 agent 定义。
- **v1.1 待办**（Milestone `v1.1`，共 11 项）：
  - P2 遗留：`#155`、`#131`、`#126`、`#9`、`#8`、`#89`、`#85`、`#216`、`#217`；
  - CR-001 评审带出：`#235`（seed_demo 删除映射写全、列举固定排序）；
  - CI 偶发失败：`#237`（`DatasourceFormView.spec` 收尾时报 Unhandled Rejection）。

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
| F | 变更与演进 | 🔄 CR-001 演示数据 ✅（2026-12-08） |

## 下一步
0. 本会话（2026-12-09）合完 PR #240、#242 后按新规则 `/clear`。本记录 PR 的评审行在下次记录时补进调度日志。
1. 产品负责人决定 v1.1 怎么排：开 v1.1 Sprint 1，消化 Milestone `v1.1` 的 11 项；或者先提新的变更（CR-002）。
2. 新需求一律按章程 §9 走：先开 `type:cr` issue，architect 写变更单，reviewer 评审，CR 关口拍板，再拆单。
3. #237 会让 CI 偶发变红，排期时优先处理。遇到时先 `gh run rerun <id> --failed`，不要推空提交。

## 未决与遗留
- **#89**（后端 P2，Milestone `v1.1`）：累计评审建议含 MariaDB `@@version_comment`、MySQL 错误原文清洗客户端 IP、PG NaN/Infinity 与超范围年份、PG DATE 截断 Pacific/Apia 偏移、负偏移时区用例、Jackson `USE_BIG_DECIMAL_FOR_FLOATS`、`SpecToIr` `fieldsById()` O(1)、`listSourceColumns` / `previewSourceTable` 注解校验与单语句 `LEFT JOIN`。
- **其余 P2 小项**（均在 Milestone `v1.1`，另有 `#216` 饼图标签 HTML 转义、`#217` 饼图半径按容器宽度切换）：`#155`（CI 缺工程文件应失败）、`#131`（review-gate 文档部分）、`#126`（`test_check_spec_samples.py` 等收尾）、`#85`（`LogSafeExceptions` 脱敏单测）、`#9`、`#8`。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md`（未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（含管理员）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
