# API 网关详细设计

2026-12-15

## 0. 范围与关键决定

API 网关是浏览器访问后端的唯一入口。网关只负责**认证、路由、限流、熔断和安全响应头**，不做业务判断，也不做细粒度权限判断（权限点由各服务用公共 SDK 判断）。

| # | 决定 | 原因 |
| --- | --- | --- |
| G1 | **白名单路由**：只转发本文第 2 章列出的路径，其余一律返回 404 | 各服务的 `/internal/**`、模型能力接口 `/v1/**`、数据/知识服务的读写接口都不应从外部访问。用白名单而不是黑名单，新增接口默认不暴露 |
| G2 | 网关校验令牌后**原样转发**，下游再次校验 | 与架构方案一致：系统不做网络隔离，下游不能只信任网关 |
| G3 | **拒绝外部请求携带服务令牌**（`acct_type=SERVICE`） | 服务令牌只用于服务之间调用。服务令牌一旦泄露，外部也无法通过网关使用 |
| G4 | **refresh_token 由网关放进 HttpOnly Cookie**：账号权限服务在响应体中返回 refresh_token，网关把它移到 Cookie 中，响应体中删除；刷新时网关从 Cookie 中取出，放回请求体 | 浏览器的 JavaScript 读不到 refresh_token，XSS 无法窃取长期凭证。账号权限服务的接口保持简单，命令行等非浏览器客户端仍可直接调用它 |
| G5 | 限流用 Spring Cloud Gateway 自带的 Redis 令牌桶，熔断用 Spring Cloud CircuitBreaker（Resilience4j），**暂不用 Sentinel** | 项目锁定 Spring Boot 3.5 / Spring Cloud 2025.0，Resilience4j 已包含在 Spring Cloud 版本中，不用另找兼容版本。Sentinel 依赖 Spring Cloud Alibaba，确认其兼容版本后再评估。这条修订架构方案“技术选型”中的 Sentinel |
| G6 | 管理类接口可配置**来源 IP 白名单** | 等保三级要求限制管理终端的接入地址。白名单为空时不限制，由甲方部署时决定 |
| G7 | 浏览器、前端静态资源和 API **同源**，不开 CORS | 少一类跨域配置错误；Cookie 可以使用 `SameSite=Strict` |

### 0.1 部署位置

```mermaid
flowchart LR
    B[浏览器] -->|HTTPS| IN["入口 Nginx（TLS 终止）"]
    IN -->|"workbench 域名 /"| FE1[工作台静态资源]
    IN -->|"admin 域名 /"| FE2[管理台静态资源]
    IN -->|"/api/**、/api/ntf/ws"| GW[API 网关 ×2]
    IN -->|"files 域名"| MINIO[MinIO]
    GW --> IAM[账号权限]
    GW --> BIZ[业务]
    GW --> NTF[通知交付]
    GW --> AUD[审计]
    GW --> MDL[模型引擎]
    GW --> SRC[信源]
    GW --> DATA[数据/知识]
```

- **入口 Nginx** 只做 TLS 终止、静态资源和按域名分流，不做认证。
- **对象存储单独用一个域名**（如 `files.<域名>`），直接转发给 MinIO，不经过网关。原因：上传和下载使用 MinIO 预签名地址，签名包含主机名和路径，经网关改写路径会导致签名失效；大文件也不应占用网关连接。MinIO 的 `MINIO_SERVER_URL` 配置成这个域名，预签名地址才能从浏览器直接访问。
- 网关至少部署 2 个实例，无状态；限流计数、令牌黑名单存在 Redis 中。
- 网关直接使用 Kubernetes Service 地址访问下游（`http://basira-biz:8082` 等），由 Kubernetes 负载均衡。路由表和限流参数放在 Nacos 配置中（热更新尚未实现，见《开发进度与实现说明》1.6）。

---

## 1. 请求处理过程

