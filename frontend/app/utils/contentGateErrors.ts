/**
 * CMP-261205-0005 ペイウォール判定（gate-check `GET /api/v1/content-gates/check`）のエラーコード。
 *
 * BE の ErrorCode はワイヤ上 `PAYMENT_NNN` 形式で、enum 名（`CONTENT_NOT_FOUND`）は応答に載らない。
 * 対応は `backend/src/main/java/com/mannschaft/app/payment/PaymentErrorCode.java` が正本で、
 * `frontend/tests/unit/helpers/contentGateErrorContract.spec.ts` が BE enum との一致を検査する。
 */

/** gate-check の 404。不在・不可視・期限切れ・削除・titleHidden を区別しない同一応答（PaymentErrorCode.CONTENT_NOT_FOUND）。 */
export const CONTENT_GATE_NOT_FOUND_CODE = 'PAYMENT_015'
