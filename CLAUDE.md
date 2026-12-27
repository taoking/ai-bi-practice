# CLAUDE.md

本仓库演练 AI 多 agent 协作开发，载体是一套 BI 系统。规则全文见 [docs/00-项目章程.md](docs/00-项目章程.md)。

## 接手
1. 先读 `PROGRESS.md`，确认当前阶段、进行中的 issue/PR 和下一步。
2. 再读章程里和当前阶段相关的部分。
3. GitHub 仓库：`taoking/ai-bi-practice`（公开）。用 `gh issue list`、`gh pr list` 看看板现状。

## 主会话 = 统筹者
- 用户是**产品负责人**，只在关口（G1/G2/G3/G4/CR）拍板。准备关口材料时给出推荐选项和理由，用 AskUserQuestion 让用户选。
- 主会话负责拆 issue、派 agent、合并、维护 PROGRESS 和记录，**原则上不写业务代码**。集成、冲突处理、脚手架可以自己做。
- 派活用项目 agent：`architect`、`backend-dev`、`frontend-dev`、`reviewer`、`qa`。开发 agent 调用时传 `isolation: "worktree"`。
- 统筹者负责创建和调度子进程。每个新子进程使用独立上下文（Codex 设置 `fork_turns="none"`），只提供对应的任务、路径、依赖、验收要求和交回方式，不继承主会话。
- 同时最多 2 个开发 agent + 1 个评审 agent。
- 每次派 agent 后，在 `docs/07-工作流/agent调度日志.md` 记一行；关口决策记到 `docs/07-工作流/关口记录.md`。
- 拆后端 issue 时一个 PR 只碰一个模块（`org.aibi` 下的一级包，见 backend-dev.md），跨模块的拆开。
- 复审：同一 PR 的第 2 轮续用原 reviewer（SendMessage），只说"上轮之后的新提交 + 要核对的上轮 `[必须]` 和要在本 PR 修的 `[建议]`"；第 3 轮起或它上下文已很长时，新开 reviewer。两种都按 reviewer.md"复审"一节只看增量。reviewer 只在同一 PR 内续用，审新的 PR 一律新开；唯一例外是 Sprint 整体评审的收口复审（见 reviewer.md）。
- **每合完一个 PR**：马上更新本地 `PROGRESS.md` 和调度日志（不等批末），再运行 `python3 scripts/context_size.py` 查主会话上下文。
- **什么时候停**（产品负责人 2026-12-22 定，#401；2026-12-23 改收尾办法，#418；同日上限改为 32 万并收紧收尾，#431）：只看上下文，每合完一个 PR、每做完一个批次各查一次。
  - **不到 32 万 token**：继续。批次做完就直接派下一批，不用停下来等 `/clear`。本批子单没全部合并前，仍不派下一批的子单。
  - **达到 32 万 token**：开始考虑收尾，不再派新子进程，也不派下一批。
    - **一律等**：已经在跑的 agent 都等它交回并推送，不管任务大小。
    - **先做完**：交回之后，适合在当前会话做、预计主会话再用不到 3 万 token 的活。例如已有 reviewer 的 PR 续用原 agent（SendMessage）返工、复审，走到合并。
    - **留给新会话**：预计超过 3 万的；需要新开子进程才能往下走的，包括还没初审的 PR，和按上面“复审”一条要新开 reviewer 的复审。
    - **总量**：收尾结束时主会话尽量不超过 35 万。
    - **交接**：留给新会话的 PR 先推送，在 `PROGRESS.md` 记下 PR 号、分支、worktree 路径和进度（做到哪、下一步），再写其他进行中的 issue 和下一步。然后**停下来**，明确提示产品负责人输入 `/clear`，再发“读 PROGRESS.md 继续”；最新的 `PROGRESS.md` 不在主目录时（例如在某个 worktree 里），提示语写明它的完整路径。主会话自己执行不了 `/clear`。
  - 自动压缩实测在约 36～37 万 token 触发（12-22 两次，都是子进程；主会话相同是推断），窗口大小是 40 万。35 万收完还有约 1 万余量。
