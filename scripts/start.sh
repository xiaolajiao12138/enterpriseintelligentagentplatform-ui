#!/usr/bin/env bash
# 启动本平台两个进程，拒绝占用端口，不影响旧平台服务。
set -euo pipefail
platform_root="$(cd "$(dirname "$0")/.." && pwd)"
source "$platform_root/scripts/java21-env.sh"
export PATH="$JAVA_HOME/bin:/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:$PATH"
mkdir -p "$platform_root/runtime/logs" "$platform_root/runtime/pids" "$platform_root/runtime/tmp"
export TMPDIR="$platform_root/runtime/tmp"
if [[ -f "$platform_root/runtime/config/local.env" ]]; then set -a; source "$platform_root/runtime/config/local.env"; set +a; fi
export NEWPLATFORM_DATA_DIR="$platform_root/runtime"
backend_port="${NEWPLATFORM_PORT:-18080}"
frontend_port="${NEWPLATFORM_WEB_PORT:-15173}"
# 前后端共用监听地址，默认允许内网访问；浏览器API仍走前端同源代理。
bind_address="${NEWPLATFORM_BIND_ADDRESS:-0.0.0.0}"
# 旧进程可能已经释放监听端口，但仍在关闭工作线程；同一runtime不能重叠运行。
for service in backend frontend; do
  pid_file="$platform_root/runtime/pids/$service.pid"
  if [[ -f "$pid_file" ]]; then
    previous_pid="$(cat "$pid_file")"
    if [[ "$previous_pid" =~ ^[0-9]+$ ]] && kill -0 "$previous_pid" 2>/dev/null; then
      previous_command="$(ps -p "$previous_pid" -o command=)"
      if [[ "$previous_command" == *"$platform_root/runtime/app/newplatform-server-1.0.0.jar"* ]] || [[ "$service" == frontend && "$previous_command" == *"node_modules/vite/bin/vite.js"* && "$previous_command" == *"--port $frontend_port --strictPort"* ]]; then
        printf '本平台 %s 进程仍存在 (%s)，请等待stop.sh完成后再启动\n' "$service" "$previous_pid" >&2
        exit 1
      fi
    fi
  fi
done
for port in "$backend_port" "$frontend_port"; do
  if lsof -nP -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; then printf '端口已使用：%s；请先用本平台stop.sh停止自身进程\n' "$port" >&2; exit 1; fi
done
cd "$platform_root/server"
build_jar="$platform_root/server/target/newplatform-server-1.0.0.jar"
jar_path="$platform_root/runtime/app/newplatform-server-1.0.0.jar"
[[ -f "$build_jar" ]] || { printf '请先执行build.sh\n' >&2; exit 1; }
# 编译成功仍可能得到不完整的增量归档，启动前确认核心入口和运行类确实在最终JAR内。
jar_entries="$("$JAVA_HOME/bin/jar" tf "$build_jar")"
for required_class in NewPlatformApplication assets/ResourceController assets/ResourceService runtime/AgentExecution; do
  if [[ "$jar_entries" != *"BOOT-INF/classes/com/shenzhenenergy/newplatform/$required_class.class"* ]]; then
    printf '构建JAR缺少核心类：%s；请执行build.sh完整清理重打包\n' "$required_class" >&2
    exit 1
  fi
done
mkdir -p "$platform_root/runtime/app"
cp "$build_jar" "$jar_path"
# 每轮保留独立日志；不截断仍可能被诊断工具读取的上一轮日志文件。
log_stamp="$(date +%Y%m%d-%H%M%S)-$$"
for service in backend frontend; do
  log_file="$platform_root/runtime/logs/$service.log"
  if [[ -f "$log_file" ]]; then mv "$log_file" "$platform_root/runtime/logs/$service-$log_stamp.log"; fi
done
nohup "$JAVA_HOME/bin/java" -Djava.io.tmpdir="$TMPDIR" -jar "$jar_path" > "$platform_root/runtime/logs/backend.log" 2>&1 < /dev/null &
printf '%s\n' "$!" > "$platform_root/runtime/pids/backend.pid"
cd "$platform_root/web"
nohup node node_modules/vite/bin/vite.js --host "$bind_address" --port "$frontend_port" --strictPort > "$platform_root/runtime/logs/frontend.log" 2>&1 < /dev/null &
printf '%s\n' "$!" > "$platform_root/runtime/pids/frontend.pid"
printf '%s\n' "$frontend_port" > "$platform_root/runtime/pids/frontend.port"
printf '后台进程已启动；前端 http://127.0.0.1:%s；后端 http://127.0.0.1:%s/api/health\n' "$frontend_port" "$backend_port"
printf '监听地址：%s；内网浏览器使用 http://<本机内网IP>:%s\n' "$bind_address" "$frontend_port"
# 自动验收工具会回收已结束shell的子进程；此模式保留父会话以持续提供服务。
if [[ "${NEWPLATFORM_KEEPALIVE:-0}" == 1 ]]; then wait; fi
