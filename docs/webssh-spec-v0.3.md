# WebShell — v0.3 功能增强提案 · 产品与技术规格书

> 版本 v0.3-proposal · 状态：M5a/M5b 已实施，其余待评审
> **实施状态（2026-09）**：F8（TOTP）、F9（会话暂留，tmux 模式未做）、F12.1/12.2（审计导出/录制下载）、F14.1/14.2/14.3（搜索/OSC 52/信息条）已实现并通过验证；F7（SFTP）、F10、F11、F13、F15 及 F12.3 syslog 未实施。实施中的偏差：恢复不做输出回填（回放为准）、"记住此设备"通过绑定开通时间的 HMAC Cookie 实现。
> 基于 v0.2 规格（[webssh-spec.md](webssh-spec.md)）与当前实现（M0–M4 已交付）整理；v0.2 中的 M5 可选项与开放问题 Q4/Q7 在本文档中细化。
>
> 变更记录：
> - v0.3-proposal：初稿。细化 SFTP（F7）、新增 2FA / 会话暂留 / 主机导入导出 / 批量执行增强 / 审计增强 / 主密钥轮换 / 终端体验细节（F8–F14）。

---

## 1. 背景与目标

v0.2 已交付核心链路（交互终端、审计回放、命令库、批量执行）。本提案回答"下一个版本做什么"，选型原则与 v0.2 一致：

1. **补齐 v0.2 自己画过的饼**：M5 三项（SFTP、2FA、tmux 持久会话）只列条目未细化，应落地或明确放弃；
2. **解决已知边界里最疼的**：切换页面即断终端（终端实例绑定页面 DOM）；
3. **消化开放问题中已有共识方向**：审计导出（Q4）、脚本下发（Q7）；
4. **不扩张非目标**：继续不做协作/屏幕共享、端口转发、多协议、命令内容审查（Q6 仍开放）。

**优先级定义**：P0 = 下一版本必做（小而高价值）；P1 = 主力特性；P2 = 资源允许时做。

## 2. 建议功能总览

| 编号 | 名称 | 优先级 | 一句话理由 | 来源 |
|------|------|--------|-----------|------|
| F7 | SFTP 文件管理 | P1 | v0.2 已规划 M5，运维最高频缺口 | v0.2 M5 |
| F8 | 双因子认证（TOTP） | P0 | 面向内网运维系统，账号安全收益大、实现小 | v0.2 M5 / Q1 |
| F9 | 终端会话暂留与恢复 | P0 | 直接消除"切页断终端"已知边界，纯服务端实现 | README 已知边界 |
| F10 | 主机批量导入/导出 + 连通性巡检 | P2 | 主机数上规模后手工录入不可持续 | 新增 |
| F11 | 批量执行增强（脚本下发/实时输出/导出/Webhook） | P1 | 批量执行是核心卖点，增强性价比高 | Q7 / 新增 |
| F12 | 审计增强（CSV 导出、录制下载、syslog 可选） | P2 | 合规刚需，实现成本低 | Q4 |
| F13 | 主密钥轮换 | P2 | WEBSHELL_MASTER_KEY 泄露或定期轮换时的自救手段 | 新增 |
| F14 | 终端体验细节（搜索、OSC 52 剪贴板） | P0 | 依赖已在 vendor/ 本地化，改动极小 | 新增 |
| F15 | LDAP / OIDC 登录 | P2（远期） | 团队扩大前不做，仅预留设计余地 | 新增 |

**v0.3 非目标**（延续 v0.2 并补充）：不做会话共享观看、不做端口转发/SOCKS、不做 Telnet/RDP、不做命令内容审批流（Q6 继续开放）、不做移动端 App、不做多租户。

---

## 3. 功能需求

### F7 SFTP 文件管理（P1，v0.2 F7 细化）

