# E2E（Playwright）

PRD US-84 的 E2E 基线。维护人：qa。环境隔离的规则见《[架构](../docs/03-设计/架构.md)》§1.2"E2E 环境隔离"。

## 跑

只需要 Docker 和 Node 24。

```sh
cd e2e
npm ci
npx playwright install --only-shell chromium   # 首次；网络慢时加 PLAYWRIGHT_DOWNLOAD_CONNECTION_TIMEOUT=300000
npm test                                       # 重置环境 → 跑全部用例 → 删掉环境
```

`npm test` 做三件事（`scripts/run.sh`）：`scripts/env.sh up` 用空卷起一套独立的 compose 项目 → `playwright test` → `scripts/env.sh down` 删掉它。元数据库是空卷，后端首次启动只建初始管理员，正好是 US-84 要的初始状态。示例库只读，随项目一起重建。

| 变量 | 默认 | 说明 |
|---|---|---|
| `E2E_PROJECT` | `aibi-e2e-local` | compose 项目名，必须匹配 `^aibi-e2e-[a-z0-9-]{1,40}$`；CI 用 `aibi-e2e-ci-<run id>` |
| `E2E_HTTP_PORT` | `18080` | Nginx 发布到宿主机的端口，和开发环境的 8080 错开 |
| `E2E_KEEP=1` | — | 跑完不删环境，方便排查；之后 `npm run env:down` 删 |
| `E2E_PULL` | `missing` | `up --pull` 策略；镜像都在本地、网络慢时用 `never` |

环境已经起着时只跑用例：`npm run test:only -- tests/users.spec.ts`。

## 安全规则（`scripts/env.sh`）

- 项目名不匹配上面的正则 → 退出码 2，不执行任何 docker 命令。
- 项目里任何容器或**命名卷**没有 `org.aibi.env=e2e` 标签 → 退出码 3，什么都不删。标签由 `docker-compose.e2e.yml` 打；匿名卷打不上标签，跟着已校验的容器一起删。
- 只用带 `-p` 的 `docker compose down -v`。不按名字删卷、不 prune、不对数据库执行 `TRUNCATE` / `DROP`。
- 用例里需要 docker 时（重启后端、查元数据库）一律经 `env.sh compose ...`，同样先过这两道校验。

隔离验收（两个临时项目互不影响、`E2E_PROJECT=aibi` 退出码 2、不带覆盖文件的项目退出码 3）：`bash scripts/verify-isolation.sh`。改了 `env.sh`、compose 文件或覆盖文件后重跑一次，结果贴进 PR。

## 约定

- 用例名以 issue 号开头，并写对应的验收条目，如 `#36 US-05-6 ...`。
- 断言值从 `sample-data/expected/expected.json` 读（`support/env.ts` 的 `EXPECTED`、`samplePg()`），不在用例里手写数字。账号和密码从 `.env.e2e` 读。
- `.env.e2e` 入库，只放假密码（PRD US-80 的例外），不要拿去别处用。
- 串行执行（`workers: 1`）：所有用例共用一个后端。每个用例自己建用户、自己登录，名字带随机后缀，不依赖别的用例留下的数据。
- `rate-limit.spec.ts` 前后各重启一次后端：失败计数在内存里，重启清零，跑完不会把宿主机 IP 锁住。
- 等图表只用 `data-render-state`（US-47，Sprint 3 起）。
- 依赖还没合入的接口的用例写成 `test.fixme`，标题写明等哪个 issue。
