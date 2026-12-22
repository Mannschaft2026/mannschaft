package com.mannschaft.app.cms.entity;

import com.mannschaft.app.cms.PostPriority;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PostType;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * ブログ記事・お知らせエンティティ。
 */
@Entity
@Table(
        name = "blog_posts",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_bp_slug_team_active", columnNames = {"team_id", "slug", "active_unique_key"}),
                @UniqueConstraint(name = "uq_bp_slug_org_active",
                        columnNames = {"organization_id", "slug", "active_unique_key"}),
                @UniqueConstraint(name = "uq_bp_slug_user_active", columnNames = {"user_id", "slug", "active_unique_key"}),
                @UniqueConstraint(name = "uq_bp_source_team_active",
                        columnNames = {"source_post_id", "team_id", "active_unique_key"}),
                @UniqueConstraint(name = "uq_bp_source_org_active",
                        columnNames = {"source_post_id", "organization_id", "active_unique_key"})
        },
        indexes = @Index(name = "idx_bp_publication_request", columnList = "publication_request_id"))
@Check(name = "chk_bp_publication_pair",
        constraints = "(source_post_id IS NULL) = (publication_request_id IS NULL)")
@Check(name = "chk_bp_publication_scope", constraints = "source_post_id IS NULL OR (user_id IS NULL "
        + "AND social_profile_id IS NULL AND (team_id IS NOT NULL OR organization_id IS NOT NULL))")
