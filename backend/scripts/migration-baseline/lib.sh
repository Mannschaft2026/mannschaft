#!/usr/bin/env bash
# migration-baseline 共通関数・設定。直接実行せず他スクリプトから source する。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"

# --- 設定（環境変数で上書き可）-------------------------------------------------
# Flyway: アプリが使う版（Spring Boot 3.5.16 BOM 管理 = 11.7.2）に合わせる。
# 版は `./gradlew dependencyInsight --dependency flyway-core --configuration runtimeClasspath` で確認。
FLYWAY_IMAGE="${FLYWAY_IMAGE:-flyway/flyway:11.7.2}"
MYSQL_IMAGE="${MYSQL_IMAGE:-mysql:8.0}"
MIG_DIR="${MIG_DIR:-$BACKEND_DIR/src/main/resources/db/migration}"
OUT_DIR="${OUT_DIR:-$BACKEND_DIR/build/migration-baseline}"   # backend/build/ は .gitignore 済み
DB_NAME="${DB_NAME:-mannschaft}"
DB_PASSWORD="${DB_PASSWORD:-root}"
NET="${NET:-mb-baseline-net}"
OLD_CT="${OLD_CT:-mb-old}"
NEW_CT="${NEW_CT:-mb-new}"
# ベースラインの Flyway 版名（最終決定は凍結時。ここは検証用の仮値）
BASELINE_VERSION="${BASELINE_VERSION:-0.0}"
BASELINE_PREFIX="${BASELINE_PREFIX:-V}"   # V=単独適用の検証用 / B=Flyway baseline migration（旧 V を残す方式）
BASELINE_FILE_NAME="${BASELINE_PREFIX}${BASELINE_VERSION}__baseline.sql"
# seed 対象から常に除外する表（一時表・検証残骸・Flyway 履歴）
SEED_EXCLUDE_REGEX='^(flyway_schema_history|collation_precheck_findings|tmp_.*)$'

log() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

# MySQL 起動引数。Testcontainers 系テスト（--log_bin_trust_function_creators=1）と
# 本番 RDS パラメータグループ（infra/terraform/modules/data/main.tf: utf8mb4 / utf8mb4_0900_ai_ci / UTC）に合わせる。
# SchemaCollationPolicy.UNIFIED_CHARSET / PRODUCTION_COLLATION_SERVER と同値であること。
MYSQL_ARGS=(
  --character-set-server=utf8mb4
  --collation-server=utf8mb4_0900_ai_ci
  --default-time-zone=+00:00
  --log_bin_trust_function_creators=1
)

ensure_net() { docker network inspect "$NET" >/dev/null 2>&1 || docker network create "$NET" >/dev/null; }

start_mysql() { # $1=container name
  local ct="$1"
  docker rm -f "$ct" >/dev/null 2>&1 || true
  ensure_net
  # datadir は tmpfs（速度優先・使い捨て）
  docker run -d --name "$ct" --network "$NET" --tmpfs /var/lib/mysql:rw \
    -e MYSQL_ROOT_PASSWORD="$DB_PASSWORD" -e MYSQL_DATABASE="$DB_NAME" \
    "$MYSQL_IMAGE" "${MYSQL_ARGS[@]}" >/dev/null
  log "waiting for $ct ..."
  for _ in $(seq 1 120); do
    # 初期化用の一時サーバは TCP 無効なので、TCP で ping が通れば本起動済み
    if docker exec "$ct" mysqladmin ping -h127.0.0.1 -uroot -p"$DB_PASSWORD" --silent >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  echo "mysql $ct did not become ready" >&2
  return 1
}

stop_mysql() { docker rm -f "$1" >/dev/null 2>&1 || true; }

mysql_cli() { # $1=container, rest=mysql args（SQL は stdin or -e）
  local ct="$1"; shift
  docker exec -i "$ct" mysql -uroot -p"$DB_PASSWORD" --default-character-set=utf8mb4 "$@" 2>/dev/null
}

# flyway_migrate <container> <locations-dir>  — Flyway CLI（OSS）で migrate。Spring 設定（out-of-order: true）と揃える。
flyway_migrate() {
  local ct="$1" dir="$2"
  ensure_driver
  docker run --rm --network "$NET" -v "$dir":/flyway/sql:ro \
    -v "$OUT_DIR/drivers/mysql-connector-j-$CONNECTOR_VERSION.jar":/flyway/drivers/mysql-connector-j.jar:ro "$FLYWAY_IMAGE" \
    -url="jdbc:mysql://$ct:3306/$DB_NAME?allowPublicKeyRetrieval=true&useSSL=false&connectionTimeZone=UTC" \
    -user=root -password="$DB_PASSWORD" \
    -locations=filesystem:/flyway/sql -outOfOrder=true -connectRetries=10 \
    migrate
}

# MySQL Connector/J（アプリと同じドライバ）。Flyway CLI イメージは MariaDB ドライバしか同梱せず、
# それだと接続照合順序が utf8mb4_unicode_ci になり V215 等が "Illegal mix of collations" で落ちる（アプリと挙動が異なる）。
# 版はアプリと同じ 9.6.0（Boot 3.5.16 の BOM 既定 9.7.0 は CVE のため backend-conventions の extra["mysql.version"] で戻している。
# ./gradlew dependencyInsight --dependency mysql-connector-j --configuration runtimeClasspath で確認）。
CONNECTOR_VERSION="${CONNECTOR_VERSION:-9.6.0}"
ensure_driver() {
  local dir="$OUT_DIR/drivers" jar="mysql-connector-j-$CONNECTOR_VERSION.jar" base
  mkdir -p "$dir"
  [ -s "$dir/$jar" ] && return 0
  for base in https://repo1.maven.org/maven2 https://maven-central.storage-download.googleapis.com/maven2 https://repo.maven.apache.org/maven2; do
    if curl -sS -f --retry 3 -o "$dir/$jar" "$base/com/mysql/mysql-connector-j/$CONNECTOR_VERSION/$jar"; then return 0; fi
  done
  rm -f "$dir/$jar"; echo "failed to download $jar" >&2; return 1
}

# 秒を `XmYYs` に
fmt_sec() { local s="$1"; printf '%dm%02ds' $((s/60)) $((s%60)); }
