# ADR-004 会话认证与 CSRF

- 状态：提议（G2 确认后改为"已接受"）
- 日期：2026-11-30
- 关联：issue #11；[方案选项对比](../01-方案探索/方案选项对比.md) §7、§8.2；[PRD](../03-设计/PRD.md) §2.1、§2.2、US-02～US-05、US-08；功能 PF-01、AC-10

## 背景

v1 要做本地账号登录、三种角色、登出、禁用用户立即生效、登录限流和 CSRF 防护。部署是 Docker Compose：Nginx 托管前端静态文件，并把 `/api` 反向代理到后端，前端和 API **同源**（[方案选项对比](../01-方案探索/方案选项对比.md) §7）。后端单实例。

要定三件事：认证方式（会话还是 Token）、CSRF 怎么做、会话存在哪里。

## 选项

### 1. 认证方式

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| A. 服务端会话 + HttpOnly Cookie | Spring Security 标准做法，会话 ID 放在 HttpOnly Cookie 里 | 登出、禁用立即生效；JS 拿不到凭证；同源部署最简单；agent 最熟 | 要做 CSRF；多实例时要共享会话 | 基线 | 低 |
| B. JWT 存 localStorage | 前端每次请求带 `Authorization` 头 | 无状态，天然免 CSRF | 难以吊销（禁用用户不能立即生效）；XSS 能直接偷走 Token；agent 常写出不验签、不设过期的实现 | +S | 高 |
| C. JWT 放 HttpOnly Cookie | 无状态 + JS 拿不到 | 多实例简单 | 仍要做 CSRF；吊销还是难，要另建黑名单，等于又做了一套会话 | +S～M | 中 |
| D. 外置 IdP（OIDC） | Keycloak 等 | 一步到位 SSO | 多一个服务，v1 用不上（PF-06 远期） | M～L | 偏离目标 |

### 2. CSRF 防护

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| a. Spring Security `csrf.spa()` | Token 存在可被 JS 读取的 `XSRF-TOKEN` Cookie 里，前端把它放进 `X-XSRF-TOKEN` 请求头；Spring Security 7.1 文档给出的单页应用写法，内置对 BREACH 的处理 | 一行配置；官方推荐；前端只需从 Cookie 读值 | Token 默认延迟生成，登录、登出后 Cookie 被清除，前端要主动再取一次 | 基线 | 低 |
| b. 会话里存 Token，接口返回给前端 | 提供一个接口返回 Token，前端存在内存里 | 不依赖可读 Cookie | 要自己写接口和刷新逻辑；页面刷新后要重新取 | +S | 低 |
| c. 只靠 `SameSite` Cookie | 不做 Token | 最省事 | 老浏览器和同站子域场景防不住；章程和 G1 已把 CSRF 列为必须项 | 0 | 中 |

### 3. 会话存储

| 选项 | 说明 | 优点 | 缺点 | 成本 | 风险 |
|---|---|---|---|---|---|
| i. 内存（Tomcat 默认） | 不额外配置 | 零成本 | 重启后全部会话失效；不能多实例 | 0 | 低（单实例 + 演练环境） |
| ii. Spring Session JDBC | 会话存在元数据库 | 重启不掉线；以后可以多实例 | 多两张表、一个依赖；每次请求多一次数据库读写 | +S | 低 |

## 决策（建议）

**认证选 A，CSRF 选 a，会话存储选 i（内存）。** 具体规则：

### 登录与会话
1. 登录接口是 JSON 接口（`POST /api/auth/login`，路径以 #12 为准），由控制器调用 `AuthenticationManager` 完成认证，不用 Spring Security 的表单登录和重定向。成功返回 200 和当前用户信息。
2. 认证成功后**更换会话 ID**（防会话固定），并把认证信息存进会话（Spring Security 7 要显式保存 `SecurityContext`，用 `HttpSessionSecurityContextRepository`）。
3. 会话 Cookie：名称由 #12 定；`HttpOnly`、`SameSite=Lax`、`Path=/`；`Secure` 由 `BI_COOKIE_SECURE` 控制（本地 compose 走 HTTP，默认 false；上 HTTPS 时必须设为 true）。
4. 空闲超时 `BI_SESSION_IDLE_MINUTES`，默认 30 分钟。
5. 未登录访问受保护接口返回 401 JSON（自定义 `AuthenticationEntryPoint`），不重定向；无权限返回 403 JSON（自定义 `AccessDeniedHandler`）。错误体按 PRD §2.4。
6. 登出接口 `POST /api/auth/logout`：使会话失效，清除会话 Cookie，返回 204。

