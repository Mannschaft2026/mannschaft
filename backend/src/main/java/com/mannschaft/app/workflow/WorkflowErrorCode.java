package com.mannschaft.app.workflow;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F05.6 汎用ワークフロー・承認エンジンのエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum WorkflowErrorCode implements ErrorCode {

    /** テンプレートが見つからない */
    TEMPLATE_NOT_FOUND("WORKFLOW_001", "ワークフローテンプレートが見つかりません", Severity.WARN),

    /** 申請が見つからない */
    REQUEST_NOT_FOUND("WORKFLOW_002", "ワークフロー申請が見つかりません", Severity.WARN),

    /** ステップが見つからない（IDOR 秘匿 → 404 を {@link com.mannschaft.app.common.GlobalExceptionHandler} で明示登録） */
    STEP_NOT_FOUND("WORKFLOW_003", "承認ステップが見つかりません", Severity.WARN),

    /** 承認者が見つからない */
    APPROVER_NOT_FOUND("WORKFLOW_004", "承認者が見つかりません", Severity.WARN),

    /** コメントが見つからない */
    COMMENT_NOT_FOUND("WORKFLOW_005", "コメントが見つかりません", Severity.WARN),

    /** 添付ファイルが見つからない */
    ATTACHMENT_NOT_FOUND("WORKFLOW_006", "添付ファイルが見つかりません", Severity.WARN),

    /** 無効な申請ステータス遷移 */
    INVALID_STATUS_TRANSITION("WORKFLOW_007", "この操作は現在のステータスでは実行できません", Severity.WARN),

    /** テンプレートが無効化されている */
    TEMPLATE_INACTIVE("WORKFLOW_008", "このテンプレートは無効化されています", Severity.WARN),

    /** 承認権限なし */
    NOT_APPROVER("WORKFLOW_009", "この承認ステップの承認権限がありません", Severity.WARN),

    /** 既に承認済み */
    ALREADY_DECIDED("WORKFLOW_010", "既に判断済みです", Severity.WARN),

    /** 必須フィールド未入力 */
    REQUIRED_FIELD_MISSING("WORKFLOW_011", "必須フィールドが未入力です", Severity.ERROR),

    /** フィールド値が不正 */
    INVALID_FIELD_VALUE("WORKFLOW_012", "フィールド値が不正です", Severity.WARN),

    /** ステップ定義が不正 */
    INVALID_STEP_DEFINITION("WORKFLOW_013", "ステップ定義が不正です", Severity.ERROR),

    /** 電子印鑑が必要 */
    SEAL_REQUIRED("WORKFLOW_014", "このワークフローには電子印鑑が必要です", Severity.WARN),

    /** 楽観的排他制御エラー（409） */
    OPTIMISTIC_LOCK_CONFLICT("WORKFLOW_015", "データが他のユーザーによって更新されています", Severity.WARN),

    /** 提出しようとしたテンプレートに承認ステップが無い、または段の順序が連番でない（409） */
    TEMPLATE_STEPS_NOT_READY("WORKFLOW_016", "このテンプレートには承認ステップが正しく設定されていないため、提出できません", Severity.WARN),

    /** 承認者の居ないステップ、または既に承認できなくなった承認者を含むステップがある（409） */
    APPROVER_UNAVAILABLE("WORKFLOW_017", "承認できる人が設定されていない承認ステップがあるため、提出できません", Severity.WARN),

    /** 承認者本人の有効な印鑑ではない（他人の印鑑・不在・削除済みを区別しない。400） */
    INVALID_SEAL("WORKFLOW_018", "押印に使える印鑑ではありません", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