```mermaid
flowchart TB
    A[请求进入] --> B{在白名单中？}
    B -- 否 --> X404[404]
    B -- 是 --> C[清理请求头 · 生成 trace_id]
    C --> D{公开路径？}
    D -- 是 --> RL1[按 IP 限流]
    D -- 否 --> E[校验令牌]
    E -- 失败 --> X401[401]
    E -- 成功 --> F{管理类接口？}
    F -- 是 --> G{IP 白名单 + 粗粒度角色}
    G -- 不通过 --> X403[403]
    G -- 通过 --> RL2[按账号、组织限流]
    F -- 否 --> RL2
    RL1 --> H[熔断器 → 转发]
    RL2 --> H
    H --> I[加安全响应头，返回]
```

过滤器按以下顺序执行（数字越小越先执行）：

| 顺序 | 过滤器 | 作用 |
| --- | --- | --- |
| 10 | `EdgeFilter` | 删除客户端传来的内部请求头（见 1.2），生成 `X-Trace-Id`，确定客户端 IP，访问日志，安全响应头（第 5 章）。放在最前，404 响应也带 trace_id |
| 20 | `WhitelistFilter` | 路径不在白名单内返回 404，不透露服务是否存在 |
| 30 | `TokenAuthFilter` | 校验令牌（见 1.1） |
| 40 | `AdminGuardFilter` | 管理类接口的 IP 白名单和粗粒度角色检查（见 1.3） |
| 50 | `RateLimitFilter` | 限流（见第 3 章） |
| 60 | `RefreshCookieFilter` | 只作用于登录、刷新、退出接口（见第 4 章） |
| 路由级 | CircuitBreaker、超时、重试 | 见第 3 章 |

### 1.1 令牌校验

网关复用公共 SDK 中不依赖 Servlet 的部分：`basira-sdk-core` 的 `TokenVerifier` 和 `basira-sdk-security` 的 `TokenClaims`。网关基于 WebFlux，不能直接使用 SDK 中基于 Servlet 的认证过滤器，因此另写一个响应式过滤器，调用同一套校验代码，保证规则一致。

| 检查 | 规则 | 失败时 |
| --- | --- | --- |
| 签名 | RS256；公钥从账号权限服务的 JWKS 拉取并缓存；遇到未知 `kid` 时立即重新拉取，最多每 30 秒一次 | `GW-AUTH-0001` |
| 签发方、有效期 | `iss` 与配置一致；`exp` 未过期，允许 30 秒时钟误差 | `GW-AUTH-0001`；过期时为 `GW-AUTH-0002`，前端据此刷新令牌 |
| 账号类型 | `acct_type` 不能是 `SERVICE`（G3） | `GW-AUTH-0003` |
| 会话吊销 | 查 Redis `iam:revoked-sid:<sid>`，存在即拒绝 | `GW-AUTH-0004`，前端回到登录页 |
| Redis 不可用 | 拒绝请求，不跳过吊销检查（宁可不可用，也不放行已吊销的会话） | `GW-SYS-0003`，503 |

- 网关**不检查** `authz_version`。角色变化后返回 `IAM-AUTH-0006`、要求刷新令牌的逻辑由 SDK 在下游完成，网关不调用账号权限服务。
- 代管令牌（带 `dlg` 声明）照常放行。代管范围和只读限制由下游 SDK 判断。
- 令牌从 `Authorization: Bearer` 读取。WebSocket 握手时浏览器不能自定义请求头，令牌通过子协议 `Sec-WebSocket-Protocol: basira.v1, <access_token>` 传递，网关校验后改写成 `Authorization` 请求头再转发。通知交付服务握手成功时只回应子协议 `basira.v1`，不回显令牌。不使用 URL 参数传递令牌，避免令牌写进访问日志。

### 1.2 请求头处理

**删除客户端传来的以下请求头**，防止伪造：

- `X-Basira-*`（内部保留前缀，SDK 处理消息时用于指定组织等）
- `X-Org-Id`、`X-Account-Id`、`X-User-*`
- `X-Forwarded-For`、`X-Real-IP`：只保留入口 Nginx 设置的值。网关只信任来自入口 Nginx 地址段的这两个头，其他来源的一律删除后重新设置为对端地址。

**添加或保证存在：**

