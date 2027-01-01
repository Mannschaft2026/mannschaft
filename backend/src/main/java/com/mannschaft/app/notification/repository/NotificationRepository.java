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
     * 読み出し時の親チーム上限（CMP-261124-0159 PR-N・F00 §20.3.1・AC-0159-39）。本人宛ての通知を読む全クエリ
     * （一覧・件数・個別取得・全件既読・フォルダ・統合インボックス・個人ダッシュボード）の WHERE に、取得する行そのものへ掛ける。
     *
     * <p>送り元が非公開チーム（{@code teams.visibility = 'MEMBERS_AND_ABOVE'}。論理削除済みのチームも公開範囲どおり）の
     * 通知は、受信者が今そのチームの正式メンバー以上であるときだけ返す: 在籍中（{@code left_at}・{@code archived_at} が NULL）で、
     * 明示の ADMIN / DEPUTY_ADMIN ロールを持つか、在籍が {@code role_kind = 'MEMBER'} で明示の GUEST ロールを持たないこと。
     * 受信者行（通知の行）は今も在籍していることを示さないため、SYSTEM_ADMIN の免除はしない（区分 (b)。PR-SA・TODO・投稿と同じ）。
     * 公開側のチーム・TEAM 以外のスコープの通知は従来どおり。判定を取得と同じ 1 本の SQL に入れるため、一覧・件数で別の
     * スナップショットにならず、追加の問い合わせも無い（通知の件数・チーム数に比例しない）。行は削除しない（K-4）。
     * 共通の門の判定（{@code ScopeContentAccessGate#isBeyondTeamContentCap}）と結果が一致し、明示の GUEST だけさらに外すことは
     * {@code NotificationTeamContentCapIT} が固定する。</p>
     */
    String TEAM_CONTENT_CAP = " AND (n.scope_type <> 'TEAM' OR n.scope_id IS NULL"
            + " OR NOT EXISTS (SELECT 1 FROM teams ct WHERE ct.id = n.scope_id AND ct.visibility = 'MEMBERS_AND_ABOVE')"
            + " OR EXISTS (SELECT 1 FROM memberships cm WHERE cm.user_id = n.user_id AND cm.scope_type = 'TEAM'"
            + " AND cm.scope_id = n.scope_id AND cm.left_at IS NULL AND cm.archived_at IS NULL"
            + " AND (EXISTS (SELECT 1 FROM user_roles ca JOIN roles cr ON cr.id = ca.role_id"
            + " WHERE ca.user_id = n.user_id AND ca.team_id = n.scope_id AND ca.organization_id IS NULL"
            + " AND cr.name IN ('ADMIN', 'DEPUTY_ADMIN'))"
            + " OR (cm.role_kind = 'MEMBER' AND NOT EXISTS (SELECT 1 FROM user_roles cg JOIN roles gr ON gr.id = cg.role_id"
            + " WHERE cg.user_id = n.user_id AND cg.team_id = n.scope_id AND gr.name = 'GUEST')))))";

    /**
     * スヌーズ中の通知を外す述語（CMP-261231-2120）。通知一覧・未読と全体の件数・フォルダ別・ホームの通知欄・「すべて既読」の
     * WHERE に掛ける（本文の取得と countQuery の両方）。
     *
     * <p>スヌーズの正本は受信箱（F04.11）の {@code inbox_item_states} だけで、通知一覧と受信箱のどちらから操作しても同じ行になる
     * （{@code notifications.snoozed_until} は使わない旧列）。他ドメインの表を読むのは、{@link #TEAM_CONTENT_CAP} と同じく
     * 判定を取得と同じ 1 本の SQL に入れるため: 先に ID を集めて渡す形では、一覧・総件数・ベルの件数が別のスナップショットになり、
     * スヌーズの数だけ IN 句が伸びる。読み取りだけで、書き込みは受信箱の Service が行う。</p>
     *
     * <p>{@code snoozed_until} は UTC の壁時計で格納される（{@code hibernate.jdbc.time_zone: UTC}）ので、JST の
     * {@code LocalDateTime.now()} は束縛せず {@code UTC_TIMESTAMP(6)}（列と同じ精度）と比べる。保管（{@code archived_at}）は見ない。</p>
     *
     * <p><b>付けない読み手</b>: 個別取得（{@link #findByIdAndUserId}）、受信箱の取得（隠すと「スヌーズ中」タブから消える）、
     * 個人データの出力（{@link #findAllByUserIdForExport}）、管理者統計。</p>
     */
    String NOT_SNOOZED = " AND NOT EXISTS (SELECT 1 FROM inbox_item_states sz WHERE sz.user_id = n.user_id"
            + " AND sz.source_type = 'NOTIFICATION' AND sz.source_id = n.id"
            + " AND sz.snoozed_until > UTC_TIMESTAMP(6))";

    /**
     * 本人宛ての通知を全件返す（個人データの出力専用。CMP-261231-2120）。
     *
     * <p>{@link #findByUserIdOrderByCreatedAtDesc} と違い、スヌーズ中の通知も含める（画面から一時的に隠しているだけで、
     * 本人のデータであることは変わらない）。親チーム上限は従来どおり掛ける。</p>
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId" + TEAM_CONTENT_CAP
            + " ORDER BY n.created_at DESC, n.id DESC", nativeQuery = true)
    List<NotificationEntity> findAllByUserIdForExport(@Param("userId") Long userId);

    /**
     * 本人宛ての既読の通知を未読へ戻す（スヌーズした通知が、時刻が来たとき未読で戻るようにする。CMP-261231-2120）。
     *
     * @return 未読へ戻した件数（既に未読・他人宛・不在なら 0）
     */
    @Modifying
    @Query("UPDATE NotificationEntity n SET n.isRead = false, n.readAt = NULL"
            + " WHERE n.id = :id AND n.userId = :userId AND n.isRead = true")
    int markAsUnreadByIdAndUserId(@Param("id") Long id, @Param("userId") Long userId);

    /** 本人宛ての指定した通知のうち、指定した種別のものの ID（スヌーズの知らせ役を選ぶ。CMP-261231-2120）。 */
    @Query("SELECT n.id FROM NotificationEntity n WHERE n.userId = :userId AND n.id IN :ids"
            + " AND n.notificationType IN :types")
    List<Long> findIdsByUserIdAndIdInAndNotificationTypeIn(@Param("userId") Long userId,
            @Param("ids") Collection<Long> ids, @Param("types") Collection<String> types);

    /**
     * ユーザーの通知一覧をページング取得する（作成日時降順）。
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId" + TEAM_CONTENT_CAP + NOT_SNOOZED
            + " ORDER BY n.created_at DESC, n.id DESC",
            countQuery = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId" + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    Page<NotificationEntity> findByUserIdOrderByCreatedAtDesc(@Param("userId") Long userId, Pageable pageable);

    /**
     * ユーザーの通知一覧を既読状態で絞り込んでページング取得する。
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId AND n.is_read = :isRead"
            + TEAM_CONTENT_CAP + NOT_SNOOZED + " ORDER BY n.created_at DESC, n.id DESC",
            countQuery = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId AND n.is_read = :isRead"
                    + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    Page<NotificationEntity> findByUserIdAndIsReadOrderByCreatedAtDesc(
            @Param("userId") Long userId, @Param("isRead") Boolean isRead, Pageable pageable);

    /**
     * ユーザーの未読通知一覧をページング取得する。
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId AND n.is_read = 0" + TEAM_CONTENT_CAP + NOT_SNOOZED
            + " ORDER BY n.created_at DESC, n.id DESC",
            countQuery = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId AND n.is_read = 0"
                    + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    Page<NotificationEntity> findByUserIdAndIsReadFalseOrderByCreatedAtDesc(@Param("userId") Long userId, Pageable pageable);

    /**
     * IDとユーザーIDで通知を取得する。
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.id = :id AND n.user_id = :userId" + TEAM_CONTENT_CAP,
            nativeQuery = true)
    Optional<NotificationEntity> findByIdAndUserId(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * ユーザーの未読通知件数を取得する。
     */
    @Query(value = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId AND n.is_read = 0" + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    long countByUserIdAndIsReadFalse(@Param("userId") Long userId);

    /**
     * ユーザーの通知一覧から、指定のスコープ種別（閉鎖中の範囲外）を除いてページング取得する（陣 A3-5b）。
     * 同時刻の行でページ境界が揺れないよう、一意な二次キー id で並びを確定させる（CMP-261021-0661）。
     */
    default Page<NotificationEntity> findByUserIdAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
            Long userId, Collection<NotificationScopeType> excludedScopeTypes, Pageable pageable) {
        return findVisibleExcludingScopeTypeNames(userId, null, names(excludedScopeTypes), pageable);
    }

    /**
     * 既読状態で絞り込み、指定のスコープ種別（閉鎖中の範囲外）を除いてページング取得する（陣 A3-5b）。
     * 同時刻の行でページ境界が揺れないよう、一意な二次キー id で並びを確定させる（CMP-261021-0661）。
     */
    default Page<NotificationEntity> findByUserIdAndIsReadAndScopeTypeNotInOrderByCreatedAtDescIdDesc(
            Long userId, Boolean isRead, Collection<NotificationScopeType> excludedScopeTypes, Pageable pageable) {
        return findVisibleExcludingScopeTypeNames(userId, isRead, names(excludedScopeTypes), pageable);
    }

    /**
     * 閉鎖中の範囲外スコープ種別（格納値）を除いた本人に見える通知のページ（{@code isRead} が null なら既読・未読の両方。
     * 親チーム上限は {@link #TEAM_CONTENT_CAP}）。
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId"
            + " AND (:isRead IS NULL OR n.is_read = :isRead) AND n.scope_type NOT IN (:excluded)" + TEAM_CONTENT_CAP + NOT_SNOOZED
            + " ORDER BY n.created_at DESC, n.id DESC",
            countQuery = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId"
                    + " AND (:isRead IS NULL OR n.is_read = :isRead) AND n.scope_type NOT IN (:excluded)"
                    + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    Page<NotificationEntity> findVisibleExcludingScopeTypeNames(
            @Param("userId") Long userId, @Param("isRead") Boolean isRead,
            @Param("excluded") Collection<String> excludedScopeTypes, Pageable pageable);

    /**
     * 指定のスコープ種別（閉鎖中の範囲外）を除いた未読件数（陣 A3-5b）。
     */
    default long countByUserIdAndIsReadFalseAndScopeTypeNotIn(
            Long userId, Collection<NotificationScopeType> excludedScopeTypes) {
        return countUnreadExcludingScopeTypeNames(userId, names(excludedScopeTypes));
    }

    /** {@link #countByUserIdAndIsReadFalseAndScopeTypeNotIn} の実体（ネイティブ。親チーム上限つき）。 */
    @Query(value = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId AND n.is_read = 0"
            + " AND n.scope_type NOT IN (:excluded)" + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    long countUnreadExcludingScopeTypeNames(
            @Param("userId") Long userId, @Param("excluded") Collection<String> excludedScopeTypes);

    /** スコープ種別の格納値（{@code @Enumerated(EnumType.STRING)} の定数名）。 */
    private static List<String> names(Collection<NotificationScopeType> scopeTypes) {
        return scopeTypes.stream().map(NotificationScopeType::name).toList();
    }

    /**
     * ユーザーの全通知件数を取得する。
     */
    @Query(value = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId" + TEAM_CONTENT_CAP + NOT_SNOOZED, nativeQuery = true)
    long countByUserId(@Param("userId") Long userId);

    /**
     * ユーザーの未読通知を全て既読にする。
     */
    @Modifying
    @Query(value = "UPDATE notifications n SET n.is_read = 1, n.read_at = UTC_TIMESTAMP()"
            + " WHERE n.user_id = :userId AND n.is_read = 0" + TEAM_CONTENT_CAP + NOT_SNOOZED, nativeQuery = true)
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
    @Query(value = "UPDATE notifications n SET n.is_read = 1, n.read_at = UTC_TIMESTAMP() "
            + "WHERE n.user_id = :userId AND n.is_read = 0 AND n.scope_type NOT IN (:excluded)" + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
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
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId"
            + " AND n.scope_type = :#{#scopeType.name()} AND n.scope_id IN (:scopeIds)" + TEAM_CONTENT_CAP + NOT_SNOOZED
            + " ORDER BY n.created_at DESC, n.id DESC",
            countQuery = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId"
                    + " AND n.scope_type = :#{#scopeType.name()} AND n.scope_id IN (:scopeIds)" + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    Page<NotificationEntity> findByUserIdAndScopeTypeAndScopeIdInOrderByCreatedAtDesc(
            @Param("userId") Long userId, @Param("scopeType") NotificationScopeType scopeType,
            @Param("scopeIds") List<Long> scopeIds, Pageable pageable);

    /**
     * 指定ユーザーのフォルダ内通知を既読状態でも絞り込んでページング取得する。
     */
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId"
            + " AND n.scope_type = :#{#scopeType.name()} AND n.scope_id IN (:scopeIds) AND n.is_read = :isRead"
            + TEAM_CONTENT_CAP + NOT_SNOOZED + " ORDER BY n.created_at DESC, n.id DESC",
            countQuery = "SELECT COUNT(*) FROM notifications n WHERE n.user_id = :userId"
                    + " AND n.scope_type = :#{#scopeType.name()} AND n.scope_id IN (:scopeIds) AND n.is_read = :isRead"
                    + TEAM_CONTENT_CAP + NOT_SNOOZED,
            nativeQuery = true)
    Page<NotificationEntity> findByUserIdAndScopeTypeAndScopeIdInAndIsReadOrderByCreatedAtDesc(
            @Param("userId") Long userId, @Param("scopeType") NotificationScopeType scopeType,
            @Param("scopeIds") List<Long> scopeIds, @Param("isRead") Boolean isRead, Pageable pageable);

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
    @Query(value = "SELECT n.* FROM notifications n WHERE n.user_id = :userId AND n.notification_type <> :excludedType"
            + TEAM_CONTENT_CAP
            + " ORDER BY CASE n.priority WHEN 'URGENT' THEN 0 WHEN 'HIGH' THEN 1 WHEN 'LOW' THEN 3 ELSE 2 END ASC,"
            + " n.created_at DESC",
            nativeQuery = true)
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
