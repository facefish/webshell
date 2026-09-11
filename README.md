# WebShell — 基于 Java 的 Web SSH 运维终端

浏览器里的 SSH 终站：交互式 Web 终端 + 命令库 + 多主机批量执行 + 会话审计回放。
后端 Spring Boot 3 / SSHJ，前端 xterm.js（无构建步骤），单 jar 交付，开箱即用。

> 完整需求见 [docs/webssh-spec.md](docs/webssh-spec.md)（v0.2 规格书），本实现覆盖 M0–M4 里程碑。

## 功能一览

| 模块 | 说明 |
|------|------|
| 概览仪表盘 | 登录默认页（v0.6）：主机健康（UP/DOWN/未检/分组）、活动/暂留会话、近 7 天批量成功率、命令库规模、近 7 天活动趋势与最近会话/任务；非 ADMIN 仅见本人与可见主机数据；60 秒自动刷新 |
| Web 终端 | 浏览器 xterm.js ↔ WebSocket ↔ SSHJ PTY 双向透传；多标签；窗口自适应 resize；vim/htop/中文正常 |
| 主机管理 | 密码/私钥凭据 **AES-256-GCM 加密入库**；TOFU 主机指纹校验（变更即拒绝）；分组/授权（ACL）；**CSV 导出/导入**（dry-run 逐行校验报告、凭据永不进出 CSV）与**批量连通性巡检**（状态点回填）（v0.5，F10） |
| 命令库 | 个人/共享命令；`{{变量}}` 占位符弹窗填充；终端快捷面板一键插入（默认不自动回车）；搜索/标签过滤/排序/收藏置顶（v0.6.3） |
| 批量执行 | 多主机并发 exec（非交互），收集 stdout/stderr/exit code；占位符；执行前二次确认；主机勾选支持搜索过滤且跨搜索保留（v0.6.4）；历史（状态过滤 + 分页，v0.6.3）与一键重跑；详情轮询仅携带输出预览（失败自动退避重试，v0.6.4），完整输出按需加载（v0.3.3）；**运行中任务可取消**（未开始的主机不再执行、进行中的命令中止，v0.8 / F12）；**任务完成 Webhook 推送**（企业微信/钉钉/Slack/自建网关等，HMAC-SHA256 签名，v0.7 / F11） |
| 文件管理 | SFTP 面板（v0.3.4）：目录浏览/上传/下载/重命名/删除/改权限；单文件 500MB 上限；上传/下载/删除等操作全部入审计（只记路径不记内容） |
| 审计 | 交互会话 asciinema v2 录制 + 网页回放（自研 xterm 播放器，倍速/重播，长空档自动加速跳过 v0.6.4）；批量任务留痕；操作日志；时间过滤按浏览器时区换算（v0.6.4）；CSV 导出（含状态过滤）与录制下载（ADMIN） |
| 账号 | ADMIN/USER 角色；登录防爆破（5 次锁 10 分钟，锁定写入审计）；空闲超时/心跳超时自动断开；**TOTP 双因子认证**（验证器 + 恢复码 + 记住此设备 30 天）；认证成功后轮换会话 id（会话固定防护，v0.5.3） |
| 会话暂留 | 切页/断网后服务端暂留 SSH 会话（默认 5 分钟，`webshell.terminal.park-min`），回终端页一键恢复现场，录制不中断 |
| 终端增强 | Ctrl+F 内容搜索、连接信息条（用户@主机/时长/录制状态）、可选 OSC 52 远端剪贴板（确认后写入） |

## 快速开始

要求：JDK 21+（服务器上仅需 JRE）。已提供开箱即用的 `target/webshell.jar`。

```bash
# 方式一：直接运行已构建的 jar
java -jar target/webshell.jar

# 方式二：自行构建（需要 JDK21 + Maven）
mvn package -DskipTests
java -jar target/webshell.jar
```

打开 http://localhost:8080 ，默认账号 **admin / admin123**（登录后请立即通过右上角「改密」修改）。

数据（H2 数据库、主密钥、会话录制）默认写在运行目录 `./data/` 下。

## 连接你的第一台服务器

1. 「主机」页 → 新增主机：填地址/端口/SSH 用户名，选择密码或私钥认证；
2. 点「测试」验证连通性（首次连接自动记录主机指纹，TOFU）；
3. 「终端」页点击主机卡片即开终端；
4. 「批量执行」页可勾选多台主机下发命令（注意：exec 非交互，`vim`、需密码的 `sudo` 会超时）。

## 配置项（application.yaml / 环境变量 / 命令行）

