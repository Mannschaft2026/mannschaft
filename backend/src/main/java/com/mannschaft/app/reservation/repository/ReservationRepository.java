package com.mannschaft.app.reservation.repository;

import com.mannschaft.app.reservation.ReservationStatus;
import com.mannschaft.app.reservation.entity.ReservationEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 予約リポジトリ。
 */
public interface ReservationRepository extends JpaRepository<ReservationEntity, Long> {

    /** COUNTを発行しない有界走査の行。bookedAt枝は従来TIMESTAMPDIFFの意味を保持する。 */
    interface PendingExpireCandidate {
        ReservationEntity getPrimary();
        LocalDate getSlotDate();
        LocalDate getEndDate();
        LocalTime getEndTime();
        Boolean getEnabled();
        Boolean getBookedExpired();
    }

    String PENDING_EXPIRE_SELECT = "SELECT r AS primary, s.slotDate AS slotDate, "
            + "s.endDate AS endDate, s.endTime AS endTime, "
            + "CASE WHEN p.id IS NULL OR p.pendingExpireHours IS NOT NULL THEN TRUE ELSE FALSE END AS enabled, "
            + "CASE WHEN FUNCTION('TIMESTAMPDIFF', HOUR, r.bookedAt, :now) "
            + ">= COALESCE(p.pendingExpireHours, :defaultHours) THEN TRUE ELSE FALSE END AS bookedExpired "
            + "FROM ReservationEntity r LEFT JOIN ReservationSlotEntity s "
            + "ON s.id = r.reservationSlotId AND s.deletedAt IS NULL "
            + "LEFT JOIN ReservationPolicyEntity p ON p.teamId = r.teamId "
            + "WHERE r.status = :pendingStatus AND r.isGroupPrimary = TRUE AND r.deletedAt IS NULL ";

    @Query("SELECT COALESCE(MAX(r.id), 0) FROM ReservationEntity r")
    long findPendingExpireHighWater();

    @Query(PENDING_EXPIRE_SELECT + "AND r.id > :cursor AND r.id <= :highWater ORDER BY r.id ASC")
    List<PendingExpireCandidate> findPendingPrimaryCandidates(
            @Param("pendingStatus") ReservationStatus pendingStatus,
            @Param("cursor") long cursor, @Param("highWater") long highWater,
            @Param("now") LocalDateTime now, @Param("defaultHours") int defaultHours, Pageable pageable);

    @Query(PENDING_EXPIRE_SELECT + "AND r.id IN :ids ORDER BY r.id ASC")
    List<PendingExpireCandidate> findPendingPrimaryCandidatesByIds(
            @Param("pendingStatus") ReservationStatus pendingStatus, @Param("ids") Collection<Long> ids,
            @Param("now") LocalDateTime now, @Param("defaultHours") int defaultHours);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.id = :id")
    Optional<ReservationEntity> findPendingExpirePrimaryForUpdate(@Param("id") long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.groupId = :groupId "
            + "AND r.deletedAt IS NULL ORDER BY r.id ASC")
    List<ReservationEntity> findPendingExpireGroupForUpdate(@Param("groupId") UUID groupId);

    /** unitの最新policy/primary値で従来のSQL時間切捨てを再判定する。 */
    @Query(value = "SELECT TIMESTAMPDIFF(HOUR, :bookedAt, :now)", nativeQuery = true)
    long pendingExpireElapsedHours(@Param("bookedAt") LocalDateTime bookedAt,
            @Param("now") LocalDateTime now);

    /**
     * チームの予約をステータス指定でページング取得する（代表行のみ・F03.4.3 §5.6 #10）。
     *
     * <p>グループの兄弟行を N 行並べず「グループ=1 件」で返すため {@code is_group_primary = TRUE} に絞る。
     * 単枠予約（group_id NULL）は常に TRUE のため従来どおり全件現れる（挙動後退ゼロ）。</p>
     */
    Page<ReservationEntity> findByTeamIdAndStatusAndIsGroupPrimaryTrueOrderByBookedAtDesc(
            Long teamId, ReservationStatus status, Pageable pageable);

    /**
     * チームの予約をページング取得する（代表行のみ・F03.4.3 §5.6 #10）。
     */
    Page<ReservationEntity> findByTeamIdAndIsGroupPrimaryTrueOrderByBookedAtDesc(Long teamId, Pageable pageable);

    /**
     * ユーザーの予約をステータス指定で取得する（代表行のみ・F03.4.3 §5.6 #10）。
     */
    List<ReservationEntity> findByUserIdAndStatusAndIsGroupPrimaryTrueOrderByBookedAtDesc(
            Long userId, ReservationStatus status);

    /**
     * ユーザーの予約一覧を取得する（代表行のみ・F03.4.3 §5.6 #10）。
     */
    List<ReservationEntity> findByUserIdAndIsGroupPrimaryTrueOrderByBookedAtDesc(Long userId);

    /**
     * IDとチームIDで予約を取得する。
     */
    Optional<ReservationEntity> findByIdAndTeamId(Long id, Long teamId);