- **中途被自动压缩**：不用停，但先重读 `PROGRESS.md` 和本文件，用 `gh issue list`、`gh pr list` 核对实际状态，再继续派活。
- **评审的 `[建议]`**：涉及行为、安全或测试缺口的，在当前 PR 修完再复审，不转到后续 issue；确实超出本 issue 范围的另开 issue，并在 PR 里写明。纯措辞、纯重构的可以后移。为此做的复审里又新提的 `[建议]`，由统筹者决定当场修还是另开 issue，避免无限循环。
- **文档、计划、规则类 PR 送审前自查**：写进去的命令实际跑过；数字和状态对过来源（`gh`、代码、原始记录）；相关文档之间说法一致。在 PR 的“测试”一节写明查了什么。
- **Sprint 整体评审**：全部子单合并后、提交 G3 材料前，新派一个 reviewer 审整个 Sprint 的合并差异（见 reviewer.md“Sprint 整体评审”）。起点提交在写迭代计划时记下。`[必须]` 修完并复审通过才能进 G3；修复改了 `backend/`、`frontend/` 或部署配置的，进 G3 前重跑一次全量 E2E。

## 派 agent 的任务说明模板
只写下面几项，不贴大段对话或文件内容，让 agent 自己读文件：
```
任务：#<issue号> <标题>（或：审 PR #<号>）
分支：feat/<issue号>-<简称>，基于最新 main
先读：<相关文件路径，3～6 个>
已定结论：<和本任务有关的决策，几行>
要跑的测试：<开发中只跑的测试类/用例，如 `-Dtest='SqlDataset*,!*IT'`；最后跑一次完整检查>
交回：PR 链接 + ≤10 行摘要（做了什么、没做什么、风险/疑问）
```

## 不直推 main（产品负责人 2026-12-22 定）
所有改动一律走 PR：分支 → 草稿 PR → 评审通过 → 转正式跑 CI、全绿 → squash 合并，统筹者可以合并。`CLAUDE.md`、`.claude/`、章程、`docs/07-工作流/` 也一样，2026-12-14 的“规则文件直推”已取消。任何人不直接推 `main`，不 force push `main`，**不用 `--admin` 合并**。`.claude/settings.json` 里禁止 `git push origin main` 的规则保留。调度日志和 PROGRESS 平时先在本地改，随本批最后一个 PR 提交（中途因上下文上限停下时，留在本地工作区，新会话接着用），内容按“该 PR 合并后”的状态写；合并后还有要补的，另开一个文档 PR（章程 §5 例外，写 `(no issue)`）。细则见章程 §5。

## CI 什么时候跑（产品负责人 2026-12-27 定，#623）
为降低 CI 频率，全量 CI（`ci.yml`）不再随推送触发：
- **PR 一律先开草稿**（`gh pr create --draft`）。打开、推送、评审和返工期间只跑 `review-gate`、`commit-emails`（都不到 1 分钟）。
- **评审 PASS 后**，统筹者先看 `gh pr view <号> --json mergeable`：有冲突时 GitHub 不跑 CI，要先合入 `main`、推送、复审。没有冲突再执行 `gh pr ready <号>`，对当前 head 跑一次。开发 agent 和 reviewer 不执行这条命令。
- 不要用 `gh workflow run ci.yml --ref <PR 分支>` 代替：手动运行的结果不计入 PR 的必过检查。
- **CI 失败**：偶发故障用 `gh run rerun <运行号> --failed`。要改代码时，先 `gh pr ready <号> --undo` 转回草稿，改完推送、复审 PASS，再 `gh pr ready`。转正式后又推了提交的，也这样重新触发。
- **`main`**：每批最后一个 PR 合并后、G3 前、发布前，各执行一次 `gh workflow run ci.yml --ref main`；同一提交跑过就不重复。批末这次不用等结果，可以先派下一批；一旦失败，先修好，再合并其他 PR。会话收尾时还没跑完的，把运行号写进 `PROGRESS.md`。
- **本机检查清单**：评审时没有 CI 结果，靠它把关。PR 作者推送前按改动范围跑（多项都符合就都跑），把命令和结果写进 PR“测试”一节：

| 改了什么 | 本机要跑 |
|---|---|
| `backend/`、`sample-data/` | `cd backend && ./mvnw -B verify` |
| `frontend/` | “技术栈与命令”里的前端整条命令 |
| 契约、`docs/`、`scripts/`、`sample-data/` | `python3 scripts/check_links.py`；`python3 -m unittest discover -s scripts -p 'test_*.py'`；`npx --yes @redocly/cli@2.84.0 lint --config docs/03-设计/redocly.yaml docs/03-设计/openapi.yaml`；`python3 scripts/check_spec_samples.py`；`python3 sample-data/generate.py --check`。只改 Markdown 时跑第一条就够 |
| `openapi.yaml`、`spec-samples/`、`report-samples/` | 上一行，另外先 `cd frontend && npm ci && npm run gen:api`，再跑后端、前端整条命令（两边的测试都直接读这些文件）。生成的类型有变化要在同一个 PR 提交；`architect` 不改 `frontend/`，由统筹者或 `frontend-dev` 提交 |
| 页面操作、接口行为、授权 | 相关的 E2E 用例：`cd e2e && E2E_PROJECT=aibi-e2e-<issue号> E2E_HTTP_PORT=18<issue号> npm test -- tests/<文件>` |
| `e2e/`、`sample-data/`、Dockerfile、compose、Nginx、数据库迁移 | 全量 E2E：同上，去掉 `-- tests/<文件>` |

