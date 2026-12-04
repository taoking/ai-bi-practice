# 进度

新会话接手：在本目录启动，先读本文件和 [CLAUDE.md](CLAUDE.md)，再 `gh issue list` / `gh pr list` 看看板。

## 当前状态
- 阶段：**Sprint 3 进行中**（2026-12-04 开工）。计划见 [docs/05-迭代/Sprint-3.md](docs/05-迭代/Sprint-3.md)（#136，PR #151 已合并）；Sprint 2 记录见 [Sprint-2.md](docs/05-迭代/Sprint-2.md)
- 计划当量 18.25（后 9.5 / 前 8.75），容量 10 / agent，无超量；issue #136～#150 已开
- 已合并：#151 计划、#152 CI、#153（#138）、#154（#19）、#156（#144）、#157（#142 样例）、#158 / #160 / #163（#126、#89 小项）、#159（#139）、#162（#145）
- 进行中：#140（PR #161，backend-dev 补表预览）；#146（frontend-dev）。下一步后端 #141，前端 #147
- 判断 agent 是否已停：看对应远端分支和 `git worktree list` 里 worktree 的最后改动时间；用量上限打断后用 SendMessage 续做，不重派
- #131 第 1 条已验证（PR #135 上 review-gate 来源 15368，PASS 后变绿）；剩文档部分
- 带着的小项：#126、#131（文档）、#85、#89、#8、#9

## 阶段进度
| 阶段 | 内容 | 状态 |
|---|---|---|
| A 立项 | 章程、CLAUDE.md、5 个 agent 定义、settings、PR/issue 模板、CI 骨架、GitHub 仓库、标签 | ✅ 2026-11-30（CI 绿；三个 issue 模板已被识别；仓库公开 + 分支保护 + review-gate） |
| B 方案探索 | 全量功能清单、方案选项对比、取舍与版本方案 + 评审意见 | ✅ 2026-11-30（PR #7，评审三轮：必须 3 → 2 → 0） |
| G1 | 取舍定版本 | ✅ 2026-11-30（10 题全选推荐：标准版 + 砍线，上限 6 个 Sprint） |
| C 设计 | PRD、架构、数据模型、openapi.yaml、ADR | ✅ 2026-11-30（PR #13 评审 4 轮；PR #18 评审 2 轮） |
| G2 | 设计评审 | ✅ 2026-11-30（通过，遗留 #19） |
| D Sprint | 见 docs/05-迭代/ | Sprint 1 ✅（G3 2026-12-02）；Sprint 2 ✅（G3 2026-12-04）；Sprint 3 🔄（2026-12-04 开工） |
| G4 / E | 发布 v1.0 | ⬜ |
| F | 变更与演进 | ⬜ |

## 下一步：Sprint 3
顺序见 Sprint-3.md §4。
1. #161 补完表预览 → 评审 → 合入；后端接着 #141 → #142 → #143。
2. 前端 #146 → #147 → #148；联调按 Sprint-3.md §3.2 顺延到下一单。
3. QA #149：按 Sprint-3.md §4，同步与表预览部分在 #139、#140、#144 都合入后开始。#139（PR #159）、#144（PR #156）已合入，只差 #140 的表预览（PR #161）。
4. 各 PR 点名的设计回写点继续记成 #150 的评论；#126 还剩统筹者的脚本单测（见 #126 评论）；#155 有空做。

## 未决与遗留
- **#89**（后端 P2）已累积多条评审建议：MariaDB `@@version_comment`、MySQL 错误原文带客户端 IP、cause 链工具方法、PG NaN/Infinity 与超范围年份、PG DATE 截断在 Pacific/Apia 偏移、负偏移时区用例；第 2 条前端文案已随 PR #163 完成。#85（P2）未做；#126 只剩统筹者的脚本单测（见 #126 评论）。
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

