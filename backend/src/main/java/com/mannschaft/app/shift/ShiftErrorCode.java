package com.mannschaft.app.shift;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F03.5 シフト管理のエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum ShiftErrorCode implements ErrorCode {

    /** シフトスケジュールが見つからない */
    SHIFT_SCHEDULE_NOT_FOUND("SHIFT_001", "シフトスケジュールが見つかりません", Severity.WARN),

    /** シフト枠が見つからない */
    SHIFT_SLOT_NOT_FOUND("SHIFT_002", "シフト枠が見つかりません", Severity.WARN),

    /** シフト希望が見つからない */
    SHIFT_REQUEST_NOT_FOUND("SHIFT_003", "シフト希望が見つかりません", Severity.WARN),

    /** シフトポジションが見つからない */
    SHIFT_POSITION_NOT_FOUND("SHIFT_004", "シフトポジションが見つかりません", Severity.WARN),

    /** 交代リクエストが見つからない */
    SWAP_REQUEST_NOT_FOUND("SHIFT_005", "交代リクエストが見つかりません", Severity.WARN),

    /** 開始日と終了日の整合性エラー */
    INVALID_DATE_RANGE("SHIFT_010", "開始日は終了日より前である必要があります", Severity.WARN),

    /** 希望提出期限超過 */
    REQUEST_DEADLINE_PASSED("SHIFT_011", "希望提出期限を過ぎています", Severity.WARN),

    /** シフトスケジュールのステータスが不正 */
    INVALID_SCHEDULE_STATUS("SHIFT_012", "この操作は現在のステータスでは実行できません", Severity.WARN),

    /** 交代リクエストのステータスが不正 */
    INVALID_SWAP_STATUS("SHIFT_013", "この操作は現在の交代リクエストステータスでは実行できません", Severity.WARN),

    /** 重複するポジション名 */
    POSITION_NAME_DUPLICATE("SHIFT_014", "同名のポジションが既に存在します", Severity.WARN),

    /** 重複する希望提出 */
    REQUEST_ALREADY_EXISTS("SHIFT_015", "既に希望を提出済みです", Severity.WARN),

    /** 自分自身への交代リクエスト */
    SWAP_SELF_REQUEST("SHIFT_016", "自分自身に交代リクエストを送ることはできません", Severity.WARN),

    /** アサイン人数超過 */
    SLOT_ASSIGNMENT_EXCEEDED("SHIFT_017", "シフト枠の必要人数を超過しています", Severity.WARN),

    /** 楽観的ロック競合 */
    OPTIMISTIC_LOCK_CONFLICT("SHIFT_018", "他のユーザーによって更新されています。再度お試しください", Severity.WARN),

    /** アクセス権なし */
    ACCESS_DENIED("SHIFT_019", "このシフトへのアクセス権がありません", Severity.WARN),

    /** 勤務制約が見つからない（v2 新規） */
    WORK_CONSTRAINT_NOT_FOUND("SHIFT_020", "勤務制約が見つかりません", Severity.WARN),

    /** 勤務制約の全項目が NULL（v2 新規） */
    WORK_CONSTRAINT_ALL_NULL("SHIFT_021", "少なくとも1つの勤務制約項目を指定してください", Severity.WARN),

    /** 勤務制約の管理権限なし（v2 新規） */
    WORK_CONSTRAINT_FORBIDDEN("SHIFT_022", "勤務制約を管理する権限がありません", Severity.WARN),

    /** 自動割当実行ログが見つからない */
    ASSIGNMENT_RUN_NOT_FOUND("SHIFT_024", "自動割当実行ログが見つかりません", Severity.WARN),

    /** 目視確認が完了していない（公開ゲート） */
    VISUAL_REVIEW_REQUIRED("SHIFT_025", "目視確認が完了していない割当提案があります。確認後に公開してください", Severity.WARN),

    /** 自動割当実行ログのステータスが不正 */
    INVALID_ASSIGNMENT_RUN_STATUS("SHIFT_026", "この操作は現在の実行ステータスでは実行できません", Severity.WARN),

    /** 変更依頼が見つからない */
    CHANGE_REQUEST_NOT_FOUND("SHIFT_030", "シフト変更依頼が見つかりません", Severity.WARN),

    /** 変更依頼のステータスが不正 */
    INVALID_CHANGE_REQUEST_STATUS("SHIFT_031", "この操作は現在の変更依頼ステータスでは実行できません", Severity.WARN),

    /** オープンコールの月次上限超過 */
    OPEN_CALL_MONTHLY_LIMIT_EXCEEDED("SHIFT_032", "オープンコールは月3件までしか申請できません", Severity.WARN),

    /** 手動リマインドの連打防止スロットリング（Valkey 同時実行ロック取得失敗） */
    MANUAL_REMINDER_THROTTLED("SHIFT_036", "リマインドは連続して送信できません。15 秒ほど待ってから再操作してください", Severity.WARN),

    /**
     * 希望提出の {@code slotId} と {@code slotDate} が食い違う（設計 §11.5.1.1-2）。
     *
     * <p>越境ではなく<b>クライアントの自己矛盾</b>なので 400 とする
     *（{@code Severity.WARN} の既定が 400 のため {@code GlobalExceptionHandler} への登録は不要）。
     * 越境（他 schedule 配下の枠・存在しない枠）は {@link #ACCESS_DENIED}（403）で畳む。</p>
     */
    REQUEST_SLOT_DATE_MISMATCH("SHIFT_037", "指定された枠の日付と希望日が一致しません", Severity.WARN),

    /** 枠時刻の前後関係が不正（F03.5 §11.2.5・400） */
    INVALID_TIME_RANGE("SHIFT_040", "開始時刻と終了時刻の組み合わせが正しくありません。日をまたぐ枠は「翌日終了」を指定し、またがない枠は開始時刻を終了時刻より前にしてください", Severity.WARN),

    /** 枠時刻の刻み・枠長が不正（F03.5 §11.2.5・400） */
    INVALID_SLOT_GRANULARITY("SHIFT_041", "シフト枠は15分単位で、最小15分以上24時間未満である必要があります", Severity.WARN),

    /**
     * 同じシフト表内で時間が重なる割当（F03.5 §11.3.5・409）。CMP-261125-2115 でマスター裁定により意味を拡張した。
     *
     * <p>同じシフト表の中で、同じ人物を時間の重なる別の枠へ入れる操作（完全一致・部分重なり・包含・日またぎを含む）を
     * 拒否する。端点が接するだけ（半開区間）は重ならない。別のシフト表・別チームとは突き合わせない。
     * 同じ枠にすでに入っている人の重複追加（交代の受諾者など）も同じコードで返す。
     * 重なる相手の枠は {@code error.details.conflicts} で返す（{@code ShiftAssignmentOverlapException}）。</p>
     *
     * <p>状態競合なので 409。兄弟の {@code SHIFT_012}（INVALID_SCHEDULE_STATUS）と同様、
     * {@code GlobalExceptionHandler.ERROR_CODE_STATUS_MAP} への明示登録が要る
     *（{@code Severity.WARN} の既定は 400 のため）。</p>
     */
    DUPLICATE_ASSIGNMENT("SHIFT_042", "時間が重なる別の枠に同じメンバーが既に割り当てられています", Severity.WARN),

    /**
     * デフォルト勤務可能時間の {@code preference} が {@link com.mannschaft.app.shift.ShiftPreference}
     * の有効値ではない（CMP-260912-1758・400）。
     *
     * <p>根治前は {@code ShiftPreference.valueOf()} が素通しで {@code IllegalArgumentException} を
     * 未捕捉のまま投げ、{@code COMMON_999}（500）になっていた。</p>
     */
    INVALID_AVAILABILITY_PREFERENCE("SHIFT_043", "勤務希望区分の指定が不正です", Severity.WARN),

    /**
     * デフォルト勤務可能時間の一括設定で、同一 {@code dayOfWeek} の行が重複している
     *（CMP-260912-1758・400）。
     */
    DUPLICATE_AVAILABILITY_DAY_OF_WEEK("SHIFT_044", "同じ曜日の勤務可能時間が複数指定されています", Severity.WARN),

    /**
     * 変更依頼の依頼者本人による審査（自己審査）の禁止（CMP-261010-1432・403）。
     *
     * <p>マスター決裁（2026-10-12）により SYSTEM_ADMIN も例外にしない。自分の依頼は取下げで代替する。
     * 判定は status・version の照合より先に行う。</p>
     */
    SELF_REVIEW_FORBIDDEN("SHIFT_045", "自分の変更依頼は審査できません。取り下げをご利用ください", Severity.WARN),

    /**
     * 枠間移動で、移動元の枠に当該メンバーが割り当てられていない（CMP-261010-1432・409）。
     *
     * <p>画面の表示が古いまま操作した状態競合として 409 にする（version 不一致の SHIFT_018 と同じ扱い）。</p>
     */
    MOVE_SOURCE_NOT_ASSIGNED("SHIFT_046", "移動元の枠にこのメンバーは割り当てられていません。最新の状態を読み込み直してください", Severity.WARN),

    /**
     * 予算に連動する勤務日の割当者に有効な時給がなく、公開できない（CMP-261115-1821・400）。
     *
     * <p>公開後の予算計上は時給のない割当者を黙って外すため、公開前に対象者・勤務日を返して拒否する。</p>
     */
    HOURLY_RATE_MISSING_FOR_PUBLICATION("SHIFT_047",
            "予算管理の対象日に、勤務時給が未設定の割当メンバーがいるため公開できません", Severity.WARN),

    /** 希望のある枠の日付変更は、希望も移動する確認が必要（409）。 */
    REQUEST_DATE_MOVE_CONFIRMATION_REQUIRED("SHIFT_048", "この枠には希望が提出されています。希望も新しい日付へ移動することを確認してください", Severity.WARN),

    /**
     * 割当の追加先が、枠のシフト表のチームの現役メンバーではない（CMP-261123-1821・400）。
     *
     * <p>他チーム・非所属・SUPPORTER・非 ACTIVE・存在しないユーザーはすべて同一の応答にし、存在オラクルにしない。</p>
     */
    ASSIGNEE_NOT_TEAM_MEMBER("SHIFT_049", "割り当てできないメンバーが含まれています", Severity.WARN),

    /**
     * 管理者が希望を入力する対象が、シフト表のチームの現役メンバーではない（CMP-261204-2259・400）。
     *
     * <p>他チーム・非所属・SUPPORTER・非 ACTIVE・存在しないユーザーはすべて同一の応答にし、存在オラクルにしない
     * （{@link #ASSIGNEE_NOT_TEAM_MEMBER} と同じ扱い）。</p>
     */
    REQUEST_TARGET_NOT_TEAM_MEMBER("SHIFT_050", "希望を入力できないメンバーです", Severity.WARN),

    /**
     * アーカイブ解除の期限切れ（CMP-261203-1211 PR-2・409）。期間終了から
     * {@link ShiftArchivePolicy#ARCHIVE_AFTER_DAYS} 日を過ぎたシフト表は解除できない。
     */
    UNARCHIVE_PERIOD_EXPIRED("SHIFT_051",
            "期間の終了から7日を過ぎたシフト表は、アーカイブを解除できません", Severity.WARN),

    /** 一度も公開されていないシフト表はアーカイブ解除で公開に戻せない（CMP-261203-1211 PR-2・409）。 */
    NEVER_PUBLISHED_SCHEDULE_CANNOT_UNARCHIVE("SHIFT_052",
            "一度も公開されていないシフト表は、アーカイブを解除して公開に戻せません", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
