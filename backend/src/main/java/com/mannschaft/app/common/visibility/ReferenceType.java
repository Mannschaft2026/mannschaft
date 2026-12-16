package com.mannschaft.app.common.visibility;

/**
 * コルクボード・通知・検索など、横断的に参照されるコンテンツの種別。
 *
 * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §3.3 / §6.1。
 *
 * <p><strong>DB との一致要件</strong>:
 * 既存の {@code corkboard_card_reference} テーブルの {@code reference_type} カラム
 * (VARCHAR(30), F09.8.1) と値を一致させること。
 *
 * <p><strong>値の改廃ポリシー</strong> (設計書 §15 D-12):
 * 本 enum からは <strong>値の削除を禁止する</strong>。deprecated 化のみ許可。
 * 削除すると DB に残存する旧 type 文字列が起動時 {@code valueOf} 失敗 →
 * 過去データすべて fail-closed で利用者実害となるため。
 *
 * <p>新 referenceType 追加手順は §6.3 を参照。
 */
public enum ReferenceType {

    // ---------------------------------------------------------------------
    // Phase 1 対象 (設計書 §3.3 / Phase B〜D で順次サポート)
    // ---------------------------------------------------------------------

    /** ブログ記事 (Phase B / 既存 enum: {@code cms.Visibility}). */
    BLOG_POST,

    /** イベント (Phase B / 既存 enum: {@code event.entity.EventVisibility}). */
    EVENT,

    /** 活動結果 (Phase B / 既存 enum: {@code activity.ActivityVisibility}). */
    ACTIVITY_RESULT,

    /** スケジュール (Phase B / 既存 enum: {@code schedule.ScheduleVisibility}). */
    SCHEDULE,

    /** タイムライン投稿 (Phase B / visibility 概念なし、所属固定). */
    TIMELINE_POST,

    /** チャットメッセージ (Phase B / visibility 概念なし、チャネル所属で判定). */
    CHAT_MESSAGE,

    /** 掲示板スレッド (Phase C / visibility 概念なし、所属固定). */
    BULLETIN_THREAD,

    /** トーナメント (Phase C / 既存 enum: {@code tournament.TournamentVisibility}). */
    TOURNAMENT,

    /** 募集案件 (Phase C / 既存 enum: {@code recruitment.RecruitmentVisibility}). */
    RECRUITMENT_LISTING,
    RECRUITMENT_WAIVER_RESULT,
    RECRUITMENT_WAIVER_REPEAT_ALERT,

    /** ジョブ投稿 (Phase C / 既存 enum: {@code jobmatching.enums.VisibilityScope}). */
    JOB_POSTING,

    /** アンケート (Phase C / 既存 enum: {@code survey.ResultsVisibility}, CUSTOM 多). */
    SURVEY,

    /** 回覧板ドキュメント (Phase C / 配信先 ACL で判定). */
    CIRCULATION_DOCUMENT,

    /** コメント (Phase C / 親コンテンツの可視性に従属). */
    COMMENT,

    /** 写真アルバム (Phase D / 既存 enum: {@code gallery.AlbumVisibility}). */
    PHOTO_ALBUM,

    /**
     * お知らせウィジェットフィード（F02.6 / F08.9 P4b ペイウォール連結）。
     *
     * <p>フィード単体の可視性は {@code announcement_feeds.visibility} のロールベース値
     * ({@code PUBLIC}/{@code SUPPORTERS_AND_ABOVE}/{@code MEMBERS_AND_ABOVE})、
     * または F08.9 P4b ペイウォール連結用の {@code CUSTOM} で表現される。
     * {@link com.mannschaft.app.social.announcement.visibility.AnnouncementFeedVisibilityResolver}
     * が {@link com.mannschaft.app.payment.service.PaymentGateService#checkAccess}
     * を経由してペイウォール判定を行う（設計書 F08.9 02 §6）。</p>
     */
    ANNOUNCEMENT_FEED,

    /** ファイル添付 (Phase D / 添付元コンテンツの可視性に従属). */
    FILE_ATTACHMENT,

    /** チーム (Phase D / 既存 enum: {@code TeamEntity.Visibility}). */
    TEAM,

    /** 組織 (Phase D / 既存 enum: {@code OrganizationEntity.Visibility}). */
    ORGANIZATION,

    /**
     * 物件履歴パッケージ (F09.13 Phase 1 / 既存 enum: {@code property.WorkPackageVisibility}).
     *
     * <p>マンション管理組合等の改修・修繕・点検・事故・打合せ等を集約する
     * パッケージ単位の可視性判定に用いる。MEMBERS_MASKED / PUBLIC_MASKED などの
     * マスキング系 visibility は MEMBERS_ONLY / PUBLIC として正規化し、
     * 金額マスキング自体は本基盤外の {@code PropertyWorkPackageMaskingService}
     * で処理する（責務分離）。</p>
     */
    PROPERTY_WORK_PACKAGE,

