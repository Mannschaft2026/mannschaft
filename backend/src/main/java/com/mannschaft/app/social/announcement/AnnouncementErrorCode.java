package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F02.6 お知らせウィジェットのエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum AnnouncementErrorCode implements ErrorCode {

    /** お知らせが見つからない（404） */
    ANNOUNCE_001("ANNOUNCE_001", "お知らせが見つかりません", Severity.WARN),

    /** この操作を行う権限がありません（403。ピン留め等。お知らせ化の権限なしは CMP-261202-1137 から ANNOUNCE_006） */
    ANNOUNCE_002("ANNOUNCE_002", "この操作を行う権限がありません", Severity.WARN),

    /** 同じコンテンツは既にお知らせ登録済みです（409） */
    ANNOUNCE_003("ANNOUNCE_003", "同じコンテンツは既にお知らせ登録済みです", Severity.WARN),

    /** ピン留め上限（5件）に達しています（409） */
    ANNOUNCE_004("ANNOUNCE_004", "ピン留め上限（5件）に達しています", Severity.WARN),

    // ANNOUNCE_005 は欠番（旧「元コンテンツが対象スコープに属していません」400。番号は再利用しない）。
    // sourceId の実在と所属を教える存在オラクルだったため CMP-261202-1137 で廃止し、ANNOUNCE_006 に統合した。

    /**
     * 対象コンテンツが見つかりません（404）。
     *
     * <p>お知らせ化の元コンテンツの不在・他スコープ・個人ブログ／ソーシャルプロフィール投稿・作成資格（著者本人 or
     * ADMIN 以上）なしを区別せず、すべてこのコードで返す（CMP-261202-1137）。</p>
     */
    ANNOUNCE_006("ANNOUNCE_006", "対象コンテンツが見つかりません", Severity.WARN),

    // ANNOUNCE_007 は欠番（旧「個人ブログ・ソーシャルプロフィールはお知らせ化できません」400。番号は再利用しない）。
    // 個人ブログの記事 ID の実在を教える存在オラクルだったため CMP-261202-1137 で廃止し、ANNOUNCE_006 に統合した。

    // ── F02.8 告知ウィザード用エラーコード ──

    /** MEMBER は NORMAL 以外の優先度を指定できません（400） */
    BROADCAST_001("BROADCAST_001", "MEMBERはNORMAL以外の優先度を指定できません", Severity.WARN),

    /** target_team_ids に無効なチームIDが含まれています（400） */
    BROADCAST_002("BROADCAST_002", "target_team_idsに無効なチームIDが含まれています", Severity.WARN),

    /** テンプレートが見つかりません（400。F01.2.1 §8.6。他スコープ・不在を区別しない） */
    BROADCAST_003("BROADCAST_003", "テンプレートが見つかりません", Severity.WARN),

    /** 指定されたチャネルアダプターが登録されていません（500） */
    BROADCAST_004("BROADCAST_004", "指定されたチャネルアダプターが登録されていません", Severity.ERROR),

    /** MEMBER は target_role=MEMBERS_AND_ABOVE 以外を指定できません（400） */
    BROADCAST_005("BROADCAST_005", "MEMBERはメンバー以上（内輪）以外の対象範囲を指定できません", Severity.WARN),

    // ── F02.8 範囲テンプレート管理エラーコード ──

    /** テンプレートが見つからない（404） */
    ANNOUNCE_008("ANNOUNCE_008", "テンプレートが見つかりません", Severity.WARN),

    /** テンプレート操作権限なし（403） */
    ANNOUNCE_009("ANNOUNCE_009", "テンプレートの操作には ADMIN 権限が必要です", Severity.WARN),

    /** テンプレート上限超過（409） */
    ANNOUNCE_010("ANNOUNCE_010", "テンプレートの上限（20件）に達しました", Severity.WARN),

    /** 一覧の続きの位置を保存・読み出しできません（503。Valkey 障害。続きを黙って隠さず失敗させる） */
    ANNOUNCE_011("ANNOUNCE_011", "お知らせ一覧の続きを一時的に取得できません。しばらくしてからやり直してください", Severity.WARN),

    /** 指定したチームグループは選択できません（400） */
    BROADCAST_006("BROADCAST_006", "指定したチームグループは選択できません", Severity.WARN),

    /** この組織ではチームグループ機能が無効です（400） */
    BROADCAST_007("BROADCAST_007", "この組織ではチームグループ機能が無効です", Severity.WARN),

    /** 範囲の指定が正しくありません（開始が終了より後ろです）（400） */
    BROADCAST_008("BROADCAST_008", "範囲の指定が正しくありません（開始が終了より後ろです）", Severity.WARN),

    /** 対象になる人がいません（400） */
    BROADCAST_009("BROADCAST_009", "対象になる人がいません", Severity.WARN),

    /** 個別に選べるチームは500までです。「すべてのチーム」かチームグループを使ってください（400） */
    BROADCAST_010("BROADCAST_010", "個別に選べるチームは500までです。「すべてのチーム」かチームグループを使ってください", Severity.WARN),

    /** チームの個別指定とチームグループ指定は同時に使えません（400） */
    BROADCAST_011("BROADCAST_011", "チームの個別指定とチームグループ指定は同時に使えません", Severity.WARN),

    /** チームの告知ではチームグループを指定できません（400） */
    BROADCAST_012("BROADCAST_012", "チームの告知ではチームグループを指定できません", Severity.WARN),

    /** テンプレートの範囲に削除されたチームグループが含まれています。範囲を選び直してください（400） */
    BROADCAST_013("BROADCAST_013", "テンプレートの範囲に削除されたチームグループが含まれています。範囲を選び直してください", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
