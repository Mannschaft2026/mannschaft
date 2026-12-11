package com.mannschaft.app.notification.repository;

import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 通知リポジトリ。
 */
public interface NotificationRepository extends JpaRepository<NotificationEntity, Long> {

    /**
     * ユーザーの通知一覧をページング取得する（作成日時降順）。
     */
    Page<NotificationEntity> findByUserIdOrderByCreatedAtDesc(Long userId, Pageable pageable);

    /**
     * ユーザーの通知一覧を既読状態で絞り込んでページング取得する。
     */
    Page<NotificationEntity> findByUserIdAndIsReadOrderByCreatedAtDesc(
            Long userId, Boolean isRead, Pageable pageable);

    /**
     * ユーザーの未読通知一覧をページング取得する。
     */
    Page<NotificationEntity> findByUserIdAndIsReadFalseOrderByCreatedAtDesc(Long userId, Pageable pageable);

    /**
     * IDとユーザーIDで通知を取得する。
     */
    Optional<NotificationEntity> findByIdAndUserId(Long id, Long userId);

    /**
     * ユーザーの未読通知件数を取得する。
     */
    long countByUserIdAndIsReadFalse(Long userId);

    /**
     * ユーザーの通知一覧から、指定のスコープ種別（閉鎖中の範囲外）を除いてページング取得する（陣 A3-5b）。
     * 同時刻の行でページ境界が揺れないよう、一意な二次キー id で並びを確定させる（CMP-261021-0661）。
     */
    Page<NotificationEntity> findByUserIdAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
            Long userId, Collection<NotificationScopeType> excludedScopeTypes, Pageable pageable);

    /**
     * 既読状態で絞り込み、指定のスコープ種別（閉鎖中の範囲外）を除いてページング取得する（陣 A3-5b）。
     * 同時刻の行でページ境界が揺れないよう、一意な二次キー id で並びを確定させる（CMP-261021-0661）。
     */
    Page<NotificationEntity> findByUserIdAndIsReadAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
            Long userId, Boolean isRead, Collection<NotificationScopeType> excludedScopeTypes, Pageable pageable);

    /**
     * 指定のスコープ種別（閉鎖中の範囲外）を除いた未読件数（陣 A3-5b）。
     */
    long countByUserIdAndIsReadFalseAndScopeTypeNotIn(Long userId, Collection<NotificationScopeType> excludedScopeTypes);

    // ─── CMP-261124-0159 PR-N: 送り元が非公開チームの通知の読み出し時の除外（F00 §20.3.1・AC-0159-39） ───
    //
    // 除外するチーム ID（excludedTeamIds）は呼び出し側が共通の門（ScopeContentAccessGate#findTeamIdsBeyondContentCap）で
    // 1 回の一括判定から求めて渡す（通知の件数・チーム数に比例して問い合わせを増やさない）。空のときは従来のクエリを使うこと
    // （空の IN を渡さない）。行は削除しない（K-4。読み出し時の除外だけ）。

    /**
     * 本人宛ての通知の送り元チーム ID（{@code scope_type = 'TEAM'}）を重複なしで返す（読み出し時の除外判定の候補）。
     */
    @Query("SELECT DISTINCT n.scopeId FROM NotificationEntity n WHERE n.userId = :userId"
            + " AND n.scopeType = com.mannschaft.app.notification.NotificationScopeType.TEAM AND n.scopeId IS NOT NULL")
    List<Long> findDistinctTeamScopeIdsByUserId(@Param("userId") Long userId);

    /**
     * 指定チーム（親チーム上限を越えるチーム）から送られた通知を除いて、本人の通知をページング取得する。
     * {@code isRead} が null なら既読・未読の両方。並びは作成日時降順・id 降順（ページ境界を確定させる）。
     */
    @Query(value = "SELECT n FROM NotificationEntity n WHERE n.userId = :userId"
            + " AND (:isRead IS NULL OR n.isRead = :isRead)"
            + " AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)"
            + " ORDER BY n.createdAt DESC, n.id DESC",
            countQuery = "SELECT COUNT(n) FROM NotificationEntity n WHERE n.userId = :userId"
                    + " AND (:isRead IS NULL OR n.isRead = :isRead)"
                    + " AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)")
    Page<NotificationEntity> findVisibleByUserIdExcludingTeams(
            @Param("userId") Long userId, @Param("isRead") Boolean isRead,
            @Param("excludedTeamIds") Collection<Long> excludedTeamIds, Pageable pageable);

    /**
     * {@link #findVisibleByUserIdExcludingTeams} に、閉鎖中の範囲外スコープ種別（陣 A3-5b）の除外を重ねた版。
     */
    @Query(value = "SELECT n FROM NotificationEntity n WHERE n.userId = :userId"
            + " AND (:isRead IS NULL OR n.isRead = :isRead)"
            + " AND n.scopeType NOT IN :excludedScopeTypes"
            + " AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)"
            + " ORDER BY n.createdAt DESC, n.id DESC",
            countQuery = "SELECT COUNT(n) FROM NotificationEntity n WHERE n.userId = :userId"
                    + " AND (:isRead IS NULL OR n.isRead = :isRead)"
                    + " AND n.scopeType NOT IN :excludedScopeTypes"
                    + " AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)")
    Page<NotificationEntity> findVisibleByUserIdExcludingTeamsAndScopeTypes(
            @Param("userId") Long userId, @Param("isRead") Boolean isRead,
            @Param("excludedScopeTypes") Collection<NotificationScopeType> excludedScopeTypes,
            @Param("excludedTeamIds") Collection<Long> excludedTeamIds, Pageable pageable);

    /**
     * 指定チームから送られた通知を除いた件数。{@code isRead} が null なら総件数、false なら未読件数。
     */
    @Query("SELECT COUNT(n) FROM NotificationEntity n WHERE n.userId = :userId"
            + " AND (:isRead IS NULL OR n.isRead = :isRead)"
            + " AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)")
    long countVisibleByUserIdExcludingTeams(
            @Param("userId") Long userId, @Param("isRead") Boolean isRead,
            @Param("excludedTeamIds") Collection<Long> excludedTeamIds);

    /**
     * {@link #countVisibleByUserIdExcludingTeams} に閉鎖中の範囲外スコープ種別の除外を重ねた版。
     */
    @Query("SELECT COUNT(n) FROM NotificationEntity n WHERE n.userId = :userId"
            + " AND (:isRead IS NULL OR n.isRead = :isRead)"
            + " AND n.scopeType NOT IN :excludedScopeTypes"
            + " AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)")
    long countVisibleByUserIdExcludingTeamsAndScopeTypes(
            @Param("userId") Long userId, @Param("isRead") Boolean isRead,
            @Param("excludedScopeTypes") Collection<NotificationScopeType> excludedScopeTypes,
            @Param("excludedTeamIds") Collection<Long> excludedTeamIds);

    /**
     * 指定チームから送られた通知を除いて、本人の未読通知を全て既読にする（一覧から外したものを書き換えない）。
     * {@code read_at} は {@code UTC_TIMESTAMP()} で書く（{@link #markAllAsReadByUserIdExcludingScopeTypeNames} と同じ理由）。
     */
    @Modifying
    @Query(value = "UPDATE notifications SET is_read = 1, read_at = UTC_TIMESTAMP() "
            + "WHERE user_id = :userId AND is_read = 0 "
            + "AND (scope_type <> 'TEAM' OR scope_id IS NULL OR scope_id NOT IN (:excludedTeamIds))", nativeQuery = true)
    int markAllAsReadByUserIdExcludingTeams(@Param("userId") Long userId,
                                            @Param("excludedTeamIds") Collection<Long> excludedTeamIds);

    /**
     * {@link #markAllAsReadByUserIdExcludingTeams} に閉鎖中の範囲外スコープ種別（格納値）の除外を重ねた版。
     */
    @Modifying
    @Query(value = "UPDATE notifications SET is_read = 1, read_at = UTC_TIMESTAMP() "
            + "WHERE user_id = :userId AND is_read = 0 AND scope_type NOT IN (:excluded) "
            + "AND (scope_type <> 'TEAM' OR scope_id IS NULL OR scope_id NOT IN (:excludedTeamIds))", nativeQuery = true)
    int markAllAsReadByUserIdExcludingTeamsAndScopeTypeNames(
            @Param("userId") Long userId, @Param("excluded") Collection<String> excludedScopeTypes,
            @Param("excludedTeamIds") Collection<Long> excludedTeamIds);

    /**
     * {@link #findInboxByUserIdOrderByPriorityThenCreatedAtDesc} から、指定チーム（親チーム上限を越えるチーム）から
     * 送られた通知を除いた版（統合インボックスの NOTIFICATION ソース。並びは同一）。
     */
    @Query("""
            SELECT n FROM NotificationEntity n
            WHERE n.userId = :userId AND n.notificationType <> :excludedType
              AND (n.scopeType <> com.mannschaft.app.notification.NotificationScopeType.TEAM OR n.scopeId IS NULL OR n.scopeId NOT IN :excludedTeamIds)
            ORDER BY
              CASE n.priority
                WHEN com.mannschaft.app.notification.NotificationPriority.URGENT THEN 0
                WHEN com.mannschaft.app.notification.NotificationPriority.HIGH THEN 1
                WHEN com.mannschaft.app.notification.NotificationPriority.LOW THEN 3
                ELSE 2
              END ASC,
              n.createdAt DESC
            """)
    List<NotificationEntity> findInboxByUserIdExcludingTeamsOrderByPriorityThenCreatedAtDesc(
            @Param("userId") Long userId, @Param("excludedType") String excludedType,
            @Param("excludedTeamIds") Collection<Long> excludedTeamIds, Pageable pageable);

    /**
     * ユーザーの全通知件数を取得する。
     */
    long countByUserId(Long userId);

    /**
     * ユーザーの未読通知を全て既読にする。
     */
    @Modifying
    @Query("UPDATE NotificationEntity n SET n.isRead = true, n.readAt = CURRENT_TIMESTAMP WHERE n.userId = :userId AND n.isRead = false")
    int markAllAsReadByUserId(@Param("userId") Long userId);

    /**
     * 指定のスコープ種別（閉鎖中の範囲外）を除いて、ユーザーの未読通知を全て既読にする（陣 A3-5b）。
     *
     * <p>{@code read_at} は {@code UTC_TIMESTAMP()} で書く（{@link #markAllAsReadByUserIdExcludingScopeTypeNames}）。
     * スコープ種別は {@code @Enumerated(EnumType.STRING)} の格納値（定数名）へ変換して渡す。</p>
     *
     * @param userId   ユーザー ID
     * @param excluded 除外するスコープ種別（呼び出し元が空でないことを保証する）
     * @return 既読にした件数
     */
    default int markAllAsReadByUserIdExcludingScopeTypes(Long userId, Collection<NotificationScopeType> excluded) {
        return markAllAsReadByUserIdExcludingScopeTypeNames(
                userId, excluded.stream().map(NotificationScopeType::name).toList());
    }

    /**
     * {@link #markAllAsReadByUserIdExcludingScopeTypes} の実体（ネイティブ UPDATE）。
     *
     * <p><b>{@code UTC_TIMESTAMP()} を使う理由</b>（CMP-260909-1446）: 本アプリは
     * {@code hibernate.jdbc.time_zone: UTC} により Entity の {@code read_at}
     * （{@link NotificationEntity#markAsRead()} の {@code LocalDateTime.now()}）を UTC 壁時計で格納する。
     * {@code CURRENT_TIMESTAMP} は接続セッションのタイムゾーン依存で基準が食い違うため、
     * タイムゾーン設定に依らず UTC 壁時計を返す {@code UTC_TIMESTAMP()} で書く。</p>
     *
     * @param userId              ユーザー ID
     * @param excludedScopeTypes  除外するスコープ種別の格納値（空であってはならない）
     * @return 既読にした件数
     */
    @Modifying
    @Query(value = "UPDATE notifications SET is_read = 1, read_at = UTC_TIMESTAMP() "
            + "WHERE user_id = :userId AND is_read = 0 AND scope_type NOT IN (:excluded)", nativeQuery = true)
    int markAllAsReadByUserIdExcludingScopeTypeNames(@Param("userId") Long userId,
                                                     @Param("excluded") Collection<String> excludedScopeTypes);

    /**
     * 本人宛ての、指定ソース（種別・ID）かつ指定の通知種別の未読通知を既読にする（CMP-261002-1602 AC1-3）。
     *
     * <p>確認通知を確認したとき、配信・リマインドで本人に作られた通知の行（同じソースキー）を
     * まとめて既読にし、インボックスのカードが未読のまま残らないようにする。既読の行は触らない（read_at を保つ）。</p>
     *
     * @return 既読にした件数
     */
    @Modifying
    @Query("UPDATE NotificationEntity n SET n.isRead = true, n.readAt = function('UTC_TIMESTAMP')"
            + " WHERE n.userId = :userId AND n.sourceType = :sourceType AND n.sourceId = :sourceId"
            + " AND n.notificationType IN :notificationTypes AND n.isRead = false")
    int markAsReadByUserIdAndSource(
            @Param("userId") Long userId,
            @Param("sourceType") String sourceType,
            @Param("sourceId") Long sourceId,
            @Param("notificationTypes") Collection<String> notificationTypes);

    /**
     * 全ユーザー分の、指定ソース（種別・ID）かつ指定の通知種別の未読通知を既読にする（CMP-261002-1602 マスター裁定）。
     *
     * <p>確認通知が取り消し（CANCELLED）・期限切れ（EXPIRED）になったとき、配信・リマインドで全受信者に作られた
     * 通知の行をまとめて既読にし、もう確認できない通知のカードがインボックスに未読のまま残らないようにする。
     * 既読の行は触らない（read_at を保つ）。</p>
     *
     * <p>{@code idx_notifications_source (source_type, source_id)} で 1 つの確認通知の行だけに絞った 1 文で足りる
     * （行数は受信者数 × 受信者向け種別の数で頭打ち。チャンクに分けても同じトランザクションの中ではロック量は減らない）。</p>
     *
     * @return 既読にした件数
     */
    @Modifying
    @Query("UPDATE NotificationEntity n SET n.isRead = true, n.readAt = function('UTC_TIMESTAMP')"
            + " WHERE n.sourceType = :sourceType AND n.sourceId = :sourceId"
            + " AND n.notificationType IN :notificationTypes AND n.isRead = false")
    int markAsReadBySource(
            @Param("sourceType") String sourceType,
            @Param("sourceId") Long sourceId,
            @Param("notificationTypes") Collection<String> notificationTypes);

    /**
     * 全ユーザーの未読通知件数を取得する（管理者統計用）。
     */
    long countByIsReadFalse();

    /**
     * ソースタイプとソースIDで通知件数を取得する。
     */
    long countBySourceTypeAndSourceId(String sourceType, Long sourceId);

    /**
     * スコープタイプとスコープIDで通知一覧をページング取得する（フレンド通知一覧用）。
     *
     * <p><b>scopeType は必ず {@link NotificationScopeType} で受けること。</b>
     * {@code NotificationEntity#scopeType} は {@code @Enumerated(EnumType.STRING)} の enum 属性であり、
     * 派生クエリのバインド型はエンティティ属性側で決まる。{@code String} で宣言すると
     * Hibernate のパラメータ束縛時に
     * {@code InvalidDataAccessApiUsageException: Argument [...] of type [java.lang.String] did not match
     * parameter type [NotificationScopeType]} となり、実行時に必ず 500 になる（列名が同じ VARCHAR でも通らない）。</p>
     */
    Page<NotificationEntity> findByScopeTypeAndScopeIdOrderByCreatedAtDesc(
            NotificationScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープタイプとスコープIDで未読フィルタ付き通知一覧をページング取得する。
     *
     * <p>scopeType を enum で受ける理由は
     * {@link #findByScopeTypeAndScopeIdOrderByCreatedAtDesc} の javadoc を参照。</p>
     */
    Page<NotificationEntity> findByScopeTypeAndScopeIdAndIsReadOrderByCreatedAtDesc(
            NotificationScopeType scopeType, Long scopeId, Boolean isRead, Pageable pageable);

    /**
     * 組織に紐づく通知一覧を取得する（テナント絞り込み用）。
     *
     * @param organizationId 組織ID
     * @param userId         ユーザーID
     * @return 通知エンティティのリスト
     */
    List<NotificationEntity> findByOrganizationIdAndUserId(Long organizationId, Long userId);

    /**
     * 組織の通知数を返す（シャーディングキー確認用）。
     *
     * @param organizationId 組織ID
     * @return 通知件数
     */
    long countByOrganizationId(Long organizationId);

    /**
     * F15.3: 指定ユーザーの通知を scope_type + scope_id 集合で絞り込んでページング取得する。
     *
     * <p>マイスコープフォルダによるフィルタリングに使用する（設計書 §5.2.4）。
     * scope_id IN (...) と scope_type 完全一致の AND 条件。</p>
     *
     * <p>scopeType を enum で受ける理由は
     * {@link #findByScopeTypeAndScopeIdOrderByCreatedAtDesc} の javadoc を参照。</p>
     *
     * @param userId    ユーザーID
     * @param scopeType スコープタイプ（{@code TEAM} / {@code ORGANIZATION}）
     * @param scopeIds  scope_id 集合（フォルダ内のチーム/組織 ID）
     * @param pageable  ページング
     * @return 通知ページ
     */
    Page<NotificationEntity> findByUserIdAndScopeTypeAndScopeIdInOrderByCreatedAtDesc(
            Long userId, NotificationScopeType scopeType, List<Long> scopeIds, Pageable pageable);

    /**
     * 指定ユーザーのフォルダ内通知を既読状態でも絞り込んでページング取得する。
     */
    Page<NotificationEntity> findByUserIdAndScopeTypeAndScopeIdInAndIsReadOrderByCreatedAtDesc(
            Long userId, NotificationScopeType scopeType, List<Long> scopeIds, Boolean isRead, Pageable pageable);

    /**
     * 指定ユーザー向けに、同一の notification_type / source_type / source_id の通知が
     * 指定時刻以降に既に作成されているか判定する（F04.3 期限リマインダー重複送信防止用）。
     *
     * <p>TODO_OVERDUE の毎朝1回配信を実現するため、当日の 00:00 以降に既に
     * 同一 TODO へ同種通知を送っていればスキップする、といった用途を想定する。</p>
     *
     * @param userId           送信先ユーザー ID
     * @param notificationType 通知種別
     * @param sourceType       ソース種別（例: "TODO"）
     * @param sourceId         ソース ID
     * @param since            判定起点時刻（これ以降に作成された通知を対象）
     * @return 既に送信済みであれば true
     */
    boolean existsByUserIdAndNotificationTypeAndSourceTypeAndSourceIdAndCreatedAtGreaterThanEqual(
            Long userId, String notificationType, String sourceType, Long sourceId, LocalDateTime since);

    /**
     * F04.11 Phase3 ②：指定種別を除外したユーザーの通知一覧をページング取得する（作成日時降順）。
     *
     * <p>統合インボックスの NOTIFICATION アダプタが、スヌーズ復帰 push 自身
     * （{@code notification_type = 'INBOX_SNOOZE_REVIVAL'}）を受信箱へ再度流入させない
     * （＝自己増殖を防ぐ）ために使用する。復帰 push はベル/通知一覧には出るが、
     * インボックス受信箱には元のスヌーズ項目が戻るのみとする
     * （設計書 03_business_logic.md §5）。</p>
     *
     * @param userId            ユーザー ID
     * @param excludedType      除外する通知種別（{@code INBOX_SNOOZE_REVIVAL}）
     * @param pageable          ページング
     * @return 除外後の通知ページ
     */
    Page<NotificationEntity> findByUserIdAndNotificationTypeNotOrderByCreatedAtDesc(
            Long userId, String excludedType, Pageable pageable);

    /**
     * F04.11 Phase3 ③：指定種別を除外したユーザーの通知一覧を
     * <b>InboxPriority 相当の優先度順（URGENT→HIGH→NORMAL→LOW）→ 作成日時降順</b>でページング取得する。
     *
     * <p>統合インボックスの NOTIFICATION アダプタが「境界付きウィンドウページング」（Phase3 ③）で
     * 取りこぼしを根絶するために使用する。{@code findByUserIdAndNotificationTypeNotOrderByCreatedAtDesc}
     * は created_at 降順のみのため、「古いが高 priority の通知」が window 外へ脱落しうる（後ページ送りでも
     * page0 で欠落する）。本クエリは取得順を集約サービスのグローバル全順序（priority 第一）に一致させ、
     * 自ソース内のグローバル上位 window 件を漏れなく返す。</p>
     *
     * <p><b>ORDER BY の写像</b>: {@code InboxPriorityNormalizer.mapNotification} と完全一致させる。
     * URGENT=0 / HIGH=1 / LOW=3 / それ以外（NORMAL 等の未知値含む）=2（NORMAL 相当）。
     * これは {@code InboxPriority} の ordinal（URGENT=0, HIGH=1, NORMAL=2, LOW=3）と一致する。
     * 同一 priority 内は created_at 降順（新着優先）。</p>
     *
     * <p>既存の {@code findByUserIdAndNotificationTypeNotOrderByCreatedAtDesc} は他用途（保留中一覧等）が
     * 使用しうるため温存し、本メソッドを新設する（CLAUDE.md 根治原則・既存非破壊）。</p>
     *
     * @param userId       ユーザー ID
     * @param excludedType 除外する通知種別（{@code INBOX_SNOOZE_REVIVAL}）
     * @param pageable     ページング
     * @return 優先度第一順（priority 降順 → created_at 降順）の有界通知一覧。総件数COUNTは発行しない。
     */
    @Query("""
            SELECT n FROM NotificationEntity n
            WHERE n.userId = :userId AND n.notificationType <> :excludedType
            ORDER BY
              CASE n.priority
                WHEN com.mannschaft.app.notification.NotificationPriority.URGENT THEN 0
                WHEN com.mannschaft.app.notification.NotificationPriority.HIGH THEN 1
                WHEN com.mannschaft.app.notification.NotificationPriority.LOW THEN 3
                ELSE 2
              END ASC,
              n.createdAt DESC
            """)
    List<NotificationEntity> findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
            @Param("userId") Long userId, @Param("excludedType") String excludedType, Pageable pageable);

    /**
     * 指定ユーザーの通知本体を全件削除する（クロスドメインFK撤廃キャンペーン 第二陣E）。
     *
     * <p>{@code NotificationAnonymizationEventListener#handleUserAnonymized} が退会受付直後
     * （{@code UserAnonymizedEvent} 即時匿名化）に呼び出し、users 本体削除より前に
     * 通知本体（title / body ＝宛先ユーザー向けの個人の内容＝PII）を先行削除する安全弁メソッド。
     * これにより V100.001 で撤廃する {@code fk_notifications_user}（ON DELETE CASCADE）が冗長になる。</p>
     *
     * <p>{@code NotificationEntity} は {@code @SQLRestriction} を持たず（論理削除カラム deleted_at なし）、
     * 派生 delete クエリでも消し残しは発生しないため通常の派生 delete を用いる。</p>
     *
     * @param userId 退会ユーザーID
     * @return 削除された行数
     */
    int deleteByUserId(Long userId);

    /**
     * 本人宛ての、指定ソース種別・ソース ID 群・通知種別の通知の行を物理削除する（CMP-261002-1602 AC1-11）。
     *
     * <p>チーム・組織を脱退した人に、そのスコープの確認通知のベルの行を見せないために使う。
     * {@code NotificationEntity} は論理削除カラムを持たないため、利用者から消す手段は物理削除
     * （{@link #deleteByUserId} と同じ扱い）。</p>
     *
     * @return 削除した件数
     */
    @Modifying
    @Query("DELETE FROM NotificationEntity n WHERE n.userId = :userId AND n.sourceType = :sourceType"
            + " AND n.sourceId IN :sourceIds AND n.notificationType IN :notificationTypes")
    int deleteByUserIdAndSource(
            @Param("userId") Long userId,
            @Param("sourceType") String sourceType,
            @Param("sourceIds") Collection<Long> sourceIds,
            @Param("notificationTypes") Collection<String> notificationTypes);
}