| 请求头 | 说明 |
| --- | --- |
| `X-Trace-Id` | 客户端传来的忽略；网关生成 32 位十六进制 ID，同时设置 W3C `traceparent`（`X-Trace-Id` 即其中的 trace-id），供 OpenTelemetry 串联 |
| `X-Forwarded-For` | 客户端真实 IP，账号权限服务记录登录 IP、审计记录来源 IP 时使用 |
| `Accept-Language` | 原样转发。下游 SDK 据此返回中文、英文或阿拉伯文错误信息 |

### 1.3 管理类接口的保护

管理类接口指第 2 章路由表中“分组”为**管理**的路径。网关对它们额外做两项检查：

1. **IP 白名单**：配置项 `basira.gateway.admin.allowed-cidrs`，为空时不限制。
2. **粗粒度角色**：令牌的 `roles` 中至少有一个管理类角色（SYS_ADMIN、SEC_ADMIN、SEC_AUDITOR、ORG_ADMIN、PUBLIC_CURATOR），否则返回 403。

具体能调用哪个接口仍由下游的权限点判断。网关这一层只用于缩小攻击面：普通分析员的令牌即使泄露，也无法用于试探管理接口。

> 白名单按**路径**判断，不按访问的域名判断。域名由客户端决定，可以伪造。

---

## 2. 路由表

外部路径统一为 `/api/<服务简称>/<服务内路径>`。网关去掉前两段后转发，例如 `/api/biz/alerts/ALT-1` 转发为 `basira-biz` 的 `/alerts/ALT-1`。这样各服务内部的路径可以重名（多个服务都有 `/admin/**`、`/assets`），不需要在服务之间协调路径。

分组：**公开**不需要令牌；**工作台**是分析工作台使用的接口；**管理**是管理台使用的接口，受 1.3 的保护。

| 外部前缀 | 服务 | 放行的服务内路径 | 分组 |
| --- | --- | --- | --- |
| `/api/iam` | 账号权限 | `/auth/login`、`/auth/mfa/**`、`/auth/password/change-by-ticket`、`/auth/refresh`、`/auth/logout` | 公开 |
| | | `/auth/password/change`（需要令牌）、`/me`、`/me/**` | 工作台 |
| | | `/orgs/**`、`/accounts/**`、`/permissions/**`、`/role-templates/**`、`/security-policies/**`、`/sessions/**`、`/org/**`、`/delegations/**`、`/public-curators`、`/admin/**`（死信） | 管理 |
| `/api/biz` | 业务 | `/overview/**`、`/graph/**`、`/assets/**`、`/search/**`、`/copilot/**`、`/alerts/**`、`/alert-rules/**`、`/corroborations/**`、`/corroboration-rulesets/**`、`/merge-suggestions/**`、`/assessments/**`、`/reports/**`、`/report-templates/**`、`/watchlists/**`、`/approvals/**`、`/tasks/**`、`/voiceprints/**`、`/public-graph/**` | 工作台 |
| | | `/admin/**`（本体、公共图谱修正、流程模板） | 管理 |
| `/api/ntf` | 通知交付 | `/ws`（WebSocket）、`/messages/**`、`/todos/**`、`/counters`、`/deliveries/**`、`/grants/**`、`/me/preferences` | 工作台 |
| | | `/admin/**` | 管理 |
| `/api/audit` | 审计 | `/records/**`、`/traces/**`、`/exports/**`、`/verifications/**`、`/anchors`、`/gaps`、`/security-alerts/**`、`/security-alert-rules`、`/stats` | 管理 |
| `/api/model` | 模型引擎 | `/admin/**`、`/jobs/**`、`/org-external/**` | 管理 |
| `/api/model` | 模型引擎 | `/v1/translate`、`/v1/summarize`（新闻翻译、分析页摘要，权限点 me.model:invoke，超时 90 秒；其他 `/v1/**` 不开放）、`/voiceprints/**`、`/jobs/**` | 工作台 |
| `/api/source` | 信源 | `/admin/**` | 管理 |
| `/api/data` | 数据/知识 | `/admin/**` | 管理 |

**任何前缀下的 `/internal/**` 都不放行**，即使路由表写错，网关也在 `RouteWhitelistFilter` 中统一拦截。

说明：