    // ---------------------------------------------------------------------
    // Phase 2 予約 (設計書 §3.3)
    // Phase 1 では Resolver 未実装のため fail-closed。
    // ContentVisibilityChecker.canView(...) を呼ぶことを ArchUnit ルールで禁止する (§13.5)。
    // ---------------------------------------------------------------------

    /**
     * 個人時間割 (Phase 2 予約).
     *
     * <p>F03.15 個人時間割が Mention 配信されるユースケース対応。
     * Phase 1 では Resolver 未実装。
     */
    PERSONAL_TIMETABLE,

    /**
     * フォロー一覧 (Phase 2 予約).
     *
     * <p>フォロー一覧自体を corkboard カードとして引用するユースケース対応。
     * Phase 1 では Resolver 未実装。
     */
    FOLLOW_LIST,

    // ---------------------------------------------------------------------
    // F09.15 / F09.16 系 UUIDv7 reference 予約 (2026-05-12 S0 で追加)
    // CLAUDE.md 原則 6 により F09.15/16 の新規テーブルは UUIDv7 主キーであり、
    // F00 設計書 §3.4 の F00-A 案（並列カラム追加）に基づき、
    // 本セクションの reference_type は corkboard_cards.reference_id_uuid を使う。
    //
    // 規約: 「使用カラム」マッピング表 (本 enum コメント内が真値)
    //   - 上方 (BLOG_POST 〜 FOLLOW_LIST): reference_id (BIGINT) を使う
    //   - 下方 (SUCCESSION_* / RESIDENT_*): reference_id_uuid (BINARY(16)) を使う
    //
    // S0 時点では Resolver 未実装。Phase A-2 以降の S1/S2 で本登録する。
    // ContentVisibilityChecker.canView(...) を呼ぶことを ArchUnit ルールで禁止する (§13.5)。
    // ---------------------------------------------------------------------

    /**
     * 区分所有者の事前登録 (F09.15 / S2 で実装予定).
     *
     * <p>「もしもの備え」事前登録レコード。封緘状態 (SEALED / UNSEAL_REQUESTED /
     * UNSEALED / RE_SEALED) に応じて状態遷移ベースで可視性を判定する。
     * Resolver 未実装のため S0 時点では fail-closed。
     *
     * <p>使用カラム: {@code corkboard_cards.reference_id_uuid} (UUIDv7)
     */
    SUCCESSION_PRE_REGISTRATION,

    /**
     * 入居時誓約 (F09.15 / S1 で実装予定).
     *
     * <p>SUCCESSION_PRE_REGISTRATION / PRIVACY_CONSENT / MONITORING_CONSENT の
     * 3 種誓約を保存する succession_covenants テーブルのレコード可視性。
     * S0 時点では Resolver 未実装。
     *
     * <p>使用カラム: {@code corkboard_cards.reference_id_uuid} (UUIDv7)
     */
    SUCCESSION_COVENANTS,

    /**
     * 居住実態スナップショット (F09.16 / S3〜S4 で実装予定).
     *
     * <p>resident_activity_snapshots テーブルの推定スコア・最終活動日時等の
     * メタデータ可視性。本人 + ADMIN + WATCHER のみ閲覧可能。
     * S0 時点では Resolver 未実装。
     *
     * <p>使用カラム: {@code corkboard_cards.reference_id_uuid} (UUIDv7)
     */
    RESIDENT_ACTIVITY_SNAPSHOT,

    // ---------------------------------------------------------------------
    // F08.10 試合記録・分析 (matches は UUIDv7 主キー)
    // ---------------------------------------------------------------------

    /**
     * 試合 (F08.10 / {@code MatchVisibilityResolver} が実装).
     *
     * <p>{@code matches} テーブル（UUIDv7 / BINARY(16) 主キー）の可視性判定に用いる。
     * 閲覧可視性は独自述語を書かず {@code MatchVisibilityResolver} 経由で F00 正準に委譲する
     * （03_permissions_and_recording_modes.md §C.3.2）。{@link #idKind()} は {@link IdKind#UUID_V7}。</p>
     *
     * <p><b>コルクボード引用は対象外</b>: match はコルクボード（引用・ピン留め）の対象に含めない方針のため、
     * 引用先 ID を保持する {@code corkboard_cards.reference_id_uuid} カラムを使う用途は当面無い
     * （引用要件が顕在化したら追加する）。本値は {@code ContentVisibilityChecker.canViewUuid} の
     * 単発・バッチ判定経路でのみ参照される。</p>
     */
    MATCH,