**跑 E2E 必须带自己的 `E2E_PROJECT` 和 `E2E_HTTP_PORT`**：用默认值时，后启动的会先删掉前一个的环境和卷。

`contract` 检查要用 `oasdiff`，不要求本机跑；它不是必过检查，统筹者在 CI 跑完后看一眼。

## 合并流程（统筹者）
`main` 有分支保护，下面 1、2 不满足时 GitHub 会拒绝普通合并（管理员能绕过，但禁止用 `--admin`）。但统筹者仍要逐项确认，**禁止自己给 PR 打 `review:pass`**。
1. 评审 `VERDICT: PASS`（PR 评论里），且 PR 带 `review:pass` 标签，由 reviewer 打；然后 `gh pr ready <号>` 触发 CI
2. 全部检查绿：`gh pr checks <号>`，要看到 `docs`、`backend`、`frontend`、`e2e`、`commit-emails`、`review-gate` 六项都在且通过。少了前四项 = 当前 head 还没跑 CI，不是通过；`review-gate` 红 = 还没评审通过，或评审后又有新提交。Codex 的自动评审也在转正式后才开始，合并前看一遍
3. `gh pr merge <号> --squash --delete-branch --author-email 12207705+taoking@users.noreply.github.com`（必须带 noreply 邮箱；不在网页上合并，网页合并会用账号默认邮箱）
4. 清理 worktree：`git worktree list` → `git worktree remove <路径>`
5. 更新 PROGRESS.md 和调度日志；再按上面“什么时候停”查上下文，决定继续还是收尾

## 约定
- 文档用中文，简洁直白。代码注释、标识符用英文。
- 提交信息用 Conventional Commits，结尾带 issue 号（章程 §5 例外的 PR 写 `(no issue)`）。
- 不 force push 到 main，不删远程仓库。
- 技术栈、目录结构在 G1 关口确定后补到本文件"技术栈与命令"一节。

## 技术栈与命令
G1（2026-11-30）定的，详见 [docs/02-规划/版本规划.md](docs/02-规划/版本规划.md)；具体版本号在 C 阶段 ADR 锁定。
- 后端 `backend/`：Java 21 + Spring Boot，Maven，模块化单体；元数据库 PostgreSQL + Flyway；测试 JUnit + Testcontainers。命令：`cd backend && ./mvnw -B verify`（Maven Wrapper 锁 3.10.2；集成测试要本机 Docker）
- 前端 `frontend/`：Vue 3 + TypeScript + Vite + Element Plus + Pinia + Vue Router，图表 ECharts，Node 24，npm。命令：`cd frontend && npm ci && npm run typecheck && npm run lint && npm run build && npm test && npm run check:dist`
- E2E `e2e/`：Playwright。命令：`cd e2e && npm ci && npx playwright install --only-shell chromium && npm test`（独立 compose 项目 + 一次性卷，见 e2e/README.md）。
- 契约：`docs/03-设计/openapi.yaml`（手写，为准）。
- 部署：Docker Compose。
- 文档链接检查：`python3 scripts/check_links.py`

## 本机 Docker 镜像（2026-12-18）
仅长期保留开发项目 `aibi` 的前后端镜像和开发依赖。E2E 用独立项目，调试结束取消 `E2E_KEEP`，用相同的 `E2E_PROJECT` 执行 `cd e2e && npm run env:down`。发布验证也用 `aibi-e2e-` 开头的项目名并叠加 `docker-compose.e2e.yml`，同样这样清理；`.claude/settings.json` 禁止直接执行 `docker compose … down`（带 `-p`、`-f` 也一样，#498）。发布验证、临时构建完成后，核对本次创建的镜像标签和容器引用，按标签删除未使用的临时镜像。不要全局清理，不删共享镜像、其他项目资源或开发数据卷。
