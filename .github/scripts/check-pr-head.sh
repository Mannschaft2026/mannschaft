#!/usr/bin/env bash
# 初回 PR の light-checks 専用。他の run を取り消さず、自分の head が古い場合だけ残りを止める。
set -euo pipefail

# API 障害・取得不能・履歴の分岐は従来どおり全検査。待ち続けないよう各照会に上限を置く。
if ! current=$(timeout 10s gh api "repos/$GITHUB_REPOSITORY/pulls/$PR_NUM" --jq 'select(.state == "open") | .head.sha') ||
   [[ ! "$current" =~ ^[0-9a-f]{40}$ || ! "$PR_HEAD" =~ ^[0-9a-f]{40}$ ]]; then
  echo '::warning::PR の head を確認できないため検査を続行します。'
  exit 0
fi
if [[ "$current" == "$PR_HEAD" ]]; then exit 0; fi

# イベントの後着や force push での巻き戻しを「新しい push」と取り違えない。
if ! relation=$(timeout 10s gh api "repos/$GITHUB_REPOSITORY/compare/$PR_HEAD...$current" --jq '.status'); then
  echo '::warning::PR の履歴を比較できないため検査を続行します。'
  exit 0
fi
if [[ "$relation" == ahead ]]; then
  echo "STALE_PR=true" >> "$GITHUB_ENV"
  echo "::error::PR #$PR_NUM の head が $PR_HEAD から $current に進みました。旧コミットの軽量検査を打ち切ります。"
  exit 1
fi