- 工作台访问素材、图谱、检索、上传、问答都经过业务服务（与架构方案一致），不直接访问数据/知识服务、信源服务和模型引擎。工作台直接访问的只有账号权限服务（登录和当前用户）和通知交付服务（消息、待办、WebSocket）：这两类是通用功能，经业务服务转发没有意义，WebSocket 也不适合多转一层。
- 组织管理员维护流程定义（`/approvals/process-definitions`）和报告模板（`/report-templates`）走业务服务的工作台路径，由权限点 `biz.process:manage`、`biz.report-template:manage` 控制，网关不按管理类处理。

### 2.1 本文对其他服务接口的补充

路由表中有几组路径在各服务的设计中还没有定义，需要补进相应文档：

| 服务 | 补充的接口 | 说明 |
| --- | --- | --- |
| 业务服务 | `/voiceprints/**` | 转发模型引擎的声纹登记、解除、以声搜声。工作台不直接访问模型引擎 |
| 业务服务 | `/public-graph/**`（工作台）、`/admin/public-graph/**`（管理） | 公共图谱浏览、错误报告；公共数据管理员的合并、拆分、否决和错误报告处理（《业务服务详细设计》8.2 只列了操作，没有给路径） |
| 模型引擎 | `GET /org-external`、`POST /org-external:request`、`POST /org-external:disable`、`POST /org-external/{org_id}/approve`、`/reject` | 组织外部处理开关的申请、关闭、审批（权限点已在 9 章定义） |
| 公共 SDK | `/admin/dead-letters`、`/admin/dead-letters/{id}/replay`、`/discard` | 每个服务都由 SDK 提供死信查看和重放接口，权限点 `<服务>.dead-letter:manage`，预置给 SYS_ADMIN。管理台按服务汇总显示 |

---

## 3. 限流、超时与熔断

### 3.1 限流

使用 Redis 令牌桶（`RequestRateLimiter`），默认值如下，系统管理员可在 Nacos 中调整：

| 对象 | 维度 | 默认速率 | 突发 | 超出时 |
| --- | --- | --- | --- | --- |
| 登录、双因素、修改密码 | 客户端 IP | 每分钟 20 次 | 20 | `GW-LIMIT-0001` |
| 刷新令牌 | 客户端 IP | 每分钟 60 次 | 60 | `GW-LIMIT-0001` |
| 普通接口 | 账号 | 每秒 20 次 | 60 | `GW-LIMIT-0001` |
| 普通接口 | 组织 | 每秒 300 次 | 600 | `GW-LIMIT-0002` |
| 问答、报告起草（SSE） | 账号 | 每分钟 10 次 | 10 | `GW-LIMIT-0003` |
| 导出类接口（`/reports/*/export`、`/exports`） | 账号 | 每小时 20 次 | 5 | `GW-LIMIT-0003` |
| 态势地图瓦片、字形（`/api/source/situation/tiles/**`、`/glyphs/**`，2026-12-24） | 账号 | 每秒 100 次 | 400 | `GW-LIMIT-0001` |

- 超出时返回 429，带 `Retry-After` 响应头。
- 规则可以用 `exclude-paths` 排除路径（2026-12-24）：地图一屏要几十个瓦片，瓦片和字形不计入“普通接口/账号”规则，只计入上表单独的一条。同一请求命中的多条规则都要通过。
- 同一个工号的登录失败锁定由账号权限服务按安全策略处理，网关只按 IP 限流，两者互相补充。
- 限流计数存在 Redis 中。Redis 不可用时限流**放行**（与令牌吊销检查不同：限流失效的后果是可用性风险，吊销检查失效的后果是安全风险）。

### 3.2 超时与重试

| 路由 | 响应超时 | 重试 |
| --- | --- | --- |
| 默认 | 10 秒 | 只对 `GET` 重试 1 次，只在连接失败时重试 |
| `/api/biz/overview/brief` | 90 秒（AI 态势简报调用模型） | 不重试 |
| `/api/biz/overview/**` | 5 秒（业务服务内部对各下游 2 秒超时，返回 `partial: true`） | 同上 |
| `/api/biz/copilot/**`、`/api/biz/reports/*/draft` | 120 秒，SSE 流式，关闭响应缓冲 | 不重试 |
| `/api/ntf/ws` | 无响应超时；空闲 60 秒没有心跳时断开 | 不重试 |
| 导出类 | 30 秒（导出是异步任务，接口只返回任务 ID） | 不重试 |

