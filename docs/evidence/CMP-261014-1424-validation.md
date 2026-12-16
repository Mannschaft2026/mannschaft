# CMP-261014-1424 個別リマインド分数の検証

対象は [PR #5563](https://github.com/Mannschaft2026/mannschaft/pull/5563) の head `97d157aaccde3104090ba520ada74af9efa88bbb`。2026-12-10 00:42 JST、通常キューから `5b3a23ed9465ef9b220e74ca18b35256fef29eb7` で main に採用された。受付トランザクションで分数を通知本体へ設定し、既存ワーカーの解決順を使う。公開API・同期送信を変更していない。

## 回帰と通常CI

- ConfirmableNotificationServiceTest の対象15件。修正前は明示値の3件が失敗、修正後は15件合格。
- PR head の専用実MySQLで ConfirmableNotificationDraftSendIT は8件合格、失敗・スキップ0。組織の実受付202から、通知本体を別取引で、ワーカー処理後の宛先行をさらに読み直した。両明示240/60、初回NULLは90/60、2回目省略かつスコープ既定なしは240/120。外部メール配送・実リマインド時刻は未検証。チームコントローラー経由の別の実DB試験とは扱わない。
- 同じheadの [通常 Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/48074476750) は成功。別SHAである合成コミットの [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/48320662364)、[OpenAPI](https://github.com/Mannschaft2026/mannschaft/actions/runs/48320662384)、[ER](https://github.com/Mannschaft2026/mannschaft/actions/runs/48320662264)、[台帳構造](https://github.com/Mannschaft2026/mannschaft/actions/runs/48320662433) も成功した。

## 実機・独立探索

同一実装headの実 Spring Boot、Nuxt、MySQL 8.0.46、Valkey を用い、Chromium 390×844でモックなし。合成組織で実受付202から実ワーカーで宛先1人を展開。現行画面は個別分数を入力・表示しないので、分数は別の実MySQL試験で証明した。

- 管理者は組織の「クイック確認」から「発信履歴」と宛先を開き、実GETがともに200、対象の未確認宛先1人を確認。読み取り専用の宛先件数プレビューのPOSTは1件200、その他通知に対する非GET試行は0。
- 宛先本人は通常の「受信箱」から通知詳細を表示。実GETは両方200。宛先外は同じ組織で受信箱の実GETが200、実応答と読み込み後の画面の双方で対象通知がなかった。
- 自動試験とは別の3担当が管理者、宛先本人、宛先外として独立したログインとブラウザーで探索。履歴の未確認宛先、本人の通知詳細、宛先外での通知と管理入口の非表示を確認した。送信、確認、催促は操作せず、通知・宛先DBは試験前、自動後、独立後で一致。専用環境を撤収した。

## 共通基線故障

[実装headの軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/48074476665) と [合成コミットの軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/48320662363) は失敗であり、成功CIではない。前者の別ブランチ対照 [#5562](https://github.com/Mannschaft2026/mannschaft/actions/runs/48072930549) と [#5447](https://github.com/Mannschaft2026/mannschaft/actions/runs/48072861923) は同一workflow、6時間以内、失敗ステップ3件の集合が同じ。日本語証拠パスの修復は [#5531](https://github.com/Mannschaft2026/mannschaft/pull/5531)、画面→API一覧の修復は [#5565](https://github.com/Mannschaft2026/mannschaft/pull/5565)。

### 修復の反映

#5531 は `f665f844db1a55f718c00347597575cf356be34a` で main に入り、Git の日本語パスの引用を解消した。#5565 は 2026-12-10 03:05 JST に `251a7181c5db916f95f41629ca605d689f364da5` で main に入り、画面→API一覧を正規の抽出結果と同期した。#5565 の合成コミットでは [軽量検査](https://github.com/Mannschaft2026/mannschaft/actions/runs/48353372142) と [Backend CI](https://github.com/Mannschaft2026/mannschaft/actions/runs/48353372008) が成功した。両修復の main 到達と、完了申告の基点で修復後の一覧が維持されていることを確認した。

完了証拠の `baseFailureWaivers` は main 起因の通常軽量検査1件のみに宣言する。合成CIの結果は参考記録であり、実装headの成功CIや失敗に代えていない。

## 同じ実装コミットの台帳チェック

旧チェック [147957913423](https://github.com/Mannschaft2026/mannschaft/runs/147957913423) は GitHub 上で検査中のまま残っている。同一PR・head SHA・GitHub Actions app・check suite の後続チェック [147957975263](https://github.com/Mannschaft2026/mannschaft/runs/147957975263) は実装マージ前に成功した。正式な [Actions run 48202441830](https://github.com/Mannschaft2026/mannschaft/actions/runs/48202441830) の検査・報告結果と、チェックの作成・完了時刻を照合した。判定には [#5756](https://github.com/Mannschaft2026/mannschaft/pull/5756) の台帳ゲートを使用する。