    /**
     * CMP-260822-1730 AC-1730-6: 状態遷移（承認・取消・完了等）用の行ロック付き取得。
     * 仮押さえ失効バッチ（{@code findPendingExpirePrimaryForUpdate}）と同じ行ロックで直列化し、
     * 先に commit した側の状態を後続が必ず読むようにする（失効済み予約の CONFIRMED 上書き防止）。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.id = :id AND r.teamId = :teamId")
    Optional<ReservationEntity> findByIdAndTeamIdForUpdate(@Param("id") Long id, @Param("teamId") Long teamId);

    /**
     * CMP-260822-1730 AC-1730-6: スコープ条件を持たない内部経路（series 解除など）用の行ロック付き取得。
     * {@code ReservationEntity} は {@code @Version}・{@code @DynamicUpdate} を持たず、メタデータだけの更新でも
     * 状態列を書き戻すため、失効・取消と同じ行ロックで直列化してから読む。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.id = :id")
    Optional<ReservationEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * CMP-260822-1730 AC-1730-6: 複数行を <b>id 昇順</b>で一括ロックする（PK の IN 走査は id 昇順で行ロックを取る）。
     *
     * <p>一括取消（臨時休業・定期不可枠の強行登録）は、対象行の id 集合をスカラー問い合わせで先に確定し、
     * 本メソッドで一度にロックする。行ごと・グループごとに分けてロックすると、失効バッチ（代表行→兄弟行）
     * との間でロック順序が逆転しデッドロックの循環を作るため、取得順を id 昇順の 1 文に統一する。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.id IN :ids ORDER BY r.id ASC")
    List<ReservationEntity> findByIdInForUpdate(@Param("ids") Collection<Long> ids);

    /**
     * 起点予約の series ID だけをスカラーで読む（チームスコープ・AC-1730-6）。
     *
     * <p>エンティティを非ロックで読むと永続化コンテキストに古い状態が残り、後続の行ロック付き取得が
     * 同じインスタンスを返して最新状態を読めない。series 全行を id 昇順で一括ロックする前段として、
     * エンティティを載せずに series ID だけを得る。</p>
     */
    @Query("SELECT r.recurringSeriesId FROM ReservationEntity r WHERE r.id = :id AND r.teamId = :teamId")
    Optional<UUID> findRecurringSeriesIdByIdAndTeamId(@Param("id") Long id, @Param("teamId") Long teamId);

    /** 起点予約の series ID だけをスカラーで読む（本人スコープ・AC-1730-6）。 */
    @Query("SELECT r.recurringSeriesId FROM ReservationEntity r WHERE r.id = :id AND r.userId = :userId")
    Optional<UUID> findRecurringSeriesIdByIdAndUserId(@Param("id") Long id, @Param("userId") Long userId);

    /** 指定行のうちグループ所属行のグループ ID（一括ロック対象の展開用・エンティティを載せない）。 */
    @Query("SELECT DISTINCT r.groupId FROM ReservationEntity r WHERE r.id IN :ids AND r.groupId IS NOT NULL")
    List<UUID> findGroupIdsByIdIn(@Param("ids") Collection<Long> ids);

    /** グループ群の兄弟行 ID（チームスコープ・一括ロック対象の展開用・エンティティを載せない）。 */
    @Query("SELECT r.id FROM ReservationEntity r WHERE r.groupId IN :groupIds AND r.teamId = :teamId")
    List<Long> findIdsByGroupIdInAndTeamId(@Param("groupIds") Collection<UUID> groupIds,
                                          @Param("teamId") Long teamId);

    /** 指定枠群の active 予約 ID（臨時休業の一括取消の対象確定用・エンティティを載せない）。 */
    @Query("SELECT r.id FROM ReservationEntity r WHERE r.reservationSlotId IN :slotIds AND r.status IN :statuses")
    List<Long> findIdsByReservationSlotIdInAndStatusIn(@Param("slotIds") Collection<Long> slotIds,
                                                      @Param("statuses") Collection<ReservationStatus> statuses);

    // ===== F03.4.3 機能G: 予約グループ（案(b) 兄弟行方式）=====

    /**
     * グループの兄弟行をチームスコープで取得する（F03.4.3 §5.1。
     * 他チームの groupId は空 → 404 = RESERVATION_040 で存在秘匿）。
     */
    List<ReservationEntity> findByGroupIdAndTeamIdOrderById(UUID groupId, Long teamId);

    /** グループ状態遷移用の行ロック付き取得（id 昇順でロック・AC-1730-6）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.groupId = :groupId AND r.teamId = :teamId ORDER BY r.id ASC")
    List<ReservationEntity> findByGroupIdAndTeamIdForUpdate(@Param("groupId") UUID groupId,
                                                            @Param("teamId") Long teamId);

    /**
     * 複数グループの「枠数・末尾枠終了時刻」を 1 クエリで集約する
     * （一覧の {@code GroupSummaryDto} 一括解決・N+1 回避・F03.4.3 §5.6 #10）。
     *
     * @return {@code [groupId(UUID), count(Long), maxEndTime(LocalTime)]} の配列リスト
     */
    @Query("SELECT r.groupId, COUNT(r), MAX(s.endTime) FROM ReservationEntity r, ReservationSlotEntity s "
            + "WHERE r.reservationSlotId = s.id AND r.groupId IN :groupIds "
            + "GROUP BY r.groupId")
    List<Object[]> aggregateGroupSummaries(@Param("groupIds") Collection<UUID> groupIds);

