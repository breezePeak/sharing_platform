#!/bin/bash
# 共享平台 Linux 启动脚本
# 用法: ./start.sh start|stop|restart|status
#
# 首次使用前:
#   1. 修改下方 DB_URL / DB_USERNAME / DB_PASSWORD 为实际数据库信息
#   2. chmod +x start.sh

APP_NAME="sharing-platform"
PID_FILE="${APP_NAME}.pid"
LOG_FILE="${APP_NAME}.log"
JAR_FILE=""

# 自动探测 jar 位置：优先 target/ 子目录，其次脚本同目录
resolve_jar() {
    local candidate
    for candidate in "target/sharing_platform-1.0-SNAPSHOT.jar" "sharing_platform-1.0-SNAPSHOT.jar"; do
        if [ -f "$candidate" ]; then
            JAR_FILE="$candidate"
            return 0
        fi
    done
    for candidate in target/*.jar *.jar; do
        if [ -f "$candidate" ] && [ "${candidate%.original}" = "$candidate" ]; then
            JAR_FILE="$candidate"
            return 0
        fi
    done
    return 1
}

# ===== 数据库连接信息（必须修改这三行）=====
export DB_URL="jdbc:postgresql://192.168.60.40:9432/emergency"
export DB_USERNAME="postgres"
export DB_PASSWORD="Superman@2026"

# ===== Java 路径（按实际安装位置修改；留空则使用 PATH 中的 java）=====
JAVA_BIN="/usr/local/java/jdk11.0/bin/java"

# ===== 可选项 =====
SERVER_PORT=8050
JAVA_OPTS="-Xms512m -Xmx1024m"

# JAVA_BIN 未配置或无效时回退到 PATH 中的 java
if [ -z "$JAVA_BIN" ] || [ ! -x "$JAVA_BIN" ]; then
    JAVA_BIN="java"
fi

start() {
    if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
        echo "已在运行（PID $(cat "$PID_FILE")），如需重启请执行: $0 restart"
        exit 1
    fi
    if ! resolve_jar; then
        echo "当前目录和 target/ 子目录都没有找到 jar 包。"
        echo "请把打包好的 jar（如 sharing_platform-1.0-SNAPSHOT.jar）上传到本目录，"
        echo "或在开发机执行 mvn package -DskipTests 后把 target 下的 jar 传上来。"
        echo "当前目录内容:"
        ls -l
        exit 1
    fi
    echo "使用 jar: $JAR_FILE"
    nohup "$JAVA_BIN" $JAVA_OPTS -jar "$JAR_FILE" --server.port=$SERVER_PORT \
        > "$LOG_FILE" 2>&1 &
    echo $! > "$PID_FILE"
    echo "已启动（PID $(cat "$PID_FILE")），日志: $LOG_FILE"
    echo "等待启动结果..."
    sleep 5
    if kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
        echo "进程存活，访问: http://服务器IP:$SERVER_PORT"
        echo "若页面打不开，请查看日志确认启动是否完成: tail -f $LOG_FILE"
    else
        echo "进程已退出，启动失败，查看日志排查: tail -50 $LOG_FILE"
        rm -f "$PID_FILE"
        exit 1
    fi
}

stop() {
    if [ ! -f "$PID_FILE" ]; then
        echo "未在运行（无 PID 文件）"
        return
    fi
    PID=$(cat "$PID_FILE")
    if kill -0 "$PID" 2>/dev/null; then
        kill "$PID"
        for i in $(seq 1 30); do
            kill -0 "$PID" 2>/dev/null || break
            sleep 1
        done
        if kill -0 "$PID" 2>/dev/null; then
            echo "进程未响应，强制结束..."
            kill -9 "$PID"
            sleep 1
        fi
        echo "已停止（PID $PID）"
    else
        echo "PID $PID 已不存在，清理 PID 文件"
    fi
    rm -f "$PID_FILE"
}

status() {
    if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
        echo "运行中（PID $(cat "$PID_FILE")）"
    else
        echo "未运行"
        rm -f "$PID_FILE"
    fi
}

case "$1" in
    start)   start ;;
    stop)    stop ;;
    restart) stop; start ;;
    status)  status ;;
    *) echo "用法: $0 start|stop|restart|status"; exit 1 ;;
esac
