# 05 实践：AI 多 agent 协作开发 BI 系统

用一个 BI 系统做载体，演练真实项目的开发流程。**重点是工作流**：角色分工、方案取舍、版本规划、并行开发、代码评审、测试验收、需求变更与迭代。

- GitHub：`taoking/ai-bi-practice`（公开）
- 规则：[项目章程](docs/00-项目章程.md)
- 进度与交接：[PROGRESS.md](PROGRESS.md)
- AI 协作约定：[CLAUDE.md](CLAUDE.md)
- [用户手册](docs/08-用户手册.md)

## 角色
| 角色 | 担任 |
|---|---|
| 产品负责人 | 用户（只在关口拍板） |
| 统筹者 | 主会话 |
| 架构师、后端开发、前端开发、评审、QA | `.claude/agents/` 下的项目 agent |

## 流程
```
A 立项 → B 方案探索 →【G1 取舍定版本】→ C 设计 →【G2 设计评审】
→ D Sprint×N（每个 Sprint 末【G3 验收】）→【G4 发布】→ F 变更与演进
```

## 目录
- `docs/00-项目章程.md`：角色、关口、DoD、分支/PR 规范
- `docs/01-方案探索/`：全量功能清单、方案选项对比、取舍与版本方案
- `docs/02-规划/`：版本规划
- `docs/03-设计/`：PRD、架构、数据模型、OpenAPI 契约
- `docs/04-决策/`：ADR
- `docs/05-迭代/`：每个 Sprint 的计划、实际、复盘
- `docs/06-变更/`：需求变更单
- `docs/07-工作流/`：[关口记录](docs/07-工作流/关口记录.md)、[agent调度日志](docs/07-工作流/agent调度日志.md)、[工作流手册](docs/07-工作流/工作流手册.md)
- `backend/`、`frontend/`：后端、前端；`sample-data/`：示例库；`deploy/`：部署用脚本；`e2e/`：E2E（Sprint 1 末）

## 怎么开始
在本目录启动 Claude Code（这样项目 agent 和 CLAUDE.md 才会加载），让它读 PROGRESS.md 接着做。

本机运行后端测试前请确认 `locale charmap` 为 UTF-8。测试会读取中文文件名，请在启动 Maven 前选择系统已安装的 UTF-8 locale。

## 本地运行（Docker Compose）
只需要 Docker。
```sh
cp .env.example .env        # 把 change-me 都换掉；BI_ENCRYPTION_KEY 用 openssl rand -base64 32 生成；BI_TIME_ZONE 填服务器时区，如 Asia/Shanghai
docker compose up -d --build --wait
```
- 打开 `http://localhost:8080`（端口改 `.env` 里的 `BI_HTTP_PORT`）。只有 Nginx 对宿主机开放端口，后端和数据库只在 compose 内部网络。
- 首次启动用 `BI_ADMIN_USERNAME` / `BI_ADMIN_PASSWORD` 登录。
- 想一键灌入能展示全部功能的演示数据（演示用户、两库数据源、22 张图表、3 个仪表盘、4 张报表），在 `.env` 设好 `DEMO_USER_PASSWORD` 后执行 `python3 scripts/seed_demo.py`，见《[用户手册](docs/08-用户手册.md#10-演示数据可选)》§10。
- 示例数据源：`sample-pg`（端口 5432，库 `sample`）、`sample-mysql`（端口 3306，库 `sample`），只读账号 `bi_reader`，密码见 `.env`。说明见 [sample-data/README.md](sample-data/README.md)。
- 改了示例库初始化脚本后只重建示例库：`docker compose up -d --force-recreate --renew-anon-volumes sample-pg sample-mysql`。
- **不要在开发 / 演示环境用 `docker compose down -v`**：会连元数据库卷 `aibi_metadb-data` 一起删掉。E2E 用独立项目（`aibi-e2e-*`）和覆盖文件 `docker-compose.e2e.yml`，见《[架构](docs/03-设计/架构.md)》§1.2。
- 元数据库的应用账号只在空卷首次启动时创建；之后改 `METADB_APP_PASSWORD` 要先用 `postgres` 账号 `ALTER ROLE`。
