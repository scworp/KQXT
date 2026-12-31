#!/bin/sh
# 考勤系统 · 飞牛OS 升级脚本
# 仅备份并覆盖 attendance.jar、重启容器并做健康检查；绝不修改 .env、docker-compose.yml、data/
set -e
cd "$(dirname "$0")"

NEW_JAR="${1:-attendance-new.jar}"
BAK_PREFIX="attendance.jar.bak-"

echo "======================================"
echo "  轻量考勤系统 · 升级（仅替换 jar）"
echo "======================================"

if [ ! -f attendance.jar ]; then
  echo "[错误] 当前目录未找到 attendance.jar，请在 Docker 部署目录执行本脚本。"
  exit 1
fi
if [ ! -f docker-compose.yml ]; then
  echo "[错误] 当前目录未找到 docker-compose.yml，请在 Docker 部署目录执行本脚本。"
  exit 1
fi
if [ ! -f "$NEW_JAR" ]; then
  echo "[错误] 新包不存在: $NEW_JAR"
  echo "用法: sh upgrade.sh attendance-new.jar（省略参数时默认同目录 attendance-new.jar）"
  exit 1
fi
case "$NEW_JAR" in
  attendance.jar|./attendance.jar)
    echo "[错误] 新包不能与当前 attendance.jar 同路径，请先改名为 attendance-new.jar 等。"
    exit 1
    ;;
esac
if ! command -v curl >/dev/null 2>&1; then
  echo "[错误] 未检测到 curl，无法执行健康检查（升级未开始）。"
  exit 1
fi
if docker compose version >/dev/null 2>&1; then
  DC="docker compose"
elif command -v docker-compose >/dev/null 2>&1; then
  DC="docker-compose"
else
  echo "[错误] 当前 Docker 缺少 compose 插件，升级未开始。"
  exit 1
fi

# 1. 备份旧包（不自动删除任何历史备份）
BAK="${BAK_PREFIX}$(date +%Y%m%d-%H%M%S)"
cp -p attendance.jar "$BAK"
echo "[备份] 旧包已保存为 $BAK"
BAK_COUNT=$(find . -maxdepth 1 -type f -name "${BAK_PREFIX}*" | wc -l | tr -d ' ')
if [ "$BAK_COUNT" -gt 3 ]; then
  echo "[提示] 当前已有 $BAK_COUNT 份旧包备份（超过 3 份），请人工确认后清理不需要的备份；本脚本不会自动删除。"
fi

# 2. 覆盖新包
cp "$NEW_JAR" attendance.jar
echo "[替换] 已用 $NEW_JAR 覆盖 attendance.jar（.env、docker-compose.yml、data/ 均未改动）"

# 3. 重启容器
echo "[重启] 执行 $DC restart ..."
if ! $DC restart; then
  echo "[失败] 容器重启失败，请检查服务状态。"
  echo "        查看日志: $DC logs --tail=100"
  echo "        回滚旧包: cp \"$BAK\" attendance.jar && docker compose restart"
  exit 1
fi

# 4. 健康检查：最多 60 秒，每 3 秒探测一次
PORT=$(grep '^PORT=' .env 2>/dev/null | head -n1 | cut -d= -f2 || true)
PORT="${PORT:-8082}"
echo "[检查] 轮询 http://127.0.0.1:${PORT}/ （最多 60 秒）..."
i=0
OK=0
while [ "$i" -lt 20 ]; do
  if curl -fsS "http://127.0.0.1:${PORT}/" >/dev/null 2>&1; then
    OK=1
    break
  fi
  i=$((i + 1))
  sleep 3
done

if [ "$OK" -eq 1 ]; then
  echo "[完成] 升级成功，服务已恢复 HTTP 200。旧包备份：$BAK"
  exit 0
fi

echo "[失败] 60 秒内健康检查未返回 HTTP 200，请检查服务状态。"
echo "        查看日志: $DC logs --tail=100"
echo "        回滚旧包: cp \"$BAK\" attendance.jar && $DC restart"
exit 1
