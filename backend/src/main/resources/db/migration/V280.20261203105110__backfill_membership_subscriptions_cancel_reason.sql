-- CMP-261203-1520: V279 で追加した membership_subscriptions.cancel_reason の既存行を埋める（DML のみ）。
--
-- 対象は「期末解約が予約済み（cancel_at_period_end=1）で、由来が未記入（NULL）」の行だけ。
--   1. 払い手退会の作業行（membership_payer_withdrawal_cancellations）が復旧対象（PENDING/FAILED/SUCCEEDED/RESTORING）
--      として残っている契約は PAYER_WITHDRAWAL（退会取消で解除される予約）
--   2. それ以外は USER（本人の明示解約。ELIGIBILITY_LOST は本 migration より後に生まれる値）
-- どちらの UPDATE も cancel_reason IS NULL を条件にするため、再実行しても既存の記入を上書きしない（冪等）。
-- ロールバックは V279 の rollback（列ごと削除）に含まれる。

UPDATE membership_subscriptions ms
    JOIN membership_payer_withdrawal_cancellations c ON c.subscription_id = ms.id
   SET ms.cancel_reason = 'PAYER_WITHDRAWAL'
 WHERE ms.cancel_at_period_end = 1
   AND ms.cancel_reason IS NULL
   AND c.status IN ('PENDING', 'FAILED', 'SUCCEEDED', 'RESTORING');

UPDATE membership_subscriptions
   SET cancel_reason = 'USER'
 WHERE cancel_at_period_end = 1
   AND cancel_reason IS NULL;
