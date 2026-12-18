# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**F 变更与演进 · v1.1 Sprint 1**（2026-12-14 开工，计划 [v1.1-Sprint-1.md](docs/05-迭代/v1.1-Sprint-1.md)，#244）。v1.0 已发布（G4 2026-12-07）。CR-001「内置演示数据」已完成（2026-12-08）。
- **规则文件直推**（2026-12-14）：`CLAUDE.md`、`.claude/`、章程、`docs/07-工作流/` 由统筹者直接提交到 main，不走 PR。`.claude/settings.json` 仍禁止 agent 执行 `git push origin main`，所以由产品负责人在会话里执行 `! git push origin main`。推之前先看 `git log origin/main..main`。
- **CR-001**：`scripts/seed_demo.py` 通过 REST API 一键建立演示数据：4 个用户、2 个数据源、5 个数据集、22 张图表、3 个仪表盘、9 个全局筛选器。可以重复执行、中断后补齐，`--purge --yes` 只清理清单内的资源。说明见[用户手册](docs/08-用户手册.md) §10，变更单见 [CR-001](docs/06-变更/CR-001-演示数据.md)（PR #226），PRD 为 US-92。拆成 4 单：#227 / PR #231、#228 / PR #233、#229 / PR #232、#230 / PR #236，设计回写为 PR #234。
- **演示环境**：本机 `aibi`（`http://localhost:18100`）已按 main 重建，并灌入了演示数据（36 项，3 个仪表盘 23 张图全部能渲染）。演示用户的密码在本机 `.env` 的 `DEMO_USER_PASSWORD`，管理员账号不变。不用时 `docker compose stop`，**不要** `down -v`。
- **本机镜像**（2026-12-18）：只保留开发镜像 `aibi-backend:latest`、`aibi-frontend:latest` 及依赖。已删除 44 个闲置镜像（含 v1.0.0 本地镜像），开发卷保留。发布验证后清掉临时镜像，E2E 自动清理已合入（PR #264）。
- **工作流调整**（#239 / PR #240、#241 / PR #242，2026-12-09）：按 2026-12-08 用量报告压上下文。后端 issue 一个 PR 只碰一个模块，开发中只跑相关测试；复审只看上轮之后的增量（第 2 轮续用 reviewer，第 3 轮起或上下文很长时新开，不跨 PR 续用）；qa 只读失败摘要；**主会话每合完 2 个 PR，写好本文件后停下来，提示产品负责人 `/clear`**。细则见 CLAUDE.md 与各 agent 定义。
- **v1.1 Sprint 1**：Milestone `v1.1` 的 11 项已纳入计划，#89 拆成 #245～#251、#256（见计划 §2.1），另有 #257（设计回写）、#258（Sprint 末回归）。计划当量 11.75（后端 8.75、前端 3.0）。
  - 已合并：PR #252（计划 #244）、#253（#235 seed_demo）、#259（#237 前端测试偶发失败）、#254（#85 后端脱敏集成测试）、#255（#245 契约与时区边界）、#264（#262 E2E 临时镜像清理）。
  - #246 已核实由 PR #163 完成，已关闭并勾选 #89。前端本地提示与后端模拟分开断言，typecheck 与 38 项测试通过。
  - 第四批：PR #266（#260，三个弹窗测试隔离 ElMessage 计时器）已合并。PR #265（#247）首审发现 MariaDB 在版本识别前可能因 MySQL 专用设置失败，返工后复审通过，已合并。单测 1410 项、集成测试 792 项通过。MariaDB 10.6.27 实连验证 UTC 和 Asia/Shanghai，11.4 仅模拟。
  - 第五批：#267（#155，必过 CI 缺少工程文件时失败）、#268（#216，饼图标签保留原文，HTML 提示框继续转义）均已合并。#250 开发完成，PR #269 待评审，单测 1414 项、集成测试 792 项通过。
  - PR #263 的前两版 CI 分别在 E2E 和后端下载 Maven 时失败。第二版已补回 #256 并通过复审。第五批交接提交后须另开 reviewer 增量复审，检查最新 CI，优先合入，避免交接长期滞后。
  - 开工决定：#131 只改文档（review-gate 早已绑定来源）；#8 跑绿后加入必过检查；#9 只警告。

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
| F | 变更与演进 | 🔄 CR-001 演示数据 ✅（2026-12-08）；v1.1 Sprint 1 进行中（2026-12-14 起） |

## 下一步
1. 先核对 `git log origin/main..main` 和 GitHub 看板。若主分支的进度记录尚未更新，以 PR #263 的 PROGRESS.md 为准。
2. 统筹者为每项新任务创建独立上下文（`fork_turns="none"`），只提供任务所需资料。先复审 #263，再评审 #269。后端按 #250（提取异常链遍历）→ #256（评估 JSON 小数精度）→ #249 → #248 推进。#250、#256 涉及共享代码，各自单独进行。前端 #217 的依赖已解除。前端线完成且名额空出后再并行 #251。
3. 计划 §4 图里 #251 借调要注明"名额空出时"（PR #252 第 2 轮建议），下次改计划时顺手改。
4. 按计划 §4 的顺序推进 v1.1 Sprint 1。每合完 2 个 PR 停下来 `/clear`。
5. 新需求一律按章程 §9 走：先开 `type:cr` issue，architect 写变更单，reviewer 评审，CR 关口拍板，再拆单。

## 未决与遗留
- **#89**（后端 P2，Milestone `v1.1`）：数据源四项已由 #265 完成。待处理异常链遍历、PG NaN/Infinity 与超范围年份、PG DATE 截断 Pacific/Apia 偏移、负偏移时区用例、Jackson `USE_BIG_DECIMAL_FOR_FLOATS`、`SpecToIr` `fieldsById()` O(1)、`previewSourceTable` 注解校验。
- **其余 P2 小项**（均在 Milestone `v1.1`，另有 `#217` 饼图半径按容器宽度切换）：`#131`（review-gate 文档部分）、`#126`（`test_check_spec_samples.py` 等收尾）、`#9`、`#8`。
- **GitHub Actions 偶有延迟**：加标签后 review-gate 运行可能晚几分钟创建，或 PR 漏触发检查；先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- **本机未跟踪文件**：仓库根有历史审查笔记 `plan.md` 和本地会话报告（未入库），提交时请按目录精确 `git add`，避免误提交。

## 备注
- 本机演示环境：compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`（已被 `.gitignore` 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- 本机网络慢：Docker Hub、npm 偶尔超时，镜像都在本地时 E2E 用 `E2E_PULL=never`。
- 公开仓库 `taoking/ai-bi-practice`，`main` 分支保护（2026-12-14 起不对管理员生效，只为规则文件直推；其余禁止 `--admin` 合并）：必过检查 `docs` / `backend` / `frontend` / `e2e` / `review-gate`（来源锁 GitHub Actions `15368`），禁止 force push。
- 合并一律 `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`，合并后确认 `MERGED` 再清 worktree 与派下游。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
