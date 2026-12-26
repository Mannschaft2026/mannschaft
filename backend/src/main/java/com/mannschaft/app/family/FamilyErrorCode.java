package com.mannschaft.app.family;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F01.4 ファミリーチーム・ライフユーティリティのエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum FamilyErrorCode implements ErrorCode {

    /** 帰宅予定時刻が過去 */
    FAMILY_001("FAMILY_001", "帰宅予定時刻は未来の日時を指定してください", Severity.WARN),

    /** お出かけ先が未指定 */
    FAMILY_002("FAMILY_002", "行き先を入力してください", Severity.WARN),

    /** ロール呼称変更不可（SYSTEM_ADMIN / GUEST） */
    FAMILY_003("FAMILY_003", "このロールの呼称は変更できません", Severity.WARN),

    /** ロール呼称の文字数超過 */
    FAMILY_004("FAMILY_004", "表示名は50文字以内で入力してください", Severity.WARN),

    /** コイントス選択肢が2〜6個の範囲外 */
    FAMILY_005("FAMILY_005", "選択肢は2〜6個で指定してください", Severity.WARN),

    /** コイントス選択肢の文字数超過 */
    FAMILY_006("FAMILY_006", "各選択肢は50文字以内で入力してください", Severity.WARN),

    /** コイントスレートリミット超過 */
    FAMILY_007("FAMILY_007", "コイントスの実行回数が上限を超えました。しばらくお待ちください", Severity.WARN),

    /** コイントス結果が存在しない */
    FAMILY_008("FAMILY_008", "コイントスの結果が見つかりません", Severity.WARN),

    /** コイントス共有済み */
    FAMILY_009("FAMILY_009", "既にチャットに共有済みです", Severity.WARN),

    /** コイントス共有権限なし */
    FAMILY_010("FAMILY_010", "コイントスの実行者のみ共有できます", Severity.WARN),

    /** お買い物リストが見つからない */
    FAMILY_011("FAMILY_011", "お買い物リストが見つかりません", Severity.WARN),

    /** お買い物リスト数が上限に到達 */
    FAMILY_012("FAMILY_012", "お買い物リスト数が上限（10件）に達しています", Severity.WARN),

    /** お買い物アイテムが見つからない */
    FAMILY_013("FAMILY_013", "アイテムが見つかりません", Severity.WARN),

    /** お買い物アイテム数が上限に到達 */
    FAMILY_014("FAMILY_014", "アイテム数が上限（100件）に達しています", Severity.WARN),

    /** お買い物リスト削除権限なし */
    FAMILY_015("FAMILY_015", "このリストの削除権限がありません", Severity.WARN),

    /** 当番ローテーションが見つからない */
    FAMILY_016("FAMILY_016", "当番ローテーションが見つかりません", Severity.WARN),

    /** 当番ローテーション数が上限に到達 */
    FAMILY_017("FAMILY_017", "当番ローテーション数が上限（10件）に達しています", Severity.WARN),

    /** 記念日が見つからない */
    FAMILY_018("FAMILY_018", "記念日が見つかりません", Severity.WARN),

    /** 記念日数が上限に到達 */
    FAMILY_019("FAMILY_019", "記念日数が上限（50件）に達しています", Severity.WARN),

    /** 壁紙が見つからない */
    FAMILY_020("FAMILY_020", "壁紙が見つかりません", Severity.WARN),

    /** テンプレートリストではない */
    FAMILY_021("FAMILY_021", "指定されたリストはテンプレートリストではありません", Severity.WARN),

    /** コピー先リストがARCHIVED */
    FAMILY_022("FAMILY_022", "アーカイブ済みのリストにはコピーできません", Severity.WARN),

    /** 質問文の文字数超過 */
    FAMILY_023("FAMILY_023", "質問文は200文字以内で入力してください", Severity.WARN),

    /** 不正なロール名 */
    FAMILY_024("FAMILY_024", "不正なロール名です", Severity.WARN),

    // === ケアリンク関連（F03.12）===

    /** ケアリンクが見つからない */
    FAMILY_025("FAMILY_025", "ケアリンクが見つかりません", Severity.WARN),

    /** 自己参照のケアリンクは作成できない */
    FAMILY_026("FAMILY_026", "自己参照のケアリンクは作成できません", Severity.WARN),

    /** ケアリンク上限超過 */
    FAMILY_027("FAMILY_027", "ケアリンクは1人のケア対象につき最大5件まで登録できます", Severity.WARN),

    /** 同一ペアの重複 */
    FAMILY_028("FAMILY_028", "同一ペアのケアリンクは既に存在します", Severity.WARN),

    /** 招待トークン無効または期限切れ */
    FAMILY_029("FAMILY_029", "招待トークンが無効または期限切れです", Severity.WARN),

    /** 操作権限なし */
    FAMILY_030("FAMILY_030", "このケアリンクを操作する権限がありません", Severity.WARN),

    /** 既にアクティブなケアリンク */
    FAMILY_031("FAMILY_031", "既にアクティブなケアリンクです", Severity.WARN),

    /** チーム通知設定が見つからない */
    FAMILY_032("FAMILY_032", "チーム通知設定が見つかりません", Severity.WARN),

    // === 当番・コイントス共有（CMP-261224-0933）===

    /** 当番の担当者に、チームの正式メンバーでない利用者が含まれる */
    FAMILY_033("FAMILY_033", "担当メンバーはチームのメンバーから選んでください", Severity.WARN),

    /** コイントスの共有先として使えないチャンネル（理由は区別しない） */
    FAMILY_034("FAMILY_034", "共有先のチャンネルが見つかりません", Severity.WARN),

    // === 壁紙管理（CMP-261224-1648）===

    /** 壁紙画像の形式・サイズが不正 */
    FAMILY_035("FAMILY_035", "壁紙画像は10MB以下のJPEG・PNG・WebPを指定してください", Severity.WARN),

    /** 壁紙画像のキーが不正（採番キー以外・実体なし） */
    FAMILY_036("FAMILY_036", "壁紙画像の指定が不正です。画像をアップロードしてから登録してください", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
