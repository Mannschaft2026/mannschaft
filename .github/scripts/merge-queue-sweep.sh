#!/usr/bin/env bash
# merge queue の無駄な run を止める（CMP-261126-1645 (1)）。.github/workflows/merge-queue-sweep.yml から呼ぶ。
#
# 1. 孤児 run の掃除: queued / in_progress の merge_group run のうち、検証対象の一時ブランチ
#    （gh-readonly-queue/main/pr-N-<sha>）がもう存在しないものを cancel する。merge queue はグループを
#    組み直したりエントリを外したりするとそのブランチを消すが、走行中の run は止めない。ブランチが無い
#    状態は正常マージ後にも起きるため、完了がマージに必須の workflow に限って止める。
#    存在判定は HTTP 404 のときだけ「無い」とみなす（429・5xx などの一時的な失敗では cancel しない）。
# 2. 早期打ち切り: FAILED_HEAD_SHA が与えられたとき（数分で終わる必須チェックが merge group で赤になったとき）、
#    同じ head_sha の他の merge_group run を cancel する。同じ合成コミットの検証で、エントリは既に赤が確定している。
#
# 環境変数: REPO（owner/repo, 必須）、FAILED_HEAD_SHA（任意）、DRY_RUN=true で cancel せず判定だけ出す。
set -euo pipefail

: "${REPO:?REPO（owner/repo）が必要}"
DRY_RUN="${DRY_RUN:-false}"
SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"
cancelled=0

# delete は確認の合図だけに使う。対象を限定できない場合は全体掃除に切り替えない。
target_branch=''
branch_filter=''
if [[ "${GITHUB_EVENT_NAME:-}" == delete ]]; then
  [[ "${DELETED_BRANCH:-}" =~ ^gh-readonly-queue/main/pr-[0-9]+-[0-9a-f]{40}$ ]] || exit 0
  target_branch="$DELETED_BRANCH"
  branch_filter="&branch=${target_branch}"
  FAILED_HEAD_SHA=''
fi

cancel_run() {
  local id="$1" label="$2" reason="$3"
  if [ "${DRY_RUN}" = "true" ]; then
    echo "[dry-run] cancel 対象: ${label} (run ${id}) — ${reason}"
  else
    echo "cancel: ${label} (run ${id}) — ${reason}"
    # 既に完了していた等の競合は止める対象が無いだけなので、警告にとどめて残りを続ける。
    if ! gh api -X POST "repos/${REPO}/actions/runs/${id}/cancel" >/dev/null 2>&1; then
      echo "::warning::run ${id}（${label}）の cancel に失敗（既に完了した可能性）"
      return 0
    fi
  fi
  cancelled=$((cancelled + 1))
  echo "- ${label} (run ${id}): ${reason}" >> "${SUMMARY}"
}

active_runs() {
  # 出力: id<TAB>name<TAB>head_branch<TAB>head_sha<TAB>path
  local status
  for status in queued in_progress; do
    gh api --paginate "repos/${REPO}/actions/runs?event=merge_group&status=${status}&per_page=100${branch_filter}" \
      --jq '.workflow_runs[] | [.id, .name, .head_branch, .head_sha, .path] | @tsv' || return 1
  done
}

echo "### merge queue の掃除" >> "${SUMMARY}"
# queued 取得後に in_progress へ遷移した同じ run を重複して止めない。
runs="$(active_runs | awk -F '\t' '!seen[$1]++')"

# 2. 早期打ち切り（先に行う。同じ run を二重に cancel しないよう、ここで止めた id を覚えておく）
declare -A handled=()
if [ -n "${FAILED_HEAD_SHA:-}" ] && [ -n "${runs}" ]; then
  while IFS=$'\t' read -r id name branch sha workflow_path; do
    if [ "${sha}" = "${FAILED_HEAD_SHA}" ]; then
      cancel_run "${id}" "${name} / ${branch#gh-readonly-queue/main/}" "同じ merge group の必須チェックが赤"
      handled["${id}"]=1
    fi
  done <<< "${runs}"
fi

# 1. 孤児 run の掃除（ブランチごとに 1 回だけ存在を確かめる）
declare -A ref_state=()
if [ -n "${runs}" ]; then
  while IFS=$'\t' read -r id name branch sha workflow_path; do
    [ -n "${handled[${id}]:-}" ] && continue
    [[ -z "$target_branch" || "$branch" == "$target_branch" ]] || continue
    # PR 軽量検査は必須の Secret Scan 完了後も他の検査が続く。正常マージ後も完走させる。
    # 未知の workflow や path 欠落時も保留する。必須検査失敗時の処理は上で独立して行う。
    case "$workflow_path" in
      .github/workflows/backend-ci.yml|.github/workflows/er-diagram-drift-check.yml|\
      .github/workflows/openapi-drift-check.yml|.github/workflows/task-list-pr-gate-merge-group.yml) ;;
      *) continue ;;
    esac
    case "${branch}" in
      gh-readonly-queue/*) ;;
      *) continue ;;
    esac
    if [ -z "${ref_state[${branch}]:-}" ]; then
      if err="$(gh api "repos/${REPO}/git/ref/heads/${branch}" --jq .ref 2>&1 >/dev/null)"; then
        ref_state["${branch}"]=live
      elif printf '%s' "${err}" | grep -q 'HTTP 404'; then
        ref_state["${branch}"]=gone
      else
        echo "::warning::${branch} の存在確認に失敗したため判定を保留: ${err}"
        ref_state["${branch}"]=unknown
      fi
    fi
    if [ "${ref_state[${branch}]}" = "gone" ]; then
      cancel_run "${id}" "${name} / ${branch#gh-readonly-queue/main/}" "グループがもう queue に無い（一時ブランチが削除済み）"
    fi
  done <<< "${runs}"
fi

echo "cancel ${cancelled} 件（dry_run=${DRY_RUN}）"
[ "${cancelled}" -eq 0 ] && echo "- 止める run はありません" >> "${SUMMARY}"
exit 0
