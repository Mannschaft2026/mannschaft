# 承認済みカードでのプラン変更（設計・未実装）

この文書は WIP。現行実装はこの方式を提供しない。顧客指定カードでの手動 invoice と、支払前の旧 Price 維持は専用 Stripe test sandbox で確認済み。税明細の一致、署名 webhook、3DS 完了、返金と復旧は未検証。

## 状態と不変条件

操作と見積・操作者・token・Customer・Subscription・カード・金額・通貨・明細を durable に束縛し、契約の操作 pointer を処理完了まで保持する。invoice/PI、返金 ID と段階別 Stripe 冪等キーを永続化する。各外部呼出の前に CAS で段階と呼出中を記録し、タイムアウトや worker 再起動は結果不明のまま Stripe の同一参照を照合する。別の invoice や支払を再起票しない。

1. 未払: 指定カードで手動 invoice を起票・支払。3DS 中も旧権利。成功は署名済み invoice.paid と同一 invoice・PI・Customer・金額・通貨・カード・完全な明細の照合が必要。偽/順不同/重複イベントは権利を変えない。
2. 支払済み・切替待ち: 契約の現認可、契約版、Stripe の旧 Price/数量と現在の期間を再照合し、無按分切替を専用冪等キーで実施。切替の応答喪失時は同一 Subscription と operation を照合し続ける。新 Price の確証または切替済みの可能性が残る限り返金しない。
3. 切替確定: 署名済み支払証跡と Stripe 切替結果の両方を照合し、契約・権利・操作を一つの DB transaction で反映。変更後の権利を早期発行しない。
4. 切替が確実に不可能: 送信済み試行の結果不明が解消し、旧 Price が維持され、切替が起きないことを確認後、同一 PI の全額返金を専用冪等キーで送る。返金成功/失敗/結果不明を区別し、結果不明は照合のみ。返金送信は同じ元の決済に対して行い、別カードを指定しない。
5. 返金済み: Stripe の返金結果を照合後に失敗状態を確定し、DB transaction 内の outbox に通知を一意に記録する。通知の再試行は返金を再実行しない。

3 と 4 は同じ契約のロック・CAS で排他にし、処理中 pointer を解除して後続の変更が走ることを防ぐ。Stripe での切替可能性を否定できない時は保留し、自動返金に進めない。期間境界・解約・手動変更・未配信 webhook を含め、確実に不可能と判断できる条件は既存の回復処理と実 Stripe の挙動に基づいて狭く定義し、単なるエラーやタイムアウトを不能とみなさない。

## 必須の試練

- 署名済み本人と実 MySQL/Valkey、Stripe 境界のみ mock: 同額カード差替え、別 Customer/Invoice/PI/額/通貨/明細、期限切れ、権限喪失を拒否。3DS 再取得で異なる PI・カードは拒否。
- 署名済み invoice.paid 前、支払中、3DS、支払後の切替中、切替応答喪失中はいずれも旧権利を維持。重複・順不同 webhook と worker 再実行でも支払・切替は一回。
- 切替成功後に応答を失った場合、再照合は成功を復元し返金ゼロ。切替が不明/可能性ありも返金ゼロ。確定不能な旧契約のみ同一 PI の全額返金を一回。返金の応答喪失・重複通知は照合と同じ冪等キーに収束。
- 切替と返金の並行 CAS、プロセス停止位置、契約更新/期間境界/解約との競合、通知 outbox の再送を実 DB で検証。
- 手動 invoice の明細・日割り・税・丸め・割引が承認済み Stripe 見積と一致し、既存領収書投影も受け入れることを test sandbox で立証。負額旧プラン控除は現行投影が manual に許さないため要改修。実際の 3DS 完了と署名 webhook、返金の test-only 実証も必要。

## 差額 0 円の候補（未公開）

Stripe test sandbox では JPY 0 明細1件の manual invoice が finalize のみで paid となり、due / paid / total は 0、PaymentIntent は null、paid_out_of_band=false、paid_at あり、明細・通貨・指定 PM が一致した。署名 Webhook の受信と全条件・競合は未検証。

本人による ZeroAmountBinding と同じ proration_at の0円再見積・明細/税/割引・次回条件を確かめ、0円専用の予約と確定キーを先に保存する。manual invoice の実額・通貨・完全明細・Customer・Subscription・operation metadata・PI 不存在・paid を照合し、署名済み invoice.paid を同一 invoice に紐付ける。イベントが bind 前に先着したら保留または再送待ちとし、切替や権利を反映しない。両方が揃った後にのみ、同じ切替試行を proration なしで送り、Stripe の陽性確認と契約 tx2 の CAS を行う。カード pay・架空の PI・返金は行わない。既存 Store の正額制約・PI 必須・状態遷移は使えないため、読取先行 migration と専用状態、署名・順不同・再送・応答喪失・競合の試練が必要。実証まで公開しない。
