# WebShell — 基于 Java 的 Web SSH 终端 · 产品与技术规格书

> 版本 v0.2 · 状态：待评审
> 定位：浏览器里直接 SSH 到自己管理的服务器进行运维操作，类似 Wetty / Shell In A Box / WebSSH2 的 Java 实现，并在此基础上提供命令库与多主机批量执行。
>
> 变更记录：
> - v0.2：新增 F5 命令管理、F6 批量执行；新增对应接口/数据模型/安全项；里程碑调整（SFTP 顺延至 M5）。
> - v0.1：初稿。

---

## 1. 背景与目标

运维人员经常在不可信或没有本地 SSH 客户端的环境（平板、跳板机受限、客户现场）下需要登录服务器。本项目提供一个自托管的 Web 终端：

- 打开浏览器网页即可获得完整交互式终端（vim / top / htop 可正常使用）；
- 常用命令入库管理，可一键插入终端，也可批量下发到多台主机执行并汇总结果；
- 服务器凭据集中加密管理，不在客户端落盘；
- 所有会话可审计、可回放，满足合规需求。

**非目标（v1 不做）：**

- 不做多人协作/屏幕共享；
- 不做 SSH 端口转发 / SOCKS 代理 / Agent Forwarding（安全风险高，后续版本再评估）；
- 不做 RDP / VNC / Telnet 等其他协议；
- 不做危险命令的服务端内容审查/审批流（见开放问题 Q6）。

### 基本假设（如与实际不符需调整 spec）

| # | 假设 |
|---|------|
| A1 | 单机部署、小团队使用（≤ 50 用户、并发 ≤ 50 交互会话），非互联网公开服务 |
| A2 | 目标服务器均为使用方自己拥有或被授权管理的机器 |
| A3 | 生产部署在 HTTPS 反向代理之后（Nginx/Caddy），应用本身只出 WSS/HTTP |

---

## 2. 技术选型

| 层 | 选型 | 理由 |
|----|------|------|
| 后端框架 | Spring Boot 3.x + Java 21 LTS | 生态成熟，WebSocket 支持完善 |
| WebSocket | Spring 原生 `WebSocketHandler`（二进制透传） | 终端是字节流，STOMP 纯属负担，不用 |
| SSH 客户端库 | **SSHJ**（`com.hierynomus:sshj`，首选）；备选 Apache MINA SSHD | SSHJ API 简洁（connect/auth/PTY/shell/exec 一目了然）；MINA 功能更全可作升级备选；JSch 原版已停止维护，排除 |
| 终端前端 | xterm.js 5 + addon-fit / addon-web-links / addon-search | 事实标准 |
| 前端框架 | Vue 3 + Vite + TypeScript | 轻量、单页即可 |
| 数据库 | 默认嵌入式 H2（文件模式），生产可切 PostgreSQL | 单机部署零依赖起步 |
| 认证 | Spring Security + 服务端 Session Cookie | 同源部署下 WS 握手自动携带 Cookie，避免 token 泄露到 URL/日志 |
| 异步执行 | Java 21 虚拟线程 + `Semaphore` 限并发 | 批量执行大量阻塞式 SSH 连接，虚拟线程天然合适 |
| 构建/部署 | Maven 单模块（前端产物打进 jar）+ Docker 镜像 | `java -jar app.jar` 一键跑 |

---

## 3. 总体架构

```
浏览器 (xterm.js / 命令面板 / 批量任务页)
   │  WSS (binary + JSON text 控制帧)  ·  REST (命令/任务/主机)
   ▼
Spring Boot
 ├── AuthFilter / Spring Security      ← 登录态校验
 ├── TerminalWebSocketHandler          ← 每个 WS 连接 ↔ 一个 SSH 会话（交互式，PTY + shell）
 ├── CommandService                    ← 命令库 CRUD、占位符校验
 ├── BatchService                      ← 批量任务编排：线程池 + 每主机一个 exec 通道
 ├── HostService                       ← 主机/凭据 CRUD，AES-GCM 解密
 ├── AuditService                      ← 会话元数据 + asciinema v2 录制 + 批量任务留痕
 ▼
SSHJ ClientSession
 ├── shell channel (PTY)               ← 交互终端
 └── exec channel（非交互）            ← 批量执行，收集 stdout/stderr/exit code
   ▼
目标服务器 sshd
```

