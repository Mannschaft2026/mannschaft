# 請求担当引継 RESUME の運用権限案（CMP-260910-0025）

**未裁可・設計中**。以下は裁可を求める提案であり、実装や運用権限の付与を意味しない。対象はアプリ内の運用経路、付与・取消、監査、運用画面とその検証。#5334 は別件である。

## 背景と推奨

[既存設計](billing_payer_handover_design.md) §3.6.2・§9 は Stripe の実データを確認できる運用者による MANUAL_INTERVENTION の決着を想定する。しかし現行テナント API の `BillingAccessGuard` と深層の `BillingOperationAuthorizer` はテナントの権限を検査する。入口への OR 追加だけでは深層で拒否される。既存のテナント ADMIN／課金権限付き DEPUTY_ADMIN の経路と越境拒否を維持し、SYSTEM_ADMIN による一般通過は設けない。

推奨は `POST /api/v1/system-admin/billing/handovers/{handoverId}/resume` の専用運用 API と `BILLING_HANDOVER_RESUME` 専用許可。要求の TEAM/ORG 種別・ID と handover ID を保存済み対象に照合する。有効な運営アカウント本人に対し、別の付与権限者が **単一 handover 単位、最大1時間**で明示付与し、取消可能とする。一度使用した付与は消費し、再び MANUAL_INTERVENTION に戻っても再利用できない。自己付与は禁止。付与権限自体を RESUME 許可から分離し、付与・取消も監査する。専用許可は他の請求操作や Stripe 閲覧権を与えない。既存 `SystemAdminBillingController` のベースパスも `/api/v1/system-admin/billing` である。付与・取消も専用 API で行い、認可と監査を強制する。

運営画面で対象を確認し、Stripe 実物を確認済みと記録、理由を入力した上で遷移先と差し戻しを選択する。確認済みの申告は実際の Stripe 照合の代替ではない。画面は影響と処理結果、後始末未完了時の対応を示す。void/refund は自動化しない。

## データ・構成案

- `billing_handover_resume_grants`（仮）: `id`、`handover_id`、`scope_type`、`scope_id`、`grantee_user_id`、`granted_by_user_id`、`granted_at`、`expires_at`、`revoked_at`、`revoked_by_user_id`、`consumed_at`。必須列は NOT NULL、期限は付与時刻より後かつ最大1時間、付与者と受領者の相違、取消日時と取消者の整合を制約とサービスで保証する。`(handover_id, grantee_user_id, expires_at)` を索引とし、主キーで取消を特定する。実スキーマ・移行方式は裁可後に確認する。
- 監査は既存基盤に、操作者、認可経路、対象種別・ID、handover ID、時刻、理由、Stripe 確認済み、遷移先、差し戻し選択、結果、相関 ID を保存する。付与・取消も対象、操作者、有効期限、結果を記録する。秘密、決済情報、不要な個人情報は残さない。既存 `AuditLogService.recordSync` は例外を捕捉するため、同サービスに保存失敗を伝播する同期メソッドを追加する案とし、他ドメインから監査 Repository を直接呼ばない。保持期間は裁可点。
- `SystemAdminBillingHandoverController`、`BillingHandoverResumeGrantService`、`BillingHandoverOperationsAuthorizer`（いずれも仮）を設け、運用経路専用の深層認可から既存状態機械に合流する。テナント側認可はそのまま維持し、サービス直接呼出でも運用認可を迂回できない構造とする。

認可の線形化点は状態変更トランザクション内とする。運営アカウント、対象、未失効・未取消・未使用の付与、状態をロック下で再確認し、取消も同じ付与行のロックを取得する。先にロックを得た処理の確定順に従い、期限は状態変更時のサーバ時刻で判定する。付与の消費・状態変更と成功監査を同一 TX で確定し、監査保存失敗時は両方 rollback する。拒否・競合監査は別 TX で保存し、失敗時は成功を返さず障害を通知する。外部 Stripe 操作は DB と原子的ではないため、既存の後始末・再試行で回収する。

## 受け入れ条件

1. **認可**: 有効な運営アカウントと当該 handover の専用許可の両方を持つ本人だけが運用経路を使用できる。未認証、権限なし、SYSTEM_ADMIN のみ、他対象、失効・取消済み・使用済み、偽造、scope すり替え、自己付与、深層直接呼出を拒否し、既存の 403/404 規約とテナント経路の成功・拒否・越境 404 を維持する。使用後に再度 MANUAL_INTERVENTION に戻っても同じ付与を再利用できない。TEAM/ORG 両方を対象とする。
2. **空・null／境界**: 対象、確認済み、理由、遷移先、差し戻し選択の欠落・null・空文字、不正な列挙値を拒否し副作用を残さない。期限直前は有効、期限時刻以降は無効、付与期間が0以下または1時間超は拒否する。理由の長さ等の具体的な上限は裁可後に確定する。
3. **状態と競合**: 作用直前に MANUAL_INTERVENTION と対象を再検証する。SWITCHING は Stripe を即時操作せず次回バッチで再評価、FAILED は CAS で FAILING_CLEANUP に進め、新 trial の取消と選択時のみ旧予約差し戻しを既存の再試行で行う。他状態は拒否。同時 RESUME、取消、切替、夜次照合、webhook との競合で勝者だけが作用し、敗者を成功とせず終端状態の巻き戻し・二重 Stripe 操作を防ぐ。現行 `markFailedPendingCleanup` の CAS 不成立時の応答と SWITCHING の再ロックを重点確認する。
4. **途中失敗と監査**: 成功・拒否・競合・後始末未完了を区別して監査し、失敗を成功と記録しない。成功監査失敗では状態変更を rollback、拒否監査は別 TX で保存する。Stripe の失敗・タイムアウトや部分成功は後始末未完了として残し、再試行で回収する。既存 pointer、webhook、夜次照合、重複防止を維持する。
5. **性能**: 認可は上記索引を利用し、対象件数の増加に対して要求当たりのクエリ数を一定に保つ。実 DB の実行計画とクエリ数を検証し、一覧の全件走査や N+1 を防ぐ。
6. **運用導線**: 運営画面で対象、Stripe 確認済み、理由、遷移先と差し戻しを明示して実行し、結果と未完了時の対応を確認できる。既存 Stripe Billing webhook は維持し、税設定変更は対象外。

## 順序と検証

1. マスターが対象・付与権限者・期限・取消・API/UI・DDL・監査保持を裁可する。未裁可のまま実装しない。
2. 試練担当が実装前に red を作る。実 HTTP・実 DB で AC 1〜6、TEAM/ORG、既存テナント回帰、空/null・境界・途中失敗・認可・性能を検証。実 Repository と同期障壁を使い競合、Stripe 境界の失敗・タイムアウト・再試行も再現する。
3. 足軽が隔離 worktree で実装して green 化し、独立検分者が AC と試験・実装の対応、認可・競合・監査を確認する。
4. 実機 E2E で権限あり／なし／他テナントと URL 直打ちを検証し、その後に独立探索（アリシゼーション）を行う。証跡を残す。現段階は未裁可の設計中のため、実機と独立探索は未実施。