    /**
     * 本人履歴のグループを代表予約IDごとに集約する。
     *
     * <p>同じグループIDでも予約の本人・チームが一致する兄弟行だけを数える。
     * 枠は削除済みも含めるため native SQL を使い、同チームの枠へ LEFT JOIN する。
     * 不在・他チームの枠が一つでもあれば、既知の予約件数は維持し終了時刻を不明とする。
     * TIME のまま返し、Entity と同じ Hibernate の JDBC 時刻変換を適用する。
     * CHAR 化すると UTC 保管値が未変換で返り、業務時刻からずれる。</p>
     *
     * @return [代表予約ID(Number), 兄弟予約件数(Number), 末尾時刻(java.sql.Time、参照不明時null)]
     */
    @Query(value = "SELECT p.id, COUNT(r.id), "
            + "CASE WHEN COUNT(s.id) = COUNT(r.id) THEN MAX(s.end_time) ELSE NULL END "
            + "FROM reservations p JOIN reservations r ON r.group_id = p.group_id "
            + "AND r.team_id = p.team_id AND r.user_id = p.user_id AND r.deleted_at IS NULL "
            + "LEFT JOIN reservation_slots s ON s.id = r.reservation_slot_id AND s.team_id = r.team_id "
            + "WHERE p.id IN (:reservationIds) AND p.user_id = :userId "
            + "AND p.deleted_at IS NULL AND p.is_group_primary = TRUE GROUP BY p.id", nativeQuery = true)
    List<Object[]> aggregateGroupsForHistory(@Param("reservationIds") Collection<Long> reservationIds,
            @Param("userId") Long userId);

    /**
     * IDとユーザーIDで予約を取得する。
     */
    Optional<ReservationEntity> findByIdAndUserId(Long id, Long userId);

    /** 本人取消用の行ロック付き取得（AC-1730-6）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.id = :id AND r.userId = :userId")
    Optional<ReservationEntity> findByIdAndUserIdForUpdate(@Param("id") Long id, @Param("userId") Long userId);

    // ===== F03.4.5 §6.2 W2-5: 定期予約（series 兄弟行方式）=====

    /**
     * series の兄弟行を<b>ユーザースコープ</b>で取得する（「以降すべてキャンセル」の唯一の経路・AC-5-8）。
     *
     * <p><b>なぜ {@code userId} を条件に含めるのが必須か（IDOR 根治）</b>: {@code recurring_series_id} は
     * UUID の推測困難性しか持たない<b>ケイパビリティではない</b>。他人の series ID を何らかの経路で
     * 知った利用者が「以降すべてキャンセル」を投げたときに他人の予約まで消えてしまう事故を、
     * <b>クエリの形で</b>構造的に防ぐ（Service 層のフィルタに頼らない）。
     * 「認可条件をリポジトリメソッドから外に出すと、いつか誰かが素の finder を使う」という
     * 当リポジトリの典型事故（{@code feedback_centralized_helper_not_proof_all_paths_use_it}）を避けるため、
     * <b>series を userId 無しで引く finder は意図的に用意しない</b>。</p>
     *
     * @param recurringSeriesId series ID
     * @param userId            所有者ユーザーID（本人のみ）
     * @return 本人が所有する series の行（id 昇順）
     */
    List<ReservationEntity> findByRecurringSeriesIdAndUserIdOrderById(UUID recurringSeriesId, Long userId);

    /** series 以降取消用の行ロック付き取得（id 昇順でロック・AC-1730-6）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.recurringSeriesId = :seriesId AND r.userId = :userId "
            + "ORDER BY r.id ASC")
    List<ReservationEntity> findByRecurringSeriesIdAndUserIdForUpdate(@Param("seriesId") UUID recurringSeriesId,
                                                                      @Param("userId") Long userId);

    /**
     * series の兄弟行を<b>チームスコープ</b>で取得する（{@code scope=SERIES} の一括承認の唯一の経路・AC-5-9）。
     *
     * <p>予約管理の門（{@code @PreAuthorize @reservationManageAccessGate.canManage(authentication, #teamId)}。
     * CMP-261225-0240）は URL の {@code teamId} で予約を管理できるかだけを見る。series が（データ異常や将来の仕様変更で）複数チームに跨った場合でも
     * <b>当該チームの行しか掴めない</b>ことをクエリで保証し、テナント境界越えの一括操作を構造的に封じる。</p>
     *
     * @param recurringSeriesId series ID
     * @param teamId            チームID（認可スコープ）
     * @return 当該チームに属する series の行（id 昇順）
     */
    List<ReservationEntity> findByRecurringSeriesIdAndTeamIdOrderById(UUID recurringSeriesId, Long teamId);

