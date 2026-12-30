#!/bin/sh
# 卸载（保留 data 目录中的数据库，不会删除考勤数据）
cd "$(dirname "$0")"
if docker compose version >/dev/null 2>&1; then
  docker compose down
else
  docker-compose down
fi
echo "服务已停止并移除容器。数据库仍保留在 $(pwd)/data 目录。"
echo "如需彻底清除，请手动删除当前目录。"