    // ---------------------------------------------------------------------
    // F06.5 アクティブリコール学習機能 (reflection_entries は UUIDv7 主キー)
    // ---------------------------------------------------------------------

    /**
     * 振り返りエントリ (F06.5 / {@code ReflectionEntryVisibilityResolver} が実装).
     *
     * <p>{@code reflection_entries} テーブル（UUIDv7 / BINARY(16) 主キー）の可視性判定に用いる。
     * MVP は PRIVATE 固定ゆえ「閲覧者＝所有者本人」判定。FAMILY_SHARED（保護者の学習確認）は
     * 別軍議で追加予定（設計書 §6.1 / §9.1）。{@link #idKind()} は {@link IdKind#UUID_V7}。</p>
     *
     * <p>カレンダー印（target_date / 想起予定）を F00 UUID 経路フィルタ経由で合流する保険に用いる
     * （設計書 §6.2・AC-14）。{@code ContentVisibilityChecker.canViewUuid} の経路で参照される。</p>
     */
    REFLECTION_ENTRY,

    // ---------------------------------------------------------------------
    // F03.17 キープ（日付未定の予定） (schedule_keeps は UUIDv7 主キー)
    // ---------------------------------------------------------------------

    /**
     * キープ（日付未定の予定）(F03.17 / {@code ScheduleKeepVisibilityResolver} が実装).
     *
     * <p>{@code schedule_keeps} テーブル（UUIDv7 主キー・BINARY(16)）の可視性判定に用いる。
     * 閲覧可視性は独自述語を書かず {@code ScheduleKeepVisibilityResolver} 経由で F00 正準に委譲する。
     * 同 Resolver は可視性列を持たず、チーム／組織スコープでは常に
     * {@code StandardVisibility.MEMBERS_AND_ABOVE} を返す
     * （チーム内の相談段階の情報のため応援者・ゲストは不可視。F03.17 §4.6.2）。
     * 個人スコープのキープは {@code StandardVisibility.PRIVATE} 相当（所有者本人のみ）。
     * {@link #idKind()} は {@link IdKind#UUID_V7}。</p>
     *
     * <p><b>コルクボード（引用・埋め込み）の対象外</b>: キープはチーム内の相談段階の情報であり、
     * 他所へ引用・埋め込みされる想定が無い。よって {@code corkboard_cards.reference_id_uuid} を
     * 使う用途は持たず、{@code ContentVisibilityChecker.canViewUuid} の単発・バッチ判定経路でのみ
     * 参照される（対象外を明示しないと、将来 corkboard 側が全 referenceType を舐める実装を
     * したときに巻き込まれる）。</p>
     */
    SCHEDULE_KEEP,

    // ---------------------------------------------------------------------
    // F03.16 予定コメントスレッド (schedule_comments は UUIDv7 主キー)
    // ---------------------------------------------------------------------

    /**
     * 予定コメント (F03.16 / {@code ScheduleCommentVisibilityResolver} が実装).
     *
     * <p>{@code schedule_comments} テーブル（UUIDv7 / BINARY(16) 主キー）の可視性判定に用いる。
     * コメント自身は可視性軸を一切持たず、判定は<b>親予定へ完全委譲</b>する
     * （{@code contentVisibilityChecker.canView(SCHEDULE, scheduleId, viewerUserId)} 単体。
     * F03.16 §4.5.0 マスター御裁可）。{@link #idKind()} は {@link IdKind#UUID_V7}。</p>
     *
     * <p><b>既存の {@link #COMMENT} を流用しない理由</b>（将来「なぜ2つあるのか」で誤って
     * 統合されるのを防ぐためここに残す・F03.16 §4.5.1）: {@link #COMMENT} は
     * {@code CirculationCommentVisibilityResolver} が {@code referenceType()} で<b>既に専有</b>
     * している。{@link ContentVisibilityChecker} は {@code referenceType()} をキーに
     * Resolver のディスパッチ表を構築するため、同じ値を 2 つの Resolver が返すと
     * <b>解決が一意に定まらない</b>（起動順に依存して回覧板コメントか予定コメントかの
     * 片方が握り潰される）。さらに両者は主キー型すら異なる（{@link #COMMENT} は BIGINT、
     * 本値は UUIDv7）ため、統合すると ID 経路も壊れる。
     * この一意性は {@code ScheduleCommentResolverUniquenessTest}（AC-37）が固定している。</p>
     *
     * <p><b>コルクボード引用は対象外</b>: コメントはコルクボードに貼る対象に含めない方針のため、
     * {@code corkboard/service/ReferenceTypeResolver} の {@code SUPPORTED_TYPES} /
     * {@code NAVIGATE_TEMPLATES} へは<b>意図的に追加しない</b>（F03.16 §4.5.1 チェックリスト #3）。
     * 未対応 type は {@code is_accessible = false} にフォールバックする実装なので安全に無視される。
     * よって {@code corkboard_cards.reference_id_uuid} を使う用途は持たず、本値は
     * {@code ContentVisibilityChecker.canViewUuid} / {@code filterAccessibleUuid} の
     * 判定経路でのみ参照される。</p>
     */
    SCHEDULE_COMMENT,

