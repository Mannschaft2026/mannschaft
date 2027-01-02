package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * お知らせウィジェット横断フィードエンティティ（F02.6）。
 *
 * <p>
 * 投稿者が「お知らせウィジェットへ表示する」を ON にしたコンテンツを横断集約する
 * ポリモルフィックテーブル {@code announcement_feeds} のエンティティ。
 * </p>
 *
 * <p>
 * <b>ポリモルフィック参照</b>:
 * {@code scopeType + scopeId} でチームまたは組織を参照し、
 * {@code sourceType + sourceId} でブログ記事・掲示板スレッドなど元コンテンツを参照する。
 * FK 制約は張らず、削除連動は ApplicationEvent ベースで管理する（設計書 5.2 章）。
 * </p>
 *
 * <p>
 * <b>論理削除</b>: 本テーブルは論理削除を行わない。
 * 元コンテンツ削除時は {@code sourceDeletedAt} をセットしてウィジェット表示から除外し、
 * 90 日後にバッチで物理削除する（設計書 5.2 章）。
 * </p>
 *
 * <p>
 * <b>並び順</b>: ピン留め優先 → 優先度（URGENT → IMPORTANT → NORMAL）→ 新着順。
 * </p>
 */
@Entity
@Table(name = "announcement_feeds")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class AnnouncementFeedEntity extends BaseEntity {

    /**
     * 表示スコープ種別（TEAM / ORGANIZATION）。
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AnnouncementScopeType scopeType;

    /**
     * 表示スコープの ID（teams.id または organizations.id）。
     */
    @Column(nullable = false)
    private Long scopeId;

    /**
     * 元コンテンツ種別（BLOG_POST / BULLETIN_THREAD / TIMELINE_POST / CIRCULATION_DOCUMENT / SURVEY）。
     * DB は VARCHAR(30)、Java 層でこの enum にマッピング。
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private AnnouncementSourceType sourceType;

    /**
     * 元コンテンツの ID（ポリモルフィック参照）。
     */
    @Column(nullable = false)
    private Long sourceId;

    /**
     * お知らせ表示フラグを付けた操作者（退会時は NULL に設定）。
     */
    @Column
    private Long authorId;

    /**
     * 表示用タイトル（元コンテンツから非正規化コピー。タイトルなしは本文先頭 30 文字）。
     */
    @Column(nullable = false, length = 200)
    private String titleCache;

    /**
     * 本文抜粋（非正規化コピー。リスト表示用 150 文字目安）。
     */
    @Column(length = 300)
    private String excerptCache;

    /**
     * お知らせ優先度（URGENT / IMPORTANT / NORMAL）。
     * 元コンテンツの優先度から正規化してセット（設計書 3 章）。
     */
    @Column(nullable = false, length = 20)
    @Builder.Default
    private String priority = "NORMAL";

    /**
     * ピン留めフラグ。変更できるのは ADMIN と MANAGE_CONTENT を持つ DEPUTY_ADMIN（COMMITTEE は委員会メンバー）。<b>有効なピン</b>（{@code source_deleted_at} が立っておらず、元が公開済みの
     * 告知のピン）はスコープごと最大 5 件まで（Service 層制限。上限はピン留めの操作の時点だけで掛けるので、
     * このフラグが立つ行は 5 件を超えうる）。
     */
    @Column(nullable = false)
    @Builder.Default
    private Boolean isPinned = false;

    /**
     * ピン留め操作日時（ピン留め中の並び順用）。
     */
    @Column
    private LocalDateTime pinnedAt;

    /**
     * ピン留めした ADMIN のユーザー ID（退会時は NULL）。
     */
    @Column
    private Long pinnedBy;

    /**
     * 閲覧可能範囲（元コンテンツから継承・同期更新）。
     * 値: MEMBERS_AND_ABOVE / SUPPORTERS_AND_ABOVE / PUBLIC
     */
    @Column(nullable = false, length = 30)
    @Builder.Default
    private String visibility = "MEMBERS_AND_ABOVE";

    /**
     * 組織告知でのチーム絞り込み対象（JSON 配列で team.id を保持）。
     * NULL = スコープの全対象者。TEAM スコープでは常に NULL。
     * 値例: "[1,3,5]"（team.id の JSON 配列文字列。MySQL の JSON 列は "[1, 3, 5]" と空白入りで読み戻す）
     * 照合は {@code AnnouncementAudienceMatcher} の厳密な JSON の解析で行い、不正な配列はどのチームにも一致しない。
     * ダッシュボードの表示に加え、組織告知の閲覧資格（直属の宛先資格・宛先チームへの委任。プレビュー・既読・組織一覧・
     * 削除とピン留めの入口）にも使う。元コンテンツ自身の閲覧資格とは独立（F02.8 §7 参照）。
     */
    @Column(columnDefinition = "JSON")
    private String targetTeamIds;

    /**
     * グループ宛て: 送信時に範囲を展開したチームグループ ID（UUID 文字列の JSON 配列）（F01.2.1 §5.6）。
     * NULL = グループ宛てではない。表示は閲覧時に所属と照合する。
     * 多値インデックス {@code idx_af_target_groups}（{@code CHAR(36) ARRAY}）の対象で、
     * 1 レコードの上限は 148 件（実測。{@code AnnouncementMultiValuedIndexLimitIT}）。
     * 検索は {@code ? MEMBER OF (target_group_ids->'$[*]')} の形でないと索引に乗らない。
     */
    @Column(name = "target_group_ids", columnDefinition = "JSON")
    private String targetGroupIds;

    /**
     * グループ宛て: 未分類チームも表示対象にするか。
     */
    @Column(name = "include_unassigned", nullable = false, columnDefinition = "BOOLEAN NOT NULL DEFAULT FALSE")
    @Builder.Default
    private Boolean includeUnassigned = false;

    /**
     * 送信時の宛先指定の記録（グループ名・範囲・push 宛先数）の JSON。表示判定には使わない。
     */
    @Column(name = "target_audience", columnDefinition = "JSON")
    private String targetAudience;

    /**
     * 表示開始日時（NULL = 即時）。予約公開のブログ記事を事前登録する場合に使用。
     */
    @Column
    private LocalDateTime startsAt;

    /**
     * 表示終了日時（NULL = 期限なし）。アンケート締切・回覧期限で自動失効させる場合に使用。
     */
    @Column
    private LocalDateTime expiresAt;

    /**
     * 元コンテンツ削除検出日時。ApplicationEvent 経由でセット。
     * NULL 以外の行はウィジェット一覧から除外し、90 日後にバッチで物理削除する。
     */
    @Column
    private LocalDateTime sourceDeletedAt;

    /**
     * 広告主キャンペーン由来フラグ（F09.17 Phase 11-b ε-B、景品表示法対応）。
     *
     * <p>true の場合、UI 側で「広告」バッジを表示し配色 {@code #FF9800} を適用する。
     * V67.020 でカラム追加済み、Java 層でこのフラグから判定する。
     * 既存お知らせ（チーム/組織/委員会）は常に false。</p>
     */
    @Column(name = "is_advertisement", nullable = false)
    @Builder.Default
    private Boolean isAdvertisement = false;

    // --- ドメインメソッド ---

    /**
     * お知らせをピン留めする。
     *
     * @param pinnedByUserId ピン留めした ADMIN のユーザー ID
     */
    public void markPinned(Long pinnedByUserId) {
        this.isPinned = true;
        this.pinnedAt = LocalDateTime.now();
        this.pinnedBy = pinnedByUserId;
    }

    /**
     * お知らせのピン留めを解除する。
     */
    public void unpin() {
        this.isPinned = false;
        this.pinnedAt = null;
        this.pinnedBy = null;
    }

    /**
     * 元コンテンツが削除されたことを記録する。
     * このレコードはウィジェット一覧から除外され、90 日後にバッチで物理削除される。
     */
    public void markSourceDeleted() {
        this.sourceDeletedAt = LocalDateTime.now();
    }

    /**
     * 元コンテンツの削除を取り消す（復元時に使用）。
     */
    public void restoreSource() {
        this.sourceDeletedAt = null;
    }

    /**
     * タイトルキャッシュと抜粋キャッシュを更新する（元コンテンツ更新時の同期用）。
     *
     * @param newTitleCache   新しいタイトルキャッシュ
     * @param newExcerptCache 新しい抜粋キャッシュ
     */
    public void updateCaches(String newTitleCache, String newExcerptCache) {
        this.titleCache = newTitleCache;
        this.excerptCache = newExcerptCache;
    }

    /**
     * 閲覧可能範囲を更新する（元コンテンツの visibility 変更時の同期用）。
     *
     * @param newVisibility 新しい visibility 値
     */
    public void updateVisibility(String newVisibility) {
        this.visibility = newVisibility;
    }

    /**
     * 優先度を更新する（元コンテンツの優先度変更時の同期用）。
     *
     * @param newPriority 新しい優先度値
     */
    public void updatePriority(String newPriority) {
        this.priority = newPriority;
    }
}
