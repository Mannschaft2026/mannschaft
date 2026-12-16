package com.mannschaft.app.cms;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F06.1 CMS・ブログのエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum CmsErrorCode implements ErrorCode {

    /** 記事が見つからない */
    POST_NOT_FOUND("CMS_001", "記事が見つかりません", Severity.WARN),

    /** タグが見つからない */
    TAG_NOT_FOUND("CMS_002", "タグが見つかりません", Severity.WARN),

    /** シリーズが見つからない */
    SERIES_NOT_FOUND("CMS_003", "シリーズが見つかりません", Severity.WARN),

    /** リビジョンが見つからない */
    REVISION_NOT_FOUND("CMS_004", "リビジョンが見つかりません", Severity.WARN),

    /** slug重複 */
    DUPLICATE_SLUG("CMS_005", "同じスラッグが既に存在します", Severity.WARN),

    /** タグ名重複 */
    DUPLICATE_TAG_NAME("CMS_006", "同じスコープ内に同名のタグが存在します", Severity.WARN),

    /** 権限不足 */
    INSUFFICIENT_PERMISSION("CMS_007", "この操作に必要な権限がありません", Severity.WARN),

    /** 不正なステータス遷移 */
    INVALID_STATUS_TRANSITION("CMS_008", "このステータス遷移は許可されていません", Severity.WARN),

    /** 楽観的ロック競合 */
    VERSION_CONFLICT("CMS_009", "他のユーザーにより更新されています。ページを再読み込みしてください", Severity.WARN),

    /** 記事が既に公開済み（プレビュー不要） */
    ALREADY_PUBLISHED("CMS_010", "記事は既に公開されています", Severity.WARN),

    // CMS_011（プレビュートークン無効）は欠番。無効なトークンは存在秘匿のため POST_NOT_FOUND(CMS_001) に統一した（CMP-261202-1736）。

    /** ソーシャルプロフィール記事の共有不可 */
    SOCIAL_PROFILE_SHARE_NOT_ALLOWED("CMS_012", "ソーシャルプロフィール名義の記事は共有できません", Severity.WARN),

    /** 共有先への重複共有 */
    DUPLICATE_SHARE("CMS_013", "同一チーム/組織に既に共有済みです", Severity.WARN),

    /** 却下理由なし */
    REJECTION_REASON_REQUIRED("CMS_014", "却下理由を入力してください", Severity.WARN),

    /** タグ数上限超過 */
    TAG_LIMIT_EXCEEDED("CMS_015", "1記事あたりのタグ数上限（10個）を超えています", Severity.WARN),

    /** 一括操作上限超過 */
    BULK_LIMIT_EXCEEDED("CMS_016", "一括操作の上限（50件）を超えています", Severity.WARN),

    /** 本文サイズ超過 */
    BODY_SIZE_EXCEEDED("CMS_017", "本文は50,000文字以内で入力してください", Severity.WARN),

    /** 自身の投稿でない */
    NOT_AUTHOR("CMS_018", "自分の投稿のみ編集できます", Severity.WARN),

    /** 共有が見つからない */
    SHARE_NOT_FOUND("CMS_019", "共有が見つかりません", Severity.WARN),

    /** ブログ設定が見つからない */
    SETTINGS_NOT_FOUND("CMS_020", "ブログ設定が見つかりません", Severity.WARN),

    /** リアクション（みたよ！）が既に存在する */
    REACTION_ALREADY_EXISTS("CMS_021", "既にみたよ！を送信済みです", Severity.WARN),

    /** リアクション（みたよ！）が見つからない */
    REACTION_NOT_FOUND("CMS_022", "みたよ！が見つかりません", Severity.WARN),

    /** ストレージクォータ超過 */
    MEDIA_QUOTA_EXCEEDED("CMS_023", "ストレージ容量が不足しているためアップロードできません", Severity.WARN),

    /** チームが見つからない（publicId解決時） */
    TEAM_NOT_FOUND("CMS_024", "指定されたチームが見つかりません", Severity.WARN),

    /** 組織が見つからない（publicId解決時） */
    ORG_NOT_FOUND("CMS_025", "指定された組織が見つかりません", Severity.WARN),

    /**
     * 予約公開待ち記事の共有不可（issue #2616）。
     *
     * <p>予約時刻より前に他スコープへ露出させないための状態ガード。
     * 素の下書き（{@code published_at} なし）の共有は従来どおり許可する。</p>
     *
     * <p>HTTP 409 CONFLICT（記事の状態と操作の競合。権限ではなく状態の問題なので 403 ではない）。</p>
     */
    SCHEDULED_POST_SHARE_NOT_ALLOWED("CMS_026", "予約公開待ちの記事は共有できません。公開時刻の到来を待つか予約を解除してください", Severity.WARN),

    /**
     * 自動採番した slug（URL）の割り当てが同時作成と競合し続けた（CMP-261123-2341）。
     *
     * <p>利用者は slug を指定していないため、{@link #DUPLICATE_SLUG}（「同じスラッグが既に存在します」）とは
     * 文言を分ける。利用者が取れる対処は再送だけ。HTTP 409 CONFLICT。</p>
     */
    SLUG_AUTO_ASSIGN_CONFLICT("CMS_027", "記事の URL の自動割り当てが混み合いました。もう一度お試しください", Severity.WARN),

    /**
     * 記事作成・複製が DB のデッドロックに続けて巻き込まれ、再試行の上限に達した（CMP-261124-2159）。
     *
     * <p>デッドロックの被害者は MySQL がトランザクション全体をロールバックするため、何も確定していない。
     * 一時的な混雑なので再送で解消する。HTTP 503 SERVICE_UNAVAILABLE。</p>
     */
    POST_WRITE_DEADLOCK("CMS_028", "記事の保存が混み合っています。しばらくしてからもう一度お試しください", Severity.WARN),

    /**
     * 閲覧できない状態（DRAFT / PENDING_REVIEW 以外）の記事にプレビュー用リンクを発行しようとした（CMP-261202-1736）。
     *
     * <p>PUBLISHED は {@link #ALREADY_PUBLISHED}（CMS_010）。ARCHIVED・REJECTED・PENDING_SELF_REVIEW はプレビューの
     * 閲覧側が必ず 404 にするため、発行しても使えないリンクになる。HTTP 409 CONFLICT。</p>
     */
    PREVIEW_STATUS_NOT_ALLOWED("CMS_029", "この状態の記事にはプレビュー用リンクを発行できません", Severity.WARN),

    /**
     * 公開側に出る状態（PUBLISHED・ARCHIVED）の記事への自動保存（CMP-261206-0729）。
     *
     * <p>自動保存は下書きの保存であり、公開中の内容をその場で書き換えない。公開中の記事の更新は明示の保存（PUT）だけで行い、
     * PUT は編集前の公開版をリビジョンに残す。書込の門と version 照合（CMS_009）を通った後に判定する。
     * 記事の状態と操作の競合なので HTTP 409 CONFLICT（CMS_009 と違い、編集画面は競合として扱わず自動保存だけを止める）。
     * CMS_029 はプレビュー発行（CMP-261202-1736・PR #5253）が使うため 030 を使う。</p>
     */
    AUTO_SAVE_NOT_ALLOWED("CMS_030", "公開中・アーカイブ済みの記事は自動保存できません。保存ボタンで更新してください", Severity.WARN),

    /**
     * 有料記事（{@code visibility = CUSTOM}）の掲載申請（CMP-261207-0834。F06.1 判定順 7）。
     *
     * <p>有料の記事をスコープのブログへ写すと購読の境界が崩れるため受け付けない。記事の状態と操作の競合なので
     * HTTP 409 CONFLICT。</p>
     */
    PUBLICATION_PAID_POST_NOT_ALLOWED("CMS_031", "有料の記事は掲載申請できません", Severity.WARN),

    /**
     * 同じ記事・同じ掲載先に審査待ち（PENDING）の申請が既にある（CMP-261207-0834。F06.1 判定順 8）。HTTP 409 CONFLICT。
     */
    PUBLICATION_REQUEST_ALREADY_PENDING("CMS_032", "この掲載先には審査待ちの申請が既にあります", Severity.WARN),

    /**
     * 掲載申請が見つからない（CMP-261207-0834）。
     *
     * <p>他人の申請・審査権の無いスコープの申請・不正な ID・掲載先が削除またはアーカイブされた申請は、不存在と同一の
     * HTTP 404 に畳む（IDOR・存在オラクル対策）。</p>
     */
    PUBLICATION_REQUEST_NOT_FOUND("CMS_033", "掲載申請が見つかりません", Severity.WARN),

    /**
     * 承認の時点で申請者が掲載先に所属していない（脱退済み。CMP-261207-0834 裁定 Q5=(a)）。
     *
     * <p>申請は審査待ちのまま残り、管理者は却下、申請者は取消ができる。HTTP 409 CONFLICT。</p>
     */
    PUBLICATION_APPLICANT_NOT_SCOPE_MEMBER("CMS_034", "申請者がこの掲載先のメンバーではなくなったため承認できません", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