    // ---------------------------------------------------------------------
    // F06.4.1 個人の頑張り記録（effort_records / effort_team_shares は UUIDv7 主キー）
    // ---------------------------------------------------------------------

    /**
     * 個人の頑張り記録の原本（F06.4.1 / {@code EffortRecordVisibilityResolver} が実装）。
     *
     * <p>私的原本は所有者本人だけが読める（管理者・SYSTEM_ADMIN も不可）。{@link #idKind()} は
     * {@link IdKind#UUID_V7}。コルクボード引用の対象外で、{@code ContentVisibilityChecker.canViewUuid} の
     * 判定経路でのみ参照される。</p>
     */
    EFFORT_RECORD,

    /**
     * 個人の頑張り記録のチーム共有（F06.4.1 / {@code EffortTeamShareVisibilityResolver} が実装。contentId は share UUID）。
     *
     * <p>閲覧者の現在のチーム所属・チームの有効性・team 行と owner 行の両方が VISIBLE で版と hash が一致すること・
     * 投稿者の加入期間 ID の資格を読み取り時に毎回確認する（データ設計 §3・§8）。照会障害は fail closed ではなく
     * {@code EFFORT_004}（503）として呼出元へ伝える（障害を「0件」に置き換えない）。{@link #idKind()} は
     * {@link IdKind#UUID_V7}。コルクボード引用の対象外。</p>
     */
    EFFORT_TEAM_SHARE;

    /**
     * 本 reference_type が参照する主キー型を返す。
     *
     * <p>F00 設計書 §3.4 (F00-A 案) に基づくマッピング規約:
     * <ul>
     *   <li>{@link IdKind#BIGINT} — corkboard_cards.reference_id (BIGINT UNSIGNED) を使う</li>
     *   <li>{@link IdKind#UUID_V7} — corkboard_cards.reference_id_uuid (BINARY(16)) を使う</li>
     * </ul>
     *
     * <p>Resolver 実装側はこの判定により、機能側 Repository に Long ID を渡すか
     * UUID ID を渡すかを切り替える。
     *
     * @return この reference_type が使う主キー型
     */
    public IdKind idKind() {
        return switch (this) {
            case SUCCESSION_PRE_REGISTRATION,
                 SUCCESSION_COVENANTS,
                 RESIDENT_ACTIVITY_SNAPSHOT,
                 MATCH,
                 REFLECTION_ENTRY,
                 SCHEDULE_KEEP,
                 // F03.16: schedule_comments は UUIDv7 主キー（設計書 §1.6 の裁定変更）。
                 // ⚠️ ここへ書き忘れると default -> BIGINT に落ち、
                 // ContentVisibilityChecker.canViewUuid / filterAccessibleUuid が
                 // 「BIGINT 主キーの referenceType に UUID 経路が呼ばれた」と判定して
                 // WARN ログ 1 行だけ残して fail-closed する（＝全コメントが静かに不可視になる）。
                 SCHEDULE_COMMENT,
                 // F06.4.1: effort_records / effort_team_shares は UUIDv7 主キー（書き忘れると全件 deny になる）。
                 EFFORT_RECORD,
                 EFFORT_TEAM_SHARE -> IdKind.UUID_V7;
            default -> IdKind.BIGINT;
        };
    }

    /** 確定操作UUIDと配信時の閲覧資格を必ず照合する募集免除通知。 */
    public boolean isRecruitmentWaiverNotification() {
        return this == RECRUITMENT_WAIVER_RESULT || this == RECRUITMENT_WAIVER_REPEAT_ALERT;
    }

    /**
     * reference_type が参照する主キー型の区分。
     *
     * <p>F00-A 案（並列カラム追加）の運用規約を enum 値ごとに表現する。
     */
    public enum IdKind {
        /** BIGINT UNSIGNED 主キー (corkboard_cards.reference_id 経路). */
        BIGINT,
        /** UUIDv7 主キー (corkboard_cards.reference_id_uuid 経路). */
        UUID_V7
    }
}