### 每个请求重新加载用户
7. 会话里只存用户 ID。每个请求由过滤器按 ID 从元数据库读一次用户（`id`、`role`、`enabled`、`passwordChangedAt`）：
   - 用户不存在或已禁用 → 使会话失效，返回 401；
   - 管理员重置过密码（`passwordChangedAt` 晚于会话的认证时间）→ 同上；
   - 角色以库里的值为准，所以角色变更从下一个请求起生效。
   这样不需要会话注册表就能满足 PRD US-05 的"立即生效"。代价是每个请求多一次按主键查询，单实例 + 小用户量下可以接受；以后有需要再加短时缓存。

### CSRF
8. `http.csrf(csrf -> csrf.spa())`。前端 HTTP 封装从 `XSRF-TOKEN` Cookie 读值，放进 `X-XSRF-TOKEN` 请求头。
9. 提供一个 `GET /api/auth/csrf`（不需要登录，返回 204），作用是让后端生成 Token 并写 Cookie。前端在应用启动时、登录成功后、登出后各调一次（Spring Security 在认证成功和登出时会清掉 Token Cookie）。
10. 登录、登出也受 CSRF 保护（防"登录 CSRF"）。
11. CSRF 失败返回 403，错误码 `CSRF_INVALID`；前端按 PRD §2.2 重新取 Token 并自动重试一次。

### 登录限流
12. 内存计数（Boot 已管理 Caffeine 3.2.4，可直接用），按"用户名"和"IP"两个维度、15 分钟滑动窗口，阈值见 PRD US-04。IP 取 Nginx 传来的 `X-Forwarded-For` 的第一个值，后端只信任来自 compose 内部网络的代理（Spring Boot `server.forward-headers-strategy=native` 加 Tomcat 可信代理配置，具体由 #12 定）。

### 密码
13. `PasswordEncoderFactories.createDelegatingPasswordEncoder()`，默认 BCrypt，存储带 `{bcrypt}` 前缀。密码长度规则见 PRD US-05（UTF-8 不超过 72 字节，避免 BCrypt 截断）。

### 角色校验的写法
14. 统一用方法级注解（`@PreAuthorize` 或自定义注解，#12 定一种），所有者校验放在服务层的一个公共方法里（如 `OwnershipGuard.check(resource, currentUser)`），不在控制器里各写各的。PRD §2.3 的越权测试按接口逐个覆盖。

## 后果

**正面**
- 凭证不暴露给 JS；登出、禁用、重置密码、改角色都从下一个请求起生效，验收标准清楚。
- CSRF 用框架内置方案，前端只需读一个 Cookie。

**负面**
- 后端重启会让所有人掉线，限流计数清零（PRD §12.2 已知限制第 3 条）。
- 每个请求多一次用户查询。
- `XSRF-TOKEN` Cookie 能被 JS 读取，所以 XSS 仍然能发起带 Token 的请求；XSS 要靠 PRD §2.10 和 US-08 的措施（不用 `v-html`、CSP）单独防住。
- 以后多实例部署时，要换成 Spring Session JDBC（选项 ii），并把限流计数移到共享存储。

**后续动作**
- #12：在 `openapi.yaml` 写登录、登出、CSRF、当前用户四个接口，以及 Cookie 名称。
- Sprint 1：PF-01 / AC-10 的 issue 验收里加"登录前后会话 ID 不同""登出后 CSRF Cookie 重新获取""禁用后原会话下一个请求返回 401"三个测试。

## 来源

- Spring Security 7.1 CSRF 文档（单页应用一节给出 `csrf.spa()`，并说明认证成功和登出后 Token Cookie 会被清除）：[docs.spring.io/spring-security/reference/7.1/servlet/exploits/csrf.html](https://docs.spring.io/spring-security/reference/7.1/servlet/exploits/csrf.html)，2026-11-30 查看。