- F7.1 入口：主机卡片/终端页打开"文件"面板，与终端共用主机授权（ACL）与目标地址防护（S5）校验。
- F7.2 操作：目录浏览、进入子目录、新建目录、重命名、删除（文件/空目录）、修改权限（chmod）、上传、下载。不做在线编辑（编辑器体验差且易与 vim 习惯冲突，后续再议）。
- F7.3 路径安全（S15）：所有路径先经 SFTP `canonicalize` 取规范路径，再校验其在允许根内；允许根默认为**用户远程家目录**，可按主机配置为 `/`（配置项 `webshell.sftp.scope: home | all`，默认 home）。禁止 `..` 逃逸：校验基于 canonicalize 结果而非客户端传入字符串。
- F7.4 传输限制：单文件上传/下载 ≤ 500MB（可配置）；上传走 `multipart/form-data`，服务端流式落临时文件再写远端，不整文件进内存；下载用流式响应。单用户并发传输 ≤ 2。
- F7.5 连接复用：同一用户对同一主机的 SFTP 操作复用一条 SSH 连接（空闲 5 分钟关闭），避免每次点击建连；连接数计入全局 SSH 资源上限。
- F7.6 审计（S15）：浏览/下载为读操作记一条；mkdir/rm/mv/chmod/upload 每次操作写审计日志（用户、主机、路径、操作、结果）；下载行为必须留痕。
- F7.7 错误呈现：权限不足、磁盘满、路径不存在等 SSHD 错误映射为明确中文文案。

### F8 双因子认证 TOTP（P0）

- F8.1 算法：RFC 6238 TOTP（HMAC-SHA1，6 位，步长 30s，容差 ±1 窗口）。在服务端自行实现（约 50 行，仅需 Base32 + HmacSHA1），**不新增第三方依赖**，与项目零依赖交付原则一致。
- F8.2 开通：用户"安全设置"页开通 → 服务端生成随机密钥（20 字节）→ 展示 `otpauth://totp/WebShell:{username}?issuer=WebShell` 二维码（前端本地渲染，密钥不经过日志）→ 输入一个有效验证码激活。激活时一次性展示 **10 个恢复码**，每个以 SHA-256 哈希存储、单次有效。
- F8.3 登录：开启后密码校验通过 → 要求输入 6 位验证码或任一恢复码；验证码尝试次数并入 F1.1 防爆破计数（5 次锁 10 分钟）。提供"记住此设备 30 天"（独立 Cookie，仅对该用户生效，可随时在设置页吊销全部记住设备）。
- F8.4 存储：TOTP 密钥用与凭据相同的 AES-256-GCM 方案加密入库（主密钥保护，S14）；不导出、不在任何响应中回传。
- F8.5 管理：用户可自行关闭 2FA（需当前验证码确认）；ADMIN 可重置任意用户的 2FA（写审计日志）；`mustChangePassword` 流程不受影响。
- F8.6 登录页交互：第一页账密、第二页验证码，两页均为同一会话的中间态（未完全登录，不可访问任何 `/api/**` 业务接口）。

### F9 终端会话暂留与恢复（P0）

- F9.1 动机：现实现中 WS 断开即终止 SSH 会话，切换页面/网络抖动即丢现场。v0.3 在**服务端**暂留 SSH 会话，前端无感恢复。
- F9.2 行为：WS 异常断开（非用户主动关闭）时，服务端保留 SSH 通道与录制器，状态置 `PARKED`，保留 `webshell.terminal.park-min`（默认 5 分钟，0 = 关闭）后强制关闭；期间空闲超时（F3.7）与心跳超时照常生效，录制（S7）不间断。
- F9.3 恢复：用户重新打开该主机终端时优先展示"可恢复会话"入口；恢复走同一 WS 端点、携带 `sessionId` 查询参数，服务端校验属主（同用户）后重新绑定新 WS 连接，回一条 `{"type":"attached","sessionId":...}` 并补发一行分隔提示"── 会话已恢复，中间输出请见审计回放 ──"（不做输出回填，回放文件即完整真相）。
- F9.4 显式关闭：终端页关闭按钮/正常 tab 关闭信令仍立即终止 SSH 会话，不暂留。
- F9.5 tmux 模式（可选，不做承诺）：按主机开启后由服务端在目标机 `tmux new -A -s webshell-{sessionId}` 附加，额外获得"应用重启也不丢会话"能力；依赖目标机装有 tmux，作为 F9.2 的增强开关（`host.terminal_mode: plain | tmux`），失败自动回退 plain 并提示。
- F9.6 数据模型：`terminal_sessions.state`（ACTIVE/PARKED/CLOSED）+ `parked_until`；审计页"结束原因"区分 `PARK_EXPIRED`。

### F10 主机批量导入/导出 + 连通性巡检（P2）

