#!/usr/bin/env bash
# 一键演示脚本：以 local profile 运行五个关键场景并自动退出
set -euo pipefail

SKIP_BUILD=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-build) SKIP_BUILD=1; shift ;;
    *) echo "未知参数: $1" >&2; exit 1 ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

resolve_jdk21() {
  local candidates=()
  if [[ -n "${JAVA_HOME:-}" ]]; then candidates+=("$JAVA_HOME"); fi
  candidates+=(
    "/c/Java/jdk21"
    "C:/Java/jdk21"
    "/usr/lib/jvm/java-21-openjdk-amd64"
    "/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home"
  )
  for dir in "${candidates[@]}"; do
    if [[ -x "$dir/bin/java" ]] && "$dir/bin/java" -version 2>&1 | grep -q '"21\.'; then
      echo "$dir"
      return 0
    fi
  done
  if command -v java >/dev/null 2>&1 && java -version 2>&1 | grep -q '"21\.'; then
    local home
    home="$(java -XshowSettings:properties -version 2>&1 | awk -F' = ' '/java.home =/{print $2; exit}')"
    if [[ -n "$home" ]]; then
      echo "$home"
      return 0
    fi
  fi
  return 1
}

JDK_HOME="$(resolve_jdk21)" || { echo "未找到 JDK 21，请安装 JDK 21 并设置 JAVA_HOME。" >&2; exit 1; }
export JAVA_HOME="$JDK_HOME"
echo "[demo] JAVA_HOME=$JDK_HOME"

BACKEND_DIR="$PROJECT_ROOT/backend"
cd "$BACKEND_DIR"
if [[ "$SKIP_BUILD" -eq 0 ]]; then
  echo "[demo] 构建工程（mvn -q -DskipTests package）..."
  mvn -q -DskipTests package
fi
JAR="$BACKEND_DIR/harness-app/target/harness-app-1.0.0-SNAPSHOT.jar"
if [[ ! -f "$JAR" ]]; then
  echo "未找到可执行 Jar: $JAR" >&2
  exit 1
fi

RUN_ID="$(date +%s)"
TEMP_ROOT="${TMPDIR:-/tmp}/jn-harness-demo-${RUN_ID}"
QUEUE_DIR="${TEMP_ROOT}/queues"
echo "[demo] 使用隔离存储目录运行五个演示场景: $TEMP_ROOT"

exec "$JDK_HOME/bin/java" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "$JAR" \
  --spring.profiles.active=local --server.port=0 --harness.demo.run=true \
  --spring.main.banner-mode=off --logging.level.root=WARN \
  "--harness.storage.local-dir=$TEMP_ROOT" "--harness.storage.queue-dir=$QUEUE_DIR"
