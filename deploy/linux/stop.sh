#!/usr/bin/env bash
# 停止后端与 OCR
cd "$(dirname "$0")"
source ./env.sh

stop_one() {
  name="$1"
  pidfile="$2"
  if [ -f "$pidfile" ]; then
    pid="$(cat "$pidfile" 2>/dev/null)"
    if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
      kill "$pid" 2>/dev/null || true
      for _ in $(seq 1 10); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 1
      done
      kill -9 "$pid" 2>/dev/null || true
      echo "已停止 $name (PID $pid)"
    fi
    rm -f "$pidfile"
  fi
}

# 后端/OCR 统一由 systemd 托管：绝不能 pkill jar 后再由 nohup 起第二个实例——
# systemd Restart=always 会把被杀的进程不断拉起（实测 6 万次重启），端口冲突、
# CPU 打满、阅卷慢到十几秒。systemd 不存在时才走旧的 PID 文件方式。
if systemctl list-unit-files 2>/dev/null | grep -q '^exam-scan\.service'; then
  systemctl stop exam-scan 2>/dev/null || true
else
  stop_one "后端" "$PID_DIR/backend.pid"
fi

if systemctl list-unit-files 2>/dev/null | grep -q '^exam-ocr\.service'; then
  systemctl stop exam-ocr 2>/dev/null || true
else
  stop_one "OCR" "$PID_DIR/ocr.pid"
fi

# 兜底清理仅针对非 systemd 场景：systemd 托管时用 pkill 会与 Restart=always 打架
if ! systemctl list-unit-files 2>/dev/null | grep -q '^exam-scan\.service'; then
  pkill -f "exam-scan-1.0.0.jar" 2>/dev/null || true
fi
if ! systemctl list-unit-files 2>/dev/null | grep -q '^exam-ocr\.service'; then
  pkill -f "uvicorn app:app" 2>/dev/null || true
fi

echo "完成。"
