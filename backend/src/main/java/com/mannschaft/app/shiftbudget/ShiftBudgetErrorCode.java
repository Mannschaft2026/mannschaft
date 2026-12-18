package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F08.7 シフト-予算-TODO 連携機能のエラーコード定義。
 *
 * <p>Phase 9-α: 逆算 API ({@code POST /api/v1/shift-budget/calc/required-slots}) のバリデーション
 * ・フィーチャーフラグ系（001〜009）。</p>
 *
 * <p>Phase 9-β: シフト予算割当 / 消化記録 CRUD 系（010〜019）。
 * 設計書 F08.7 (v1.2) §5.2 HAS_CONSUMPTIONS 運用ルール / §8 権限・ロール / §9.2 楽観的ロックに対応。</p>
 *
 * <p>後続の Phase 9-γ/δ で TODO 紐付・警告・月次締め系のコードを追加予定。</p>
 *
 * <p>HTTP ステータスマッピングは
 * {@link com.mannschaft.app.common.GlobalExceptionHandler#ERROR_CODE_STATUS_MAP} に登録する。</p>
 */
@Getter
@RequiredArgsConstructor
public enum ShiftBudgetErrorCode implements ErrorCode {

    /** フィーチャーフラグ OFF 時の API 呼出 (HTTP 503) */
    FEATURE_DISABLED("SHIFT_BUDGET_001",
            "シフト予算機能は無効化されています", Severity.WARN),

    /** position_required_counts が空配列 (HTTP 400) */
    EMPTY_POSITION_LIST("SHIFT_BUDGET_002",
            "ポジション別必要人数を1件以上指定してください", Severity.WARN),

    /** position_required_counts に重複する position_id がある (HTTP 400) */
    DUPLICATE_POSITION_ID("SHIFT_BUDGET_003",
            "重複するポジションIDが指定されています", Severity.WARN),

    /** required_count が 0 以下 (HTTP 400) */
    INVALID_REQUIRED_COUNT("SHIFT_BUDGET_004",
            "必要人数は1以上で指定してください", Severity.WARN),

    /** スロット時間が範囲外 (HTTP 400) */
    INVALID_SLOT_HOURS("SHIFT_BUDGET_005",
            "スロット時間は0.25時間以上24時間以下で指定してください", Severity.WARN),

    /** EXPLICIT モードで avg_hourly_rate が未指定 (HTTP 400) */
    MISSING_EXPLICIT_RATE("SHIFT_BUDGET_006",
            "EXPLICITモードでは avg_hourly_rate の指定が必須です", Severity.WARN),

    /** POSITION_AVG モードで position_required_counts が未指定 (HTTP 400) */
    MISSING_POSITION_COUNTS("SHIFT_BUDGET_007",
            "POSITION_AVGモードでは position_required_counts の指定が必須です", Severity.WARN),

    /** チームが存在しない / 組織スコープ不一致 (HTTP 404 IDOR 対策) */
    TEAM_NOT_FOUND("SHIFT_BUDGET_008",
            "対象のチームが見つかりません", Severity.WARN),

    /** 予算金額が負数 (HTTP 400) */
    INVALID_BUDGET_AMOUNT("SHIFT_BUDGET_009",
            "予算額は0以上で指定してください", Severity.WARN),

    // ====================================================================
    // Phase 9-β: シフト予算割当 / 消化記録 CRUD 系（010〜019）
    // ====================================================================

    /** 割当が見つからない / 別組織のIDを参照（IDOR対策で 404 統一） (HTTP 404) */
    ALLOCATION_NOT_FOUND("SHIFT_BUDGET_010",
            "対象のシフト予算割当が見つかりません", Severity.WARN),

    /** 同一スコープ（org × team × project × category × period）に生存割当が既存 (HTTP 409) */
    ALLOCATION_ALREADY_EXISTS("SHIFT_BUDGET_011",
            "同一スコープのシフト予算割当が既に存在します", Severity.WARN),

    /** PLANNED な消化レコードが残存し割当を削除できない (HTTP 409) */
    HAS_CONSUMPTIONS_PLANNED("SHIFT_BUDGET_012",
            "計画中の消化レコードが残存しているため割当を削除できません", Severity.WARN),

    /** CONFIRMED な消化レコードが残存し割当を削除できない (HTTP 409) */
    HAS_CONSUMPTIONS_CONFIRMED("SHIFT_BUDGET_013",
            "確定済みの消化レコードが残存しているため割当を削除できません", Severity.WARN),

    /** 楽観的ロック競合（version 不一致） (HTTP 409) */
    OPTIMISTIC_LOCK_CONFLICT("SHIFT_BUDGET_014",
            "他の操作と競合したため処理を中断しました。再読込のうえ再試行してください", Severity.WARN),

    /** period_start > period_end など期間指定が不正 (HTTP 400) */
    INVALID_PERIOD("SHIFT_BUDGET_015",
            "期間指定が不正です（開始日が終了日を超えています）", Severity.WARN),

    /** 割当額が負数 (HTTP 400) */
    INVALID_ALLOCATED_AMOUNT("SHIFT_BUDGET_016",
            "割当額は0以上で指定してください", Severity.WARN),

    /** CONFIRMED な消化レコードに対する更新試行 (HTTP 409) */
    CONFIRMED_RECORD_IMMUTABLE("SHIFT_BUDGET_017",
            "確定済みの消化レコードは更新できません", Severity.WARN),

    /** BUDGET_VIEW 権限が不足 (HTTP 403) */
    BUDGET_VIEW_REQUIRED("SHIFT_BUDGET_018",
            "シフト予算の閲覧権限が必要です", Severity.WARN),

    /** BUDGET_MANAGE 権限が不足 (HTTP 403) */
    BUDGET_MANAGE_REQUIRED("SHIFT_BUDGET_019",
            "シフト予算の管理権限が必要です", Severity.WARN),

    // ====================================================================
    // Phase 9-γ: TODO/プロジェクト 予算紐付系（020〜029）
    // ====================================================================

    /**
     * 紐付対象の指定が不正（project_id と todo_id がどちらも NULL、または両方指定）
     * 設計書 §5.4 chk_tbl_target_xor (HTTP 400)
     */
    INVALID_LINK_TARGET("SHIFT_BUDGET_020",
            "紐付対象は project_id と todo_id のどちらか一方のみ指定してください", Severity.WARN),

    /**
     * 紐付方式の指定が不正（link_amount と link_percentage が同時指定）
     * 設計書 §5.4 chk_tbl_link_xor (HTTP 400)
     */
    INVALID_LINK_PARAMETER("SHIFT_BUDGET_021",
            "link_amount と link_percentage は同時指定できません", Severity.WARN),

    /**
     * 同一 (project_id, allocation_id) または (todo_id, allocation_id) で紐付済み (HTTP 409)
     */
    LINK_ALREADY_EXISTS("SHIFT_BUDGET_022",
            "同一の対象と割当の組み合わせで紐付が既に存在します", Severity.WARN),

    /** 紐付が見つからない / 別組織のIDを参照（IDOR対策で 404 統一） (HTTP 404) */
    LINK_NOT_FOUND("SHIFT_BUDGET_023",
            "対象の予算紐付が見つかりません", Severity.WARN),

    /** プロジェクトが見つからない / 別組織所属（IDOR対策で 404 統一） (HTTP 404) */
    PROJECT_NOT_FOUND("SHIFT_BUDGET_024",
            "対象のプロジェクトが見つかりません", Severity.WARN),

    /** TODO が見つからない / 別組織所属（IDOR対策で 404 統一） (HTTP 404) */
    TODO_NOT_FOUND("SHIFT_BUDGET_025",
            "対象の TODO が見つかりません", Severity.WARN),

    /**
     * TODO 紐付の権限が不足（todo/project の編集権 = ADMIN_OR_ABOVE が必要）。
     * 設計書 §6.1: MANAGE_TODO + BUDGET_VIEW (HTTP 403)
     */
    LINK_PERMISSION_REQUIRED("SHIFT_BUDGET_026",
            "TODO/プロジェクトの編集権限とシフト予算の閲覧権限が必要です", Severity.WARN),

    // ====================================================================
    // Phase 9-δ: 警告・月次締め・BUDGET_ADMIN クリーンカット系（027〜039）
    // ====================================================================

    /**
     * BUDGET_ADMIN 権限が不足（v1.2 クリーンカット方式の中核）。
     * <p>設計書 §8.2: 予算割当の CRUD / 警告承認 / 月次締めバッチ起動など F08.7 の管理操作で必要 (HTTP 403)</p>
     */
    BUDGET_ADMIN_REQUIRED("SHIFT_BUDGET_027",
            "シフト予算管理権限 (BUDGET_ADMIN) が必要です", Severity.WARN),

    /**
     * 月次締め重複実行検知（既に当月分の締めが完了している）。
     * <p>設計書 §4.6 / §6.1 #11: {@code budget_transactions} に
     * {@code source_type='SHIFT_BUDGET_MONTHLY'} かつ {@code source_id=allocation_id} かつ
     * {@code transaction_date=lastDayOfMonth} のレコードが既存する場合、
     * 二重仕訳を防ぐため本エラーを返却する (HTTP 409)。</p>
     */
    MONTHLY_ALREADY_CLOSED("SHIFT_BUDGET_028",
            "該当月のシフト予算は既に締め済みです", Severity.WARN),

    /**
     * 警告（{@code budget_threshold_alerts}）が見つからない / 別組織所属。
     * <p>IDOR 対策で 404 統一 (HTTP 404)。</p>
     */
    ALERT_NOT_FOUND("SHIFT_BUDGET_029",
            "対象の予算警告が見つかりません", Severity.WARN),

    // ====================================================================
    // Phase 10-β: 通知失敗リトライ・失敗イベント管理系（030〜039）
    // ====================================================================

    /**
     * 失敗イベント（{@code shift_budget_failed_events}）が見つからない / 別組織所属。
     * <p>IDOR 対策で 404 統一 (HTTP 404)。</p>
     */
    FAILED_EVENT_NOT_FOUND("SHIFT_BUDGET_030",
            "対象の失敗イベントが見つかりません", Severity.WARN),

    /**
     * 非対応種別または終端ステータス（SUCCEEDED / MANUAL_RESOLVED）は再実行不可 (HTTP 409)。
     * 対応種別のEXHAUSTEDには運用判断による再試行を許容する。
     */
    FAILED_EVENT_NOT_RETRIABLE("SHIFT_BUDGET_031",
            "対象の失敗イベントは再実行できません", Severity.WARN),

    /**
     * 締め期間がまだ終了していない（期間の終了日が業務日 JST より後）。 (HTTP 409)
     *
     * <p>CMP-261021-0657 で「当月・未来月の月次締め」を拒否するコードとして公開した。CMP-260909-2152 α で締めの単位を
     * 組織の締め期間に置き換えた後も同じ意味（締めた後に記録される消化が締めから漏れるのを防ぐ）なので、このコードに一本化する
     * （α が一時採番した 036 は欠番）。終了日当日以降は締められる（F08.7 §4.6）。</p>
     */
    CLOSE_PERIOD_NOT_ENDED("SHIFT_BUDGET_032",
            "締め期間が終了していないため締められません（期間の終了日当日以降に締めてください）", Severity.WARN),

    // ====================================================================
    // 予算警告の確認（033〜）
    // ====================================================================

    /**
     * 既に確認済みの予算警告を、上書き指定なしで再確認しようとした (HTTP 409)。
     * <p>応答の {@code error.details} に既存の確認者・確認時刻を載せる。上書きするには
     * リクエストの {@code overwrite=true} を指定して再送する（CMP-260910-1607 ③）。</p>
     */
    ALERT_ALREADY_ACKNOWLEDGED("SHIFT_BUDGET_033",
            "この予算警告は既に確認済みです", Severity.WARN),

    // ====================================================================
    // 確定済み消化の解除（034〜035。CMP-260910-1558）
    // ====================================================================

    /**
     * 会計へ計上済みの割当の確定済み消化は解除できない (HTTP 409)。
     * <p>解除は「消化だけ確定して会計へ何も届いていない」壊れた割当の後始末に限る。計上済みの確定を
     * 解除すると、会計の仕訳と消化の帳簿が食い違うため拒否する。「計上済み」は、生存する月次仕訳の金額合計が 0 でないこと、
     * または割当に締めイベント（PREPARED／CLOSED。CMP-260909-2152 の締め期間）が残ること（締め済み期間は不変。
     * CLOSED のイベントは金額 0 円でも必ず月次仕訳を持つ）。</p>
     */
    CONFIRMED_CONSUMPTIONS_POSTED("SHIFT_BUDGET_034",
            "会計へ計上済みの確定済み消化は解除できません（月次仕訳が存在します）", Severity.WARN),

    /** 解除できる確定済みの消化レコードが無い (HTTP 409)。 */
    NO_CONFIRMED_CONSUMPTIONS("SHIFT_BUDGET_035",
            "解除できる確定済みの消化レコードがありません", Severity.WARN),

    // ====================================================================
    // CMP-260909-2152: 組織の締め日と締め期間（037〜038・040。未終了の期間は 032 に一本化して 036 は欠番、039 は欠番。
    // 確認後の境界変更は α が一時採番した 034 が main の CMP-260910-1558 と衝突したため 040 へ繰り上げた）
    // ====================================================================

    /** 締め日が 0〜28（0＝末日）の整数でない（29〜31・-1・null・非数値）。 (HTTP 400) */
    CLOSING_DAY_INVALID("SHIFT_BUDGET_037",
            "締め日は 1〜28 の整数、または 0（末日）で指定してください", Severity.WARN),

    /** 締め日変更の競合（古い revision、または適用開始が今日を含む期間・最後の締めより前）。 (HTTP 409) */
    CLOSING_DAY_CHANGE_CONFLICT("SHIFT_BUDGET_038",
            "締め日を変更できません（設定が更新されたか、適用開始が下限より前です。最新の設定を取得してやり直してください）",
            Severity.WARN),

    /**
     * 手動締めの確認後に締め期間の境界が変わった（締め日の変更）。 (HTTP 409)
     *
     * <p>CMP-260909-2152 r18 P2-2: 手動締めは確認ダイアログが表示した期間の開始日・終了日を送る。締め日変更と直列化する期間行の
     * 確定（先頭行 FOR UPDATE）の下で、確定する境界と照合し、食い違えば何も書き込まずに中断する。画面は期間を読み直して
     * 改めて確認を求める。</p>
     */
    CLOSE_PERIOD_BOUNDARY_CHANGED("SHIFT_BUDGET_040",
            "締め期間が変更されたため締めませんでした（最新の期間を確認してやり直してください）", Severity.WARN),

    // ====================================================================
    // CMP-260909-2152 β: 月次締め後の訂正（041〜043。main の 032〜040 と衝突したため繰り上げ。
    // 締め済みの割当の削除拒否は α の HAS_CONSUMPTIONS_CONFIRMED に一本化したため β の HAS_CLOSED_MONTHS は持たない）
    // ====================================================================

    /** 追加しようとした勤務枠がこの割当の勤務ではない (HTTP 404) */
    CORRECTION_SLOT_NOT_FOUND("SHIFT_BUDGET_041",
            "指定された勤務枠がこの割当に見つかりません", Severity.WARN),

    /** 追加しようとした勤務者が割当の組織のメンバーではない (HTTP 404) */
    CORRECTION_USER_NOT_FOUND("SHIFT_BUDGET_042",
            "指定された勤務者が組織のメンバーに見つかりません", Severity.WARN),

    /** 訂正要求の入力が不正（種別・必須項目・範囲） (HTTP 400) */
    CORRECTION_INVALID_REQUEST("SHIFT_BUDGET_043",
            "訂正の入力が不正です", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