| 配置 | 默认 | 说明 |
|------|------|------|
| `WEBSHELL_MASTER_KEY` | 自动生成 | 凭据加密主密钥（Base64 32 字节）。未设置时自动生成 `data/master.key`，**生产环境务必用环境变量注入并妥善保管** |
| `WEBSHELL_ADMIN_PASSWORD` | admin123 | 首次启动创建管理员的初始密码 |
| `webshell.target-guard.mode` | blacklist | 目标地址防护模式：blacklist（拒绝环回/链路本地/CGNAT/云元数据/自身地址）或 whitelist（仅允许配置 CIDR） |
| `webshell.target-guard.allow-loopback` | false | 联调本机 sshd 时临时开启（`--webshell.target-guard.allow-loopback=true`） |
| `webshell.terminal.idle-timeout-min` | 15 | 终端空闲超时（分钟） |
| `webshell.terminal.max-parked-per-user` | 5 | 每用户最大暂留会话数（每个暂留占 1 条 SSH 通道），超限自动踢除最旧；0 = 不限制（v0.6.2） |
| `webshell.terminal.ws-max-message-kb` | 256 | WebSocket 单帧缓冲上限（KB）：终端大段粘贴分块发送，不会再 1009 断连（v0.5.2） |
| `webshell.terminal.ws-send-timeout-ms` | 5000 | WebSocket 单次发送时限（毫秒）：慢客户端时输出帧排队，超时/超缓冲自动断开连接，防止输出泵僵死；0 = 关闭保护（v0.6.9） |
| `webshell.terminal.ws-send-buffer-kb` | 512 | WebSocket 待发帧缓冲上限（KB），超限断开会话（v0.6.9） |
| `webshell.terminal.max-recording-mb` | 256 | 单会话录像大小上限（MB，按字符近似）：刷屏输出超限后静默截断录制，文件保持可回放；0 = 不限制（v0.6.9） |
| `webshell.ssh.tcp-connect-timeout-ms` | 10000 | SSH TCP 建连超时（毫秒）（v0.5.2） |
| `webshell.ssh.handshake-timeout-sec` | 20 | SSH 握手（banner/密钥交换/认证）整体读超时（秒），防僵死服务器挂死线程；认证成功后恢复阻塞读（v0.5.2） |
| `webshell.batch.*` | 100/10/300/3 | 单任务主机上限 / 并发连接数 / 最大超时 / 单用户并行任务数 |
| `webshell.batch.max-command-chars` | 65536 | 单任务命令文本（渲染后）字符上限，超限拒绝创建；0 = 不限制（v0.6.7） |
| `webshell.security.account-check-sec` | 30 | 账号时效复核缓存 TTL（秒）：停用/降权/重置密码后旧会话立即失效（变更即时生效，此值为兜底）；0 = 关闭复核（v0.6.8） |
| `webshell.security.login-max-fails-per-ip` | 30 | 同一来源 IP 10 分钟窗口内登录失败（含验证码尝试）的锁定阈值，跨用户名累计（防单 IP 低频遍历用户名）；达到后该 IP 锁定 10 分钟（423）；0 = 关闭 IP 维度（v0.6.10） |
| `webshell.security.trusted-proxies` | （空） | 可信代理列表（精确 IP 或 IPv4 CIDR，逗号分隔）。仅当 TCP 对端命中时才采信 X-Forwarded-For（取最右不可信跳，最左段客户端可伪造）；**反向代理部署需配置此项**，否则审计/会话中的来源 IP 显示为代理地址；为空时一律用直连地址（v0.6.10） |
| `webshell.security.login-fail-delay-ms` | 500 | 登录失败（密码错/验证码错）响应前的固定延迟（毫秒），抬高在线爆破与恶意按用户名锁定的攻击时间成本；成功登录与锁定响应（423）不延迟；0 = 关闭（v0.6.11） |
| `webshell.security.max-json-body-bytes` | 1048576 | application/json 请求体服务端上限（字节）：声明 Content-Length 超限直接 413（不读 body），chunked 超限读流时截断——防匿名端点被超大 JSON 全量缓冲压堆内存；multipart 不受此限（已有容器层上限）；0 = 关闭（v0.7.1） |
| `webshell.commands.max-content-chars` | 65536 | 命令库内容字符上限（名称/标签/备注与列宽一致固定校验）；0 = 不限制（v0.6.8） |
| `webshell.webhook.url` | （空=关闭） | 批量任务完成事件推送接收端（v0.7 / F11）：收尾后 POST 事件 JSON（taskId/状态/成功失败计数/耗时，**不含命令文本**）；仅 http/https；仅服务端配置，无 Web 修改入口 |
| `webshell.webhook.secret` | （空=不签名） | Webhook HMAC-SHA256 签名密钥：配置后请求带 `X-Webshell-Signature: sha256=<hex>` 头供接收端验真（v0.7） |
| `webshell.webhook.timeout-ms` | 5000 | Webhook 连接与响应整体超时（毫秒）（v0.7） |
| `webshell.webhook.retries / retry-backoff-ms` | 2 / 5000 | 投递失败（非 2xx/IO 异常）后的重试次数与每次重试前的固定退避（毫秒）——接收端瞬时不可用不再丢通知；全部失败仅记日志不影响任务状态；retries=0 = 单次投递（v0.7.1） |
| `webshell.sftp.*` | 500/500/2000 | 文件管理：上传/下载单文件上限（MB）/ 列目录条目上限（F7.2） |
| `webshell.ssh-pool.enabled` | true | SSH 连接复用池（v0.4）：批量 exec 与 SFTP 释放后的空闲连接缓存；false = 回到每次新建连接 |
| `webshell.ssh-pool.max-idle-per-host / max-total-idle / max-idle-sec` | 3/32/120 | 单主机空闲上限 / 全局空闲上限 / 空闲保留秒数（0 = 禁用复用）；主机信息或凭据变更时池自动失效 |
| `webshell.hosts.max-import-rows / check-concurrency / check-batch-limit` | 500/10/100 | 主机 CSV 导入行数上限 / 批量巡检并发 / 单次巡检主机上限（v0.5，F10） |
| `webshell.retention.session-days` | 90 | 已结束终端会话及其录制文件保留天数（每日 04:15 清理）；0 = 永久保留 |
| `webshell.retention.audit-log-days` | 0 | 审计操作日志保留天数；0 = 永久保留（合规默认） |
| `spring.datasource.url` | H2 文件库 | 生产可切 PostgreSQL（依赖已内置，改 URL 即可） |

