#!/bin/sh
# 考勤系统 · 飞牛OS 一键安装脚本
set -e
cd "$(dirname "$0")"

echo "======================================"
echo "  轻量考勤系统 · 飞牛OS 一键安装"
echo "======================================"

# 1. 检查 Docker
if ! command -v docker >/dev/null 2>&1; then
  echo "[错误] 未检测到 Docker。"
  echo "请先在 飞牛OS 应用中心 安装 Docker，然后重新运行本脚本。"
  exit 1
fi

# 2. 准备数据目录
mkdir -p data
mkdir -p data/backup
if [ ! -f .env ]; then
  printf 'PORT=8082\nATT_LOG_LEVEL=info\n' > .env
  echo "[初始化] 已创建 .env（本文件不含密钥，密钥在下一步自动生成）"
fi

# 3. 幂等生成密钥：缺失或为空则生成随机值写入 .env
gen_secret() {
  head -c 512 /dev/urandom 2>/dev/null | tr -dc 'A-Za-z0-9' | head -c 32
}

ensure_secret() {
  _key="$1"
  _cur=$(grep "^${_key}=" .env 2>/dev/null | head -n1 | cut -d= -f2- || true)
  if [ -z "$_cur" ]; then
    _val=$(gen_secret)
    if [ -z "$_val" ]; then
      echo "[错误] 无法生成随机密钥（/dev/urandom 不可用）"
      exit 1
    fi
    grep -v "^${_key}=" .env > .env.tmp 2>/dev/null || : > .env.tmp
    printf '%s=%s\n' "$_key" "$_val" >> .env.tmp
    mv .env.tmp .env
    echo "[密钥] 已生成 $_key 并写入 .env"
  else
    echo "[密钥] $_key 已存在，保持不变"
  fi
}

ensure_secret ATT_TOKEN_SECRET
ensure_secret ATT_WEBHOOK_SECRET
ensure_secret ATT_ICLOCK_SECRET
chmod 600 .env 2>/dev/null || true

# 4. 启动（兼容 docker compose 与 docker-compose）
echo "[启动] 正在拉取运行环境并启动服务，首次约需几分钟..."
if docker compose version >/dev/null 2>&1; then
  docker compose up -d
elif command -v docker-compose >/dev/null 2>&1; then
  docker-compose up -d
else
  echo "[错误] 当前 Docker 缺少 compose 插件，请升级 Docker 或在应用中心重装。"
  exit 1
fi

# 5. 等待服务就绪
PORT=$(grep '^PORT=' .env | cut -d= -f2)
[ -z "$PORT" ] && PORT=8082
echo "[等待] 服务启动中..."
i=0
while [ $i -lt 60 ]; do
  if command -v curl >/dev/null 2>&1 && curl -s -o /dev/null "http://127.0.0.1:$PORT/"; then
    break
  fi
  i=$((i+1))
  sleep 2
done

IP=$(hostname -I 2>/dev/null | awk '{print $1}')
echo ""
echo "======================================"
echo " 安装完成！"
echo " 访问地址: http://${IP:-<NAS_IP>}:$PORT"
echo " 默认账号: admin"
echo " 首次登录默认密码: admin123（manager=manager123，viewer=viewer123）"
echo " 登录后请立即修改默认密码；若已改过密，请使用实际口令"
echo " 数据目录: $(pwd)/data/att.db"
echo ""
echo " 常用命令:"
echo "   查看状态: docker compose ps"
echo "   查看日志: docker compose logs -f"
echo "   停止服务: docker compose down"
echo "   重新启动: docker compose up -d"
echo "======================================"
