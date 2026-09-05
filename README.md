# WebShell — 基于 Java 的 Web SSH 运维终端

浏览器里的 SSH 终站：交互式 Web 终端 + 命令库 + 多主机批量执行 + 会话审计回放。
后端 Spring Boot 3 / SSHJ，前端 xterm.js（无构建步骤），单 jar 交付，开箱即用。

> 完整需求见 [docs/webssh-spec.md](docs/webssh-spec.md)（v0.2 规格书），本实现覆盖 M0–M4 里程碑。

## 功能一览

| 模块 | 说明 |
|------|------|
| Web 终端 | 浏览器 xterm.js ↔ WebSocket ↔ SSHJ PTY 双向透传；多标签；窗口自适应 resize；vim/htop/中文正常 |
| 主机管理 | 密码/私钥凭据 **AES-256-GCM 加密入库**；TOFU 主机指纹校验（变更即拒绝）；分组/授权（ACL） |
| 命令库 | 个人/共享命令；`{{变量}}` 占位符弹窗填充；终端快捷面板一键插入（默认不自动回车） |
| 批量执行 | 多主机并发 exec（非交互），收集 stdout/stderr/exit code；占位符；执行前二次确认；历史与一键重跑 |
| 审计 | 交互会话 asciinema v2 录制 + 网页回放（自研 xterm 播放器，倍速/重播）；批量任务留痕；操作日志；CSV 导出与录制下载（ADMIN） |
| 账号 | ADMIN/USER 角色；登录防爆破（5 次锁 10 分钟）；空闲超时/心跳超时自动断开；**TOTP 双因子认证**（验证器 + 恢复码 + 记住此设备 30 天） |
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
| `webshell.batch.*` | 100/10/300/3 | 单任务主机上限 / 并发连接数 / 最大超时 / 单用户并行任务数 |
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
mvn test          # 25 个测试：加密/占位符/地址防护/TOTP(RFC 6238 向量)单测 + 内嵌 sshd 的 SSH 集成测试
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
- M5（SFTP 文件管理 / tmux 持久会话）未实现，属 spec 可选项；v0.3 增强 spec 见 `docs/webssh-spec-v0.3.md`（F8 双因子 / F9 会话暂留 / F14 终端细节 / F12 审计导出已实施）。