## 生产部署建议（对应 spec 安全要求 S1–S13）

完整 Linux 部署步骤（systemd / Docker / Nginx 反代 / 备份升级）见 **[deploy/DEPLOY.md](deploy/DEPLOY.md)**，配套文件：

- `deploy/webshell.service` — systemd 单元（自动重启 + 基础加固）
- `deploy/nginx-webshell.conf` — TLS 反代示例（WebSocket 透传 + 登录限速）
- `Dockerfile` / `docker-compose.yml` — 容器化部署（含可选 PostgreSQL 编排）

其它要点：

- **必须**置于 HTTPS 反向代理（Nginx/Caddy）之后，并设置 `server.servlet.session.cookie.secure=true`；
- 用环境变量注入 `WEBSHELL_MASTER_KEY`，不要把 `data/master.key` 提交到代码库；
- 内网部署建议把 `webshell.target-guard.mode` 切为 whitelist，仅允许目标网段；
- 修改默认管理员密码、按需创建普通用户并在主机编辑中做授权；
- 批量执行默认不做事前命令内容审查（spec 开放问题 Q6），请通过账号授权与审计约束。

## 开发

```bash
mvn test          # 280 个单元/切片测试：加密/占位符/地址防护/TOTP(RFC 6238 向量+重放防护)/防爆破并发/
                  # 批量任务创建/取消与清理/Webhook 推送/审计日志过滤/UTF-8 流解码/asciinema 录制格式与去抖落盘等单测
                  # 另有内嵌 sshd 的 SSH 集成测试（SshConnectionServiceIT），可用
                  # mvn test -Dtest=SshConnectionServiceIT 单独执行（v0.8 起 8 个用例全绿，
                  # 此前 execTimeout 因 SSHJ join 超时语义误读长期失败，已随 v0.8 取消功能修复）
mvn spring-boot:run
```

- 后端：`src/main/java/org/webshell`（ssh / terminal / service / web 分层）
- 前端：`src/main/resources/static`（原生 ES Module + xterm.js，无 Node 构建链；xterm 运行库已本地化到 `vendor/`）
- 本地联调 sshd：`MiniSshd`（test 源码，`test/pw` 账号）可用于无真实服务器时的手工验证

### 与 spec 的两处有意偏差

1. 前端用**无构建静态 SPA**（原生 ES Module）替代 spec 中的 Vue 3 + Vite：交付物零 Node 依赖、开箱即用，功能与协议完全一致；
2. 会话回放用**自研 xterm 播放器**解析 asciinema v2 格式，而非引入 asciinema-player 依赖。

## 已知边界

- 批量执行走 exec 通道（无 TTY），交互式命令（vim/top/需密码的 sudo）会挂起至超时——页面上有明确提示；
- 切换页面/刷新后终端会话在服务端暂留（默认 5 分钟），回到终端页重新打开该主机即可恢复现场；暂留到期后需重连；
- CSV 导入创建的主机不带凭据（凭据永不进出 CSV，S18），需在主机编辑中逐台补填后才能连接/巡检为 UP；
- 规格待评审项：批量增强的脚本下发/SSE 推送（F11 余项，Webhook 通知已于 v0.7 实现）、主密钥轮换（F13）、LDAP/OIDC（F15）、tmux 持久会话（F9.5）未实现，详见 `docs/webssh-spec-v0.3.md`。
