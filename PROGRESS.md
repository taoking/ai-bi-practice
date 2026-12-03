# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**D Sprint 2 进行中（2026-12-03 开工）**：查询链路（PG + MySQL）+ 表格 / 柱 / 折线 / 指标卡渲染。计划见 [docs/05-迭代/Sprint-2.md](docs/05-迭代/Sprint-2.md)，计划 issue #91
- 计划当量：后端 10.25（#92～#97）、前端 8.25（#98～#102）；QA #103；回写 #104
- 产品决定（2026-12-03）：Sprint 2 不计 AC-01；规格 → IR 校验移到 Sprint 3 与 CH-03 后端校验合并（[关口记录](docs/07-工作流/关口记录.md)）
- 第一批：统筹者 #37 契约差异检查、#45；开发 #92（后端）、#99（前端）
- 设计以 main 上 `docs/03-设计/`、`docs/04-决策/` 为准（ADR-001～007）
- 其他未关 issue：#85、#89（P2，后端余力再做）、#19（Sprint 3 前，architect）、#8、#9（P2）

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 🔄（2026-12-03 开工） |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步
按 [Sprint-2.md](docs/05-迭代/Sprint-2.md) §4 的顺序推进：
1. 统筹者第一批：#37 契约差异检查（先改 ADR-001 锁 oasdiff 版本，再写 `scripts/contract_scope.py`，CI `env` 新增 `CONTRACT_SPRINT=2`、`CONTRACT_CUT_TIER=0`）；#45 余项。此后每个 Sprint 开始时改 `CONTRACT_SPRINT`。
2. 后端串行线 #92 → #94 →（#93）→ #95 → #96 → #97；前端 #99 → #100 → #101，#102、#98 穿插。
3. 每个 PR 合入时把回写点记进 #104。
4. 派活沿用 Sprint 1 做法：每个开发 issue 新开 agent；评审 agent 约 20 万 token 换；任务说明写"每完成一块就提交并推送"；合并后确认 MERGED 再清理和派下游。

## 待办
- ✅ 越权测试已进 PRD §2.3 和章程 §6 DoD（#14）。
- ✅ 契约扩展字段确为 `x-roles` / `x-owner-check`，与 reviewer.md 一致。
- #15 Maven Wrapper：已随 #23 完成。

## 备注
- 本机开着一套演示环境（compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`，已被 .gitignore 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- **review-gate 合并注意**：每个事件类型是独立的检查套件，只要有一个红色运行残留，分支保护就会拒绝合并。#55 合入后不再监听评审事件。在那之前开的 PR 如果还没合并 main，可能残留评审事件触发的红色运行，合并前用 `gh pr checks <号>` 确认，必要时 `gh run rerun <id>`。**合并后要确认 PR 状态是 MERGED，再清理 worktree、派下游任务**。
- 本机网络慢：Docker Hub、npm 偶尔超时，Testcontainers 首次拉镜像可能超过 2 分钟；镜像都在本地时用 `--pull never`。
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 本会话 agent 上下文经验：同一 PR 多轮修订续用同一 agent；新一批工作新开 agent（单个 agent 到 30 万 token 左右就该换）。
- 旧私有仓库已删除（#2 已关）。合并一律 `--author-email <noreply>`，见 CLAUDE.md。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。