- F10.1 导出：ADMIN 导出主机清单 CSV（名称、hostname、port、ssh_username、auth_type、分组、备注）。**任何导出均不含凭据**（S18），导出行为写审计日志。
- F10.2 导入：CSV 上传 → 服务端逐行校验（格式、端口范围、重复判定按 hostname+port+username）→ 返回校验报告（每行 OK/错误原因）→ 确认后按"存在即更新非凭据字段"upsert；单次 ≤ 500 行；导入动作写审计日志。凭据不随 CSV 导入，导入后在页面逐台补填（避免处理导入包加密这一高危路径）。全量迁移（含凭据的加密导出包）列为开放问题 Q8。
- F10.3 连通性巡检：主机列表页"批量测试"（对所选/全组主机并发执行 F2 的连通性测试，并发 ≤ 10）；结果回填 `hosts.last_check_at / last_check_status`（UP/DOWN/UNKNOWN），列表展示状态点；不做后台定时巡检（避免无意义周期性外连，如需后续加配置项）。

### F11 批量执行增强（P1）

- F11.1 脚本下发（Q7 细化）：任务类型新增 `SCRIPT`——多行脚本经 exec 通道 `bash -s` 执行，脚本内容通过 stdin 写入后关闭（修改 v0.2 F6.2"不经 stdin"的约束，仅 SCRIPT 类型适用；CMD 类型不变）。非交互限制（F6.7）同样适用并在页面提示。
- F11.2 脚本落地策略（Q7 关心的临时文件问题由此规避）：优先 `bash -s` + stdin 方案，**目标机不落临时文件**；对不支持的场景（如需要 `$0`/参数）提供 `exec "bash {tmp}"` 回退方案：tmp 路径 `/tmp/.webshell-{taskId}.sh`，权限 0700，命令串为 `trap 'rm -f {tmp}' EXIT; bash {tmp}`，任务结束无论成败校验清理（S17）。
- F11.3 实时输出（可选开关）：新增 SSE 端点 `GET /api/batch-tasks/{id}/stream`，运行中逐主机推送 stdout/stderr 增量（每主机内存缓冲上限 64KB，超出即截断标记）；任务结束后流关闭，以 REST 轮询结果为兜底（v0.2 轮询路径保留不变）。单用户并发 SSE ≤ 5。
- F11.4 结果导出：任务详情页导出 CSV（主机、状态、exit code、耗时、stdout/stderr 摘要）与 JSON 全量；导出写审计日志。
- F11.5 完成通知 Webhook（可选）：用户级配置回调 URL + HMAC 密钥；任务结束时 POST `{taskId, status, counts, finishedAt}`，头带 `X-WebShell-Signature`（HMAC-SHA256）；失败重试 3 次（间隔 10s/60s/300s）。回调 URL 复用 AddressGuard（S5）校验，防借道打内网（S20）。

### F12 审计增强（P2）

- F12.1 会话/任务 CSV 导出：审计页按当前筛选条件导出 CSV（ADMIN）；服务端流式生成，单次 ≤ 5 万行；导出行为写审计日志（谁在何时导出了什么范围）。
- F12.2 录制下载：v0.2 F4.3"不提供下载"放宽为 ADMIN 可下载 `.cast` 原文件（下载写审计日志）；普通用户维持只读回放。
- F12.3 syslog 转发（可选）：配置 syslog 地址后，登录、会话开始/结束、批量任务、命令库变更等审计事件以 RFC 5424 格式外发（TCP + TLS 可配）；发送失败只告警不阻断业务（审计主存储仍在本库，S7 不受影响）。

### F13 主密钥轮换（P2）

- F13.1 触发：ADMIN 在"系统设置"发起，需提供**新主密钥**（Base64 32 字节）；服务端校验格式后进入轮换流程。
- F13.2 流程：开启维护标志（拒绝新终端/批量/SFTP）→ 事务内用旧密钥解密、新密钥重加密全部 `secret_cipher`（hosts 凭据、TOTP 密钥、Webhook 密钥）→ 原子提交 → 新密钥写入 `data/master.key` 并提示重启生效（或本进程热替换）→ 记录轮换审计事件。任一步失败整体回滚，旧密钥继续有效。
- F13.3 前置建议：轮换前自动提示做一次 `data/` 备份（DEPLOY.md 已有备份流程，UI 给链接即可）。新密钥不落日志、不进任何响应（S19）。

### F14 终端体验细节（P0，小改动）