数据流要点：

- **交互终端**：WS 连接建立后，后端从 DB 取主机凭据、发起 SSH 连接、请求 PTY 并打开 shell；之后**二进制帧即终端裸字节流**，双向直通，不解析内容（低延迟）；控制信息（resize、心跳）走 **text 帧 JSON**。
- **批量执行**：与终端完全解耦，走 REST 创建任务；服务端对每台主机开独立 SSH 连接 + exec 通道非交互执行，结果落库，前端轮询。

---

## 4. 功能需求

### F1 认证与账号

- F1.1 用户名 + 密码登录，BCrypt 存储；登录失败 5 次锁定 10 分钟（内存计数即可）。
- F1.2 会话有效期 12h，空闲 30 分钟自动登出（前端跳转）。
- F1.3 v1 只做两种角色：`ADMIN`（全部功能）、`USER`（仅终端 + 自己的主机）。不做细粒度权限。

### F2 主机管理

- F2.1 主机记录字段：名称、hostname、port（默认 22）、登录用户名、认证方式（密码 / 私钥）。
- F2.2 凭据（密码明文或私钥 PEM）用 **AES-256-GCM** 加密后入库；主密钥来自环境变量 `WEBSHELL_MASTER_KEY`（或 KMS），**绝不入库**。
- F2.3 主机公钥指纹采用 **TOFU（首次信任）**：首次连接成功后记录指纹；之后指纹变化则**拒绝连接并在页面明确告警**，不提供"忽略继续"按钮。
- F2.4 支持主机分组/标签、备注；ADMIN 可见全部主机，USER 只见分配给它的主机。

### F3 Web 终端（核心）

- F3.1 点击主机卡片 → 打开终端标签页，建立 WS 连接并弹出 shell。
- F3.2 支持多标签同时连接不同/相同主机。
- F3.3 终端窗口 resize 时实时调整远端 PTY 尺寸（窗口变化、全屏切换均生效）。
- F3.4 交互正确性验收基准：`vim`、`htop`、`less`、Tab 补全、Ctrl+C、方向键、中文输入与显示均正常（即 PTY 模式配置正确，TERM=xterm-256color）。
- F3.5 心跳：客户端每 30s 发送控制帧；服务端 60s 未收到任何帧视为死连接，主动清理。SSH 层开启 keepalive（每 30s）。
- F3.6 断线处理：WS 断开即终止 SSH 会话（v1 不做会话保持，页面提示并提供一键重连）。
- F3.7 空闲超时：终端 15 分钟无输入输出自动断开（可配置）。
- F3.8 错误呈现：凭据错误、网络不通、指纹变更等在终端区域以明确文案提示，而非静默失败。

### F4 审计与录制

- F4.1 每次会话记录元数据：用户、主机、开始/结束时间、来源 IP、结束原因。
- F4.2 终端输出流录制为 **asciinema v2 格式**（带相对时间戳的 JSON lines），存储于 `data/recordings/{sessionId}.cast`。
- F4.3 审计页：按用户/主机/时间段查询会话列表，点击可**网页回放**（asciinema-player 接入，v1 只读回放，不提供下载）。
- F4.4 录制开关可按主机配置，默认开启；关闭录制的操作本身写审计日志。
- F4.5 批量任务的审计与交互会话同级：任务创建、命令全文、每台主机的结果均落库留痕（见 F6.9）。

### F5 命令管理

- F5.1 命令条目：名称、内容（支持多行）、标签、说明。**个人命令**仅本人可见；**共享命令**由 ADMIN 发布，全员可用；ADMIN 可停用/删除共享命令。
- F5.2 占位符：内容支持 `{{var}}` 占位符（如 `systemctl restart {{service}}`）。无论插入终端还是批量执行，运行前弹出填写框，**所有占位符必填**，未填不允许执行；填充值原样替换，不做 shell 转义（执行者本就有该主机 shell 权限，转义无安全增益）。
- F5.3 终端快捷面板：终端页侧栏命令列表（含搜索、按最近使用排序）；选中并填好占位符后，**默认只插入到当前输入行、不自动回车**，由用户确认后手动执行；面板提供"插入并执行"开关（会话内记忆）。
- F5.4 使用计数与最近使用时间记录，用于排序。
- F5.5 命令库变更（创建/修改/删除共享命令）写审计日志。