写请求不在网关重试。客户端重试时带同一个 `Idempotency-Key`，由 SDK 保证只执行一次。

### 3.3 熔断

- 每条路由一个熔断器：最近 50 次请求中失败率超过 50%，或慢调用（超过超时时间的 80%）比例超过 80% 时打开，30 秒后半开试探。
- 熔断打开时直接返回 503 `GW-SYS-0002`（服务暂时不可用）。前端显示该模块不可用，不影响其他模块。
- 只统计超时和连接失败（含下游域名无法解析）。下游返回的 4xx、5xx 响应原样转发，不计入失败率：要计入就必须把下游响应替换成网关错误。下游整体不可用时表现为连接失败或超时，同样触发熔断。

---

## 4. 令牌与 Cookie

### 4.1 refresh_token Cookie

| 属性 | 值 | 原因 |
| --- | --- | --- |
| 名称 | `basira_rt` | |
| `HttpOnly` | 是 | JavaScript 读不到 |
| `Secure` | 是 | 只走 HTTPS |
| `SameSite` | `Strict` | 其他站点发起的请求不会带上它 |
| `Path` | `/api/iam/auth` | 只发送给登录、刷新、退出接口，其他请求不带 |
| `Max-Age` | 等于会话剩余有效期（`session_expires_at`） | 会话过期后浏览器自动删除 |
| `Domain` | 不设置 | 只对当前域名有效，工作台和管理台的会话互相独立 |

### 4.2 各接口的处理

| 接口 | 网关的处理 |
| --- | --- |
| `POST /api/iam/auth/login`、`/auth/mfa/verify`、`/auth/mfa/enroll/confirm`、`/auth/password/change-by-ticket` | 响应中含 `refresh_token` 时：写入 Cookie，从响应体中删除。只返回 `access_token`、到期时间和会话到期时间 |
| `POST /api/iam/auth/refresh` | 请求体为空，网关从 Cookie 取出 refresh_token，写入请求体再转发；响应同上，用新 refresh_token 覆盖 Cookie。Cookie 不存在时直接返回 401 |
| `POST /api/iam/auth/logout` | 原样转发（账号权限服务按 access_token 中的会话 ID 结束会话）；无论结果如何都清除 Cookie |

**CSRF 防护**：Cookie 只发往 `/api/iam/auth` 下的接口，上表所有接口再加两项检查（登录也检查，防止把受害者登录到攻击者的账号）：请求的 `Origin` 必须是配置的前端域名之一；请求必须带自定义请求头 `X-Basira-Client: web`（跨站表单无法设置自定义请求头）。网关检查后删除该请求头。

### 4.3 access_token

- 前端只把 access_token 保存在内存中，不写 `localStorage`、`sessionStorage` 或 Cookie。刷新页面后，前端先调用一次 `/auth/refresh` 恢复会话。
- access_token 有效期 15 分钟（账号权限服务设计 1.7）。

---

## 5. 安全响应头

所有响应都加上：

| 响应头 | 值 |
| --- | --- |
| `Strict-Transport-Security` | `max-age=31536000; includeSubDomains`。**使用自签证书期间不发送**（见 5.1） |
| `X-Content-Type-Options` | `nosniff` |
| `X-Frame-Options` | `DENY` |
| `Referrer-Policy` | `no-referrer` |
| `Cache-Control` | API 响应一律 `no-store` |
| `Content-Security-Policy` | 由入口 Nginx 为前端页面设置（见《前端详细设计》7.2），API 响应设为 `default-src 'none'` |

删除下游服务返回的 `Server`、`X-Powered-By` 等暴露实现细节的响应头。

### 5.1 第一版使用自签证书（2026-12-15 确认）

第一版先用自签证书，以后换成正式证书。做法：