    /** series 一括承認用の行ロック付き取得（id 昇順でロック・AC-1730-6）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReservationEntity r WHERE r.recurringSeriesId = :seriesId AND r.teamId = :teamId "
            + "ORDER BY r.id ASC")
    List<ReservationEntity> findByRecurringSeriesIdAndTeamIdForUpdate(@Param("seriesId") UUID recurringSeriesId,
                                                                      @Param("teamId") Long teamId);

    /**
     * 指定スロット群のうち<b>当該ユーザーが既に active 予約を持つ</b>スロット ID を列挙する
     * （定期予約の週次解決で二重予約週を事前に弾く・N+1 回避の一括クエリ）。
     *
     * <p>週ごとに {@link #existsByReservationSlotIdAndUserIdAndStatusIn} を呼ぶと 12 週で 12 クエリになる。
     * 候補枠が確定した時点で 1 クエリにまとめる（AC-5-10 の趣旨）。</p>
     *
     * @param userId   予約者ユーザーID
     * @param slotIds  候補枠 ID 群
     * @param statuses active と見なすステータス（PENDING / CONFIRMED）
     * @return 既に予約済みの枠 ID
     */
    @Query("SELECT DISTINCT r.reservationSlotId FROM ReservationEntity r "
            + "WHERE r.userId = :userId AND r.reservationSlotId IN :slotIds AND r.status IN :statuses")
    List<Long> findSlotIdsAlreadyReservedByUser(
            @Param("userId") Long userId,
            @Param("slotIds") Collection<Long> slotIds,
            @Param("statuses") List<ReservationStatus> statuses);

    /**
     * スロットIDとユーザーIDで有効な予約が存在するか確認する。
     */
    boolean existsByReservationSlotIdAndUserIdAndStatusIn(
            Long slotId, Long userId, List<ReservationStatus> statuses);

    /**
     * スロットに紐付く予約を取得する。
     */
    List<ReservationEntity> findByReservationSlotIdOrderByBookedAtAsc(Long slotId);

    /**
     * スロットに active（指定ステータスのいずれか）な予約が存在するか確認する。
     * スロット削除ガード（オーファン化防止）で使用する。
     * {@code @SQLRestriction("deleted_at IS NULL")} により論理削除済み予約は自動除外される。
     */
    boolean existsByReservationSlotIdAndStatusIn(
            Long slotId, List<ReservationStatus> statuses);

    /**
     * 指定ラインに active（指定ステータスのいずれか）な予約が存在するか確認する
     * （ライン削除フロー手順2の唯一の 409 ガード・F03.4.2 §5.5）。
     */
    boolean existsByLineIdAndStatusIn(Long lineId, List<ReservationStatus> statuses);

    /**
     * 指定スロット群のうち active（指定ステータスのいずれか）な予約が紐づくスロット ID を列挙する
     * （ライン削除フロー手順3の purge 除外判定・F03.4.2 §5.5。N+1 回避の一括クエリ）。
     */
    @Query("SELECT DISTINCT r.reservationSlotId FROM ReservationEntity r "
            + "WHERE r.reservationSlotId IN :slotIds AND r.status IN :statuses")
    List<Long> findSlotIdsWithActiveReservations(
            @Param("slotIds") List<Long> slotIds,
            @Param("statuses") List<ReservationStatus> statuses);

    /**
     * チームの予約統計: ステータス別件数を取得する（代表行のみ・F03.4.3 §5.6 #4。
     * グループ=1 予約で数え、兄弟行による件数水増しを防ぐ）。
     */
    long countByTeamIdAndStatusAndIsGroupPrimaryTrue(Long teamId, ReservationStatus status);

    /**
     * F10.1.1 / P3b: 指定チームの「指定時刻以降に作成された」指定ステータス予約の件数を取得する
     * （管理者レンズ ⑤ ADMIN_TEAM_ALERT の「新規予約」用・本日 CONFIRMED。代表行のみ・F03.4.3 §5.6 #4）。
     * {@code @SQLRestriction("deleted_at IS NULL")} により論理削除済みは自動除外される。
     */
    long countByTeamIdAndStatusAndIsGroupPrimaryTrueAndCreatedAtGreaterThanEqual(
            Long teamId, ReservationStatus status, LocalDateTime createdAtFrom);

    /**
     * ユーザーの直近の予約を取得する（CONFIRMED かつ「来店日時（枠の日付＋開始時刻）が現在以降」）。
     *
     * <p>直近予約は「申込時刻（{@code booked_at}）」ではなく「来店日時（予約枠 {@code reservation_slots}
     * の {@code slot_date} ＋ {@code start_time}）」で判定する。過去に申し込んだ未来枠の予約を正しく
     * 直近予約として拾うため、{@link ReservationSlotEntity} を結合して枠の来店日時で絞り込む。</p>
     *
     * <p>来店日時の比較は「日付が今日より後」または「日付が今日ちょうどで開始時刻が現在時刻以降」で表現する。
     * これにより枠開始ちょうど（{@code start_time == :nowTime}）の予約も直近予約に含める（半開ではなく閉区間の下限）。
     * 並び順は来店日時（日付→開始時刻）の昇順。{@code @SQLRestriction("deleted_at IS NULL")} により
     * 論理削除済みの予約・枠は自動除外される。</p>
     *
     * @param userId  対象ユーザーID
     * @param today   現在の日付（{@code LocalDateTime.now(clock).toLocalDate()}）
     * @param nowTime 現在の時刻（{@code LocalDateTime.now(clock).toLocalTime()}）
     */
    @Query("SELECT r FROM ReservationEntity r, ReservationSlotEntity s " +
            "WHERE r.reservationSlotId = s.id " +
            "AND r.userId = :userId AND r.status = 'CONFIRMED' " +
            // F03.4.3 §5.6 #10: グループは代表行 1 件に折りたたむ（単枠は常に TRUE で従来どおり）
            "AND r.isGroupPrimary = TRUE " +
            "AND (s.slotDate > :today OR (s.slotDate = :today AND s.startTime >= :nowTime)) " +
            "ORDER BY s.slotDate ASC, s.startTime ASC")
    List<ReservationEntity> findUpcomingByUserId(
            @Param("userId") Long userId,
            @Param("today") LocalDate today,
            @Param("nowTime") LocalTime nowTime);

