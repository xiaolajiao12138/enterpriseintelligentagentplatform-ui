#!/usr/bin/env bash
# 仅按本平台PID记录停止本任务进程，额外校验命令行以防PID复用。
set -euo pipefail
platform_root="$(cd "$(dirname "$0")/.." && pwd)"
frontend_port=15173
if [[ -f "$platform_root/runtime/pids/frontend.port" ]]; then frontend_port="$(cat "$platform_root/runtime/pids/frontend.port")"; fi
[[ "$frontend_port" =~ ^[0-9]+$ ]] || { printf '前端端口记录无效，停止前请检查本平台PID记录\n' >&2; exit 1; }
for service in frontend backend; do
  pid_file="$platform_root/runtime/pids/$service.pid"
  if [[ -f "$pid_file" ]]; then
    platform_pid="$(cat "$pid_file")"
    if [[ "$platform_pid" =~ ^[0-9]+$ ]] && kill -0 "$platform_pid" 2>/dev/null; then
      command_line="$(ps -p "$platform_pid" -o command=)"
      if [[ "$service" == backend && "$command_line" == *"$platform_root/runtime/app/newplatform-server-1.0.0.jar"* ]] || [[ "$service" == frontend && "$command_line" == *"node_modules/vite/bin/vite.js"* && "$command_line" == *"--port $frontend_port --strictPort"* ]]; then
        kill "$platform_pid"
        printf '已请求停止 %s (%s)\n' "$service" "$platform_pid"
        # 端口释放不代表线程和文件句柄已关闭，必须等待原进程退出再允许复用runtime。
        for attempt in {1..30}; do
          if ! kill -0 "$platform_pid" 2>/dev/null; then break; fi
          sleep 1
        done
        if kill -0 "$platform_pid" 2>/dev/null; then
          printf '%s (%s) 仍在关闭，请检查本平台日志并等待退出；未强制终止\n' "$service" "$platform_pid" >&2
          exit 1
        fi
        printf '已确认退出 %s (%s)\n' "$service" "$platform_pid"
      else printf 'PID记录与本任务不符，未停止：%s\n' "$service" >&2; exit 1; fi
    fi
  fi
done
