# CMP-261226-0124 検分記録（実装 PR #6493）

- 検分日: 2026-12-27（UTC）
- 検分者: Claude（書いた側と別の独立エージェント。読み取り専用）。Codex は OpenAI 組織の設定で起動できないため、マスター承認済みの Claude 検分で代替。
- 対象: `git diff f2136dcc4^1 f2136dcc4`（#6493 のマージ差分、PR head 5d2efcdc7）
- 観点: `.claude/commands/検分.md` の品質ゲート。ID を取る全経路の隠蔽、判定条件、サービス認可との整合・TOCTOU、テストの実効性、仕様書。

## 総合判定（一次）
条件付き合格（重大なし、中 1 件、軽微 4 件）

## 要点
- ID を取るのは DigestController の 5 本（publish / GET / DELETE / regenerate / PATCH）だけで、すべてサービス呼び出し前に `concealFromOutsider` を通る。DigestConfigController はスコープ指定、DigestAdminController は SYSTEM_ADMIN 限定の /usage のみ。非同期実行器・ランナーは利用者入力の経路ではない。
- 不在時と同じ `BusinessException(DIGEST_011)`（固定文言）を投げるため status・code・message が一致。`@Valid` の 400 はコントローラ前で走り差が出ない。
- TEAM / ORGANIZATION ともダイジェスト本体由来のスコープで判定し取り違えなし。SYSTEM_ADMIN を特別扱いしない。
- コントローラとサービスで 2 回読むが、スコープは不変で、間の削除もサービスが同じ DIGEST_011 を返すため実害なし。
- `DigestScopeContractIT` の Concealment は MockMvc＋実 MySQL で 5 経路×2 人の一致を確認。403→404 に変えた既存期待（:211, :222, :276, :370）は妥当。

## 中の指摘
M1. 非公開チームで在籍行が無く `user_roles` だけ残った元管理者は、生の `isAdminOrAbove` により所属外とみなされず、実在 ID で 403、不在 ID で 404 となり実在が分かる。F00 §20.2 規則 9 と `ScopeContentAccessGate.isScopeAdminOrAboveWithoutExemption` の規則（非公開チームではロールだけの元管理者を管理者扱いしない）に反する。追加テスト「ロールだけの管理者は所属外にしない」は公開チームのみ（insertTeam は PUBLIC 固定）。

## 軽微な指摘
1. F06.3 :205「所属者の権限不足は 403」の書き方が実装とずれる（隠す方向のずれ）。
2. 非公開チーム・ORGANIZATION スコープでの公開・破棄・再生成・編集の隠蔽テストが無い。
3. GET /{id} で canAccessScopeContent を 2 回呼ぶ（性能のみ）。
4. F06.3 の GET 節の認可欄・公開のエラー表が PR 以前から実装と不整合。変更履歴に未追記。

## 対応
- M1: 追補 PR #6554（head 39f350e7a。完了証拠の作成時点では未マージで、マージキューの対象）で是正。`DigestController.concealFromOutsider` の管理者判定を `ScopeContentAccessGate.isScopeAdminOrAboveWithoutExemption` に変更し、非公開チームのロールだけの元管理者を所属外（404 DIGEST_011）とした（F00 §20.2 規則 9）。`DigestScopeContractIT` に非公開チームの元管理者・在籍 ADMIN・組織の部外者のテストを追加。`child_existence_contracts.tsv` のダイジェスト 3 行を「秘匿済み」に更新。CI は 19 成功・1 skipped、失敗なし。
- 範囲外（別行で起票予定）: ID を取らない `POST /timeline-digest/generate`、`PUT`/`DELETE /timeline-digest/config` は、サービス側の `checkAdminOrAbove` がロールだけを見るため、非公開チームの元管理者がまだ操作できる（コード読みによる判断、テスト未再現）。
- 軽微 2（非公開チーム・組織の隠蔽テスト）: #6554 のテスト追加で解消。
- 軽微 1・4（F06.3 の記述ずれ）: #6554 で「所属外」の定義と変更履歴を更新。GET 節の認可欄・公開のエラー表の既存不整合は残る（隠す方向のずれで動作影響なし）。
- 軽微 3（canAccessScopeContent の二重呼び出し）: 性能のみのため対応しない。