    /**
     * 司令塔第二弾（ADHD-UX戦役第四陣）: 個人ダッシュボード「今後の予定」統合用に、
     * 指定ユーザーの CONFIRMED 予約（代表行のみ）を指定期間 {@code [fromDate, untilDate)} で取得する。
     *
     * <p>{@link #findUpcomingByUserId} は「現在時刻以降すべて」（上限なし）を返すのに対し、
     * 本メソッドは日次ダッシュボードの表示ウィンドウ（days=N）に合わせた上限付き版。
     * {@code reservations} × {@code reservation_slots} を 1 クエリで JOIN し、
     * 呼び出し側の件数に関わらず固定 1 クエリで完結させる（N+1 回避・AC-B2-5）。</p>
     *
     * <p>返却は {@code Object[]}: {@code [id(Long), slotTitle(String), slotDate(LocalDate),
     * startTime(LocalTime), endTime(LocalTime), teamId(Long)]}。並び順は日付→開始時刻の昇順。</p>
     *
     * @param userId    対象ユーザーID
     * @param fromDate  取得期間の開始日（含む）
     * @param untilDate 取得期間の終了日（含まない・排他的上限）
     */
    @Query("SELECT r.id, s.title, s.slotDate, s.startTime, s.endTime, r.teamId " +
            "FROM ReservationEntity r, ReservationSlotEntity s " +
            "WHERE r.reservationSlotId = s.id " +
            "AND r.userId = :userId AND r.status = 'CONFIRMED' " +
            "AND r.isGroupPrimary = TRUE " +
            "AND s.slotDate >= :fromDate AND s.slotDate < :untilDate " +
            "ORDER BY s.slotDate ASC, s.startTime ASC")
    List<Object[]> findUpcomingByUserIdBetween(
            @Param("userId") Long userId,
            @Param("fromDate") LocalDate fromDate,
            @Param("untilDate") LocalDate untilDate);

    /**
     * 指定期間内のチームの予約件数を取得する（代表行のみ・F03.4.3 §5.6 #4）。
     */
    long countByTeamIdAndIsGroupPrimaryTrueAndBookedAtBetween(Long teamId, LocalDateTime from, LocalDateTime to);

    /**
     * F10.1.1 / P3b Wave2: 指定チームの「指定ステータス群」かつ「booked_at が半開区間 [from, to) 内」の
     * 予約件数を取得する（管理者レンズ「予約サマリ」の本日の予約数用・本日 JST に予約された CONFIRMED/PENDING の有効予約）。
     *
     * <p>上限を排他（{@code < :to}）にすることで、翌日 0:00 ちょうどの予約を本日分に二重計上しない。
     * {@code @SQLRestriction("deleted_at IS NULL")} により論理削除済みは自動除外される。</p>
     */
    @Query("SELECT COUNT(r) FROM ReservationEntity r " +
            "WHERE r.teamId = :teamId AND r.status IN :statuses " +
            // F03.4.3 §5.6 #4: グループ=1 予約で数える（代表行絞り）
            "AND r.isGroupPrimary = TRUE " +
            "AND r.bookedAt >= :from AND r.bookedAt < :to")
    long countByTeamIdAndStatusInAndBookedAtRange(
            @Param("teamId") Long teamId,
            @Param("statuses") List<ReservationStatus> statuses,
            @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to);

    /**
     * 指定スロットIDリストに紐付くアクティブ予約を取得する（臨時休業通知用）。
     */
    List<ReservationEntity> findByReservationSlotIdInAndStatusIn(
            List<Long> slotIds, List<ReservationStatus> statuses);

    /**
     * 当日（JST 0時以降）に作成された CONFIRMED 予約をチーム別に集計する（F10.7 業務アラート用）。
     *
     * @param teamIds    対象チーム ID リスト
     * @param todayStart 本日 0:00:00 JST を UTC に変換した LocalDateTime
     * @return [teamId, count] の配列リスト
     */
    @Query(value =
            "SELECT r.team_id, COUNT(*) as cnt FROM reservations r " +
            "WHERE r.team_id IN (:teamIds) " +
            "AND r.status = 'CONFIRMED' " +
            "AND r.created_at >= :todayStart " +
            "AND r.is_group_primary = TRUE " + // F03.4.3 §5.6 #4: グループ=1 予約で数える
            "AND r.deleted_at IS NULL " +
            "GROUP BY r.team_id",
            nativeQuery = true)
    List<Object[]> countTodayConfirmedByTeamIds(@Param("teamIds") List<Long> teamIds,
                                                @Param("todayStart") LocalDateTime todayStart);

