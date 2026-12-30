#!/bin/sh
# 考勤系统（飞牛OS / Docker）数据库恢复脚本
# 用法：
#   sudo sh restore.sh                   # 默认取 data/backup 下最新一份 att-*.db
#   sudo sh restore.sh data/backup/att-20261217-020000.db
# 脚本会：核对备份清单 SHA-256 → 停止容器 → 保留当前库到 data/backup/pre-restore-* → 覆盖 → 启动容器
set -e
cd "$(dirname "$0")"

BACKUP_FILE="$1"
BACKUP_DIR="data/backup"
DB_FILE="data/att.db"

if [ -z "$BACKUP_FILE" ]; then
  BACKUP_FILE=$(ls -1t "$BACKUP_DIR"/att-*.db 2>/dev/null | head -n1 || true)
fi
if [ -z "$BACKUP_FILE" ] || [ ! -f "$BACKUP_FILE" ]; then
  echo "[错误] 没有可用备份文件（目录 $BACKUP_DIR，或用参数指定）"
  exit 1
fi
BACKUP_FILE=$(cd "$(dirname "$BACKUP_FILE")" && pwd)/$(basename "$BACKUP_FILE")
SIZE=$(wc -c < "$BACKUP_FILE" | tr -d ' ')
if [ "$SIZE" -le 0 ]; then
  echo "[错误] 备份文件为空：$BACKUP_FILE"
  exit 1
fi
echo "[恢复] 备份文件：$BACKUP_FILE（$SIZE 字节）"

# 1) 备份清单核对（同目录存在 backup-manifest.txt 时）
MANIFEST="$(dirname "$BACKUP_FILE")/backup-manifest.txt"
if [ -f "$MANIFEST" ]; then
  NAME=$(basename "$BACKUP_FILE")
  LINE=$(grep -F "$NAME" "$MANIFEST" | tail -n1 || true)
  if [ -n "$LINE" ]; then
    case "$LINE" in
      *integrity=ok*) echo "[核对] 清单标记 integrity=ok" ;;
      *) echo "[警告] 清单未标记 integrity=ok，请确认备份来源" ;;
    esac
    EXPECT=$(printf '%s\n' "$LINE" | sed -n 's/.*sha256=\([0-9a-fA-F]\{64\}\).*/\1/p')
    if [ -n "$EXPECT" ] && command -v sha256sum >/dev/null 2>&1; then
      ACTUAL=$(sha256sum "$BACKUP_FILE" | awk '{print $1}')
      if [ "$ACTUAL" != "$EXPECT" ]; then
        echo "[错误] 备份文件 SHA-256 与清单不一致，文件可能损坏，已中止恢复"
        exit 1
      fi
      echo "[核对] SHA-256 与备份清单一致"
    fi
  fi
fi

# 2) 停止服务（兼容 docker compose 与 docker-compose）
COMPOSE=""
if docker compose version >/dev/null 2>&1; then COMPOSE="docker compose";
elif command -v docker-compose >/dev/null 2>&1; then COMPOSE="docker-compose"; fi
if [ -n "$COMPOSE" ]; then
  echo "[停止] 正在停止考勤服务..."
  $COMPOSE stop attendance >/dev/null 2>&1 || true
fi

# 3) 保留当前库（含 -wal/-shm）后覆盖
STAMP=$(date +%Y%m%d-%H%M%S)
SAFETY="$BACKUP_DIR/pre-restore-$STAMP"
mkdir -p "$SAFETY"
if [ -f "$DB_FILE" ]; then
  cp -p "$DB_FILE" "$SAFETY/"
  [ -f "$DB_FILE-wal" ] && cp -p "$DB_FILE-wal" "$SAFETY/"
  [ -f "$DB_FILE-shm" ] && cp -p "$DB_FILE-shm" "$SAFETY/"
  echo "[备份] 恢复前副本已保存到 $SAFETY"
fi
rm -f "$DB_FILE-wal" "$DB_FILE-shm"
mkdir -p "$(dirname "$DB_FILE")"
cp "$BACKUP_FILE" "$DB_FILE"
chmod 600 "$DB_FILE" 2>/dev/null || true
# 防止旧 WAL 套用到已恢复的库上
rm -f "$DB_FILE-wal" "$DB_FILE-shm"
echo "[恢复] 数据库已覆盖为备份文件"

# 4) 启动并等待就绪
if [ -n "$COMPOSE" ]; then
  echo "[启动] 正在启动考勤服务..."
  $COMPOSE start attendance >/dev/null 2>&1 || $COMPOSE up -d >/dev/null 2>&1 || true
  PORT=$(grep '^PORT=' .env 2>/dev/null | cut -d= -f2 || true)
  [ -z "$PORT" ] && PORT=8082
  i=0
  while [ $i -lt 30 ]; do
    if command -v curl >/dev/null 2>&1 && curl -s -o /dev/null "http://127.0.0.1:$PORT/api/health/ready"; then
      echo "[完成] 服务已就绪：http://127.0.0.1:$PORT"
      break
    fi
    i=$((i + 1))
    sleep 2
  done
  if [ $i -ge 30 ]; then
    echo "[提示] 服务尚未探测到就绪，请查看 docker 日志：$COMPOSE logs -f attendance"
  fi
else
  echo "[提示] 未检测到 Docker Compose，请手动启动考勤服务"
fi
echo "如需回退：把 $SAFETY 中的 att.db（连同 -wal/-shm）复制回 $DB_FILE 后重启服务"
