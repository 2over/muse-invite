#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "$0")"
app_dir=$PWD
jar="$app_dir/muse.jar"
if [[ ! -f "$jar" ]]; then
    jar="$app_dir/target/muse.jar"
fi
log_dir="$app_dir/logs"
log_file="$log_dir/muse.log"
pid_file="$log_dir/muse.pid"
port=${MUSE_PORT:-8766}
java=java
if [[ -n ${JAVA_HOME:-} ]]; then
    java="$JAVA_HOME/bin/java"
fi

action=${1:-start}
case "$action" in
    start|stop|restart|status) ;;
    *) echo "用法：bash deploy.sh {start|stop|restart|status}" >&2; exit 2 ;;
esac

mkdir -p "$log_dir"
exec 9>"$log_dir/deploy.lock"
flock -n 9 || { echo "另一个部署操作正在执行" >&2; exit 1; }

# 检查 Java 启动参数中的 JAR 路径，避免误停其他应用。
is_muse() {
    local process=$1 path i
    local -a args
    [[ "$process" =~ ^[1-9][0-9]*$ ]] || return 1
    mapfile -d '' -t args 2>/dev/null < "/proc/$process/cmdline" || return 1
    [[ ${args[0]:-} == java || ${args[0]:-} == */java ]] || return 1
    for ((i = 1; i + 1 < ${#args[@]}; i++)); do
        [[ ${args[i]} == -jar ]] || continue
        path=${args[i+1]}
        if [[ "$path" != /* ]]; then
            path=$(readlink -f -- "/proc/$process/cwd/$path" 2>/dev/null) || return 1
        fi
        [[ "$path" == "$app_dir/muse.jar" || "$path" == "$app_dir/target/muse.jar" ]]
        return
    done
    return 1
}

# PID 文件缺失或失效时，仅接管当前目录下唯一匹配的进程。
find_muse() {
    local cmdline candidate found=""
    if [[ -r "$pid_file" ]] && read -r pid saved_port < "$pid_file" &&
        [[ "$saved_port" =~ ^[0-9]+$ ]] && is_muse "$pid"; then
        return 0
    fi
    for cmdline in /proc/[0-9]*/cmdline; do
        candidate=${cmdline#/proc/}
        candidate=${candidate%/cmdline}
        is_muse "$candidate" || continue
        if [[ -n "$found" ]]; then
            echo "发现多个 Muse 进程（PID $found、$candidate），请先确认要管理的实例" >&2
            exit 1
        fi
        found=$candidate
    done
    pid=$found
    saved_port=$port
    if [[ -n "$pid" ]]; then
        printf '%s %s\n' "$pid" "$saved_port" > "$pid_file"
        echo "已识别现有 Muse 进程，PID $pid"
    fi
}

ready() {
    local code
    code=$(curl --noproxy '*' -s -o /dev/null -w '%{http_code}' --max-time 2 \
        "http://127.0.0.1:$saved_port/") || return 1
    [[ "$code" == 200 ]]
}

status() {
    if ! is_muse "$pid"; then
        echo "未找到当前目录的 Muse 进程"
        return 1
    fi
    if ready; then
        echo "Muse 正在运行，PID $pid，http://127.0.0.1:$saved_port/"
    else
        echo "Muse 进程存在，PID $pid，首页暂不可用。请查看 $log_file" >&2
        return 1
    fi
}

start() {
    if is_muse "$pid"; then
        status
        return
    fi
    [[ -f "$jar" ]] || { echo "找不到 muse.jar 或 target/muse.jar" >&2; return 1; }
    command -v "$java" >/dev/null || { echo "请配置 Java 17 或更高版本" >&2; return 1; }
    command -v curl >/dev/null || { echo "请安装 curl" >&2; return 1; }
    if [[ ! "$port" =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
        echo "MUSE_PORT 必须是 1 到 65535 之间的整数" >&2
        return 1
    fi
    saved_port=$port
    if ready; then
        echo "端口 $port 已有服务响应，请先检查现有进程" >&2
        return 1
    fi
    echo "正在启动 $jar，日志见 $log_file"
    MUSE_PORT="$port" nohup "$java" -jar "$jar" >>"$log_file" 2>&1 </dev/null 9>&- &
    pid=$!
    printf '%s %s\n' "$pid" "$port" > "$pid_file"
    local deadline=$((SECONDS + 60))
    while (( SECONDS < deadline )); do
        if ! kill -0 "$pid" 2>/dev/null; then
            rm -f -- "$pid_file"
            echo "Muse 启动失败，请查看 $log_file" >&2
            return 1
        fi
        if ready && is_muse "$pid"; then
            echo "Muse 启动成功，PID $pid，http://127.0.0.1:$port/"
            return 0
        fi
        sleep 1
    done
    echo "等待启动超时，进程仍在运行，请查看 $log_file" >&2
    return 1
}

stop() {
    if ! is_muse "$pid"; then
        echo "未找到当前目录的 Muse 进程"
        return 0
    fi
    kill -TERM "$pid"
    for ((i = 0; i < 30; i++)); do
        if ! is_muse "$pid"; then
            rm -f -- "$pid_file"
            echo "Muse 已停止"
            return 0
        fi
        sleep 1
    done
    echo "停止超时，进程 $pid 仍在运行" >&2
    return 1
}

find_muse
case "$action" in
    start) start ;;
    stop) stop ;;
    restart) stop; start ;;
    status) status ;;
esac