    /**
     * PENDING 状態の予約をチーム別に集計する（F10.7 業務アラート用）。
     *
     * @param teamIds 対象チーム ID リスト
     * @return [teamId, count] の配列リスト
     */
    @Query(value =
            "SELECT r.team_id, COUNT(*) as cnt FROM reservations r " +
            "WHERE r.team_id IN (:teamIds) " +
            "AND r.status = 'PENDING' " +
            "AND r.is_group_primary = TRUE " + // F03.4.3 §5.6 #4: グループ=1 予約で数える
            "AND r.deleted_at IS NULL " +
            "GROUP BY r.team_id",
            nativeQuery = true)
    List<Object[]> countPendingByTeamIds(@Param("teamIds") List<Long> teamIds);

    /**
     * 機能B（§5.B・§4.B）: 提案された予約不可枠と時間帯 overlap する active 予約を取得する。
     *
     * <p>「当該 {@code teamId} × {@code blockedDate} の slot（{@code resourceType='STAFF'} のときは
     * {@code staff_user_id = resourceId} に絞る）に紐づき、時間帯が半開区間で overlap する
     * {@code status IN (PENDING, CONFIRMED)} の予約」を引く。予約不可枠 作成/更新の 409 ガード
     * （RESERVATION_027）と impact API の観測点。</p>
     *
     * <p>対象軸の切り替えは {@code :resourceId} で行う: TEAM 軸のときは {@code null} を渡すと
     * {@code (:resourceId IS NULL OR ...)} が常に真になり全 slot を対象にする。STAFF 軸のときは
     * 対象スタッフ user_id を渡すと {@code s.staffUserId = :resourceId} で絞られる。</p>
     *
     * <p>時間帯 overlap は<b>半開区間</b>（{@code s.startTime < :endTimeExclusive AND
     * :startTimeInclusive < s.endTime}）。全日ブロックは呼び出し側で
     * {@code [LocalTime.MIN, LocalTime.MAX]} を渡すことで「その日の全 slot」に一致させる
     * （{@link ReservationUnavailabilityChecker} の全日 = 真と結果一致）。</p>
     *
     * <p>{@code ReservationEntity} / {@code ReservationSlotEntity} 双方の {@code @SQLRestriction}
     * （{@code deleted_at IS NULL}）により論理削除済みは自動除外される。</p>
     *
     * @param teamId             チームID
     * @param blockedDate        予約不可にしたい日
     * @param resourceId         STAFF 軸のときの対象スタッフ user_id。TEAM 軸のときは null（全 slot）
     * @param startTimeInclusive overlap 判定の開始（全日は {@code LocalTime.MIN}）
     * @param endTimeExclusive   overlap 判定の終了（全日は {@code LocalTime.MAX}）
     * @param statuses           active とみなすステータス（PENDING / CONFIRMED）
     * @return overlap する active 予約のリスト
     */
    @Query("SELECT r FROM ReservationEntity r, ReservationSlotEntity s " +
            "WHERE r.reservationSlotId = s.id " +
            "AND r.teamId = :teamId AND r.status IN :statuses " +
            "AND s.slotDate = :blockedDate " +
            "AND (:resourceId IS NULL OR s.staffUserId = :resourceId) " +
            "AND s.startTime < :endTimeExclusive AND :startTimeInclusive < s.endTime")
    List<ReservationEntity> findActiveReservationsOverlappingUnavailability(
            @Param("teamId") Long teamId,
            @Param("blockedDate") LocalDate blockedDate,
            @Param("resourceId") Long resourceId,
            @Param("startTimeInclusive") LocalTime startTimeInclusive,
            @Param("endTimeExclusive") LocalTime endTimeExclusive,
            @Param("statuses") List<ReservationStatus> statuses);

    /**
     * 機能B（§5.B・§4.B）: <b>全日</b>予約不可枠と該当する active 予約を取得する（時刻条件なし）。
     *
     * <p>全日ブロック（{@code start/end 両 null}）は「その日・その軸の全 slot」に一致するため、
     * 時間帯 overlap 判定を一切行わず {@code teamId × blockedDate × 対象軸 × status} だけで引く。</p>
     *
     * <h2>なぜ時刻条件付きクエリと分けるのか（実機E2E発見バグ・2026-07-10 根治）</h2>
     * <p>従来は全日ブロックを {@code [LocalTime.MIN, LocalTime.MAX]} に展開して
     * {@link #findActiveReservationsOverlappingUnavailability} の半開区間判定
     * （{@code s.startTime < :endTimeExclusive}）に渡していた。だが {@code reservation_slots.start_time}
     * /{@code end_time} は MySQL の {@code TIME} 型（<b>小数秒精度 0</b>）であり、
     * バインドされた {@code LocalTime.MAX}（{@code 23:59:59.999999999}）が実 DB で秒に丸められ
     * （繰り上がり）、{@code s.startTime < :endTimeExclusive} が全 slot で {@code false} になって
     * <b>overlap を検出できない</b>（impact の affectedCount が常に 0・409 ガードすり抜け）バグがあった。
     * 全日は時刻トリックを完全に排除し、日付＋軸一致だけで引くことで根治する。</p>
     *
     * <p>{@code ReservationEntity} / {@code ReservationSlotEntity} 双方の {@code @SQLRestriction}
     * （{@code deleted_at IS NULL}）により論理削除済みは自動除外される。</p>
     *
     * @param teamId      チームID
     * @param blockedDate 予約不可にしたい日（全日）
     * @param resourceId  STAFF 軸のときの対象スタッフ user_id。TEAM 軸のときは null（全 slot）
     * @param statuses    active とみなすステータス（PENDING / CONFIRMED）
     * @return その日の全 slot に紐づく active 予約のリスト
     */
    @Query("SELECT r FROM ReservationEntity r, ReservationSlotEntity s " +
            "WHERE r.reservationSlotId = s.id " +
            "AND r.teamId = :teamId AND r.status IN :statuses " +
            "AND s.slotDate = :blockedDate " +
            "AND (:resourceId IS NULL OR s.staffUserId = :resourceId)")
    List<ReservationEntity> findActiveReservationsOnDate(
            @Param("teamId") Long teamId,
            @Param("blockedDate") LocalDate blockedDate,
            @Param("resourceId") Long resourceId,
            @Param("statuses") List<ReservationStatus> statuses);

