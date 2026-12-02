# 承認待ち集約 API の実測

CMP-261130-1626 の専用環境で実 HTTP を30ケース照合した。管理者・副管理者の正数応答では縮退がなく、期待した一覧リンクと個別リンクを確認した。

| 主体 | スコープ | preview_size | HTTP | 対象ドメイン | 件数 | プレビュー要素数 | 縮退 |
|---|---|---:|---:|---|---:|---:|---|
| adminA | TEAM | 0 | 200 | MATCHING | 1 | 0 | なし |
| adminA | TEAM | 1 | 200 | MATCHING | 1 | 1 | なし |
| adminA | TEAM | 3 | 200 | MATCHING | 1 | 1 | なし |
| adminA | TEAM | 5 | 200 | MATCHING | 1 | 1 | なし |
| adminA | TEAM | -1 | 400 | — | — | — | — |
| adminA | TEAM | 6 | 400 | — | — | — | — |
| adminA | ORGANIZATION | 0 | 200 | PAYMENT | 1 | 0 | なし |
| adminA | ORGANIZATION | 1 | 200 | PAYMENT | 1 | 1 | なし |
| adminA | ORGANIZATION | 3 | 200 | PAYMENT | 1 | 1 | なし |
| adminA | ORGANIZATION | 5 | 200 | PAYMENT | 1 | 1 | なし |
| adminA | ORGANIZATION | -1 | 400 | — | — | — | — |
| adminA | ORGANIZATION | 6 | 400 | — | — | — | — |
| deputyA | TEAM | 0 | 200 | MATCHING | 1 | 0 | なし |
| deputyA | TEAM | 1 | 200 | MATCHING | 1 | 1 | なし |
| deputyA | TEAM | 3 | 200 | MATCHING | 1 | 1 | なし |
| deputyA | TEAM | 5 | 200 | MATCHING | 1 | 1 | なし |
| deputyA | TEAM | -1 | 400 | — | — | — | — |
| deputyA | TEAM | 6 | 400 | — | — | — | — |
| deputyA | ORGANIZATION | 0 | 200 | PAYMENT | 1 | 0 | なし |
| deputyA | ORGANIZATION | 1 | 200 | PAYMENT | 1 | 1 | なし |
| deputyA | ORGANIZATION | 3 | 200 | PAYMENT | 1 | 1 | なし |
| deputyA | ORGANIZATION | 5 | 200 | PAYMENT | 1 | 1 | なし |
| deputyA | ORGANIZATION | -1 | 400 | — | — | — | — |
| deputyA | ORGANIZATION | 6 | 400 | — | — | — | — |
| memberA | TEAM | 0 | 403 | — | — | — | — |
| memberA | ORGANIZATION | 0 | 403 | — | — | — | — |
| adminB | TEAM | 0 | 403 | — | — | — | — |
| adminB | ORGANIZATION | 0 | 403 | — | — | — | — |
| guest | TEAM | 0 | 401 | — | — | — | — |
| guest | ORGANIZATION | 0 | 401 | — | — | — | — |

対象ドメインの一覧ルートも、全200応答で以下と一致した。

- MATCHING `/teams/cmp1626-feda370c-a-team/admin/matching?tab=received`
- PAYMENT `/organizations/cmp1626-feda370c-a-org/payment-requests?status=UNSETTLED`