### F6 批量执行

- F6.1 任务创建：选择命令（来自命令库或临时输入，占位符同 F5.2）+ 勾选多台主机（支持按分组全选）+ 超时时间（默认 60s，上限 300s）。
- F6.2 执行方式：每台主机独立 SSH 连接 + **exec 通道非交互执行**（无 PTY），收集 `stdout` / `stderr` / `exit code` / 耗时；命令通过 stdin 不传入，仅作为 exec 命令串下发。
- F6.3 并发与限额：服务端信号量默认并发 10（可配置）；单任务主机数上限 100；单用户同时运行中的任务上限 3。
- F6.4 结果展示：每台主机一个结果卡片——状态（`PENDING / RUNNING / SUCCESS / FAILED / TIMEOUT`）、exit code、耗时、stdout/stderr（等宽字体展示，可展开/折叠）；顶部汇总栏（总数/成功/失败/超时/进行中）。
- F6.5 进度获取：前端 **2s 轮询** `GET /api/batch-tasks/{id}`（exec 模式输出在结束时一次性可得，轮询足够；不做 SSE/WS 推送）。
- F6.6 任务历史：任务与逐主机结果保留 90 天（定时清理）；支持查看历史详情、以相同参数**重新执行**（生成新任务，不覆盖原记录）。
- F6.7 非交互限制（必须明示用户）：exec 通道没有 TTY，需要交互的命令会失败或挂起至超时——`vim/top`、`sudo` 需要密码、`passwd`、脚本中途 `read` 等。任务创建页对此有固定提示文案。
- F6.8 执行前确认：创建任务弹窗展示**命令全文与受影响主机列表/数量**，用户二次确认后才提交；任务中只要包含一台未授权主机，**整个任务拒绝**（不做部分执行）。
- F6.9 审计：任务创建即落库（用户、命令全文、主机清单、参数），每台主机结果回填；与交互会话出现在同一审计页，可按"任务类型"筛选。

### F7 SFTP 文件管理（M5 里程碑，可选）

- F7.1 主机会话旁的文件面板：目录浏览、上传、下载、重命名、删除、修改权限。
- F7.2 上传/下载单文件上限 500MB，走独立 HTTP 接口而非 WS。

---

## 5. 接口设计

### 5.1 REST（`/api`，JSON）

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/login` | 登录，成功后设置 Session Cookie |
| POST | `/api/logout` | 登出 |
| GET / POST / PUT / DELETE | `/api/hosts[/{id}]` | 主机 CRUD（凭据只写不读：GET 响应永不回传凭据，仅回传"已设置"标记） |
| POST | `/api/hosts/{id}/test` | 连通性测试（建立并立即关闭 SSH 连接） |
| GET / POST / PUT / DELETE | `/api/commands[/{id}]` | 命令库 CRUD；`shared=true` 的写操作仅 ADMIN |
| GET | `/api/sessions` | 审计会话列表（分页、过滤，含批量任务） |
| GET | `/api/sessions/{id}/recording` | 回放流（asciinema cast） |
| POST | `/api/batch-tasks` | 创建并立即执行批量任务 |
| GET | `/api/batch-tasks[?user=&host=&status=&page=]` | 任务历史列表（分页） |
| GET | `/api/batch-tasks/{id}` | 任务详情 + 逐主机结果（轮询端点） |
| POST | `/api/batch-tasks/{id}/rerun` | 以相同参数重跑，生成新任务 |

批量任务创建请求示例：

```json
POST /api/batch-tasks
{
  "commandText": "systemctl restart {{service}} && systemctl status {{service}} --no-pager",
  "variables": { "service": "nginx" },
  "hostIds": [1, 2, 3, 7],
  "timeoutSec": 60
}
```

响应（任务已受理，异步执行）：

```json
{ "taskId": 501, "status": "RUNNING", "total": 4 }
```

### 5.2 WebSocket 协议（`/ws/terminal`，仅交互终端使用）

- 握手：同源 Cookie 自动认证；查询参数 `hostId`、初始 `cols`、`rows`。
- 首条服务端消息（text）：

```json
{ "type": "connected", "sessionId": 1024, "fingerprint": "SHA256:xxxx" }
```

- 失败时（text 后关闭连接）：

```json
{ "type": "error", "code": "AUTH_FAILED", "message": "凭据错误" }
```

错误码枚举：`AUTH_FAILED` / `HOST_UNREACHABLE` / `HOSTKEY_CHANGED` / `HOST_NOT_FOUND` / `FORBIDDEN` / `IDLE_TIMEOUT`。

- 数据通道：
  - 客户端 → 服务端：**binary** = 终端输入字节；**text** = 控制帧：
    - `{"type":"resize","cols":120,"rows":40}`
    - `{"type":"ping"}`（服务端回 `{"type":"pong"}`）
  - 服务端 → 客户端：**binary** = 终端输出字节；**text** = 控制帧（pong / closed：`{"type":"closed","reason":"..."}`）。

---

## 6. 数据模型（核心表）

```sql
users(id, username UNIQUE, password_hash, role, enabled, created_at)

