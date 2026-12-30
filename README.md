# 轻量考勤管理系统

一套面向单位内部使用的单机轻量考勤系统：前后端一体打包，采用 Spring Boot + Vue 3 + SQLite，无需 MySQL / Redis 等外部依赖。支持人脸/指纹设备推送、外部考勤平台同步、规则化迟到早退判定、白名单与免考勤、异常处置、统计看板、导入导出与审计留痕。

## 核心功能

- **打卡数据采集**：中控/海康/大华等设备 Webhook、`/iclock` 协议、Zk 4370 主动拉取、外部考勤平台同步、Excel 导入、白名单自动补卡。
- **考勤判定**：按部门/考勤号/生效日期匹配考勤规则，支持多时段、节假日、调休工作日、免考勤区间、白名单视同出勤。
- **日常管理**：人员花名册、部门树、考勤记录与日汇总、异常考勤处置、请假核销、外出统计、备份与一键恢复。
- **权限与审计**：四级角色 + 账号级授权（GRANT/DENY），关键写操作全部记录审计日志并支持按条件检索与导出。
- **系统设置**：自定义系统名称、LOGO、页脚、设备凭据加密、同步参数与数据保留策略。

## 技术栈与环境要求

| 项目 | 要求 |
|---|---|
| 后端 | JDK 21、Maven 3.8+（Spring Boot 3.x、MyBatis-Plus、SQLite JDBC） |
| 前端 | Node.js 18+、npm（Vue 3、Vite、Element Plus、ESLint） |
| 数据库 | SQLite（WAL 模式，首次启动自动按 `schema.sql` 建表） |
| 部署 | Windows 服务/任务计划，或任意支持 Docker Compose 的 Linux 主机/NAS |

## 从零构建与运行

### 1. 本地开发运行

```bash
# ① 启动后端（默认端口 8082，数据库为当前目录下的 ./att.db）
cd att-backend
mvn spring-boot:run

# ② 可选：单独启动前端开发服务器（默认端口 81，代理到后端）
cd att-frontend
npm install
npm run dev
```

首次启动时后端自动执行 `schema.sql` 建表并导入内置节假日与默认账号：`admin / admin123`（系统管理员）、`manager / manager123`（考勤管理员）、`viewer / viewer123`（查看员）。**部署后请立即登录修改默认口令**。仓库根目录的 `初始账号密码.txt` 仅适用于本地演示/回归库，不适用于全新部署。

浏览器访问 `http://localhost:8082`（一体包）或 `http://localhost:81`（前端开发模式）。

### 2. 构建前后端一体 jar

```bash
cd att-frontend
npm install
npm run lint && npm run build

# 将 dist 内容复制到后端静态资源目录（先建目录，如已有旧 assets 先清理）
mkdir -p ../att-backend/src/main/resources/static
cp -r dist/. ../att-backend/src/main/resources/static/

cd ../att-backend
mvn -q clean package
# 产物：att-backend/target/att-backend-1.0.0.jar
```

> 打包务必使用 `mvn clean package`，避免历史前端产物残留进 jar 的 `static/assets`。

### 3. 运行一体包

```bash
java -jar att-backend-1.0.0.jar
```

也可直接使用 `deploy/`（Windows 批处理/PowerShell 脚本）或 `fnos-package/`（Docker Compose）中的部署包，详见各自目录下的 `README.txt`。

## 目录结构

| 路径 | 说明 |
|---|---|
| `att-backend/` | Java 后端源码、Mapper XML、建表脚本、节假日数据与 JUnit 单测；`pom.xml` 为 Maven 入口 |
| `att-frontend/` | Vue 3 前端源码（视图、组件、路由、工具）；`package.json` 提供 `dev` / `lint` / `build` |
| `deploy/` | Windows 原生部署脚本与说明（`start.bat`、`stop.bat`、`config.bat`、`run.ps1`、`restore.ps1`、`README.txt`） |
| `fnos-package/` | Docker Compose 部署模板与安装/卸载/恢复脚本（`docker-compose.yml`、`.env` 模板、`install.sh`、`README.txt`） |
| `tools/` | 回归与门禁脚本：`gate.py` / `gate.bat`、`regress.py`、`extra_test.py` |
| `start.ps1` | 本地一键启动脚本（调用 Maven 构建出的后端 jar） |
| `初始账号密码.txt` | 本地演示/回归库的初始账号口令参考（**不含生产口令**） |

## 主要配置项

绝大多数配置可通过环境变量覆盖，完整项见 `att-backend/src/main/resources/application.yml`。

| 环境变量 | 默认值 | 说明 |
|---|---|---|
| `ATT_DB` | `./att.db` | SQLite 数据库文件路径 |
| `ATT_BACKUP_DIR` | `./backup` | 自动备份目录 |
| `ATT_BACKUP_KEEP` | `14` | 本地备份保留份数 |
| `ATT_TOKEN_SECRET` | 自动生成 | 登录 Token 签名密钥；未设置时自动生成并持久化到 `.att-token-secret` |
| `ATT_CRED_KEY` | 自动生成 | 设备凭据加密密钥；持久化到 `.att-cred-key`，丢失后需重新录入设备密码 |
| `ATT_WEBHOOK_SECRET` | 空 | 设备 Webhook 密钥；留空时仅允许本机调用 |
| `ATT_ICLOCK_SECRET` | 空 | `/iclock` 设备密钥；配置后强制校验密钥，不再按 IP 放行 |
| `ATT_CORS_ORIGINS` | `http://localhost:81,http://127.0.0.1:81` | 允许跨域的前端源，逗号分隔 |
| `ATT_ZK_ALLOW_LOOPBACK` | `false` | 仅本机联调访问环回模拟服务时设为 `true` |

**安全提示**：`.att-token-secret`、`.att-cred-key`、真实 `.env`、数据库文件与备份均已被 `.gitignore` 排除，请勿提交或随压缩包外发。

## 角色与权限

| 角色 | 代码 | 典型职责 |
|---|---|---|
| 系统管理员 | `ADMIN` | 系统设置、全局规则、用户与权限分配、备份恢复、审计查看 |
| 考勤管理员 | `MANAGER` | 人员/部门/设备维护、考勤记录与日汇总、异常处理、导入导出（默认 20 项权限，可按需细化） |
| 查看员 | `VIEWER` | 看板、记录、日汇总与异常只读查看 |
| 员工 | `EMPLOYEE` | 仅查看本人「我的考勤」 |

权限点定义在 `att-backend/src/main/java/com/att/common/Perms.java`，支持在账号级做额外授权或禁用（GRANT/DENY）。

## 测试

```bash
# 后端单元测试
cd att-backend && mvn test

# 完整回归门禁（编译打包 + 单测 + 功能回归 + 前端 lint/build）
python tools/gate.py
```

回归脚本默认使用本地演示库；若现场修改了账号口令，请通过 `REGRESS_ADMIN_PWD` / `REGRESS_MANAGER_PWD` / `REGRESS_VIEWER_PWD` 传入。

## 版本管理

- 源码、脚本、配置模板与本说明入库；构建产物、数据库、密钥、备份、临时工作目录均不入库（见 `.gitignore`）。
- 修改考勤判定逻辑时，须同步补充或更新后端单测与回归用例，再运行完整门禁验证。