- **自建一个根 CA**，用它给三个域名签发证书，不给每个域名单独自签。根 CA 证书安装到使用者电脑的“受信任的根证书”中（可以由甲方 IT 统一下发）。
- 必须安装根证书，不能只靠在浏览器中“继续访问”：浏览器对页面本身的证书警告可以手动跳过，但页面中向 `files` 域名发起的上传、下载请求和 WebSocket 连接遇到不受信任的证书时会直接失败，不会弹出提示。
- 使用自签证书期间**不发送 HSTS**。HSTS 生效后浏览器不再允许跳过证书错误，根证书没装好的电脑会完全打不开系统。换成正式证书后再开启。
- 根 CA 私钥离线保存，与密钥同样处理（《部署与运维设计》6.2）。
- 换正式证书只需替换入口 Nginx 上的证书文件并开启 HSTS，应用不需要改动。

---

## 6. 错误响应

网关自己产生的错误使用与 SDK 相同的响应结构，按 `Accept-Language` 返回中文、英文或阿拉伯文的 `message`：

```json
{ "code": "GW-AUTH-0002", "message": "登录已过期", "data": null, "trace_id": "4bf92f35…" }
```

| 错误码 | HTTP | 含义 | 前端处理 |
| --- | --- | --- | --- |
| `GW-AUTH-0001` | 401 | 令牌无效 | 回到登录页 |
| `GW-AUTH-0002` | 401 | 令牌已过期 | 刷新令牌后重试原请求 |
| `GW-AUTH-0003` | 401 | 不接受服务令牌 | 回到登录页 |
| `GW-AUTH-0004` | 401 | 会话已被吊销（退出、强制下线、账号停用） | 回到登录页，提示原因 |
| `GW-PERM-0001` | 403 | 来源 IP 不在管理白名单内 | 显示“当前网络不允许访问管理功能” |
| `GW-PERM-0002` | 403 | 缺少管理类角色 | 显示无权限页 |
| `GW-PERM-0003` | 403 | CSRF 检查未通过 | 回到登录页 |
| `GW-LIMIT-0001` ~ `0003` | 429 | 限流 | 按 `Retry-After` 提示稍后再试 |
| `GW-SYS-0001` | 502 | 下游返回了无法解析的错误 | 显示通用错误和 trace_id |
| `GW-SYS-0002` | 503 | 熔断打开 | 显示该模块暂不可用 |
| `GW-SYS-0003` | 503 | 依赖的 Redis 不可用 | 显示系统维护中 |
| `GW-SYS-0004` | 504 | 下游超时 | 显示通用错误和 trace_id |
| `GW-NOTFOUND-0001` | 404 | 路径不在白名单中 | 显示 404 |

下游返回的 5xx 响应体原样转发（SDK 已经屏蔽了内部细节）。

---

## 7. 审计与日志

- 网关**不发审计事件**。登录、权限拒绝、敏感操作由各服务的 SDK 记录，网关再记一份会重复。
- 例外：网关拒绝的请求下游看不到，所以以下情况由网关发审计事件（经 Kafka 主题 `audit.events`，网关没有数据库，不用 outbox，发送失败时写本地日志并告警）：
  - 管理类接口被 IP 白名单拒绝；
  - 外部请求携带服务令牌；
  - 同一 IP 在 1 分钟内超过 20 次令牌校验失败（可能在试探令牌）。
- 访问日志记录：时间、trace_id、账号 ID、组织 ID、方法、路径（不含查询参数中的值）、状态码、耗时、客户端 IP。**不记录** `Authorization`、Cookie 和请求体。日志进入 Loki（见《部署与运维设计》5.1）。
- 指标（Prometheus）：各路由的请求量、延迟分位数、4xx/5xx 数、限流次数、熔断状态、令牌校验失败数。

---

## 8. 实现

| 项 | 内容 |
| --- | --- |
| 模块 | `platform/basira-gateway`，Spring Cloud Gateway（WebFlux 版本） |
| 依赖 | `basira-sdk-core`（令牌校验、错误码）、`basira-sdk-security`（`TokenClaims`）；不依赖 SDK 的 Servlet 部分和数据部分 |
| 配置 | 路由白名单、限流参数、IP 白名单、前端域名列表放在 Nacos，支持热更新 |
| 端口 | 8080 |
| 选择 WebFlux 的原因 | WebSocket 和 SSE 长连接多，WebFlux 不会为每个连接占用一个线程；Spring Cloud Gateway 的 MVC 版本对 WebSocket 的支持不完整 |