hosts(id, name, hostname, port, ssh_username,
      auth_type,            -- PASSWORD | KEY
      secret_cipher BLOB,   -- AES-256-GCM 密文（密码或私钥 PEM）
      secret_nonce BLOB,    -- GCM nonce
      host_key_fingerprint, -- TOFU 记录，可空
      allow_recording BOOL DEFAULT TRUE,
      owner_id FK users, group_name, remark, created_at)

host_acl(host_id, user_id)          -- USER 角色的主机授权

commands(id, name, content, tags, remark,
         shared BOOL DEFAULT FALSE, owner_id FK users,
         use_count, last_used_at, created_at, updated_at)

batch_tasks(id, command_text, variables_json, timeout_sec,
            status,             -- RUNNING | FINISHED | PARTIAL | REJECTED
            total_hosts, success_count, failed_count, timeout_count,
            user_id FK, client_ip, created_at, finished_at)

batch_task_results(id, task_id FK, host_id FK,
                   status,       -- PENDING | RUNNING | SUCCESS | FAILED | TIMEOUT
                   exit_code, duration_ms, error_msg,
                   stdout CLOB,  -- 截断至 1MB
                   stderr CLOB)
```

> `batch_tasks.status`：`FINISHED` = 全部成功；`PARTIAL` = 存在失败/超时；任务内任一结果失败即整体至少 PARTIAL。

---

## 7. 安全需求（验收必查项）

| # | 要求 |
|---|------|
| S1 | 仅允许 HTTPS/WSS 对外（反代终结 TLS）；应用检测到 `X-Forwarded-Proto: http` 时在 UI 显著警告 |
| S2 | 所有 `/api/**` 与 `/ws/**` 必须已登录，匿名一律 401；WS 握手阶段完成鉴权，未登录直接拒绝 |
| S3 | 凭据加密存储（AES-256-GCM），主密钥仅存在于环境变量/KMS；DB 泄露不等于凭据泄露 |
| S4 | TOFU 主机指纹校验，指纹变更默认拒绝且无跳过入口 |
| S5 | **目标地址防护**：默认拒绝连接到环回、链路本地（169.254.0.0/16）、云元数据（如 100.64.0.0/10 及常见元数据 IP 段）以及应用自身地址；可配置 CIDR 白名单模式（推荐内网部署时启用白名单）。**交互终端与批量执行共用此校验** |
| S6 | 空闲超时（F3.7）与登录防爆破（F1.1）必须默认开启 |
| S7 | 审计不可绕过：交互会话元数据在 SSH 连接建立前落库；批量任务在执行前落库（含命令全文与主机清单）；录制失败时按配置决定"断开会话"或"告警继续"（默认断开） |
| S8 | Cookie：`HttpOnly; Secure; SameSite=Strict`；登录接口带 CSRF 防护 |
| S9 | 私钥支持 passphrase；passphrase 与私钥一同加密存储 |
| S10 | 依赖漏洞扫描进 CI（OWASP dependency-check 或 Dependabot） |
| S11 | 批量执行越权防护：任务主机清单中**任一**主机未授权给当前用户 → 整个任务 `REJECTED`，不建立任何 SSH 连接；授权校验在任务落库前完成 |
| S12 | 批量执行必须有执行前二次确认（F6.8）；服务端不做事前命令内容审查，该边界在产品文档中明示（审批流见开放问题 Q6） |
| S13 | 批量执行资源上限服务端强制：主机数 ≤ 100、并发 ≤ 配置值、单主机超时 ≤ 300s、输出截断 ≤ 1MB、单用户运行中任务 ≤ 3，防止资源耗尽 |

---

## 8. 非功能需求

- **延迟（交互终端）**：同机房目标机，按键→回显往返 P95 < 100ms（二进制透传、避免逐字符 flush 服务端缓冲）。
- **容量（交互终端）**：单实例并发 50 个活跃会话、512MB 堆内稳定运行 24h 无泄漏（WS 与 SSH 资源必须成对释放，这是重点测试项）。
- **容量（批量执行）**：单任务 100 主机、并发 10 时，任务建立到全部完成（60s 超时命令）总时长可预期；任务结束后所有 SSH 连接与线程可回收（泄漏测试同上）。
- **兼容**：Chrome / Edge / Firefox 最新两个大版本。
- **部署**：提供 Dockerfile 与 docker-compose（含 PostgreSQL 可选编排）；配置外置（`application.yaml` + 环境变量）。
- **可观测**：Spring Actuator 暴露 health/metrics；关键指标：活跃会话数、SSH 连接失败次数、WS 异常断开次数、批量任务运行数/队列等待数、批量主机执行失败次数。
- **日志**：应用日志不记录终端内容、批量输出与凭据；审计内容只进录制文件/结果表并限制访问权限。

---

## 9. 里程碑

| 里程碑 | 内容 | 完成标志 |
|--------|------|----------|
| M0 脚手架 | 登录、用户、主机 CRUD（无 SSH） | 可登录并在页面增删改主机 |
| M1 核心链路 | WS ↔ SSHJ ↔ PTY 透传，单主机终端可用 | F3.4 全部验收项通过 |
| M2 完整化 | 私钥认证、多标签、resize、心跳、空闲超时、错误呈现、目标地址防护 | F2/F3 全项通过 |
| M3 审计 | 会话录制（asciinema v2）、审计列表、网页回放 | F4 全项通过 |
| M4 命令管理与批量执行 | 命令库 CRUD + 终端快捷面板；批量任务创建/执行/结果/历史/重跑 | F5/F6 全项通过，S11–S13 过检 |
| M5 增强（可选） | SFTP 面板（F7）、2FA、tmux 持久会话 | 另行细化 spec |

---

## 10. 测试与验收

- **单元**：凭据加解密、TOFU 判断、CIDR 防护规则、心跳状态机、占位符解析（未闭合 `{{`、未知变量、多行命令）、批量任务状态机（FINISHED/PARTIAL 判定）。
- **集成**：Testcontainers 起真实 sshd 容器（如 `linuxserver/openssh-server`），跑通 密码/私钥 登录、resize、中文输出、指纹变更拒绝；
  批量执行专项：`echo` 正常路径与 exit code 断言、非零退出、stderr 捕获、`sleep 300` 触发超时并被终止、多主机部分失败（停掉一台容器）汇总为 PARTIAL、输出超 1MB 截断、越权主机整单 REJECTED、相同参数重跑生成新任务。
- **端到端（手工清单）**：vim/htop 渲染、Ctrl+C、断网重连提示、空闲超时断开、回放完整还原操作；命令面板插入不回车 → 手动回车生效；创建 20 主机批量任务观察轮询进度与汇总。
- **资源泄漏**：脚本化建立/断开 500 次交互连接、提交 50 个批量任务，比对线程数与文件句柄稳定。
- **安全检查**：S1–S13 逐条过检（匿名访问、直接连元数据地址、伪造 WS 握手、越权批量任务、超限参数绕过等用例）。

---

## 11. 开放问题（评审时定）

1. 是否需要 2FA（TOTP）？影响 M2 还是放 M5。
2. 部署形态是公网 VPS 还是纯内网？决定 S5 用黑名单还是白名单模式。
3. 合规上是否要求"会话必须录制、失败即断"（S7 默认值）？
4. 是否需要数据库审计导出（CSV/syslog 转发）？
5. 团队规模若超过 ~10 人是否需要主机按组授权的更细 ACL？
6. 批量执行是否需要危险命令审批流（如 `rm -rf` 拦截、双人审批）？v1 明确不做内容审查，若合规要求再立项。
7. 批量执行后续是否需要"脚本下发"（上传 .sh 到目标机执行并回收产物）？若需要，涉及临时文件落盘策略，建议与 SFTP（M5）一起设计。
