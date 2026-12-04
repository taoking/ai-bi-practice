# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**Sprint 2 已过 G3（2026-12-04），下一步开 Sprint 3**。Sprint 2 记录见 [docs/05-迭代/Sprint-2.md](docs/05-迭代/Sprint-2.md)（§6 实际、§7 QA 报告、§8 复盘）
- G3 决定：通过；累计 R = 1.0，不砍线；容量保持 10；确认 PRD US-42 新增验收项；分支保护里 `review-gate` 已锁来源为 GitHub Actions（#131 第 1 条，已执行）
- Sprint 2 计划 18.5（后 10.25 / 前 8.25）全部合入并经 QA 验收；#103（PR #122、#132）、#104（PR #133）、#45（PR #109、#130）已关
- 带入 Sprint 3 的小项：#126、#131（剩文档部分）、#85、#89（P2，已累积多条评审建议）、#19（Sprint 3 开工前，architect）、#8、#9
- `contract` 检查（非必过）在 main 上为绿

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 ✅（G3 2026-12-04）；Sprint 3 ⬜ |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步：Sprint 3
章程规定每个 Sprint 一个主会话，Sprint 3 在新会话里做。
1. 看 #131 评论里有没有记"锁定来源后 review-gate 在 PR #135 上正常变绿"。没有的话在下一个 PR 上确认；变不了绿就把分支保护里 `review-gate` 的 `app_id` 改回 null 并记进 #131。
2. 写 Sprint 3 计划（`docs/05-迭代/Sprint-3.md`，参照 Sprint-2.md 结构）：依据《取舍与版本方案》§4.1 Sprint 3 行和 PRD 标 Sprint 3 的故事，加上 Sprint-2.md §2.1 移过来的条目；容量 10 / agent。开 issue 前先看 Sprint-2.md §6.5 的待落项：
   - `DataType` 移到 `common.type`：单独开小 issue，放 Sprint 3 开头（PR #133 评审）。
   - `SpecValidator` issue 的验收标准加 `spec-samples/invalid/` 新样例（PR #133 评审）。
   - #19 在 Sprint 3 开工前由 architect 做。
3. Sprint 3 开工时把 CI 的 `CONTRACT_SPRINT` 改成 3。

## 未决与遗留
- **#89**（后端 P2）已累积多条评审建议：MariaDB `@@version_comment`、MySQL 错误原文带客户端 IP、cause 链工具方法、PG NaN/Infinity 与超范围年份、PG DATE 截断在 Pacific/Apia 偏移、负偏移时区用例。#85、#126（P2）也未做。
- GitHub 偶有延迟：加标签后 review-gate 运行晚几分钟才创建（期间显示红），或 PR 一个检查都不触发（关闭再重开）。先等，再 `gh run rerun`，不要推空提交（会让评审失效）。
- 用量上限经常打断 agent：续做前先看 worktree 有没有未提交的改动；worktree 被清掉且分支没有提交时直接重派。

## 待办
- ✅ 越权测试已进 PRD §2.3 和章程 §6 DoD（#14）。
- ✅ 契约扩展字段确为 `x-roles` / `x-owner-check`，与 reviewer.md 一致。
- #15 Maven Wrapper：已随 #23 完成。

## 备注
- 本机开着一套演示环境（compose 项目 `aibi`，`http://localhost:18100`，配置在仓库根 `.env`，已被 .gitignore 忽略）。不用时 `docker compose stop`；**不要** `down -v`。
- **review-gate 合并注意**：每个事件类型是独立的检查套件，只要有一个红色运行残留，分支保护就会拒绝合并。#55 合入后不再监听评审事件。在那之前开的 PR 如果还没合并 main，可能残留评审事件触发的红色运行，合并前用 `gh pr checks <号>` 确认，必要时 `gh run rerun <id>`。**合并后要确认 PR 状态是 MERGED，再清理 worktree、派下游任务**。
- 本机网络慢：Docker Hub、npm 偶尔超时，Testcontainers 首次拉镜像可能超过 2 分钟；镜像都在本地时用 `--pull never`。
- 已改用公开仓库 `taoking/ai-bi-practice`，`main` 开了分支保护（含管理员）：必过检查 docs / backend / frontend / e2e（Sprint 3 起，#137）/ review-gate，禁止 force push。
- 同一账号不能 approve 自己的 PR，评审结论看 PR 评论里的 `VERDICT:` 行和 `review:pass` 标签；`review-gate` 检查把它变成了硬关卡。
- 立项阶段已用 PR #1 端到端验证：review-gate 拦截未评审合并 → 评审 PASS 后放行 → 新提交自动撤销 → 复审 → 合并。
- 本会话 agent 上下文经验：同一 PR 多轮修订续用同一 agent；新一批工作新开 agent（单个 agent 到 30 万 token 左右就该换）。
- 旧私有仓库已删除（#2 已关）。合并一律 `--author-email <noreply>`，见 CLAUDE.md。
- 提交作者统一用 GitHub noreply 邮箱（本仓库 git config 已设置）。
- `/agents` 向导已被 Claude Code 移除；验证项目 agent 是否加载：在本目录新会话里问"列出你可用的 subagent 类型"。

