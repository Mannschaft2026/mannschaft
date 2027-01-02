package com.mannschaft.app.notification.confirmable.repository;

import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * F04.9 確認通知受信者リポジトリ。
 */
public interface ConfirmableNotificationRecipientRepository
        extends JpaRepository<ConfirmableNotificationRecipientEntity, Long> {

    /**
     * 確認トークンで受信者を取得する（トークン確認 API 用）。
     *
     * @param confirmToken 確認トークン（UUID）
     * @return 受信者（存在しない場合 empty）
     */
    Optional<ConfirmableNotificationRecipientEntity> findByConfirmToken(String confirmToken);

    /**
     * 確認トークンの宛先を、ロック前の認可用に「スカラー投影」だけで引く（CMP-261124-0159）。
     *
     * <p>親の通知エンティティも受信者エンティティも永続化コンテキストへ載せない。ロック前に載せると、
     * その後 {@code findByIdForUpdate} が行をロックしても読み込み済みのエンティティは更新されず、
     * 古い未確認件数で減算したり取消済みを確認済みにしたりする（親行のロック規約）。</p>
     *
     * @param confirmToken 確認トークン
     * @return 宛先の ID・スコープ（存在しなければ empty）
     */
    @Query("SELECT r.confirmableNotification.id AS notificationId, r.user.id AS recipientUserId, "
            + "n.scopeType AS scopeType, n.scopeId AS scopeId "
            + "FROM ConfirmableNotificationRecipientEntity r JOIN r.confirmableNotification n "
            + "WHERE r.confirmToken = :confirmToken")
    Optional<ConfirmTokenGateView> findGateViewByConfirmToken(@Param("confirmToken") String confirmToken);

    /** {@link #findGateViewByConfirmToken} の投影（ID とスコープのみ）。 */
    interface ConfirmTokenGateView {
        Long getNotificationId();

        Long getRecipientUserId();

        com.mannschaft.app.membership.ScopeType getScopeType();

        Long getScopeId();
    }

    /**
     * 通知IDで受信者一覧を取得する（通知詳細・確認率計算用）。
     *
     * @param notificationId 確認通知ID
     * @return 受信者リスト
     */
    List<ConfirmableNotificationRecipientEntity> findByConfirmableNotificationId(Long notificationId);

    /**
     * ユーザーの未確認かつ除外されていない受信者一覧を取得する（保留中一覧 API 用）。
     *
     * @param userId 対象ユーザーID
     * @return 未確認受信者リスト（作成日時降順）
     */
    @EntityGraph(attributePaths = "user")
    List<ConfirmableNotificationRecipientEntity> findByUserIdAndIsConfirmedFalseAndExcludedAtIsNull(Long userId);

    /**
     * 保留中一覧 API（{@code GET /api/v1/me/confirmable-notifications/pending}）用: 未確認かつ除外されていない受信者一覧を、
     * 親 {@code confirmableNotification}（親チーム上限の判定に使う）と受信者 {@code user}（応答の表示名・アバターに使う）の
     * 両方を JOIN FETCH して 1 本で取得する（CMP-261124-0159 PR-N）。open-in-view が無効のため、トランザクションの外の
     * Mapper が遅延ロードに触れないようにする（LazyInitializationException の防止）。親・受信者の件数に比例して
     * 問い合わせを増やさない。
     *
     * @param userId 対象ユーザーID
     * @return 未確認受信者リスト（親 confirmableNotification・user 付き）
     */
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN FETCH r.confirmableNotification " +
           "JOIN FETCH r.user " +
           "WHERE r.user.id = :userId AND r.isConfirmed = false AND r.excludedAt IS NULL")
    List<ConfirmableNotificationRecipientEntity> findPendingByUserIdWithNotificationAndUser(@Param("userId") Long userId);

    /**
     * ユーザーの未確認かつ除外されていない受信者一覧を、親 {@code confirmableNotification} を
     * JOIN FETCH して一括取得する（インボックス表示用・N+1 防止）。
     *
     * <p>{@link #findByUserIdAndIsConfirmedFalseAndExcludedAtIsNull} と同じ絞り込み条件だが、
     * 親エンティティを同一クエリで取得するため {@code FetchType.LAZY} による追加クエリが発生しない。
     * 既存の保留中一覧 API 呼び出しは変更せず、インボックスアダプタからのみ本メソッドを使用する。</p>
     *
     * @param userId 対象ユーザーID
     * @return 未確認受信者リスト（親 confirmableNotification 付き）
     */
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN FETCH r.confirmableNotification " +
           "WHERE r.user.id = :userId AND r.isConfirmed = false AND r.excludedAt IS NULL")
    List<ConfirmableNotificationRecipientEntity> findByUserIdAndIsConfirmedFalseAndExcludedAtIsNullWithNotification(
            @Param("userId") Long userId);

    /**
     * 受信箱に出す受信者行の条件: 本人宛て・未確認・未除外で、<b>親が ACTIVE</b>（CMP-261002-1602 AC1-10: 取り消し・期限切れ・
     * 完了の確認通知は、もう確認できないため「確認必須」として出さない）。全件の判定と表示分の中身で同じ文字列を使う。
     */
    String INBOX_WHERE = " FROM ConfirmableNotificationRecipientEntity r JOIN r.confirmableNotification n"
            + " WHERE r.user.id = :userId AND r.isConfirmed = false AND r.excludedAt IS NULL AND n.status = 'ACTIVE'";

    /** 受信箱に表示する中身。 */
    interface InboxContent {
        Long getId();

        Long getNotificationId();

        String getTitle();

        String getBody();

        String getActionUrl();
    }

    /** 受信箱の 1 段目: 条件に合う受信者行の判定用の行を、親の新しい順に最大 {@code limit} 件返す（CMP-270101-0901）。 */
    @Query("SELECT r.id AS id, n.id AS notificationId, n.priority AS priority, n.deadlineAt AS deadlineAt,"
            + " n.scopeType AS scopeType, n.scopeId AS scopeId, n.createdAt AS createdAt" + INBOX_WHERE
            + " ORDER BY n.createdAt DESC, r.id DESC")
    List<ConfirmableInboxRow> findInboxRows(@Param("userId") Long userId, Limit limit);

    /** 受信箱の 2 段目: 指定した受信者行のうち、いまも条件に合うものの中身（CMP-270101-0901）。 */
    @Query("SELECT r.id AS id, n.id AS notificationId, n.title AS title, n.body AS body, n.actionUrl AS actionUrl"
            + INBOX_WHERE + " AND r.id IN :ids")
    List<InboxContent> findInboxContents(@Param("userId") Long userId, @Param("ids") Collection<Long> ids);

    /**
     * 通知IDに紐づく未確認かつ除外されていない受信者を取得する（リマインドバッチ用）。
     *
     * <p>通知が ACTIVE 状態のものに絞ることで、キャンセル・期限切れ通知への
     * 不要なリマインド送信を防ぐ。</p>
     *
     * @param notificationId 確認通知ID
     * @return リマインド対象受信者リスト
     */
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN FETCH r.confirmableNotification n " +
           "WHERE n.status = 'ACTIVE' AND r.isConfirmed = false AND r.excludedAt IS NULL " +
           "AND n.id = :notificationId")
    List<ConfirmableNotificationRecipientEntity> findActiveUnconfirmedByNotificationId(
            @Param("notificationId") Long notificationId);

    /**
     * 通知IDに対する確認済み受信者数を取得する（確認率計算用）。
     *
     * @param notificationId 確認通知ID
     * @return 確認済み受信者数
     */
    long countByConfirmableNotificationIdAndIsConfirmedTrue(Long notificationId);

    /**
     * 通知IDに対する除外されていない受信者数を取得する（確認率の分母計算用）。
     *
     * @param notificationId 確認通知ID
     * @return 除外されていない受信者数
     */
    long countByConfirmableNotificationIdAndExcludedAtIsNull(Long notificationId);

    /**
     * 通知IDに紐づく受信者のユーザーIDと確認トークンのペアを取得する（メール送信用）。
     *
     * <p>メール送信リスナーが AFTER_COMMIT 後の非同期コンテキストで呼び出すため、
     * Lazy ロードを避けてスカラー値のみを射影する。</p>
     *
     * @param notificationId 確認通知ID
     * @return ユーザーID・confirmToken ペアのリスト（[userId, confirmToken] 形式）
     */
    @Query("SELECT r.user.id, r.confirmToken FROM ConfirmableNotificationRecipientEntity r " +
           "WHERE r.confirmableNotification.id = :notificationId AND r.user IS NOT NULL")
    List<Object[]> findUserIdAndConfirmTokenByNotificationId(
            @Param("notificationId") Long notificationId);

    /**
     * 指定ユーザー自身の確認通知状態を、通知ID集合に対して一括で射影する。
     *
     * <p>通常通知一覧のページ結果に確認状態を補充するために使用する。受信者エンティティを
     * 復元せず、確認通知IDと確認済みフラグだけを返す。{@code userId} を必須条件にして
     * 他ユーザーの確認状態を返さず、確認免除済み受信者も除外する。</p>
     *
     * @param userId 本人ユーザーID
     * @param notificationIds 確認通知ID集合
     * @return {@code [confirmableNotificationId, isConfirmed]} の行
     */
    @Query("SELECT r.confirmableNotification.id, r.isConfirmed FROM ConfirmableNotificationRecipientEntity r " +
           "WHERE r.user.id = :userId AND r.confirmableNotification.id IN :notificationIds " +
           "AND r.excludedAt IS NULL")
    List<Object[]> findConfirmationStatesByUserIdAndNotificationIdIn(
            @Param("userId") Long userId,
            @Param("notificationIds") List<Long> notificationIds);
    /**
     * CMP-260920-1040: チャンク内の候補 user_id のうち、既に受信者行がある user_id を求める
     * （軍議第8版確定稿 §3.4 手順1。再開時の二重防止・AC-23）。
     *
     * @param notificationId 確認通知ID
     * @param userIds        チャンク内の候補 user_id（重複してよい）
     * @return 既に受信者行がある user_id の集合
     */
    @Query("SELECT r.user.id FROM ConfirmableNotificationRecipientEntity r " +
           "WHERE r.confirmableNotification.id = :notificationId AND r.user.id IN :userIds")
    List<Long> findExistingUserIds(
            @Param("notificationId") Long notificationId, @Param("userIds") List<Long> userIds);

    /**
     * CMP-260920-1040: 通知IDとユーザーIDで受信者行を {@code SELECT ... FOR UPDATE} でロックして読む
     * （軍議第8版確定稿 §9.2・§11.1・{@code confirm} 用）。
     *
     * @param notificationId 確認通知ID
     * @param userId         受信者ユーザーID
     * @return ロック済みの受信者（存在しなければ empty）
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r " +
           "WHERE r.confirmableNotification.id = :notificationId AND r.user.id = :userId")
    Optional<ConfirmableNotificationRecipientEntity> findByNotificationIdAndUserIdForUpdate(
            @Param("notificationId") Long notificationId, @Param("userId") Long userId);

    /**
     * CMP-260920-1040: 確認トークンで受信者行を {@code SELECT ... FOR UPDATE} でロックして読む
     * （軍議第8版確定稿 §10.1 confirmByToken 手順3）。
     *
     * <p>この検索自体は「トークンから notification_id を引く」（軍議 §10.1 手順1）用ではない
     * （不変列だけを読む通常の {@link #findByConfirmToken} を使う）。本メソッドは親のロック
     * （手順2）の後に、受信者行を確定させるために呼ぶ。</p>
     *
     * @param confirmToken 確認トークン
     * @return ロック済みの受信者（存在しなければ empty）
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r WHERE r.confirmToken = :confirmToken")
    Optional<ConfirmableNotificationRecipientEntity> findByConfirmTokenForUpdate(
            @Param("confirmToken") String confirmToken);

    /**
     * CMP-260920-1040: 除外されておらず未確認の受信者数を数える（軍議第8版確定稿 §10.1 の
     * 不変条件検証用。試練が AC-63 で使う）。
     *
     * @param notificationId 確認通知ID
     * @return 除外されておらず未確認の受信者数
     */
    long countByConfirmableNotificationIdAndIsConfirmedFalseAndExcludedAtIsNull(Long notificationId);

    /**
     * CMP-260920-1040: リマインド候補（未確認・除外なし・1回目未送信）の受信者行を
     * {@code SELECT ... FOR UPDATE} でロックして読む（軍議第8版確定稿 §9.4 手順1〜2）。
     *
     * <p>候補 user_id リストに対し、ロック取得と同時に条件（未確認・除外なし・1回目未送信）を
     * 満たすものだけを返す。返ってきた行はこのトランザクション内でロック済みであり、確定して
     * よい（条件付き UPDATE と等価）。</p>
     *
     * @param notificationId    確認通知ID
     * @param candidateUserIds  候補の受信者 user_id
     * @return ロック済みかつ条件を満たす受信者行
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r " +
           "WHERE r.confirmableNotification.id = :notificationId AND r.user.id IN :candidateUserIds " +
           "AND r.isConfirmed = false AND r.excludedAt IS NULL AND r.firstReminderSentAt IS NULL")
    List<ConfirmableNotificationRecipientEntity> findFirstReminderCandidatesForUpdate(
            @Param("notificationId") Long notificationId, @Param("candidateUserIds") List<Long> candidateUserIds);

    /**
     * CMP-260920-1040: 2回目リマインド候補（未確認・除外なし・1回目送信済み・2回目未送信）の
     * 受信者行を {@code SELECT ... FOR UPDATE} でロックして読む（軍議第8版確定稿 §9.4）。
     *
     * @param notificationId    確認通知ID
     * @param candidateUserIds  候補の受信者 user_id
     * @return ロック済みかつ条件を満たす受信者行
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ConfirmableNotificationRecipientEntity r " +
           "WHERE r.confirmableNotification.id = :notificationId AND r.user.id IN :candidateUserIds " +
           "AND r.isConfirmed = false AND r.excludedAt IS NULL " +
           "AND r.firstReminderSentAt IS NOT NULL AND r.secondReminderSentAt IS NULL")
    List<ConfirmableNotificationRecipientEntity> findSecondReminderCandidatesForUpdate(
            @Param("notificationId") Long notificationId, @Param("candidateUserIds") List<Long> candidateUserIds);

    /**
     * CMP-260920-1040: ACTIVE な通知の未確認かつ除外されていない受信者の user_id だけを
     * ページングで取得する（軍議第8版確定稿 §9.4。500件ずつバッチ処理するための候補抽出）。
     *
     * @param notificationId 確認通知ID
     * @param pageable       ページング条件（500件想定）
     * @return 対象 user_id
     */
    @Query("SELECT r.user.id FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE n.status = 'ACTIVE' AND n.id = :notificationId " +
           "AND r.isConfirmed = false AND r.excludedAt IS NULL " +
           "ORDER BY r.id ASC")
    List<Long> findActiveUnconfirmedUserIdsByNotificationId(
            @Param("notificationId") Long notificationId, Pageable pageable);

    // -------------------------------------------------------------------------
    // CMP-260920-1040: 受信者一覧のページング（軍議第8版確定稿 §9.5・AC-30・AC-59・AC-60）
    // -------------------------------------------------------------------------

    /**
     * 通知IDで受信者一覧をページングして取得する（ADMIN+ 視点・全件）。
     *
     * @param notificationId 確認通知ID
     * @param pageable        ページング情報
     * @return 受信者ページ（作成日時昇順）
     */
    Page<ConfirmableNotificationRecipientEntity> findByConfirmableNotificationIdOrderByIdAsc(
            Long notificationId, Pageable pageable);

    /**
     * 通知IDで未確認かつ除外されていない受信者一覧をページングして取得する。
     *
     * @param notificationId 確認通知ID
     * @param pageable        ページング情報
     * @return 未確認受信者ページ（作成日時昇順）
     */
    Page<ConfirmableNotificationRecipientEntity> findByConfirmableNotificationIdAndIsConfirmedFalseAndExcludedAtIsNullOrderByIdAsc(
            Long notificationId, Pageable pageable);

    /**
     * 通知IDとユーザーIDで受信者1件を取得する（MEMBER 視点の受信者資格確認用）。
     *
     * @param notificationId 確認通知ID
     * @param userId          ユーザーID
     * @return 受信者（存在しない場合 empty）
     */
    /**
     * 呼び出しユーザーが当通知の（除外されていない）受信者かをロックなしで判定する
     * （CMP-260923-0954 W3b: confirm の拒否経路で FOR UPDATE を取らないための事前判定。
     * エンティティは読み込まない）。
     */
    boolean existsByConfirmableNotificationIdAndUserIdAndExcludedAtIsNull(Long notificationId, Long userId);

    Optional<ConfirmableNotificationRecipientEntity> findByConfirmableNotificationIdAndUserId(
            Long notificationId, Long userId);

    // -------------------------------------------------------------------------
    // CMP-260920-1040是正: 退会者を含む受信者一覧が500化する欠陥の根治（家老の検出・殿の確認）。
    //
    // UserEntity は @SQLRestriction("deleted_at IS NULL") を持つため、受信者の user（LAZY）を
    // 関連経由で読むと、退会者は EntityNotFoundException になり一覧全体が500化する。
    // 以下のネイティブ投影は Hibernate のエンティティ読込を経由しない（@SQLRestriction は
    // エンティティ読込にのみ適用され、素のJOINには影響しない）ため、退会者の行も
    // 「退会している」ことが分かる形（display_name/avatar_url はNULL、deleted_atで判定）で返せる。
    // 個人情報保護のため、投影自体にも表示名・メールは退会者ぶんは含めない（display_nameはNULL）。
    // -------------------------------------------------------------------------

    /** 受信者一覧の投影SELECT列（順序固定）: id, user_id, display_name, avatar_url, user_deleted_at,
     *  is_confirmed, confirmed_at, confirmed_via, excluded_at, created_at。 */
    String RECIPIENT_ROW_SELECT =
            "SELECT r.id, r.user_id, u.display_name, u.avatar_url, u.deleted_at, "
            + "r.is_confirmed, r.confirmed_at, r.confirmed_via, r.excluded_at, r.created_at "
            + "FROM confirmable_notification_recipients r "
            + "LEFT JOIN users u ON u.id = r.user_id ";

    /**
     * 確認通知の受信者一覧を投影で取得する（ADMIN+ 視点・全件・{@code /recipients}）。
     * 退会者は {@code EntityNotFoundException} にならず、行として返る（呼び出し側で withdrawn 判定）。
     *
     * @param notificationId 確認通知ID
     * @return 受信者行の投影（id順）
     */
    @Query(value = RECIPIENT_ROW_SELECT
            + "WHERE r.confirmable_notification_id = :notificationId ORDER BY r.id ASC",
            nativeQuery = true)
    List<Object[]> findRecipientRowsByNotificationId(@Param("notificationId") Long notificationId);

    /**
     * 確認通知の受信者一覧を投影でページングして取得する（ADMIN+ 視点・全件・{@code /recipients/page}）。
     *
     * @param notificationId 確認通知ID
     * @param pageable       ページング情報
     * @return 受信者行の投影ページ（id順）
     */
    @Query(value = RECIPIENT_ROW_SELECT
            + "WHERE r.confirmable_notification_id = :notificationId ORDER BY r.id ASC",
            countQuery = "SELECT COUNT(*) FROM confirmable_notification_recipients r "
                    + "WHERE r.confirmable_notification_id = :notificationId",
            nativeQuery = true)
    Page<Object[]> findRecipientRowsPage(@Param("notificationId") Long notificationId, Pageable pageable);

    /**
     * 確認通知の未確認・非除外の受信者一覧を投影でページングして取得する
     * （MEMBER 視点・{@code unconfirmedOnly=true} の {@code /recipients/page}）。
     *
     * @param notificationId 確認通知ID
     * @param pageable       ページング情報
     * @return 未確認・非除外の受信者行の投影ページ（id順）
     */
    @Query(value = RECIPIENT_ROW_SELECT
            + "WHERE r.confirmable_notification_id = :notificationId "
            + "AND r.is_confirmed = 0 AND r.excluded_at IS NULL ORDER BY r.id ASC",
            countQuery = "SELECT COUNT(*) FROM confirmable_notification_recipients r "
                    + "WHERE r.confirmable_notification_id = :notificationId "
                    + "AND r.is_confirmed = 0 AND r.excluded_at IS NULL",
            nativeQuery = true)
    Page<Object[]> findUnconfirmedRecipientRowsPage(
            @Param("notificationId") Long notificationId, Pageable pageable);

    // -------------------------------------------------------------------------
    // CMP-261002-1602: 「要対応」（F22.1）の材料。本人宛て・親 ACTIVE・未確認・未除外の確認通知。
    //
    // ファサード（dashboard）は CompletableFuture の別スレッドから呼ぶため、エンティティを返さず
    // スカラー投影と COUNT で返す（並行実行の中で LAZY 関連を読まない）。
    // -------------------------------------------------------------------------

    /**
     * 指定スコープ群のうち、本人に親 ACTIVE・未確認・未除外の確認通知があるスコープ ID を返す
     * （個人横断「要対応」の候補投影。所属集合内の候補であり、認可を代替しない）。
     *
     * @param scopeType スコープ種別
     * @param scopeIds  候補スコープ ID（空でないこと）
     * @param userId    本人ユーザー ID
     * @return 該当スコープ ID（重複なし）
     */
    @Query("SELECT DISTINCT n.scopeId FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND r.isConfirmed = false AND r.excludedAt IS NULL " +
           "AND n.status = 'ACTIVE' AND n.scopeType = :scopeType AND n.scopeId IN :scopeIds")
    List<Long> findUnconfirmedScopeIds(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeIds") Collection<Long> scopeIds,
            @Param("userId") Long userId);

    /**
     * スコープ内で本人に宛てた親 ACTIVE・未確認・未除外の確認通知の件数（COUNT）。
     */
    @Query("SELECT COUNT(r) FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND r.isConfirmed = false AND r.excludedAt IS NULL " +
           "AND n.status = 'ACTIVE' AND n.scopeType = :scopeType AND n.scopeId = :scopeId")
    long countUnconfirmedForUserInScope(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("userId") Long userId);

    /**
     * スコープ内で本人に宛てた親 ACTIVE・未確認・未除外の確認通知を、締切の近い順（締切なしは最後）→ id 昇順で
     * 投影する。行は {@code [id, title, priority, deadlineAt, createdAt]}。件数は {@link Pageable} で SQL の LIMIT に効かせる。
     */
    @Query("SELECT n.id, n.title, n.priority, n.deadlineAt, n.createdAt " +
           "FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND r.isConfirmed = false AND r.excludedAt IS NULL " +
           "AND n.status = 'ACTIVE' AND n.scopeType = :scopeType AND n.scopeId = :scopeId " +
           "ORDER BY CASE WHEN n.deadlineAt IS NULL THEN 1 ELSE 0 END, n.deadlineAt ASC, n.id ASC")
    List<Object[]> findUnconfirmedItemsForUserInScope(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("userId") Long userId,
            Pageable pageable);

    /**
     * CMP-261002-1602 AC1-11: 本人が受信者（状態・除外を問わない）になっている、指定スコープの確認通知の親 ID。
     * 脱退時に、ベルの通知の行（{@code source_id=親id}）を消す対象を決めるために使う。
     */
    @Query("SELECT DISTINCT n.id FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND n.scopeType = :scopeType AND n.scopeId = :scopeId")
    List<Long> findNotificationIdsForUserInScope(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("userId") Long userId);

    /**
     * CMP-261002-1602 AC1-11: 本人が未除外の受信者になっている、指定スコープの親 ACTIVE の確認通知の親 ID（昇順）。
     * 脱退時に受信者の行を除外扱いにする対象。昇順はロック順序を決定的にするため。
     */
    @Query("SELECT n.id FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND r.excludedAt IS NULL " +
           "AND n.status = 'ACTIVE' AND n.scopeType = :scopeType AND n.scopeId = :scopeId " +
           "ORDER BY n.id ASC")
    List<Long> findActiveNotificationIdsNotExcludedForUserInScope(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("userId") Long userId);

    /**
     * CMP-261002-1602: 脱退時に、抜けたスコープを含む上位の組織スコープの確認通知のうち、見直す必要があるものの候補を返す
     * （検分 中-1。全履歴ではなく、後始末で何かが変わり得るものだけに絞る）。
     *
     * <p>候補は、本人が受信者で、宛先ターゲットの行を持つ（持たないものは経路の判定が常に偽になる）組織スコープの確認通知のうち、
     * 次の和集合。</p>
     * <ul>
     *   <li>親が ACTIVE で、本人の受信者行が未除外のもの（受信者行を除外する対象になり得る）。</li>
     *   <li>本人宛ての、受信者向けのベルの通知の行（{@code notifications}・{@code source_type}・種別で絞る）が残っているもの
     *       （状態を問わず、行を消す対象になり得る）。</li>
     * </ul>
     * <p>投影は {@code [親ID, 除外対象か(1/0)]}、親 ID の昇順。除外対象かは「親 ACTIVE かつ未除外」。</p>
     *
     * @param scopeIds          上位の組織ID（空にしない）
     * @param userId            脱退した本人
     * @param bellSourceType    ベルの通知の行の {@code source_type}
     * @param bellNotificationTypes 受信者向けのベルの通知の種別
     * @return {@code [親ID, 除外対象か]} の一覧（親 ID 昇順）
     */
    @Query(value = "SELECT n.id, CASE WHEN n.status = 'ACTIVE' AND r.excluded_at IS NULL THEN 1 ELSE 0 END "
            + "FROM confirmable_notification_recipients r "
            + "JOIN confirmable_notifications n ON n.id = r.confirmable_notification_id "
            + "WHERE r.user_id = :userId AND n.scope_type = 'ORGANIZATION' AND n.scope_id IN (:scopeIds) "
            + "  AND EXISTS (SELECT 1 FROM confirmable_notification_targets t "
            + "      WHERE t.confirmable_notification_id = n.id) "
            + "  AND ( (n.status = 'ACTIVE' AND r.excluded_at IS NULL) "
            + "    OR EXISTS (SELECT 1 FROM notifications an WHERE an.source_type = :bellSourceType "
            + "      AND an.source_id = n.id AND an.user_id = :userId "
            + "      AND an.notification_type IN (:bellNotificationTypes)) ) "
            + "ORDER BY n.id ASC",
            nativeQuery = true)
    List<Object[]> findUpperOrganizationLeaveCandidates(
            @Param("scopeIds") Collection<Long> scopeIds,
            @Param("userId") Long userId,
            @Param("bellSourceType") String bellSourceType,
            @Param("bellNotificationTypes") Collection<String> bellNotificationTypes);

    /**
     * CMP-261124-0159: {@link #findActiveNotificationIdsNotExcludedForUserInScope} のうち、受信者行が指定時刻以前に届いたもの
     * （脱退前に届いたもの）だけ。脱退の後始末が遅れて届く間に再加入して届いた通知を除外しないために使う。
     */
    @Query("SELECT n.id FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND r.excludedAt IS NULL AND r.createdAt <= :deliveredUpTo " +
           "AND n.status = 'ACTIVE' AND n.scopeType = :scopeType AND n.scopeId = :scopeId " +
           "ORDER BY n.id ASC")
    List<Long> findActiveNotificationIdsNotExcludedForUserInScopeDeliveredUpTo(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("userId") Long userId,
            @Param("deliveredUpTo") java.time.LocalDateTime deliveredUpTo);

    /**
     * CMP-261124-0159: {@link #findNotificationIdsForUserInScope} のうち、受信者行が指定時刻以前に届いたものだけ。
     */
    @Query("SELECT DISTINCT n.id FROM ConfirmableNotificationRecipientEntity r " +
           "JOIN r.confirmableNotification n " +
           "WHERE r.user.id = :userId AND r.createdAt <= :deliveredUpTo " +
           "AND n.scopeType = :scopeType AND n.scopeId = :scopeId")
    List<Long> findNotificationIdsForUserInScopeDeliveredUpTo(
            @Param("scopeType") ScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("userId") Long userId,
            @Param("deliveredUpTo") java.time.LocalDateTime deliveredUpTo);
}