### 8.1 路由表补充（2026-12-16）

第一期补充的功能对路由白名单（`basira.gateway.services.*`）的修改：

| 服务 | 分组 | 增加 | 说明 |
| --- | --- | --- | --- |
| 业务服务 | 工作台 | `/alert-rules:dry-run`、`/geo-layers/**` | 规则试运行；导航精度降级图层，业务服务转发到数据服务。“`:动作`”是路径的一部分，需要单独列出 |
| 业务服务 | 工作台 | 去掉 `/voiceprints/**` | 业务服务没有这个接口，声纹走模型引擎 |
| 信源服务 | 工作台 | `/searches`、`/searches/**`、`/search-sources` | 按需搜索 |
| 模型引擎 | 工作台 | `/voiceprints`、`/voiceprints/**` | 声纹库（查看、登记、解除） |

数据服务仍然只有管理分组：工作台读数据都经过业务服务。测试 `phaseOneWorkbenchEndpointsAreRouted` 用实际配置检查以上路径。

---

## 9. 测试与验收

| 范围 | 用例 |
| --- | --- |
| 白名单 | 未列出的路径返回 404；任何前缀下的 `/internal/**` 返回 404；`/api/model/v1/embed`、`/api/model/v1/copilot` 返回 404（2026-12-31 起 `/v1/translate`、`/v1/summarize` 对工作台开放） |
| 令牌 | 篡改签名、过期、签发方不对、服务令牌、已吊销的 sid 都被拒绝，错误码正确；JWKS 轮换后新令牌能通过 |
| 请求头 | 客户端伪造的 `X-Org-Id`、`X-Basira-*`、`X-Forwarded-For` 不会到达下游 |
| Cookie | 登录响应体中没有 refresh_token；Cookie 属性正确；没有 `Origin` 或 `X-Basira-Client` 的刷新请求被拒绝；退出后 Cookie 被清除 |
| 管理接口 | 普通成员令牌访问 `/api/iam/orgs` 返回 `GW-PERM-0002`；白名单外 IP 返回 `GW-PERM-0001` 且有审计记录 |
| 限流 | 超出后返回 429 和 `Retry-After`；Redis 停止时普通请求放行、需校验令牌的请求返回 503 |
| 熔断 | 下游连续 5xx 后熔断打开，30 秒后恢复；4xx 不触发熔断 |
| 长连接 | SSE 逐段到达浏览器，没有被缓冲；WebSocket 通过子协议传令牌能连通，令牌无效时握手失败 |
| 性能 | 单实例 2 核 4G，令牌校验加转发的额外延迟 P99 不超过 10 毫秒，吞吐不低于 3000 次/秒 |

---

## 10. 待确认事项

- [ ] **管理接口 IP 白名单**：甲方是否有固定的管理终端网段？没有时默认不限制。
- [x] **域名与证书**：工作台、管理台、对象存储各用一个域名；第一版先用自签证书，以后换正式证书（2026-12-15 确认，做法见 5.1）。

## 11. 实现补充（2026-12-17）

- **动态配置**：路由、限流规则、管理接口来源网段和角色可以写在挂载的文件中（默认 `/etc/basira/gateway/dynamic.yml`，Helm 的 ConfigMap `basira-gateway-dynamic`），网关每 10 秒检查文件摘要，变化时重新绑定、校验并生效；校验失败保留原配置并计数。不需要重启，也不依赖配置中心。
- **指标**：`basira.gateway.rejected{code}`（各类拒绝）、`basira.gateway.rate_limited{rule}`、`basira.gateway.config_reloads{outcome}`。
- 管理接口新增：账号权限 `/service-clients/**`，审计 `/archives/**`。
- 动态配置文件中的列表（`rate-limits`、各服务的 `*-paths`）整体替换原列表，不是追加；修改时写出完整列表。地址或占位符无法解析的配置整体拒绝。
- 数据服务工作台路由：`/api/data/kb/**`。
