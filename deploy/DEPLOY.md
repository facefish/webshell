# Linux 部署指南

两种方式任选其一：**裸机 systemd**（推荐生产）或 **Docker**。都要求对外走 HTTPS 反代（spec S1）。

---

## 方式一：裸机 + systemd（推荐）

### 1. 准备服务器

```bash
# JDK 21（仅运行时需要，任选其一）
sudo apt install openjdk-21-jre-headless        # Debian/Ubuntu
sudo yum install java-21-openjdk-headless       # RHEL/CentOS/Alibaba
java -version   # 确认 21+

# 专用运行账号 + 目录
sudo useradd -r -s /usr/sbin/nologin webshell
sudo mkdir -p /opt/webshell/data /etc/webshell
```

### 2. 上传构建产物

在本机构建后上传（前端是静态资源，jar 是唯一产物）：

```bash
# 本机（Git Bash / WSL）
cd webshell && mvn -q package -DskipTests
scp target/webshell.jar user@server:/tmp/
# 服务器上
sudo mv /tmp/webshell.jar /opt/webshell/ && sudo chown -R webshell:webshell /opt/webshell
```

也可以直接在服务器上构建：装 JDK21 + Maven 后 `git clone`（或拷贝源码）→ `mvn package -DskipTests`。

### 3. 主密钥（重要）

```bash
sudo sh -c 'echo "WEBSHELL_MASTER_KEY=$(openssl rand -base64 32)" > /etc/webshell/env'
sudo sh -c 'echo "WEBSHELL_ADMIN_PASSWORD=你的初始密码" >> /etc/webshell/env'
sudo chown root:webshell /etc/webshell/env && sudo chmod 640 /etc/webshell/env
```

> 主密钥丢了 = 数据库里所有主机凭据作废。请把 `/etc/webshell/env` 的内容离线备份一份。

### 4. 安装 systemd 服务

```bash
sudo cp deploy/webshell.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now webshell
sudo systemctl status webshell      # 应为 active (running)
curl -s http://127.0.0.1:8080/actuator/health
```

服务配置了 `Restart=always`，崩溃自动拉起；`ReadWritePaths` 限定只能写 `/opt/webshell/data`。

### 5. Nginx 反向代理（必需，同时承载 WebSocket）

```bash
sudo cp deploy/nginx-webshell.conf /etc/nginx/conf.d/
# 改其中的 server_name 和证书路径，或用 certbot 一键签发：
sudo certbot --nginx -d shell.example.com
sudo nginx -t && sudo systemctl reload nginx
```

配置要点（已写好在示例里）：`Upgrade/Connection` 头透传 WebSocket、`proxy_read_timeout 3600s` 防止终端空闲被代理误断、`/api/login` 限速 10r/m 防爆破。

防火墙只放 80/443，**不要**暴露 8080：

```bash
sudo ufw allow 80,443/tcp && sudo ufw deny 8080/tcp   # 或 firewalld 对应命令
```

### 6. 初始化

浏览器打开 `https://shell.example.com` → `admin / <你在第3步设的密码>` → 立即「改密」→ 添加主机。

### 内网部署加固（可选但推荐）

目标地址防护切白名单模式，只允许连指定网段：

```bash
# 在 ExecStart 追加：
--webshell.target-guard.mode=whitelist \
--webshell.target-guard.whitelist=10.0.0.0/8,192.168.1.0/24
```

---

## 方式二：Docker

```bash
cd webshell
openssl rand -base64 32    # 复制输出
cat > .env <<'EOF'
WEBSHELL_MASTER_KEY=<粘贴上面生成的>
WEBSHELL_ADMIN_PASSWORD=你的初始密码
EOF

docker compose up -d --build
docker compose logs -f webshell     # 看启动日志
```

- 端口绑定在 `127.0.0.1:8080`，同样需要前置 Nginx/Caddy 做 TLS（配置同上）；
- 数据持久化在 `./data`（数据库 + master.key + 录制文件）；
- 想用 PostgreSQL：`docker compose --profile pg up -d`，并给 webshell 服务加环境变量
  `SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/webshell`
  `SPRING_DATASOURCE_USERNAME/PASSWORD: webshell/<PG_PASSWORD>`。

---

## 升级与备份

```bash
# 升级：替换 jar 后重启，数据目录不动（schema 自动迁移）
sudo cp webshell.jar /opt/webshell/ && sudo systemctl restart webshell

# 备份 = 整个数据目录（含 master.key！丢钥库凭据即作废）
tar czf webshell-backup.tgz /opt/webshell/data /etc/webshell/env
```

## 常见问题

| 现象 | 原因/处理 |
|------|-----------|
| 终端连上后几分钟不动就断 | 反代读超时太短，调大 `proxy_read_timeout`（示例已设 3600s） |
| 浏览器提示"未登录"但已登录 | 反代未透传 Cookie 或域名变化；确认 `proxy_set_header Host $host` |
| 主机连接报 TARGET_NOT_ALLOWED | 命中了目标地址防护（环回/元数据/白名单外），按第 6 步调整配置 |
| 换机器后凭据解密失败 | master.key 与数据库不配套，恢复原 `/etc/webshell/env` |