- F14.1 终端内搜索：`vendor/xterm/addon-search.js` 已本地化未启用；终端工具条加搜索框（Ctrl+F 唤起，Enter/Shift+Enter 上下条）。
- F14.2 OSC 52 剪贴板（可选开关，默认关）：识别 OSC 52 序列将远端复制内容写入**浏览器剪贴板**（仅在用户手势触发的粘贴确认后写入，规避无交互静默写剪贴板）；只支持写、不支持读（防剪贴板窃取）。设置页提供开关。
- F14.3 连接信息条：终端标签显示 用户@host:port、会话时长、录制状态（🔴/已关）、当前是否暂留可恢复。
- F14.4 trzsz/rz-sz（远期可选，本期不承诺）：需目标机配合（trzsz），且要拦截字节流中的 zmodem 序列，复杂度高；仅记录方向。

### F15 LDAP / OIDC（P2，远期可选）

- F15.1 仅预留：认证来源抽象为 `local | ldap | oidc`（配置驱动），本地账号始终保留（防目录服务故障锁死）；LDAP 先做（内网常见），OIDC 后做。团队规模未到（A1：≤ 50 用户）前不排期。

---

## 4. 接口设计（v0.3 新增，均继承现有认证/CSRF/授权模型）

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/hosts/{id}/sftp/ls?path=` | 列目录（F7） |
| POST | `/api/hosts/{id}/sftp/mkdir` / `mv` / `rm` / `chmod` | JSON body，写操作（F7） |
| POST | `/api/hosts/{id}/sftp/upload` | multipart 上传（F7） |
| GET | `/api/hosts/{id}/sftp/download?path=` | 流式下载（F7） |
| POST | `/api/me/totp/setup` / `enable` / `disable` | 生成密钥 / 激活 / 关闭（F8） |
| GET | `/api/me/totp/recovery-codes` | 仅激活时一次性返回（F8） |
| POST | `/api/login/totp` | 登录第二因子（F8） |
| GET | `/api/sessions?state=PARKED` | 暂留会话列表；`POST /api/sessions/{id}/close` 手动终止（F9） |
| POST | `/api/hosts/import` / `GET /api/hosts/export` | CSV 导入（带 dry-run）/ 导出（F10） |
| POST | `/api/hosts/check` | 批量连通性测试 `{hostIds[]}`（F10） |
| GET | `/api/batch-tasks/{id}/stream` | SSE 实时输出（F11） |
| GET | `/api/batch-tasks/{id}/export?format=csv\|json` | 结果导出（F11） |
| GET/PUT | `/api/me/webhook` | Webhook 配置（F11） |
| GET | `/api/audit/export?...filters` | 审计 CSV 导出（F12） |
| GET | `/api/sessions/{id}/recording/download` | ADMIN 下载 cast（F12） |
| POST | `/api/admin/master-key/rotate` | 主密钥轮换（F13） |

WebSocket `/ws/terminal` 协议增量：握手查询参数新增可选 `sessionId`（恢复暂留会话）；服务端新增 `{"type":"attached","sessionId":N}` 帧；错误码新增 `SESSION_NOT_RESUMABLE`（暂留已过期/属主不符）。

## 5. 数据模型增量

```sql
users 新增:  totp_secret_cipher BLOB NULL, totp_nonce BLOB NULL,
             totp_enabled BOOL DEFAULT FALSE,
             recovery_codes TEXT NULL,        -- 各恢复码 SHA-256 的 JSON 数组
             totp_enrolled_at TIMESTAMP NULL

hosts 新增:  sftp_scope VARCHAR(8) DEFAULT 'home',   -- home | all
             terminal_mode VARCHAR(8) DEFAULT 'plain', -- plain | tmux（F9.5）
             last_check_at TIMESTAMP NULL, last_check_status VARCHAR(8) NULL

terminal_sessions 新增: state VARCHAR(8) DEFAULT 'ACTIVE',  -- ACTIVE|PARKED|CLOSED
             parked_until TIMESTAMP NULL

batch_tasks 新增: kind VARCHAR(8) DEFAULT 'CMD',   -- CMD | SCRIPT
             script_content CLOB NULL

webhooks(id, user_id FK UNIQUE, url, secret_cipher BLOB, secret_nonce BLOB,
         enabled BOOL DEFAULT TRUE, created_at)