    @Query("SELECT r FROM ReservationEntity r, ReservationSlotEntity s " +
            "WHERE r.reservationSlotId = s.id " +
            "AND r.teamId = :teamId AND r.status IN :statuses " +
            "AND s.slotDate IN :dates " +
            "AND (:resourceId IS NULL OR s.staffUserId = :resourceId)")
    List<ReservationEntity> findActiveReservationsOnDates(
            @Param("teamId") Long teamId,
            @Param("dates") List<LocalDate> dates,
            @Param("resourceId") Long resourceId,
            @Param("statuses") List<ReservationStatus> statuses);

    /**
     * F03.4.5 §4.3（W2-2）: 定期予約不可枠の409ガード/impactが用いる、日付レンジ内の active 予約を
     * 枠情報付き projection（{@link ReservationRecurringOverlapRow}）で取得する。
     *
     * <p>曜日一致・時間帯 overlap の判定は Service 層（{@code ReservationUnavailabilityChecker} と
     * 同一の半開区間・3文字曜日変換）で行うため、本クエリでは team・日付レンジ・ライン軸のみで絞り込む。
     * ライン軸: {@code lineId=null}（ルールがチーム全体）は全 slot（共通枠含む）を対象、
     * {@code lineId} 指定時はそのラインの slot のみ（共通枠 {@code s.lineId IS NULL} は対象外＝
     * §4.2「ライン指定ルールの対象外」と同一規則）。</p>
     *
     * @param teamId   チームID
     * @param from     判定horizon開始（通常は今日）
     * @param to       判定horizon終了（通常は今日+90日）
     * @param lineId   ルールの対象ライン（null = チーム全体・全 slot 対象）
     * @param statuses active とみなすステータス（PENDING / CONFIRMED）
     * @return 該当レンジ内の active 予約 × 枠情報のリスト（曜日・時間帯フィルタは呼び出し側で行う）
     */
    @Query("SELECT new com.mannschaft.app.reservation.repository.ReservationRecurringOverlapRow("
            + "r.id, r.userId, s.id, s.slotDate, s.endDate, s.lineId, s.staffUserId, s.startTime, s.endTime, r.status) "
            + "FROM ReservationEntity r, ReservationSlotEntity s "
            + "WHERE r.reservationSlotId = s.id "
            + "AND r.teamId = :teamId AND r.status IN :statuses "
            + "AND s.slotDate BETWEEN :from AND :to "
            + "AND (:lineId IS NULL OR s.lineId = :lineId)")
    List<ReservationRecurringOverlapRow> findActiveReservationsInRangeForRecurringGuard(
            @Param("teamId") Long teamId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to,
            @Param("lineId") Long lineId,
            @Param("statuses") List<ReservationStatus> statuses);

    // ===== F03.4.5 §6.3（W2-6）: 仮押さえ(PENDING)の自動失効 =====

