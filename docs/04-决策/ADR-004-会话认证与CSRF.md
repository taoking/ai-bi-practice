# ADR-004 会话认证与 CSRF

- 状态：已接受（G2，2026-11-30，接受的是第 2 版，见[关口记录](../07-工作流/关口记录.md)）；第 3 版是 G2 后的补丁（#22，PR #39，只改第 7 条的失效判定方式，决策不变）；第 4 版是 Sprint 1 回写（#64，第 12 条补"检查 + 占位"原子化和 Caffeine 容量上限，决策不变）
- 日期：2026-12-02（第 4 版：#64 按 #29 / PR #63 的最终实现修订第 12 条：检查和占位是一个原子步骤，并发请求不能多试；写明 Caffeine 每维度 10 万键的上限和淘汰的后果）；2026-11-30（第 3 版：#22 按 G2 后的独立审查修订第 7 条，会话失效改用撤销计数。第 2 版：按 PR #13 第 1 轮评审修订登录流程、限流取 IP 的方式和校验顺序）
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
2. 控制器自己处理登录时，`AbstractAuthenticationProcessingFilter` 里的会话认证策略**不会自动执行**，要在认证成功后手动调用：
   - 注入一个 `CompositeSessionAuthenticationStrategy`，包含 `ChangeSessionIdAuthenticationStrategy`（更换会话 ID，防会话固定）和 `CsrfAuthenticationStrategy`（轮换 CSRF Token），调用其 `onAuthentication(...)`；
   - 再用 `HttpSessionSecurityContextRepository.saveContext(...)` 显式保存（Spring Security 7 不会自动保存）。
   - 保存进会话的 `Authentication` 只含用户 ID 和认证时间，**不含角色**（见第 7 条）。
   - 测试：登录前后会话 Cookie 不同；登录前取到的 CSRF Token 在登录后失效。
3. 会话 Cookie：名称由 #12 定；`HttpOnly`、`SameSite=Lax`、`Path=/`；`Secure` 由 `BI_COOKIE_SECURE` 控制（本地 compose 走 HTTP，默认 false；上 HTTPS 时必须设为 true）。
4. 空闲超时 `BI_SESSION_IDLE_MINUTES`，默认 30 分钟。
5. 未登录访问受保护接口返回 401 JSON（自定义 `AuthenticationEntryPoint`），不重定向；无权限返回 403 JSON（自定义 `AccessDeniedHandler`）。错误体按 PRD §2.4。
6. 登出接口 `POST /api/auth/logout`：使会话失效，清除会话 Cookie，返回 204。

### 每个请求重新加载用户
7. 会话里只存用户 ID、认证时间和登录时的会话撤销计数（`sessionEpoch`）。每个请求由一个过滤器（放在 `SecurityContextHolderFilter` 之后、授权过滤器之前）按 ID 从元数据库读一次用户（`id`、`role`、`enabled`、`sessionEpoch`），用库里的角色**重新构造本次请求的 `Authentication`** 放进 `SecurityContextHolder`，不写回会话：
   - 用户不存在或已禁用 → 使会话失效，返回 401；
   - 库里的 `sessionEpoch` 与会话里的不同 → 同上。禁用、重置密码都会把它加 1，所以禁用后即使又被启用，旧会话也不会复活；
   - 角色以库里的值为准，所以角色变更从下一个请求起生效。

   （#22 修订，G2 后的独立审查：原写法比较 `passwordChangedAt` 与认证时间，只覆盖了重置密码；禁用期间没有访问、随后被启用时，旧会话会复活。改为计数后两种情况一并覆盖，也不依赖时钟比较。表结构见《数据模型》§3.1，过滤器见《架构》§2.5.2。）
   这样不需要会话注册表就能满足 PRD US-05 的"立即生效"。代价是每个请求多一次按主键查询，单实例 + 小用户量下可以接受；以后有需要再加短时缓存。

### CSRF
8. `http.csrf(csrf -> csrf.spa())`。前端 HTTP 封装从 `XSRF-TOKEN` Cookie 读值，放进 `X-XSRF-TOKEN` 请求头。
9. 提供一个 `GET /api/auth/csrf`（不需要登录，返回 204），作用是让后端生成 Token 并写 Cookie（Token 默认延迟生成）。前端在应用启动时、登录成功后、登出后各调一次：登录时第 2 条的 `CsrfAuthenticationStrategy` 会轮换 Token，登出时 Spring Security 的登出处理会清除 Token，两种情况下旧 Token 都不能再用。
10. 登录、登出也受 CSRF 保护（防"登录 CSRF"）。
11. CSRF 失败返回 403，错误码 `CSRF_INVALID`；前端按 PRD §2.2 重新取 Token 并自动重试一次。