```

## 6. 安全需求增量（接续 v0.2 S1–S13）

| # | 要求 |
|---|------|
| S14 | TOTP 密钥 AES-256-GCM 加密存储；恢复码仅存哈希；验证码尝试并入防爆破计数；二维码页面密钥不经日志、不缓存 |
| S15 | SFTP：canonicalize 后做允许根前缀校验；每次变更操作与全部下载写审计；传输限额服务端强制（500MB/单用户并发 2）；连接复用池计入全局 SSH 上限 |
| S16 | 暂留会话服务端强制 TTL，到期必清；暂留期间录制与空闲/心跳超时不中断；恢复严格校验属主 |
| S17 | SCRIPT 回退方案的临时文件 0700 + `trap` 自清理 + 任务结束校验；脚本全文按 F6.9 同级落库审计 |
| S18 | 一切导出（主机 CSV、审计 CSV、任务导出）不含任何凭据/密钥/录制内容明文密码；全部导出行为写审计 |
| S19 | 主密钥轮换原子可回滚；新密钥不落日志与响应；轮换期间拒绝新会话类操作 |
| S20 | Webhook URL 经 AddressGuard 同源校验（SSRF 防护），HMAC 密钥加密存储；SSE 端点必须已登录且校验任务属主 |

## 7. 非功能需求增量

- SFTP 上传/下载全程流式，峰值内存增量 ≤ 2× 缓冲区（如 2×64KB）；500MB 文件传输中不影响同实例交互终端 P95 延迟指标。
- SSE 单用户 ≤ 5 连接、全局 ≤ 100，超限拒绝并提示；SSE 断开自动降级回轮询，前端无感。
- 轮换/导入/巡检等管理操作均为短事务，不阻塞交互终端路径。
- 新增指标：SFTP 活跃传输数、SSE 连接数、暂留会话数、脚本任务数、TOTP 登录失败次数。

## 8. 里程碑建议

| 里程碑 | 内容 | 完成标志 |
|--------|------|----------|
| M5a 快赢包 | F9 会话暂留、F14 搜索/OSC52/信息条、F12.1/12.2 审计导出与录制下载 | 切页 5 分钟内回到终端可恢复现场；F9 全项 + F12 过检 |
| M5b | F8 TOTP | F8 全项 + S14 过检；开通/登录/恢复码/重置流程走查通过 |
| M6 | F7 SFTP | F7 全项 + S15 过检；路径逃逸用例全部拒绝 |
| M7 | F11 批量增强 | 脚本任务在 MiniSshd 集成测试跑通（含临时文件清理）；SSE 与轮询结果一致 |
| M8 | F10 + F13 | 导入校验报告/导出无凭据；轮换后全部旧凭据可正常解密连接 |

## 9. 测试与验收要点

- **单元**：TOTP RFC 6238 官方向量（含 ±1 窗口与恢复码哈希）；SFTP 路径规范化（`..`、符号链接、URL 编码）；CSV 导入解析（BOM/CRLF/重复行）；轮换加解密往返。
- **集成（MiniSshd）**：暂留会话——断开 WS 后 SSH 通道存活、TTL 到期清理、异用户恢复被拒；SFTP——上传/下载/权限拒绝/磁盘满；SCRIPT——stdin 执行、回退临时文件方案执行后 `/tmp` 无残留；SSE——中途断流后轮询数据完整。
- **手工清单**：手机网络抖动恢复终端现场；TOTP 开通全流程（Google Authenticator / 微信小程序验证器）；500MB 上传中终端操作不卡顿；轮换后既有主机免重录直接连接。
- **安全用例**：S14–S20 逐条过检（路径逃逸、恢复码重放、导出内容嗅探、Webhook 指向 169.254.169.254 被拒、未登录 SSE）。

## 10. 开放问题

1. F9.5 tmux 模式是否排期？（依赖目标机装 tmux；plain 暂留已覆盖 90% 场景）
2. Q8：是否需要"含凭据的加密迁移包"（口令派生密钥 AES-GCM 打包导出/导入）？涉及口令强度策略，若做随 M8。
3. F11.5 Webhook 做用户级还是租户/全局级？默认建议仅用户级。
4. F12.3 syslog 之外是否要 OpenTelemetry/审计事件流？建议等有真实需求再立项。
5. F15 若提前触发，LDAP 与 OIDC 先做哪个？建议 LDAP。
