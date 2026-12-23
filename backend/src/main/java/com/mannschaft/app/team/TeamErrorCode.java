package com.mannschaft.app.team;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F01.2 チーム管理機能のエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum TeamErrorCode implements ErrorCode {

    /** チームが見つかりません */
    TEAM_001("TEAM_001", "チームが見つかりません", Severity.WARN),

    /** チームはアーカイブ済みです */
    TEAM_002("TEAM_002", "チームはアーカイブ済みです", Severity.WARN),

    /** 既にこのチームに所属しています */
    TEAM_003("TEAM_003", "既にこのチームに所属しています", Severity.WARN),

    /** ブロックされているため参加できません */
    TEAM_004("TEAM_004", "ブロックされているため参加できません", Severity.WARN),

    /** この操作を行う権限がありません */
    TEAM_005("TEAM_005", "この操作を行う権限がありません", Severity.WARN),

    /** チームは論理削除されていません */
    TEAM_006("TEAM_006", "このチームは削除されていないため、復元できません", Severity.WARN),

    // --- F01.2 拡張プロフィール ---

    /** URLのスキームが不正です（http/https のみ許可）*/
    TEAM_040("TEAM_040", "URLのスキームが不正です（http/https のみ許可）", Severity.WARN),

    /** 役員の登録件数が上限（50件）を超えています */
    TEAM_041("TEAM_041", "役員の登録件数が上限（50件）を超えています", Severity.WARN),

    /** 役員の並び替えリクエストが古くなっています */
    TEAM_042("TEAM_042", "役員の並び替えリクエストが古くなっています。最新の一覧を取得して再送してください", Severity.WARN),

    /** カスタムフィールドの登録件数が上限（20件）を超えています */
    TEAM_043("TEAM_043", "カスタムフィールドの登録件数が上限（20件）を超えています", Severity.WARN),

    /** カスタムフィールドの並び替えリクエストが古くなっています */
    TEAM_044("TEAM_044", "カスタムフィールドの並び替えリクエストが古くなっています。最新の一覧を取得して再送してください", Severity.WARN),

    /** 設立日と精度はセットで指定してください */
    TEAM_045("TEAM_045", "設立日と精度はセットで指定してください（片方のみの指定は不可）", Severity.WARN),

    /** テキストが長すぎます */
    TEAM_046("TEAM_046", "テキストが長すぎます（上限を超えています）", Severity.WARN),

    /** profile_visibility に不明なキーが含まれています */
    TEAM_047("TEAM_047", "profile_visibility に不明なキーが含まれています", Severity.WARN),

    /** この操作はADMINまたはDEPUTY_ADMINのみ実行できます */
    TEAM_048("TEAM_048", "この操作はADMINまたはDEPUTY_ADMINのみ実行できます", Severity.WARN),

    /** 拡張プロフィール項目は /profile エンドポイントで更新してください */
    TEAM_049("TEAM_049", "拡張プロフィール項目は /profile エンドポイントで更新してください", Severity.WARN),

    /** 役員が見つかりません */
    TEAM_050("TEAM_050", "役員が見つかりません", Severity.WARN),

    /** カスタムフィールドが見つかりません */
    TEAM_051("TEAM_051", "カスタムフィールドが見つかりません", Severity.WARN),

    // --- ユーザー任意 slug（村方式統一）---

    /** slug の形式が不正（422）。3〜30文字の英小文字・数字・ハイフン、先頭/末尾/連続ハイフン不可 */
    TEAM_060("TEAM_060", "スラッグの形式が不正です（3〜30文字の英小文字・数字・ハイフン、先頭/末尾/連続ハイフン不可）", Severity.WARN),

    /** slug が予約語（422）。フロントエンドの固定ルートと衝突する語は使用できない */
    TEAM_061("TEAM_061", "そのスラッグは予約語のため使用できません", Severity.WARN),

    /** slug が既に使用されている（409） */
    TEAM_062("TEAM_062", "そのスラッグはすでに使われています", Severity.WARN),

    /** slug が他チームの履歴に予約済み（恒久 301 リダイレクト保全のため使用不可・409） */
    TEAM_063("TEAM_063", "そのスラッグは過去に他チームで使われていたため使用できません", Severity.WARN),

    /** この組織はチームからの加盟申請を受け付けていません（403） */
    TEAM_064("TEAM_064", "この組織はチームからの加盟申請を受け付けていません", Severity.WARN),

    /** このチームはすでにこの組織に加盟しています（409） */
    TEAM_065("TEAM_065", "このチームはすでにこの組織に加盟しています", Severity.WARN),

    /** このチームとこの組織の間には、処理中の申請または招待があります（409） */
    TEAM_066("TEAM_066", "このチームとこの組織の間には、処理中の申請または招待があります", Severity.WARN),

    /** この組織への申請にはチームグループの選択が必要です（400） */
    TEAM_067("TEAM_067", "この組織への申請にはチームグループの選択が必要です", Severity.WARN),

    /** 現在この組織には申請（招待）できません（403） */
    TEAM_068("TEAM_068", "現在この組織には申請（招待）できません", Severity.WARN),

    /** 同時に申請できる組織は10件までです（422） */
    TEAM_069("TEAM_069", "同時に申請できる組織は10件までです", Severity.WARN),

    /** 申請・招待・加盟が見つかりません（404） */
    TEAM_070("TEAM_070", "申請・招待・加盟が見つかりません", Severity.WARN),

    /** この申請・招待はすでに処理されています（409） */
    TEAM_071("TEAM_071", "この申請・招待はすでに処理されています", Severity.WARN),

    /** 指定したチームグループは選択できません（400） */
    TEAM_072("TEAM_072", "指定したチームグループは選択できません", Severity.WARN),

    /** メンバー限定のチームにはサポーターを追加できません（403。CMP-261124-0159 F01.2 02 入口の拒否） */
    TEAM_073("TEAM_073", "メンバー限定のチームにはサポーターを追加できません", Severity.WARN),

    /** 公開範囲をメンバー限定にするには、サポーターとゲストが外れることの確認が必要です（409。CMP-261124-0159） */
    TEAM_074("TEAM_074", "公開範囲をメンバー限定にするには、サポーターとゲストが外れることの確認が必要です", Severity.WARN),

    /** slug を自動採番できなかった（候補が尽きた／同時作成で競合した）。slug を指定して再試行する（409） */
    TEAM_075("TEAM_075", "スラッグを自動採番できませんでした。スラッグを指定して再試行してください", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
