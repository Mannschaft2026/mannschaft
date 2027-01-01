# CMP-261021-1340 対象操作と観測点

発行元は `Auth2faService` と `MfaEmailTwoFactorService`。操作のトランザクション内で DB 更新とイベント発行を行う。成功監査の `AuditLogEventListener` とメール登録の `MfaSecurityEmailEventListener` は `AFTER_COMMIT` と `@Async("event-pool")` で処理する。配送結果は登録済み Outbox の状態で別に確認する。

| 操作 | 保存先と成功イベント | コミット後の監査とメール |
| --- | --- | --- |
| TOTP／メール方式の有効化確定 | 2FA 設定・新規バックアップコード。両サービスから MfaEnabledEvent | MFA_ENABLED、本人宛 MFA_SECURITY_NOTICE |
| 本人操作による無効化 | 2FA 設定の削除。MfaDisabledEvent（本人操作） | MFA_DISABLED、本人宛 MFA_SECURITY_NOTICE |
| バックアップコードを使った正規ログイン | 該当コードの使用状態・認証状態。MfaBackupCodeUsedEvent | MFA_BACKUP_CODE_USED と LOGIN_SUCCESS、本人宛 MFA_SECURITY_NOTICE。メール本文にコードを含めない |
| バックアップコード再生成 | コードの置換。MfaBackupCodesRegeneratedEvent | MFA_BACKUP_CODES_REGENERATED。本人通知の追加なし |
| 回復の要求 | 回復トークンの発行・旧トークンの失効。MfaRecoveryRequestedEvent | MFA_RECOVERY_REQUESTED、本人宛 MFA_RECOVERY |
| 回復の確定 | 回復トークン、2FA 設定、refresh token の更新。MfaDisabledEvent（回復）、MfaRecoveryCompletedEvent | MFA_DISABLED・MFA_RECOVERY_COMPLETED・LOGIN_SUCCESS、本人宛 MFA_SECURITY_NOTICE 1通 |

- コミット前は独立した観測用トランザクションで対象の成功監査・メール行が見えないことを確認する。明示的なロールバックでは、対象の DB 行が元に戻り、成功の副作用が増えないことを確認する。
- 失敗監査はこの一覧の成功イベントと識別する。回復要求の固定応答や同期的なOTP受付・外部メールの配送自体は、ここに挙げたコミット後メールと区別する。
- 既存の `MfaSecurityNoticeIT` と `MfaRecoveryFlowIT` が通知・回復の正常系を検証する。今回の `MfaTransactionBoundaryIT` は操作の途中に観測点を加え、ロールバックの対照と通知不能を検証する。実 Valkey は `MfaValkeyTransactionObservationIT` で確認した。
