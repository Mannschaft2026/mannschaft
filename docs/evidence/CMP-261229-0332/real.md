# 実機E2E（CMP-261229-0332）

- 実施: 2026-12-29、HEAD `5c0cf9462`。モックなし。BE `:18080`、FE `:13000`、DB `mannschaft_cmp0332`。データは検証用のテストデータ
- 対象: 8 利用者 × P（非公開チーム）/ Q（公開チーム）/ O（組織）× config の GET・PUT・DELETE と generate

## 結果

| スコープ | 利用者 | 結果 |
|---|---|---|
| P（非公開チーム） | 在籍 ADMIN、ADMIN ロール + SUPPORTER 在籍 | GET / PUT / generate / DELETE が 200 / 200 / 201 / 204 |
| P | ロールだけの元 ADMIN・元 DEPUTY_ADMIN、所属外、他チームの管理者 | すべて 403 `COMMON_002`。元管理者の応答本文は所属外と一致。設定が無いときの DELETE も 403 |
| Q（公開チーム） | 在籍 ADMIN、ロールだけの管理者 | 書き込みは成功 |
| Q | 所属外 | 403 |
| O（組織） | 管理者 / それ以外 | 管理者だけ成功 |
| — | 未認証の generate | 401 |

- 拒否の後の副作用は無い（`timeline_digests` の件数、`timeline_digest_configs` の行と `updated_at` が不変）
- 画面: 元管理者が `/teams/cmp0332-p/timeline-digest` を URL 直打ちすると、所属外と同じ「見つかりません」になる（撮った 2 枚はバイト単位で同一だったので 1 枚だけ置く）

![元管理者の画面](former-admin-digest.png)
