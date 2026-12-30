# 轻量考勤管理系统

前后端一体的单机考勤系统：Spring Boot 3 + Vue 3 + SQLite，无需 MySQL / Redis 等外部依赖，打成一个 jar 即可运行。适用于单位内部局域网部署，支持人脸/指纹设备推送、外部考勤平台同步、规则化迟到早退判定、白名单与免考勤、异常处置、统计看板、导入导出与审计留痕。

---

## 一、环境要求

| 场景 | 需要安装 |
|---|---|
| **免构建部署（推荐）** | Docker（含 Compose 插件）；从 Release 下载预构建 `attendance.jar`，**无需 JDK / Maven / Node** |
| **从源码构建** | JDK 17+、Maven 3.8+、Node.js 18+（含 npm） |
| **运行一体包 · Docker（推荐）** | Docker（含 Compose 插件），Linux / NAS / Windows Docker Desktop 均可 |
| **运行一体包 · 直接运行 jar** | 仅 JDK 17+（Windows / Linux 均可） |

> 构建只需在一台机器上做一次；不想装构建工具链时，直接使用 [Releases](https://github.com/scworp/KQXT/releases) 提供的预构建一体包即可，它与当前源码版本对应。

---

## 二、快速部署（推荐：免构建 + Docker Compose）

默认端口 **8082**，数据保存在部署目录的 `data/att.db`。二选一：**方式一**拿到现成 jar 直接跑，或**方式二**自己从源码构建。

> **仓库与运行时目录的区别**：Git 仓库只存放源码与部署模板。以下项目**不在 Git 仓库中**：
> - `attendance.jar`、`att-frontend/dist/`、`att-backend/target/`：构建产物；预构建 jar 通过 [Releases](https://github.com/scworp/KQXT/releases) 分发，不进 Git 历史；
> - `data/`（含 `data/att.db`、备份目录 `data/backup/`、密钥文件 `.att-cred-key`）：生产数据库与真实人员数据，由 `install.sh` 创建，**绝不能入库**；
> - `.env`（含随机密钥）：由 `install.sh` 自动生成，仓库只提供无密钥的 `fnos-package/.env.example`。

### 方式一：免构建部署（推荐，3 步）

#### 第 1 步：获取部署模板

```bash
git clone https://github.com/scworp/KQXT.git
# 直接把模板复制到部署目录（例如 /opt/kq），也可以只下载仓库 ZIP 后解压
mkdir -p /opt/kq
cp -r KQXT/fnos-package/. /opt/kq/
cd /opt/kq
```

#### 第 2 步：下载预构建一体包

```bash
curl -L -o attendance.jar https://github.com/scworp/KQXT/releases/download/v2026.12.30/attendance.jar
```

Windows PowerShell 可用：

```powershell
Invoke-WebRequest -Uri "https://github.com/scworp/KQXT/releases/download/v2026.12.30/attendance.jar" -OutFile "attendance.jar"
```

校验下载完整性（`v2026.12.30` 的 SHA-256 为 `1ac74af06056653f6685056deec1e8d604ac3f388973b6b69b9b86e5d4f7ae4d`，其他版本见对应 Release 说明）：

```bash
sha256sum attendance.jar          # Linux / macOS
# PowerShell: Get-FileHash attendance.jar -Algorithm SHA256
```

#### 第 3 步：生成密钥并启动

```bash
sh install.sh
```

脚本会自动做三件事：创建 `data/` 数据目录与 `data/backup/`、若 `.env` 不存在则创建并为它补齐三个独立的随机密钥（登录 Token、Webhook、设备 `/iclock`）、拉取 Java 17 镜像并后台启动容器。看到 `安装完成！` 即可，浏览器打开 `http://<服务器IP>:8082`，首次登录见「三、首次登录必做」。

### 方式二：从源码构建并部署（需要改代码时）

#### 第 1 步：获取源码

```bash
git clone https://github.com/scworp/KQXT.git
cd KQXT
```

#### 第 2 步：构建前端

```bash
cd att-frontend
npm install
npm run build
```

产物在 `att-frontend/dist/`。

#### 第 3 步：把前端资源合入后端

```bash
# 从 att-frontend 目录执行
mkdir -p ../att-backend/src/main/resources/static
cp -r dist/. ../att-backend/src/main/resources/static/
```

> 如反复构建过，先清空 `../att-backend/src/main/resources/static/assets` 再复制，避免旧文件污染 jar。

#### 第 4 步：构建前后端一体 jar

```bash
cd ../att-backend
mvn -q clean package
```

产物：`att-backend/target/att-backend-1.0.0.jar`（约 63 MB，已内含前端页面）。

#### 第 5 步：准备部署目录

把 `fnos-package/` 整个目录复制到服务器要放的位置（例如 `/opt/kq`），并用刚构建的 jar 覆盖其中的 `attendance.jar`：

```bash
# 在项目根目录执行，<部署目录> 换成实际路径，如 /opt/kq
cp -r fnos-package/. /opt/kq/
cp att-backend/target/att-backend-1.0.0.jar /opt/kq/attendance.jar
cd /opt/kq
```

目录内容应为（标注了各文件的来源）：

```
/opt/kq/
├── attendance.jar        # 方式一从 Release 下载，或方式二第 4 步构建（不进 Git 历史）
├── docker-compose.yml    # 仓库自带：容器编排
├── .env.example          # 仓库自带：环境变量示例（无密钥）
├── .env                  # 第 6 步 install.sh 自动生成（含密钥，不入库）
├── data/                 # 第 6 步 install.sh 自动创建（数据库与备份，不入库）
├── install.sh            # 仓库自带：一键安装（自动生成密钥并启动）
├── restore.sh            # 仓库自带：从备份恢复
├── uninstall.sh          # 仓库自带：卸载（保留数据）
└── README.txt            # 仓库自带：部署与设备对接详述
```

#### 第 6 步：生成密钥并启动

```bash
sh install.sh
```

脚本会自动做三件事：创建 `data/` 数据目录与 `data/backup/`（源码仓库中没有 `data/`）、若 `.env` 不存在则创建并为它补齐三个独立的随机密钥（登录 Token、Webhook、设备 `/iclock`）、拉取 Java 17 镜像并后台启动容器。看到 `安装完成！` 即可。

- 浏览器打开：`http://<服务器IP>:8082`
- 若不想用脚本，可先 `cp .env.example .env` 并填好三个密钥，创建 `data/` 目录后执行 `docker compose up -d`（详见 `fnos-package/README.txt`）
- 常用运维命令（在 `/opt/kq` 下执行）：

```bash
docker compose ps                # 查看状态
docker compose logs -f           # 查看日志
docker compose restart           # 重启（更新 attendance.jar 后必须执行）
docker compose down              # 停止服务（数据保留）
```

---

## 三、首次登录必做

首次启动会自动建表并导入内置节假日（2026、2027 年）与三个初始账号：

| 账号 | 角色 | 初始口令 |
|---|---|---|
| `admin` | 系统管理员 | `admin123` |
| `manager` | 考勤管理员 | `manager123` |
| `viewer` | 查看员 | `viewer123` |

1. 用 `admin / admin123` 登录，**立即在「用户管理」修改默认口令**。
2. 确认防火墙已放行 8082 端口（Linux 例如 `firewall-cmd --add-port=8082/tcp --permanent && firewall-cmd --reload`）。
3. 如需对接考勤机，在「设备管理」配置设备，并在 `.env` 中保管好 `ATT_WEBHOOK_SECRET` / `ATT_ICLOCK_SECRET`（配置后 `/iclock` 强制校验密钥）。详见 `deploy/README.txt`「六、设备对接」。
4. **妥善备份以下三项，丢失后需重新录入设备密码或导致登录态失效**：`/opt/kq/data/att.db`、`/opt/kq/data/.att-cred-key`、`/opt/kq/.env`。

---

## 四、其他运行方式

### 不用 Docker，直接运行 jar

```bash
# 任意目录，按需覆盖端口与数据库路径
java -jar attendance.jar --server.port=8082
```

默认数据库为当前目录下的 `./att.db`，自动备份到 `./backup`（均为首次启动时生成，仓库不含数据库文件）。jar 可直接从 [Releases](https://github.com/scworp/KQXT/releases) 下载，也可按「方式二」自行构建。Windows 用户把 jar 复制到 `deploy/` 并重命名为 `attendance.jar`，双击 `start.bat` 启动、`stop.bat` 停止；配置项见 `deploy/config.bat` 与 `deploy/README.txt`。

### 本地开发模式（改代码时用）

```bash
# 终端 1：后端（默认 8082，数据库 ./att.db）
cd att-backend && mvn spring-boot:run

# 终端 2：前端热更新（默认 81，自动代理 /api 到后端）
cd att-frontend && npm install && npm run dev
```

浏览器访问 `http://localhost:81`。

---

## 五、配置项速查

绝大多数配置通过环境变量覆盖，完整清单见 `att-backend/src/main/resources/application.yml`。Docker 部署时在 `.env` 中设置后执行 `docker compose up -d`。

| 环境变量 | 默认值 | 说明 |
|---|---|---|
| `PORT` | `8082` | 容器对外服务端口（Compose 读取） |
| `ATT_DB` | `./att.db` | SQLite 数据库路径（Compose 固定指向 `/data/att.db`） |
| `ATT_BACKUP_DIR` | `./backup` | 自动备份目录（Compose 为 `/data/backup`） |
| `ATT_BACKUP_KEEP` | `14` | 本地备份保留份数 |
| `ATT_TOKEN_SECRET` | 自动生成 | 登录 Token 签名密钥，持久化到 `.att-token-secret` / `data/.att-token-secret` |
| `ATT_CRED_KEY` | 自动生成 | 设备凭据加密密钥，持久化到 `.att-cred-key` / `data/.att-cred-key` |
| `ATT_WEBHOOK_SECRET` | 空 | 设备 Webhook 密钥；留空时仅允许本机调用 |
| `ATT_ICLOCK_SECRET` | 空 | `/iclock` 设备密钥；配置后强制校验，不再按 IP 放行 |
| `ATT_ICLOCK_ALLOW_PREFIXES` | 空 | 未配密钥时追加信任的 IP 前缀，逗号分隔 |
| `ATT_CORS_ORIGINS` | `http://localhost:81,http://127.0.0.1:81` | 允许跨域的前端源，逗号分隔 |
| `ATT_TASK_CATCHUP_DAYS` | `7` | 启动时补算近 N 天缺失的日终汇总，`0` 关闭 |
| `ATT_ZK_ALLOW_LOOPBACK` | `false` | 仅本机联调外部考勤模拟服务时设为 `true` |

**安全提示**：`.env`、`.att-token-secret`、`.att-cred-key`、`att.db`、`data/`、`backup/` 均已被 `.gitignore` 排除；仓库内仅提供无密钥的 `fnos-package/.env.example`。请勿把含密钥或真实数据的文件提交仓库或随压缩包外发。

---

## 六、目录结构

| 路径 | 说明 |
|---|---|
| `att-backend/` | Java 后端源码、Mapper XML、建表脚本 `schema.sql`、节假日 JSON 与 JUnit 单测；`pom.xml` 为 Maven 入口 |
| `att-frontend/` | Vue 3 前端源码（视图、组件、路由、工具）；`package.json` 提供 `dev` / `lint` / `build` |
| `deploy/` | Windows 原生部署脚本与说明（`start.bat`、`stop.bat`、`config.bat`、`run.ps1`、`restore.ps1`、`README.txt`） |
| `fnos-package/` | Docker Compose 部署模板与脚本（`docker-compose.yml`、`.env.example`、`install.sh`、`restore.sh`、`uninstall.sh`、`README.txt`）；`.env` 与 `data/` 不入库，由 `install.sh` 生成 |
| `tools/` | 回归与门禁脚本：`gate.py` / `gate.bat`、`regress.py`、`extra_test.py` |
| `start.ps1` | 本地一键启动脚本 |
| `初始账号密码.txt` | 本地演示/回归库口令参考（**不适用于全新部署，不含生产口令**） |

---

## 七、角色与权限

| 角色 | 代码 | 典型职责 |
|---|---|---|
| 系统管理员 | `ADMIN` | 系统设置、全局规则、用户与权限分配、备份恢复、审计查看 |
| 考勤管理员 | `MANAGER` | 人员/部门/设备维护、考勤记录与日汇总、异常处理、导入导出（默认 20 项权限，可细化） |
| 查看员 | `VIEWER` | 看板、记录、日汇总与异常只读查看 |
| 员工 | `EMPLOYEE` | 仅查看本人「我的考勤」 |

权限点定义在 `att-backend/src/main/java/com/att/common/Perms.java`，支持账号级额外授权或禁用（GRANT/DENY）。

---

## 八、备份与恢复

系统每日 02:00 及每次启动会自动备份 SQLite 库到备份目录，保留最近 14 份，并做 `PRAGMA integrity_check` 与 SHA-256 校验、写入 `backup-manifest.txt`。

- Docker 部署：在 `/opt/kq` 下执行 `sh restore.sh` 恢复最新备份，或 `sh restore.sh data/backup/<备份文件名>` 指定版本。
- Windows 部署：在 `deploy/` 下执行 `powershell -ExecutionPolicy Bypass -File restore.ps1`。
- 手工迁移：停止服务 → 覆盖 `att.db`（若有 `att.db-wal`、`att.db-shm` 一并处理）→ 启动服务。

---

## 九、常见问题

| 现象 | 排查方法 |
|---|---|
| 打不开页面 | 确认容器已启动 `docker compose ps`、防火墙放行 8082，查看 `docker compose logs -f` |
| 页面空白 / 静态资源 404 | 更新 `attendance.jar` 后**必须重启容器**：`docker compose restart` |
| 启动报 `no such table` | 使用 2026-12-30 之后的版本；旧版本在空库上引导顺序有问题，重新构建即可 |
| 登录返回 401 | 全新库请用 `admin / admin123`；若已改密或迁移了旧库，以实际口令为准 |
| 设备推送返回 401 | 检查 `.env` 中 `ATT_WEBHOOK_SECRET` / `ATT_ICLOCK_SECRET` 与设备端填写的密钥是否一致 |
| 忘记管理员密码 | 由其他管理员在「用户管理」重置，或用 sqlite3 修改 `att_user` 表 |
| 设备配置密码解密失败 | `data/.att-cred-key` 丢失或更换，重新在系统设置中填写设备密码即可 |

更多设备对接、后台任务与数据保留策略说明，见 `fnos-package/README.txt` 与 `deploy/README.txt`。

---

## 十、测试

```bash
# 后端单元测试
cd att-backend && mvn test

# 前端代码检查与构建
cd att-frontend && npm run lint && npm run build

# 完整回归门禁（编译打包 + 单测 + 功能回归 + 前端检查）
python tools/gate.py
```

回归脚本默认使用本地演示库；若现场修改了账号口令，通过 `REGRESS_ADMIN_PWD` / `REGRESS_MANAGER_PWD` / `REGRESS_VIEWER_PWD` 传入。

---

## 十一、版本管理

源码、脚本、配置模板与本说明入库；构建产物、数据库、密钥、备份与临时工作目录均不入库（见 `.gitignore`），预构建 jar 通过 [Releases](https://github.com/scworp/KQXT/releases) 按版本分发并附 SHA-256 校验值。修改考勤判定逻辑时，须同步补充或更新后端单测与回归用例，再运行完整门禁验证。
