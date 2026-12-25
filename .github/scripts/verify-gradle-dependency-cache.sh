#!/usr/bin/env bash
# CMP-261120-1042 / CMP-261223-1751: 復元した Gradle 依存キャッシュを検証し、足りなければ取得する。
#
# 背景（CMP-261120-1042）: setup-gradle の cache cleanup や、別ジョブが書いた部分集合のキャッシュを restore-key で
# 復元すると、modules-2 に POM（メタデータ）はあるのに jar（files-2.1）が無い状態が生じ、
# 「Could not find xxx.jar」で依存解決が落ちる。Gradle は欠けた jar を再取得しないため再実行でも直らない。
#
# 背景（CMP-261223-1751）: Gradle やプラグインを上げた直後は、復元したキャッシュに新しい版の依存が無いだけで
# offline 検証が落ちる。以前はこれも「壊れた」と見なして modules-2（約 1.2GB）を丸ごと捨てていたため、
# merge queue の全 shard が同時に全依存を取り直し、Maven Central / Gradle Plugin Portal から 429 を招いた。
#
# 手順:
#   1. offline で検証する。通れば終わり。
#   2. modules-2 を残したまま online で解決する（足りない版の差分だけを取得する）。
#   3. 2 が 429/5xx 以外で落ちたときだけ「壊れたキャッシュ」と見なし、modules-2 を捨てて online で取り直す。
#   2・3 の online 解決は、429/5xx を受けたときだけ間隔（指数＋ゆらぎ）を空けてやり直す。
#   やり直しても解決できないとき、および 429/5xx 以外で落ちたときは本物の障害なのでジョブを失敗させる。
#
# 使い方: backend/ をカレントにして  bash ../.github/scripts/verify-gradle-dependency-cache.sh
#
# 調整用の環境変数（テストからも使う）:
#   GRADLE_RESOLVE_MAX_ATTEMPTS        online 解決 1 段あたりの最大試行回数（既定 4）
#   GRADLE_RESOLVE_BACKOFF_BASE_SECONDS やり直し間隔の基準秒（既定 20。n 回目の後は base*2^(n-1) ＋ 0〜base のゆらぎ）
#   GRADLEW                            Gradle の起動コマンド（既定 ./gradlew）
#   SLEEP_CMD                          待機コマンド（既定 sleep）
set -u

WORKSPACE_ROOT="${GITHUB_WORKSPACE:-$(cd "$(dirname "$0")/../.." && pwd)}"
INIT_SCRIPT="$WORKSPACE_ROOT/.github/scripts/gradle-resolve-all.init.gradle"
GRADLE_HOME_DIR="${GRADLE_USER_HOME:-$HOME/.gradle}"
GRADLE_OPTS_COMMON=(--no-daemon --console=plain -q -I "$INIT_SCRIPT")
GRADLEW="${GRADLEW:-./gradlew}"
SLEEP_CMD="${SLEEP_CMD:-sleep}"
MAX_ATTEMPTS="${GRADLE_RESOLVE_MAX_ATTEMPTS:-4}"
BACKOFF_BASE="${GRADLE_RESOLVE_BACKOFF_BASE_SECONDS:-20}"

# 429（Too Many Requests）と 5xx だけを一時的な障害として扱う。
# Gradle は HTTP 応答を「Received status code NNN from server」と出力する。
TRANSIENT_PATTERN='Received status code (429|5[0-9][0-9]) from server'

LAST_LOG="$(mktemp)"
trap 'rm -f "$LAST_LOG"' EXIT

# build-logic（Kotlin テスト依存 kotlin-test-junit5 等）と本体ビルドの両方を検証対象にする。
# 出力は画面に流しつつ LAST_LOG にも残し、失敗の種類（一時的か否か）を判定する。
verify() {
  local mode="$1"   # --offline または空
  {
    $GRADLEW "${GRADLE_OPTS_COMMON[@]}" $mode verifyCachedDependencies && \
    $GRADLEW "${GRADLE_OPTS_COMMON[@]}" $mode -p build-logic verifyCachedDependencies
  } 2>&1 | tee "$LAST_LOG"
  return "${PIPESTATUS[0]}"
}

# online 解決を、429/5xx のときだけ間隔を空けてやり直す。
# 戻り値: 0=成功 / 1=429/5xx 以外の失敗 / 2=429/5xx がやり直しても解消しない
verify_online_with_retry() {
  local attempt=1 delay
  while :; do
    if verify ""; then
      return 0
    fi
    if ! grep -Eq "$TRANSIENT_PATTERN" "$LAST_LOG"; then
      return 1
    fi
    if [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
      return 2
    fi
    # shard ごとに待ち時間をずらし、やり直しが同時に集中しないようにする。
    delay=$(( BACKOFF_BASE * (1 << (attempt - 1)) + RANDOM % (BACKOFF_BASE + 1) ))
    echo "::warning title=依存の取得で 429/5xx::リポジトリが一時的に応答できません。${delay} 秒後にやり直します（${attempt}/${MAX_ATTEMPTS} 回目が失敗。CMP-261223-1751）"
    "$SLEEP_CMD" "$delay"
    attempt=$(( attempt + 1 ))
  done
}

fail_transient() {
  echo "::error title=Gradle 依存の取得が 429/5xx で失敗::${MAX_ATTEMPTS} 回やり直してもリポジトリが 429/5xx を返しました。時間を置いて再実行してください（CMP-261223-1751）"
  exit 1
}

echo "::group::Gradle 依存キャッシュの整合性検証（offline）"
if verify "--offline"; then
  echo "依存キャッシュは完全です（jar の欠落なし）。"
  echo "::endgroup::"
  exit 0
fi
echo "::endgroup::"

echo "::notice title=Gradle 依存キャッシュに不足::復元したキャッシュでは解決できない依存があります。キャッシュを残したまま online で不足分を取得します（CMP-261223-1751）"
echo "::group::Gradle 依存の不足分の取得と検証（online・キャッシュ保持）"
verify_online_with_retry
rc=$?
echo "::endgroup::"
case "$rc" in
  0) echo "不足分の取得後の依存解決に成功しました。"; exit 0 ;;
  2) fail_transient ;;
esac

echo "::warning title=Gradle 依存キャッシュが不完全::online でも解決できません（jar の欠落など）。modules-2 を破棄して再取得します（CMP-261120-1042）"
rm -rf "$GRADLE_HOME_DIR/caches/modules-2"

echo "::group::Gradle 依存の再取得と検証（online）"
verify_online_with_retry
rc=$?
echo "::endgroup::"
case "$rc" in
  0) echo "再取得後の依存解決に成功しました。"; exit 0 ;;
  2) fail_transient ;;
esac
echo "::error title=Gradle 依存の解決に失敗::キャッシュを破棄して再取得しても解決できません。リポジトリ側の依存宣言またはネットワークを確認してください"
exit 1
