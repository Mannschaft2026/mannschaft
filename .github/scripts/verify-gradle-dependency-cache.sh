#!/usr/bin/env bash
# CMP-261120-1042 / CMP-261223-1751 / CMP-261224-0936: 復元した Gradle 依存キャッシュを検証し、足りなければ取得する。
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
#   3. 2 が jar 欠落の印（Could not find xxx.jar / 依存ファイルが実在しません）で落ちたときだけ
#      「壊れたキャッシュ」と見なし、modules-2 を捨てて online で取り直す（CMP-261224-0936）。
#      依存宣言の誤り（座標ごと見つからない）や 404 などでは捨てない。捨てても直らず、全 shard が
#      約 1.2GB を取り直してレート制限を招くだけだからである。
#   2・3 の online 解決は、一時的な障害（429/5xx、状態コードを伴わない接続断・タイムアウト）のときだけ
#   間隔（指数＋ゆらぎ）を空けてやり直す。jar 欠落の印があればそちらを優先する（修復で直るため）。
#   やり直しても解決できないとき、およびそれ以外で落ちたときは本物の障害なのでジョブを失敗させる。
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

# 設定値の検査。数字でないと試行回数の比較が壊れ、やり直しが止まらなくなる（CMP-261224-0936）。
is_positive_int() { [[ "$1" =~ ^[1-9][0-9]*$ ]]; }
is_non_negative_int() { [[ "$1" =~ ^(0|[1-9][0-9]*)$ ]]; }
if ! is_positive_int "$MAX_ATTEMPTS"; then
  echo "::error title=設定が不正::GRADLE_RESOLVE_MAX_ATTEMPTS は 1 以上の整数にしてください（値: ${MAX_ATTEMPTS}）"
  exit 1
fi
if ! is_non_negative_int "$BACKOFF_BASE"; then
  echo "::error title=設定が不正::GRADLE_RESOLVE_BACKOFF_BASE_SECONDS は 0 以上の整数にしてください（値: ${BACKOFF_BASE}）"
  exit 1
fi

# 一時的な障害: 429（Too Many Requests）・5xx（Gradle は「Received status code NNN from server」と出力する）と、
# 状態コードを伴わない接続断・タイムアウト。
TRANSIENT_PATTERN='Received status code (429|5[0-9][0-9]) from server|Read timed out|Connect timed out|Connection reset|Remote host terminated the handshake'
# 壊れたキャッシュの印: メタデータはあるのに jar が無い（Gradle の Could not find xxx.jar）、
# または init script の実在検査（gradle-resolve-all.init.gradle）が見つけた欠落。
# 「Could not find g:a:v.」（座標ごと見つからない＝依存宣言の誤り）は含めない。
CORRUPT_PATTERN='Could not find [^ ]+\.(jar|aar|klib)[ .(]|依存ファイルが実在しません'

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

# online 解決を、一時的な障害のときだけ間隔を空けてやり直す。
# 戻り値: 0=成功 / 1=jar 欠落（壊れたキャッシュ） / 2=一時的な障害がやり直しても解消しない / 3=それ以外の失敗
verify_online_with_retry() {
  local attempt=1 delay
  while :; do
    if verify ""; then
      return 0
    fi
    if grep -Eq "$CORRUPT_PATTERN" "$LAST_LOG"; then
      return 1
    fi
    if ! grep -Eq "$TRANSIENT_PATTERN" "$LAST_LOG"; then
      return 3
    fi
    if [ "$attempt" -ge "$MAX_ATTEMPTS" ]; then
      return 2
    fi
    # shard ごとに待ち時間をずらし、やり直しが同時に集中しないようにする。
    delay=$(( BACKOFF_BASE * (1 << (attempt - 1)) + RANDOM % (BACKOFF_BASE + 1) ))
    echo "::warning title=依存の取得で一時的な障害::リポジトリが一時的に応答できません（429/5xx・接続断）。${delay} 秒後にやり直します（${attempt}/${MAX_ATTEMPTS} 回目が失敗。CMP-261223-1751）"
    "$SLEEP_CMD" "$delay"
    attempt=$(( attempt + 1 ))
  done
}

fail_transient() {
  echo "::error title=Gradle 依存の取得が一時的な障害で失敗::${MAX_ATTEMPTS} 回試してもリポジトリが 429/5xx・接続断を返しました。時間を置いて再実行してください（CMP-261223-1751）"
  exit 1
}

fail_resolution() {
  echo "::error title=Gradle 依存の解決に失敗::$1 リポジトリ側の依存宣言（座標・版）またはネットワークを確認してください"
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
  3) fail_resolution "キャッシュの破損（jar 欠落）ではない理由で解決できません。キャッシュは捨てずに止めます（CMP-261224-0936）。" ;;
esac

echo "::warning title=Gradle 依存キャッシュが不完全::jar の欠落があります。modules-2 を破棄して再取得します（CMP-261120-1042）"
rm -rf "$GRADLE_HOME_DIR/caches/modules-2"

echo "::group::Gradle 依存の再取得と検証（online）"
verify_online_with_retry
rc=$?
echo "::endgroup::"
case "$rc" in
  0) echo "再取得後の依存解決に成功しました。"; exit 0 ;;
  2) fail_transient ;;
esac
fail_resolution "キャッシュを破棄して再取得しても解決できません。"