@SQLRestriction("deleted_at IS NULL")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class BlogPostEntity extends BaseEntity {

    private Long teamId;

    private Long organizationId;

    private Long userId;

    private Long socialProfileId;

    private Long authorId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false, length = 200)
    private String slug;

    /**
     * 生存行（{@code deleted_at IS NULL}）だけ 1、論理削除済みは NULL になる生成列（V267）。DB が算出し、Java からは書かない。
     *
     * <p>slug の生存行一意制約 {@code uq_bp_slug_*_active} の一部。マッピングしておくことで、Flyway を使わない
     * 統合テスト（{@code ddl-auto=create}）のスキーマにも本番と同じ一意制約が入る。</p>
     */
    @Column(name = "active_unique_key", insertable = false, updatable = false,
            columnDefinition = "TINYINT GENERATED ALWAYS AS (IF(deleted_at IS NULL, 1, NULL)) VIRTUAL")
    private Integer activeUniqueKey;

    /** 本文。入力上限 50000 字を和文（3 バイト/字）でも収めるため MEDIUMTEXT（CMP-261208-0559）。 */
    @Column(nullable = false, columnDefinition = "MEDIUMTEXT")
    private String body;

    @Column(length = 500)
    private String excerpt;

    @Column(length = 500)
    private String coverImageUrl;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 15)
    @Builder.Default
    private PostType postType = PostType.BLOG;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    @Builder.Default
    private Visibility visibility = Visibility.MEMBERS_ONLY;

    /** カスタム公開範囲テンプレートID (F01.7)。visibility = CUSTOM_TEMPLATE の場合のみ使用 */
    @Column(name = "visibility_template_id")
    private Long visibilityTemplateId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    @Builder.Default
    private PostPriority priority = PostPriority.NORMAL;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private PostStatus status = PostStatus.DRAFT;

    private LocalDateTime publishedAt;

    /** rollout以前の既存記事。過去の公開資格を推測して復元しない。 */
    @Column(name = "is_ranch_publication_historical", nullable = false)
    @org.hibernate.annotations.ColumnDefault("0")
    private boolean ranchPublicationHistorical;

    /** 全native公開経路の一方向履歴。公開撤回でもfalseへ戻さない。 */
    @Column(name = "is_ranch_publication_observed", nullable = false)
    @org.hibernate.annotations.ColumnDefault("0")
    private boolean ranchPublicationObserved;

    /** 正本02のnative初公開証跡。時刻はsource writerのClockから受け取る。 */
    @Column(name = "first_published_at")
    private java.time.Instant firstPublishedAt;

    @Column(name = "first_published_author_user_id", columnDefinition = "BIGINT UNSIGNED")
    private Long firstPublishedAuthorUserId;

    @Column(name = "is_publication_history_known", nullable = false)
    @org.hibernate.annotations.ColumnDefault("0")
    private boolean publicationHistoryKnown;


    private LocalDateTime selfReviewDeadline;

    private LocalDateTime archiveAt;

    @Column(nullable = false)
    @Builder.Default
    private Boolean pinned = false;

    @Column(nullable = false)
    @Builder.Default
    private Boolean allowComments = false;

    @Column(nullable = false, length = 10)
    @Builder.Default
    private String targetType = "ALL";

    private Long targetId;

    @Column(nullable = false)
    @Builder.Default
    private Boolean crossPostToTimeline = false;

    private Long timelinePostId;

    @Column(length = 500)
    private String rejectionReason;

    @Column(nullable = false)
    @Builder.Default
    private Integer viewCount = 0;

    @Column(nullable = false)
    @Builder.Default
    private Short readingTimeMinutes = 0;

    @Version
    @Column(nullable = false)
    @Builder.Default
    private Integer version = 1;

    /**
     * F19.1 Phase 2: 投稿時の本名スナップショット。
     * 投稿者が属するチーム/組織の supporter_name_disclosure = REAL_NAME の場合のみ格納する。
     * DISPLAY_NAME モード時は NULL。
     *
     * <p>{@code updatable = false}（CMP-261217-1530 検分 P1）: 退会30日後の匿名化はネイティブ UPDATE で
     * 「退会済みユーザー」に上書きし version を進めない。通常の更新（全列 UPDATE）にこの列を含めると、匿名化の前に
     * 読んだエンティティを保存したときに古い本名を書き戻す（楽観ロックでも検出されない）。作成後に本名を正規に
     * 書き換える経路は再申請の承認で写しの本名を取り直す1つだけで、それは写しの行ロックの下で {@code BlogPostRepository#replaceAuthorRealNameSnapshot} が明示的に書くため、通常の更新から外して匿名化の後に本名が復活しないようにする。</p>
     */
    @Column(name = "author_real_name_snapshot", length = 100, updatable = false)
    private String authorRealNameSnapshot;

    /**
     * F19.1 Phase 2: 投稿の公開表示フラグ。
     * false の場合、公開ページ・sitemap・OGP から除外する（ログイン後の通常ビューには変化なし）。
     */
    @Column(name = "public_visible", nullable = false, columnDefinition = "BOOLEAN NOT NULL DEFAULT TRUE")
    @Builder.Default
    private boolean publicVisible = true;

    /** プレビュートークンの SHA-256 ハッシュ(hex64)。平文は保存せず、発行応答の1回だけ返す（CMP-261202-1736）。 */
    @Column(name = "preview_token_hash", length = 64, unique = true)
    private String previewTokenHash;

    private LocalDateTime previewTokenExpiresAt;

    private Long seriesId;

    private Short seriesOrder;

    private LocalDateTime deletedAt;

    /**
     * 掲載版の行（写し）の掲載元の個人記事（{@code blog_posts.id}。CMP-261207-0834）。
     * NULL = 直接書かれた記事（スコープの公式記事・個人記事）。{@link #publicationRequestId} と同時に非 NULL。
     */
    @Column(name = "source_post_id")
    private Long sourcePostId;

    /**
     * 写しの今の中身を出した掲載申請（{@code blog_post_publication_requests.id}。CMP-261207-0834）。
     * 再申請の承認で差し替わる。{@link #sourcePostId} と同時に非 NULL。
     */
    @Column(name = "publication_request_id")
    private UUID publicationRequestId;

    /**
     * 掲載版の行（写し）か（CMP-261207-0834）。写しは誰も編集・状態変更・復元・複製・プレビュー発行・一括操作できない
     * （書込可の者には 409 {@code CMS_008}。仕様 F06.1「5. ビジネスロジック」3a）。
     */
    public boolean isPublicationCopy() {
        return sourcePostId != null;
    }

    /**
     * 承認した掲載申請のスナップショットから写し（掲載版の行）を作る（CMP-261207-0834。仕様 F06.1「写しの不変条件」）。
     *
     * <p>{@code post_type = BLOG}・{@code author_id} は申請者・個人・ソーシャル名義の列は NULL・牧場の報酬対象外
     * （{@code ranchPublicationHistorical = true}）・タイムライン投稿なし。{@code allow_comments}・{@code public_visible} は
     * 列の既定値。状態と公開日時は呼び出し側が {@link #publish} で決める（未来なら予約の DRAFT）。</p>
     *
     * @param teamId                 掲載先チーム（組織なら NULL）
     * @param organizationId         掲載先組織（チームなら NULL）
     * @param applicantId            申請者（写しの作者）
     * @param sourcePostId           掲載元の個人記事
     * @param publicationRequestId   写しの中身を出した申請
     * @param slug                   掲載先で一意の slug
     * @param title                  スナップショットの題名
     * @param body                   スナップショットの本文
     * @param excerpt                スナップショットの要約
     * @param coverImageUrl          スナップショットのカバー画像
     * @param visibility             承認者が決めた閲覧範囲
     * @param authorRealNameSnapshot 掲載先の名義の設定で決めた申請者の本名（不要なら NULL）
     * @return 未保存の写し
     */
    public static BlogPostEntity newPublicationCopy(Long teamId, Long organizationId, Long applicantId,
                                                    Long sourcePostId, UUID publicationRequestId, String slug,
                                                    String title, String body, String excerpt, String coverImageUrl,
                                                    Visibility visibility, String authorRealNameSnapshot) {
        return BlogPostEntity.builder()
                .teamId(teamId)
                .organizationId(organizationId)
                .authorId(applicantId)
                .sourcePostId(sourcePostId)
                .publicationRequestId(publicationRequestId)
                .slug(slug)
                .title(title)
                .body(body)
                .excerpt(excerpt)
                .coverImageUrl(coverImageUrl)
                .postType(PostType.BLOG)
                .visibility(visibility)
                .status(PostStatus.DRAFT)
                .ranchPublicationHistorical(true)
                .crossPostToTimeline(false)
                .readingTimeMinutes(readingTimeOf(body))
                .authorRealNameSnapshot(authorRealNameSnapshot)
                .build();
    }

    /**
     * 再申請の承認で、写しの中身を新しい申請のスナップショットに差し替える（CMP-261207-0834）。
     * 行 ID・slug・状態・公開日時（予約を含む）・リアクション等の紐付けは変えず、version は必ず進める。
     * 本名の写し {@code author_real_name_snapshot} は通常の更新に含めない列なので、ここでは扱わず
     * {@code BlogPostRepository#replaceAuthorRealNameSnapshot} で書く（CMP-261217-1530 検分 P1）。
     *
     * @param publicationRequestId   新しい申請
     * @param title                  スナップショットの題名
     * @param body                   スナップショットの本文
     * @param excerpt                スナップショットの要約
     * @param coverImageUrl          スナップショットのカバー画像
     * @param visibility             承認者が決めた閲覧範囲
     */
    public void replacePublicationContent(UUID publicationRequestId, String title, String body, String excerpt,
                                          String coverImageUrl, Visibility visibility) {
        this.publicationRequestId = publicationRequestId;
        this.title = title;
        this.body = body;
        this.excerpt = excerpt;
        this.coverImageUrl = coverImageUrl;
        this.visibility = visibility;
        this.readingTimeMinutes = readingTimeOf(body);
        forceVersionIncrement();
    }

    /** 読了目安（500 文字で 1 分、最低 1 分。{@code BlogPostService} の算出と同じ）。 */
    private static Short readingTimeOf(String body) {
        int chars = body == null ? 0 : body.length();
        return (short) Math.max(1, (int) Math.ceil((double) chars / 500));
    }

    /**
     * 他に変更する列が無くても（タグだけの変更など）、次の flush で必ず version が加算されるようにする。
     * 記事を書き換える PUT は、結果が同じ内容でも version を進めて並行する更新を検知できるようにする。
     */
    public void forceVersionIncrement() {
        markUpdated();
    }

    /**
     * 記事のタイトル・本文・要約を更新する。
     */
    public void update(String title, String slug, String body, String excerpt,
                       String coverImageUrl, Visibility visibility, PostPriority priority,
                       Short readingTimeMinutes) {
        this.title = title;
        this.slug = slug;
        this.body = body;
        this.excerpt = excerpt;
        this.coverImageUrl = coverImageUrl;
        this.visibility = visibility;
        this.priority = priority;
        this.readingTimeMinutes = readingTimeMinutes;
    }

    /**
     * 公開ステータスを変更する。
     *
     * <p><b>DRAFT へ戻す遷移では公開日時（{@code published_at}）を破棄する</b>
     * （issue #2616 の回帰対策・AC-18/19）。予約公開バッチ
     * {@code BlogScheduledPublishBatchService} の走査条件は
     * 「{@code status = DRAFT} かつ {@code published_at <= 現在時刻}」であり、
     * 過去の公開日時を残したまま DRAFT へ戻すと、意図的に非公開化した記事が
     * 「公開時刻を過ぎた予約記事」と区別できず毎分のバッチに再公開されてしまう。
     * 仕様 {@code docs/features/F06.1_cms_blog.md} が定める
     * 「{@code published_at} が NULL ＝ 予約なし」の意味論に揃え、
     * 遷移そのものの中で不変条件を保証する（呼び出し側に委ねない）。</p>
     *
     * <p>ただし<b>未来の {@code published_at}（＝予約中）は消してはならない</b>。
     * 予約中の記事は DRAFT のまま未来時刻を持つのが正常な状態であり、
     * DRAFT → DRAFT の再保存やセルフレビューでの差し戻しで予約が失われては本末転倒である。
     * したがって破棄するのは「過去または現在時刻の公開日時」だけに限定する。</p>
     *
     * <p>ARCHIVED など DRAFT 以外への遷移では公開日時を保持する。アーカイブは
     * 「公開した事実を残したまま一覧から下げる」操作であり公開日時は履歴として意味を持つうえ、
     * バッチは {@code status = DRAFT} しか走査しないため再公開の危険もない。
     * ARCHIVED から DRAFT へ戻す場合は本メソッドの DRAFT 分岐で公開日時が破棄されるため、
     * 経路が増えても不変条件は漏れない。</p>
     *
     * <p><b>基準時刻は引数で受け取る（エンティティは現在時刻を自ら取得しない）。</b>
     * 時刻の取得はアプリケーション層（Service / バッチ）の責務であり、エンティティを
     * 実時刻から切り離すことで遷移の判定が決定的・テスト可能になる
     * （番人 {@code DateTimeAndZoneGuardTest} / CMP-023 時刻設計の全域是正）。</p>
     *
     * @param newStatus 遷移先ステータス
     * @param baseTime  「公開時刻が到来済みか」を判定する基準時刻（{@code published_at} と同じ時間基準）
     */
    public void changeStatus(PostStatus newStatus, LocalDateTime baseTime) {
        if (newStatus == PostStatus.DRAFT) {
            unpublish(baseTime);
            return;
        }
        this.status = newStatus;
    }

    /**
     * 公開状態を解除して下書きへ戻す（issue #2616 の回帰対策）。
     *
     * <p>過去の公開日時を残したまま DRAFT へ戻すと予約公開バッチに再公開されるため、
     * 「既に公開時刻が到来している公開日時」は NULL に消す。
     * 未来の公開日時は予約設定そのものなので維持する（AC-20）。</p>
     *
     * <p>基準時刻は引数で受け取る（エンティティは現在時刻を自ら取得しない）。
     * 呼び出し側は注入した {@code Clock} から {@code published_at} と同じ時間基準の
     * 時刻を渡すこと。</p>
     *
     * @param baseTime 「公開時刻が到来済みか」を判定する基準時刻
     */
    public void unpublish(LocalDateTime baseTime) {
        this.status = PostStatus.DRAFT;
        if (this.publishedAt != null && !this.publishedAt.isAfter(baseTime)) {
            this.publishedAt = null;
        }
    }

    /**
     * 旧ワークフローの残り（{@code PENDING_REVIEW}・{@code REJECTED}・{@code PENDING_SELF_REVIEW}）の直接記事を
     * 下書きへ戻す（CMP-261207-0832）。
     *
     * <p>{@link #unpublish} と違い、未来の公開日時も必ず NULL に消す。旧申請に付いていた予約を残すと、
     * 下書きへ戻しただけで予約公開バッチに公開され、管理者の公開判断を迂回できてしまうため。</p>
     */
    public void returnToDraftClearingSchedule() {
        this.status = PostStatus.DRAFT;
        this.publishedAt = null;
    }

    /**
     * 公開日時を設定する（予約公開の判定を含む・issue #2616 / F06.1 §2210-2226）。
     *
     * <p><b>公開日時が未来なら「予約」であり、即時公開してはならない。</b>
     * 予約中の記事は {@code status = DRAFT} のまま {@code published_at} に未来時刻を持つ
     * （{@code PostStatus.SCHEDULED} は新設しない）。公開系クエリはすべて
     * {@code status = PUBLISHED} の等値判定であるため、予約中記事は
     * 「まだ DRAFT だから公開系に出ない」という構造的な理由で漏れない。
     * 公開時刻に達した記事は {@code BlogScheduledPublishBatchService} が
     * {@link #completeScheduledPublish()} で {@code PUBLISHED} へ遷移させる。</p>
     *
     * <p>プレビュートークンは<b>実際に公開した場合のみ</b>破棄する。予約中の記事は
     * まだ公開前でありレビュー用のプレビュー URL が生き続ける必要があるため、
     * 予約設定でトークンを消してはならない。</p>
     *
     * <p>基準時刻は引数で受け取る（エンティティは現在時刻を自ら取得しない）。
     * 時刻の取得はアプリケーション層の責務であり、これにより「未来なら予約」の判定が
     * 決定的になりテストで固定できる。</p>
     *
     * @param publishedAt 公開日時（{@code null} なら {@code baseTime}＝即時公開）
     * @param baseTime    予約判定の基準時刻（{@code published_at} と同じ時間基準）
     */
    public void publish(LocalDateTime publishedAt, LocalDateTime baseTime) {
        LocalDateTime effectiveAt = publishedAt != null ? publishedAt : baseTime;
        this.publishedAt = effectiveAt;

        if (effectiveAt.isAfter(baseTime)) {
            // 予約公開: 公開時刻まで DRAFT に留め置き、バッチの遷移を待つ。
            this.status = PostStatus.DRAFT;
            return;
        }

        this.status = PostStatus.PUBLISHED;
        this.previewTokenHash = null;
        this.previewTokenExpiresAt = null;
    }

    /**
     * 公開中の記事を非公開（{@link PostStatus#UNPUBLISHED}）にする（CMP-261202-1047）。
     *
     * <p>{@code published_at}・{@code first_published_at} は公開の履歴として保持する（下書きへ戻す
     * {@link #unpublish} と違い NULL にしない。予約公開バッチは {@code status = DRAFT} しか走査しないため
     * 勝手に再公開されることはない）。公開面から下げる操作なので、発行済みのプレビュートークンは消す。
     * 遷移元の検証（PUBLISHED からのみ）は呼び出し側の規則が行う。</p>
     */
    public void markUnpublished() {
        this.status = PostStatus.UNPUBLISHED;
        this.previewTokenHash = null;
        this.previewTokenExpiresAt = null;
    }

    /**
     * 非公開の記事を再公開する（CMP-261202-1047）。即時公開で、予約はしない。
     *
     * <p>{@code published_at} は元の値のまま。元の値が無いときだけ基準時刻を公開日時にする。
     * 基準時刻は引数で受け取る（エンティティは現在時刻を自ら取得しない）。</p>
     *
     * @param baseTime {@code published_at} が無いときに公開日時とする基準時刻
     */
    public void republish(LocalDateTime baseTime) {
        if (this.publishedAt == null) {
            this.publishedAt = baseTime;
        }
        this.status = PostStatus.PUBLISHED;
        this.previewTokenHash = null;
        this.previewTokenExpiresAt = null;
    }

    /**
     * 予約公開バッチが公開時刻に達した記事を公開へ遷移させる（issue #2616）。
     *
     * <p>{@code published_at} は<b>ユーザーが指定した予約時刻のまま保持する</b>
     * （バッチ実行時刻で上書きしない。最大 1 分の実行遅延が公開日時に混入するのを防ぐ）。</p>
     */
    public void completeScheduledPublish() {
        this.status = PostStatus.PUBLISHED;
        this.previewTokenHash = null;
        this.previewTokenExpiresAt = null;
    }

    /**
     * 却下する。
     */
    public void reject(String rejectionReason) {
        this.status = PostStatus.REJECTED;
        this.rejectionReason = rejectionReason;
    }

    /**
     * セルフレビューに遷移する。
     */
    public void pendingSelfReview(LocalDateTime deadline) {
        this.status = PostStatus.PENDING_SELF_REVIEW;
        this.selfReviewDeadline = deadline;
    }

    /**
     * 閲覧数をインクリメントする。
     */
    public void incrementViewCount() {
        this.viewCount++;
    }

    /**
     * プレビュートークンのハッシュと期限を設定する（再発行は上書きなので旧トークンは失効する）。
     * 無効化は {@link #clearPreviewToken()}。
     */
    public void issuePreviewToken(String tokenHash, LocalDateTime expiresAt) {
        this.previewTokenHash = tokenHash;
        this.previewTokenExpiresAt = expiresAt;
    }

    /** プレビュートークンを無効化する（ハッシュと期限を消す）。 */
    public void clearPreviewToken() {
        this.previewTokenHash = null;
        this.previewTokenExpiresAt = null;
    }

    /**
     * F19.1 Phase 7: public_visible フラグを更新する。
     *
     * <p>投稿者本人のみ操作可能（権限チェックは BlogPostService 層で実施）。</p>
     *
     * @param visible true=公開ページに表示する / false=非表示にする
     */
    public void updatePublicVisible(boolean visible) {
        this.publicVisible = visible;
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
        clearPreviewToken(); // 論理削除後に有効なプレビュートークンを残さない（CMP-261202-1736）
    }
    /** 新rowだけに既知履歴の開始を宣言する。Entity内の時計・配送・Service呼出はない。 */
    @PrePersist
    private void initializeRanchNativePublication() {
        publicationHistoryKnown = !ranchPublicationHistorical;
        observeRanchNativePublication();
    }

    /** 既commitの履歴をPC再利用・撤回・再公開で消さない。資格判定には単独で使わない。 */
    @PreUpdate
    private void observeRanchNativePublication() {
        if (ranchPublicationHistorical || status == PostStatus.PUBLISHED) ranchPublicationObserved = true;
    }

    /** current-lock前状態と最終状態をsource writerが照合した後に一度だけ固定する。 */
    public boolean freezeRanchFirstPublicationMetadata(java.time.Instant at, Long protectedAuthorId) {
        if (at == null || protectedAuthorId == null || !protectedAuthorId.equals(authorId)
                || ranchPublicationHistorical || !publicationHistoryKnown || ranchPublicationObserved
                || status != PostStatus.PUBLISHED || firstPublishedAt != null
                || firstPublishedAuthorUserId != null) return false;
        firstPublishedAt = at.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        firstPublishedAuthorUserId = protectedAuthorId;
        ranchPublicationObserved = true;
        return true;
    }
}