### 登录限流
12. 内存计数（Boot 已管理 Caffeine 3.2.4，可直接用），按"（用户名, IP）"和"IP"两个维度、15 分钟窗口，阈值见 PRD US-04。不单独按用户名封锁，避免任何人每 15 分钟输错 5 次就把 admin 锁死。
   - **检查和计数必须是一个原子步骤**（PR #63 评审 [必须]）：如果"先检查、再校验密码（BCrypt 约 50 ms）、最后记失败"，同一时刻打进来的 N 个请求都能通过检查，每个窗口能试的次数变成"阈值 + 同时在处理的请求数"（上限是 Tomcat 线程数），一个 IP 开 200 个连接就能绕过。做法是"检查 + 占位"：每个维度在同一个 `compute` 里判断"窗口内失败数 + 进行中 ≥ 阈值"就拒绝（429；还没形成封锁时 `Retry-After: 1`），否则进行中加 1 放行；校验结束后，失败把占位转成一次失败，成功或账号禁用归还占位。实现细节见[架构](../03-设计/架构.md) §2.5.2 `LoginRateLimiter`。
   - **用户名先按 US-05 的格式过滤**：不符合格式（只允许 ASCII）的用户名按不存在处理，不查库，照样计数。这样限流键用的 Java 小写化和查用户用的 PG `lower()` 在 ASCII 范围内结果相同，不能用 `ADMİN` 这类写法换一个限流键试同一个账号（PR #63 评审）。
   - **容量上限**：每个维度最多保留 10 万个键（Caffeine `maximumSize`），防内存被撑爆。超出时被淘汰的键（连同其中的进行中占位）从 0 重新计数，也就是对这个键放宽。要触发淘汰，一个维度在窗口内得有 10 万个以上活跃键，IP 维度又把每个 IP 留下的键限制在约 20 个，所以只有从几千个 IP 发起的分布式猜测才做得到，这属于 PRD §12.2 第 11 条已接受的限制；Caffeine 的 W-TinyLFU 也会优先留下被集中访问的键。淘汰只会放宽，不会把正常用户锁死。
13. **客户端 IP 的取法与信任边界**：
   - 信任边界：只有 compose 里的 Nginx 是可信代理。后端端口**不对宿主机发布**（compose 里不写 `ports`，只在内部网络暴露），所以能连到后端的只有 Nginx 和同一网络里的服务。
   - Nginx：`proxy_set_header X-Forwarded-For $remote_addr;`（**覆盖**，不用会保留客户端原值的 `$proxy_add_x_forwarded_for`），同时设 `X-Real-IP $remote_addr`。客户端自己带的 `X-Forwarded-For` 因此被丢弃。
   - 后端：`server.forward-headers-strategy=native`，Tomcat `RemoteIpValve` 的 `internal-proxies` 配成 compose 内部网段（配置项，#12 定默认值）。`RemoteIpValve` 从右往左取第一个不在可信代理列表里的地址，配合 Nginx 的覆盖写法，结果就是 Nginx 看到的 `$remote_addr`。
   - 以后在 Nginx 前面再加一层负载均衡时，要把那一层加进可信代理，并改成取"可信代理追加的最右一个值"，不能取第一个值。
   - 测试（PRD US-04）：经 Nginx 发登录请求并自带伪造的 `X-Forwarded-For: 1.2.3.4`，失败计数仍落在真实 IP 上；换不同的伪造值不能绕过 IP 维度的限流。

### 密码
14. `PasswordEncoderFactories.createDelegatingPasswordEncoder()`，默认 BCrypt，存储带 `{bcrypt}` 前缀。密码长度规则见 PRD US-05（UTF-8 不超过 72 字节，避免 BCrypt 截断）。

### 角色校验的写法与校验顺序
15. 角色用方法级注解（`@PreAuthorize` 或自定义注解，#12 定一种）写在控制器方法上；所有者校验放在服务层的一个公共方法里（如 `OwnershipGuard.check(resource, currentUser)`），不在控制器里各写各的。PRD §2.3 的越权测试按接口逐个覆盖。
16. 这种写法决定了错误的先后顺序（PRD §2.5 按此书写）：过滤器链里 `CsrfFilter` 在授权之前，所以非 GET 请求先查 CSRF（未登录且没带 Token 的 POST 得到 403 `CSRF_INVALID`，不是 401）；然后是"必须登录"的 URL 规则（401）；然后 Spring MVC 解析参数，`@RequestBody` 反序列化和 `@Valid` 校验失败得到 400；然后才执行方法上的角色注解（403），再进服务层查资源（404）、查所有者（403）、乐观锁（409）。不为了"角色先于请求体"把角色规则挪到 URL 配置里：URL 规则和接口一多就难以对照，评审成本更高；代价是无权角色发送非法请求体时看到的是 400，这不泄露资源信息，可以接受。

## 后果

**正面**
- 凭证不暴露给 JS；登出、禁用、重置密码、改角色都从下一个请求起生效，验收标准清楚。
- CSRF 用框架内置方案，前端只需读一个 Cookie。

**负面**
- 后端重启会让所有人掉线，限流计数清零（PRD §12.2 已知限制第 3 条）；每个维度超过 10 万个键时被淘汰的键会放宽重新计数（第 12 条，归入 PRD §12.2 第 11 条）。
- 每个请求多一次用户查询。
- `XSRF-TOKEN` Cookie 能被 JS 读取，所以 XSS 仍然能发起带 Token 的请求；XSS 要靠 PRD §2.10 和 US-08 的措施（不用 `v-html`、CSP）单独防住。
- 以后多实例部署时，要换成 Spring Session JDBC（选项 ii），并把限流计数移到共享存储。

**后续动作**
- #12：在 `openapi.yaml` 写登录、登出、CSRF、当前用户四个接口，以及 Cookie 名称。
- Sprint 1：PF-01 / AC-10 的 issue 验收里加"登录前后会话 ID 不同""登出后 CSRF Cookie 重新获取""禁用后原会话下一个请求返回 401""禁用后直接启用，原会话仍返回 401"四个测试。

## 来源

- Spring Security 7.1 CSRF 文档（单页应用一节给出 `csrf.spa()`，并说明认证成功和登出后 Token Cookie 会被清除）：[docs.spring.io/spring-security/reference/7.1/servlet/exploits/csrf.html](https://docs.spring.io/spring-security/reference/7.1/servlet/exploits/csrf.html)，2026-11-30 查看。