    /**
     * 自動失効の対象となる PENDING 予約を<b>代表行のみ・1 クエリ</b>で抽出する（§6.3・AC-6-17）。
     *
     * <p>slot と policy を join して抽出するため、対象件数に比例したクエリ（N+1）は発生しない。
     * 抽出は {@code is_group_primary = TRUE} に絞る（<b>グループは代表行基準で判定</b>し、
     * 兄弟行の一括失効は Service 側が {@link #findByGroupIdInAndStatus} で行う。単枠予約は
     * 常に TRUE のため従来どおり全件が候補になる）。</p>
     *
     * <h2>失効条件（殿の裁定・2026-07-29）</h2>
     * <p>チームの {@code pending_expire_hours} が有効（NULL でない）であることを前提に、以下の
     * <b>いずれか</b>を満たす PENDING を対象とする:</p>
     * <ol>
     *   <li>(a) {@code booked_at} からチーム設定の時間数が経過している</li>
     *   <li>(b) <b>枠の終了時刻を経過している</b>（＝予約日を過ぎても承認されなかった仮押さえ）</li>
     * </ol>
     * <p>設計書 §6.3 初版は (b) を「既存の自動 NO_SHOW バッチの管轄」として対象外にしていたが、
     * 予約ドメインに NO_SHOW 自動バッチは実在しない（管理者手動の
     * {@code POST /{reservationId}/no-show} のみ）。初版のままでは「承認されないまま予約日を過ぎた
     * 仮押さえ」が永久に PENDING で残り、枠を塞ぎ続ける。よって (b) を対象に含める。</p>
     *
     * <h2>(a) の時刻演算について</h2>
     * <p>{@code TIMESTAMPDIFF(HOUR, booked_at, now)} は時間単位で 0 方向へ切り捨てるため、
     * 整数 H に対して {@code floor(経過時間) >= H} ⟺ {@code booked_at + H時間 <= now} と厳密に等価である
     * （境界: 24h+1分 → 24 >= 24 で対象 / 23h59分 → 23 >= 24 で非対象。AC-6-3）。
     * JPQL の {@code FUNCTION('TIMESTAMPDIFF', ...)} は
     * {@code PersonalScheduleReminderRepository} に同形の先例がある。</p>
     *
     * <h2>ポリシー行が存在しないチームの扱い</h2>
     * <p>{@code reservation_policies} は初回の設定変更で初めて行が作られるため、大半のチームは行を持たない。
     * 行が無いチームは {@code LEFT JOIN} + {@code COALESCE(:defaultHours)} により
     * <b>既定 24 時間として扱う</b>（設計書 §6.3「新規・既存とも既定 24 時間」／
     * {@code ReservationPolicyService.getOrDefault} が GET で 24 と答えることとの一貫性）。
     * 一方、行が存在して {@code pending_expire_hours IS NULL} のチーム（管理者が
     * {@code clearPendingExpireHours} で明示的に無効化した状態）は (a)(b) とも対象外にする（AC-6-4）。</p>
     *
     * <h2>1 回あたりの実行量を上限化する理由（殿の裁定・2026-07-29）</h2>
     * <p>本機能のデプロイ初回は、{@code COALESCE(24)}（ポリシー行なし＝既定 24h）と (b)（枠終了経過は
     * 無条件失効）の組み合わせにより<b>過去の未承認 PENDING が一撃で全件 CANCELLED ＋ 全件通知</b>に
     * なり得る。{@link Pageable} で 1 回あたりの単位数を上限化し「5 分ごとに最大 N 単位ずつ」へ
     * 平滑化する。加えて、上限を設けることで 1 回の実行時間が {@code lockAtMostFor} を超えて
     * ロックが失効し二重処理される窓（{@code ReservationEntity} に {@code @Version} が無いため、
     * 定員 2 以上の枠で空きが 1 多く出る構造的リスク）も閉じる。</p>
     *
     * @param pendingStatus PENDING ステータス
     * @param now           判定基準時刻（注入 {@code Clock} 由来）
     * @param today         判定基準時刻の日付
     * @param nowTime       判定基準時刻の時刻
     * @param defaultHours  ポリシー行が無いチームに適用する既定時間数（24）
     * @param pageable      1 回あたりの取得上限（実行量の平滑化）
     * @return 失効対象の代表行（単枠予約＋グループ代表行）
     */
    @Query("SELECT r FROM ReservationEntity r "
            + "JOIN ReservationSlotEntity s ON s.id = r.reservationSlotId "
            + "LEFT JOIN ReservationPolicyEntity p ON p.teamId = r.teamId "
            + "WHERE r.status = :pendingStatus "
            + "AND r.isGroupPrimary = TRUE "
            // 明示的に無効化（行あり かつ NULL）されたチームは失効させない
            + "AND (p.id IS NULL OR p.pendingExpireHours IS NOT NULL) "
            + "AND (FUNCTION('TIMESTAMPDIFF', HOUR, r.bookedAt, :now) "
            + "        >= COALESCE(p.pendingExpireHours, :defaultHours) "
            + "     OR s.slotDate < :today "
            + "     OR (s.slotDate = :today AND s.endTime <= :nowTime)) "
            + "ORDER BY r.id ASC")
    List<ReservationEntity> findExpirablePendingPrimaryRows(
            @Param("pendingStatus") ReservationStatus pendingStatus,
            @Param("now") LocalDateTime now,
            @Param("today") LocalDate today,
            @Param("nowTime") LocalTime nowTime,
            @Param("defaultHours") Integer defaultHours,
            Pageable pageable);

    /**
     * 複数グループの兄弟行を指定ステータスで一括取得する（§6.3・N+1 回避）。
     *
     * <p>グループ予約の失効はグループ単位の原子操作であり、代表行だけを CANCELLED にすると
     * 部分失効（同一グループに PENDING と CANCELLED が混在）が生じる。対象グループの兄弟行を
     * 1 クエリでまとめて引き、全行を同時に失効させるために用いる（AC-6-6）。</p>
     *
     * @param groupIds 対象グループ ID 群
     * @param status   絞り込みステータス（PENDING）
     * @return 兄弟行（代表行を含む全行）
     */
    List<ReservationEntity> findByGroupIdInAndStatus(Collection<UUID> groupIds, ReservationStatus status);
}
