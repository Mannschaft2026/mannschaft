package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.entity.UserEntity.UserStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * ユーザーリポジトリ。
 */
public interface UserRepository extends JpaRepository<UserEntity, Long>, UserEmailRepository {

    /** 表示投影に必要なscalarだけを読む。inactiveの表示値はService境界で破棄する。 */
    interface ActiveDisplayStateRow {
        Long getId();
        String getDisplayName();
        Boolean getActive();
    }

    @Query("SELECT u.id AS id, u.displayName AS displayName, "
            + "CASE WHEN u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "AND u.archivedAt IS NULL AND u.deletedAt IS NULL THEN true ELSE false END AS active "
            + "FROM UserEntity u WHERE u.id IN :ids")
    List<ActiveDisplayStateRow> findActiveDisplayStateRows(@Param("ids") Collection<Long> ids);

    /**
     * 「有効なユーザー」（{@code status = ACTIVE} かつ {@code deleted_at IS NULL}）の ID だけを 1 本の SQL で返す
     * （CMP-261008-1704 軍議案 §1.3）。条件は {@link #findByIdForUpdate} と同一（{@code deleted_at IS NULL} は
     * {@code @SQLRestriction} でも付くが、条件の一致を読み手に示すため明記する）。読み取り専用・ロックなし。
     */
    @Query("select u.id from UserEntity u where u.id in :ids "
            + "and u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "and u.deletedAt is null")
    List<Long> findEligibleIds(@Param("ids") Collection<Long> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from UserEntity u where u.id = :id "
            + "and u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    Optional<UserEntity> findByIdForUpdate(@Param("id") Long id);

    /** 退会後の空集合cleanup用。対象行の存在だけを確認し、SQLRestrictionを迂回してlockする。 */
    @Query(value = "select * from users where id = :id for update", nativeQuery = true)
    Optional<UserEntity> findByIdForUpdateIncludingDeleted(@Param("id") Long id);

    /**
     * 退会申請時刻（{@code deleted_at}）を SQLRestriction を迂回して読む（柱③-B PR-3）。
     *
     * <p>{@link UserEntity} には {@code @SQLRestriction("deleted_at IS NULL")} が付いており、
     * JPQL や {@code findById} では<b>退会申請中のユーザーは1件も返らない</b>。退会処理そのものが
     * 「退会申請中か」を判定する必要があるため、ここは native で読む必要がある。</p>
     *
     * @return 退会申請中ならその時刻、未申請なら空の Optional（行自体が無い場合も空）
     */
    @Query(value = "select deleted_at from users where id = :id", nativeQuery = true)
    Optional<LocalDateTime> findDeletedAtIncludingDeleted(@Param("id") Long id);

    /**
     * 同上を <b>{@code FOR UPDATE} 付き</b>で読む（柱③-B PR-3・Codex 検分4巡目 P1-3）。
     *
     * <p>ロックなしの読み取りでは「真値を確認した直後・自分が書き込む前」に
     * {@code cancelWithdrawal} や再退会が commit できてしまい、確認と反映が線形化しない。
     * 退会状態を根拠に書き込みを行う経路は、必ずこちらでユーザー行をロックしてから判断する。</p>
     *
     * <p>ロック順序の正準は <b>users → membership_subscriptions →
     * membership_payer_withdrawal_cancellations</b>。デッドロックを避けるため、この順を崩さないこと。</p>
     */
    @Query(value = "select deleted_at from users where id = :id for update", nativeQuery = true)
    Optional<LocalDateTime> findDeletedAtForUpdateIncludingDeleted(@Param("id") Long id);

    /** 退会申請と決済起票を直列化し、非ACTIVE・論理削除も拒否する。 */
    @Query(value = "select case when deleted_at is null and status = 'ACTIVE' then 1 else 0 end from users where id = :id for update", nativeQuery = true)
    Optional<Integer> findActiveFlagForUpdateIncludingDeleted(@Param("id") Long id);

    @Query(value = "select case when deleted_at is null and status = 'ACTIVE' then 1 else 0 end from users where id = :id", nativeQuery = true)
    Optional<Integer> findActiveFlagIncludingDeleted(@Param("id") Long id);

    /**
     * <b>退会申請中のときだけ</b>、その退会試行の識別子（{@code withdrawal_attempt_id}）を
     * 16進文字列で返す（柱③-B PR-3・Codex 単点確認の指定設計）。
     *
     * <p>退会試行の同一性は、時刻（{@code deleted_at} は DATETIME で秒精度）や作業行の状態からは
     * 判定できない。退会側が採番したこの識別子だけが正本である。</p>
     *
     * <p>{@code HEX()} で返すのは、{@code BINARY(16)} をドライバ依存のバイト列表現に頼らず
     * 一意な文字列として受け取るためである。呼び出し側で {@link java.util.UUID} へ復元する。</p>
     */
    @Query(value = "select hex(withdrawal_attempt_id) from users "
            + "where id = :id and deleted_at is not null", nativeQuery = true)
    Optional<String> findWithdrawalAttemptIdHexIfPending(@Param("id") Long id);

    /**
     * 退会申請中（{@code deleted_at IS NOT NULL}）のユーザー ID を返す（柱③-B PR-3・PR-4 の照合バッチの起点）。
     *
     * <p>同上の理由で native。退会申請から30日で物理 purge されるため運用上有界な集合である。</p>
     */
    @Query(value = "select id from users where deleted_at is not null", nativeQuery = true)
    List<Long> findIdsByDeletedAtIsNotNull();

    /**
     * 柱①「ADMINゼロ根治」§12.5 — purge開始マークを冪等に記録する（{@code purge_started_at} が
     * まだ NULL のときだけ現在時刻を書く）。{@code @Modifying} native UPDATE のため
     * {@link org.springframework.data.jpa.repository.Query} 経由で直接発行し、
     * Entity のロード・SQLRestriction を経由しない（退会済ユーザーにも書き込める必要があるため）。
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query(value = "UPDATE users SET purge_started_at = NOW() WHERE id = :id AND purge_started_at IS NULL",
            nativeQuery = true)
    int markPurgeStarted(@Param("id") Long id);

    /** {@link #markPurgeStarted(Long)} でマーク済みかどうかを返す。 */
    @Query(value = "SELECT CASE WHEN purge_started_at IS NOT NULL THEN 1 ELSE 0 END FROM users WHERE id = :id",
            nativeQuery = true)
    Optional<Integer> findPurgeStartedFlag(@Param("id") Long id);


    /** @ハンドルでユーザーを取得する（F04.8 連絡先機能）。 */
    Optional<UserEntity> findByContactHandle(String contactHandle);

    /** @ハンドルの使用有無を確認する（自分以外）。 */
    boolean existsByContactHandleAndIdNot(String contactHandle, Long excludeId);

    /** @ハンドルの使用有無を確認する（全ユーザー）。 */
    boolean existsByContactHandle(String contactHandle);

    List<UserEntity> findByStatusAndCreatedAtBefore(UserStatus status, LocalDateTime threshold);

    /**
     * ユーザーIDコレクションから一括取得する（N+1 防止）。
     *
     * <p>F03.12 §14 主催者点呼候補者一覧取得時に、表示名・アバターを 1 クエリで解決するために使用する。</p>
     *
     * @param ids ユーザーID コレクション
     * @return 該当ユーザー一覧（@SQLRestriction により未削除のみ）
     */
    List<UserEntity> findByIdIn(Collection<Long> ids);

    /**
     * F20.3 Phase2 自動付与バッチの走査対象＝活性ユーザーIDをページング列挙する（設計書 F20.3 03 §6）。
     *
     * <p><b>JPQL で scalar（{@code Long}）だけを射影する</b>: 呼び出し元（{@code billing.beta} の
     * {@code BetaPerkAutoGrantBatchService}）は billing ドメインだが、他ドメイン Entity（{@link UserEntity}）を
     * 受け取らず ID スカラのみを扱うため、クロスドメイン Entity 参照番人（D-1）に抵触しない
     * （{@code LoginActivityQueryService} が {@code AuditLogRepository} を scalar 参照するのと同型）。</p>
     *
     * <p><b>native SQL を使わない理由</b>: {@link org.hibernate.annotations.SQLRestriction @SQLRestriction}
     * （{@code deleted_at IS NULL}）は JPQL/HQL にのみ効き、native SQL は貫通してしまう。native だと退会申請直後に
     * 弱匿名化で {@code deleted_at} を立てた（＝退会撤回ウィンドウ中の）ユーザーまで拾ってしまうため、必ず JPQL で
     * {@code status = ACTIVE AND deleted_at IS NULL} を明示評価する（{@code deleted_at IS NULL} は @SQLRestriction と
     * 二重だが意図を明示するため冪等に併記）。安定ページングのため {@code id} 昇順で並べる。</p>
     *
     * @param pageable ページング（ソートは {@code id} 昇順を渡す）
     * @return 活性ユーザーの id ページ
     */
    @Query("SELECT u.id FROM UserEntity u "
            + "WHERE u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "AND u.deletedAt IS NULL")
    Page<Long> findActiveUserIdsForBeta(Pageable pageable);

    /**
     * 全利用者宛て fan-out の受信者を、id のカーソルで {@code [id, locale]} として返す。
     * 対象は ACTIVE かつ論理削除なし。件数は {@code pageable} で絞る（ページ番号は 0 固定。OFFSET は使わない）。
     */
    @Query("SELECT u.id, u.locale FROM UserEntity u "
            + "WHERE u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "AND u.deletedAt IS NULL AND u.id > :cursor AND MOD(u.id, :shardCount) = :shardIndex "
            + "ORDER BY u.id")
    List<Object[]> findActiveFanoutRecipientsAfter(@Param("cursor") long cursor,
            @Param("shardCount") int shardCount, @Param("shardIndex") int shardIndex, Pageable pageable);

    /** {@link #findActiveFanoutRecipientsAfter} の母集団の件数。 */
    @Query("SELECT COUNT(u) FROM UserEntity u "
            + "WHERE u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "AND u.deletedAt IS NULL")
    long countActiveFanoutRecipients();

    long countByStatus(UserEntity.UserStatus status);

    /**
     * F01.9 保護者同意ゲート: ユーザーの現在ステータスのみを軽量取得する。
     *
     * <p>{@link com.mannschaft.app.auth.service.StatusClaimResolver} が JWT の {@code ppc}
     * クレーム（PENDING_PARENTAL_CONSENT 判定）を解決する際に使用する。エンティティ全体を
     * ロードせず status 列のみを射影することで、トークン発行・更新の全経路で軽量に判定できる。</p>
     *
     * @param userId 対象ユーザー ID
     * @return ステータス（未削除ユーザーのみ。存在しない場合は空）
     */
    @Query("SELECT u.status FROM UserEntity u WHERE u.id = :userId")
    Optional<UserStatus> findStatusById(@Param("userId") Long userId);

    /** 他ドメインから Entity 内 enum を参照せず、有効な本人宛先を判定する。 */
    // native EXISTSはMySQLでLongになるため、JPQLのboolean射影で型を保証する。
    @Query("SELECT COUNT(u) > 0 FROM UserEntity u WHERE u.id = :userId "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "AND u.deletedAt IS NULL")
    boolean existsActiveById(@Param("userId") Long userId);

    /** 指定 ID のうち有効（ACTIVE かつ論理削除なし）なユーザーの ID を一括で返す。空の ids で呼ばないこと。 */
    @Query("SELECT u.id FROM UserEntity u WHERE u.id IN :ids "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE "
            + "AND u.deletedAt IS NULL")
    List<Long> findActiveIdsByIdIn(@Param("ids") Collection<Long> ids);

    long countByLastLoginAtAfterAndStatusAndDeletedAtIsNull(LocalDateTime since, UserEntity.UserStatus status);

    // === Analytics 集計用クエリ ===

    /**
     * 指定日に作成されたユーザー数を取得する。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT COUNT(u) FROM UserEntity u WHERE CAST(u.createdAt AS localdate) = :date")
    int countNewUsersByDate(@org.springframework.data.repository.query.Param("date") java.time.LocalDate date);

    /**
     * 指定日時点のアクティブユーザー数を取得する（ACTIVE かつ未削除）。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT COUNT(u) FROM UserEntity u WHERE u.status = 'ACTIVE' AND u.deletedAt IS NULL " +
            "AND u.createdAt <= :endOfDay")
    int countActiveUsersAsOf(@org.springframework.data.repository.query.Param("endOfDay") LocalDateTime endOfDay);

    /**
     * 指定日時点の全ユーザー数（未削除）を取得する。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT COUNT(u) FROM UserEntity u WHERE u.deletedAt IS NULL " +
            "AND u.createdAt <= :endOfDay")
    int countTotalUsersAsOf(@org.springframework.data.repository.query.Param("endOfDay") LocalDateTime endOfDay);

    /**
     * 指定月に登録されたユーザーのIDリストを取得する（コホート用）。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT u.id FROM UserEntity u WHERE CAST(u.createdAt AS localdate) BETWEEN :monthStart AND :monthEnd")
    java.util.List<Long> findUserIdsCreatedBetween(
            @org.springframework.data.repository.query.Param("monthStart") java.time.LocalDate monthStart,
            @org.springframework.data.repository.query.Param("monthEnd") java.time.LocalDate monthEnd);

    /**
     * 指定ユーザーIDリストのうちアクティブ（ACTIVE かつ未削除）なユーザー数を取得する。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT COUNT(u) FROM UserEntity u WHERE u.id IN :userIds " +
            "AND u.status = 'ACTIVE' AND u.deletedAt IS NULL")
    int countActiveByUserIds(@org.springframework.data.repository.query.Param("userIds") java.util.List<Long> userIds);

    /**
     * userId に対応する locale 文字列のみを取得する（UserLocaleFilter 用軽量クエリ）。
     */
    @org.springframework.data.jpa.repository.Query("SELECT u.locale FROM UserEntity u WHERE u.id = :userId AND u.deletedAt IS NULL")
    Optional<String> findLocaleById(@org.springframework.data.repository.query.Param("userId") Long userId);

    /**
     * 複数ユーザーの locale をまとめて取得する（{@link UserLocaleCache#getLocales} の bulk 版・N+1 防止用）。
     *
     * @param userIds 対象ユーザーID群
     * @return {@code [userId(Long), locale(String)]} の配列リスト（未存在・論理削除済みは含まれない）
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT u.id, u.locale FROM UserEntity u WHERE u.id IN :userIds AND u.deletedAt IS NULL")
    List<Object[]> findLocalesByIdIn(
            @org.springframework.data.repository.query.Param("userIds") Collection<Long> userIds);

    /**
     * userId に対応する timezone 文字列のみを取得する（F09.17 フリークエンシーキャップ
     * の週境界をユーザーローカル時刻で評価するために使用する）。
     *
     * @param userId ユーザーID
     * @return timezone 文字列（例: "Asia/Tokyo"）。ユーザー未存在・論理削除済みなら empty。
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT u.timezone FROM UserEntity u WHERE u.id = :userId AND u.deletedAt IS NULL")
    Optional<String> findTimezoneById(@org.springframework.data.repository.query.Param("userId") Long userId);

    /**
     * 複数ユーザーの timezone を <b>1 クエリ</b>で一括取得する（{@link #findTimezoneById} の bulk 版）。
     *
     * <p>F20.3 ベータ特典の {@code activeDays} 集計は「ユーザー各自の TZ で日境界を切る」ため、自動付与バッチが
     * 1 ページ分（最大 500 件）のユーザー TZ をまとめて解決する必要がある。per-user の {@code findTimezoneById} を
     * ページ内ユーザー数だけ撃つと N+1 になるため、本メソッドで 1 クエリに畳む
     * （{@code com.mannschaft.app.common.timezone.UserTimezoneCache#getTimezones} が唯一の呼び出し元）。</p>
     *
     * <p>絞り込み条件は {@link #findTimezoneById} と同一（{@code deletedAt IS NULL}）。<b>論理削除済み・未存在の
     * ユーザーは結果行に現れない</b>ため、呼び出し側で既定値へフォールバックすること。{@code timezone} が NULL の
     * 行は {@code [id, null]} として返る。空の {@code userIds} は {@code IN ()} で不正 SQL になるため、
     * 呼び出し側でガードして本メソッドを呼ばない。</p>
     *
     * @param userIds 対象ユーザーID群（非空）
     * @return {@code [userId(Long), timezone(String)]} の配列リスト（未存在・論理削除済みは含まれない）
     */
    @org.springframework.data.jpa.repository.Query(
            "SELECT u.id, u.timezone FROM UserEntity u WHERE u.id IN :userIds AND u.deletedAt IS NULL")
    List<Object[]> findTimezonesByIdIn(
            @org.springframework.data.repository.query.Param("userIds") Collection<Long> userIds);

    /**
     * 物理削除対象ユーザーを取得する。
     * @SQLRestriction("deleted_at IS NULL") をバイパスするためネイティブSQLを使用。
     */
    @Query(value = """
        SELECT * FROM users
        WHERE deleted_at < :cutoff
          AND purged_at IS NULL
          AND id != 0
        ORDER BY deleted_at ASC
        """, nativeQuery = true)
    List<UserEntity> findPurgeTargets(
            @Param("cutoff") LocalDateTime cutoff,
            Pageable pageable);

    /**
     * 退会済み（deleted_atが指定範囲内）かつ未purgeのユーザーを取得する。
     * @SQLRestriction をバイパスするためネイティブSQL使用。
     */
    @Query(value = """
        SELECT * FROM users
        WHERE deleted_at >= :from
          AND deleted_at < :to
          AND purged_at IS NULL
        ORDER BY deleted_at ASC
        """, nativeQuery = true)
    List<UserEntity> findPendingDeletionUsers(
            @Param("from") LocalDateTime from,
            @Param("to") LocalDateTime to);

    /** メンバー一覧表示用の最小プロジェクション */
    interface MemberSummary {
        Long getId();
        String getDisplayName();
        String getAvatarUrl();
    }

    /**
     * メンバー一覧用に displayName・avatarUrl のみを取得する。
     * 暗号化フィールド（lastName/firstName 等）を含むフルエンティティをロードしないことで、
     * seed データの平文カラム値による EncryptionService 復号エラーを回避する。
     */
    @Query(value = "SELECT u.id, u.display_name AS displayName, u.avatar_url AS avatarUrl FROM users u WHERE u.id = :id AND u.deleted_at IS NULL", nativeQuery = true)
    Optional<MemberSummary> findMemberSummaryById(@Param("id") Long id);

    /**
     * メンバー一覧用の最小プロジェクションを ID 一括で取得する（CMP-260910-1555）。
     *
     * <p>{@link #findMemberSummaryById} をメンバー数ぶんループすると 1 ページの表示に
     * 人数ぶんのクエリが出る（N+1）。一覧表示は常に複数ユーザーをまとめて扱うので、
     * 1 クエリで引けるようにする。</p>
     *
     * @param ids 対象ユーザーID（空リストを渡してはならない。呼び出し側で早期 return すること）
     * @return 該当ユーザーの最小プロジェクション（論理削除済みは含まれない）
     */
    @Query(value = "SELECT u.id, u.display_name AS displayName, u.avatar_url AS avatarUrl "
            + "FROM users u WHERE u.id IN (:ids) AND u.deleted_at IS NULL", nativeQuery = true)
    List<MemberSummary> findMemberSummariesByIds(@Param("ids") List<Long> ids);

    // === 広告ターゲティング セグメント検索クエリ（F09.17 AdSegmentEvaluator Phase B）===

    /**
     * GENDER セグメント: gender_hash が指定リストに含まれるアクティブユーザーIDを取得する。
     *
     * <p>gender は AES-256-GCM 暗号化済みのため直接比較不可。
     * HMAC-SHA256 のブラインドインデックス（gender_hash）を使用する。</p>
     *
     * @param hashes HMAC-SHA256 ハッシュのリスト（EncryptionService.hmac() で生成）
     * @return 一致したユーザーID リスト
     */
    @Query("SELECT u.id FROM UserEntity u WHERE u.genderHash IN :hashes AND u.deletedAt IS NULL "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    List<Long> findUserIdsByGenderHashIn(@Param("hashes") List<String> hashes);

    /**
     * GENDER セグメントの件数のみを COUNT クエリ1本で取得する（{@link #findUserIdsByGenderHashIn} の件数版）。
     * 配信対象数の見積り用途で、user_id をメモリ展開しない。
     */
    @Query("SELECT COUNT(u.id) FROM UserEntity u WHERE u.genderHash IN :hashes AND u.deletedAt IS NULL "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    long countUserIdsByGenderHashIn(@Param("hashes") List<String> hashes);

    /**
     * REGION_PREFECTURE セグメント: prefecture_code_hash が指定リストに含まれるアクティブユーザーIDを取得する。
     *
     * <p>prefecture_code は AES-256-GCM 暗号化済みのため直接比較不可。
     * HMAC-SHA256 のブラインドインデックス（prefecture_code_hash）を使用する。</p>
     *
     * @param hashes HMAC-SHA256 ハッシュのリスト（EncryptionService.hmac() で生成）
     * @return 一致したユーザーID リスト
     */
    @Query("SELECT u.id FROM UserEntity u WHERE u.prefectureCodeHash IN :hashes AND u.deletedAt IS NULL "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    List<Long> findUserIdsByPrefectureCodeHashIn(@Param("hashes") List<String> hashes);

    /**
     * REGION_PREFECTURE セグメントの件数のみを COUNT クエリ1本で取得する
     * （{@link #findUserIdsByPrefectureCodeHashIn} の件数版）。
     */
    @Query("SELECT COUNT(u.id) FROM UserEntity u WHERE u.prefectureCodeHash IN :hashes AND u.deletedAt IS NULL "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    long countUserIdsByPrefectureCodeHashIn(@Param("hashes") List<String> hashes);

    /**
     * REGION_CITY セグメント: city_code_hash が指定リストに含まれるアクティブユーザーIDを取得する。
     *
     * <p>city_code は AES-256-GCM 暗号化済みのため直接比較不可。
     * HMAC-SHA256 のブラインドインデックス（city_code_hash）を使用する。</p>
     *
     * @param hashes HMAC-SHA256 ハッシュのリスト（EncryptionService.hmac() で生成）
     * @return 一致したユーザーID リスト
     */
    @Query("SELECT u.id FROM UserEntity u WHERE u.cityCodeHash IN :hashes AND u.deletedAt IS NULL "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    List<Long> findUserIdsByCityCodeHashIn(@Param("hashes") List<String> hashes);

    /**
     * REGION_CITY セグメントの件数のみを COUNT クエリ1本で取得する（{@link #findUserIdsByCityCodeHashIn} の件数版）。
     */
    @Query("SELECT COUNT(u.id) FROM UserEntity u WHERE u.cityCodeHash IN :hashes AND u.deletedAt IS NULL "
            + "AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    long countUserIdsByCityCodeHashIn(@Param("hashes") List<String> hashes);

    /**
     * 年齢を確定しうる利用者の生年月日（<b>暗号化されたままの列値</b>）と timezone を 1 クエリで返す
     * （CMP-261216-1823）。
     *
     * <p>{@code birth_year} が {@code maxBirthYear} より後（明らかな未成年）・NULL、{@code birth_date} が NULL の
     * 利用者と、論理削除済み・存在しない利用者は返さない。</p>
     *
     * <p>JPQL で {@code u.birthDate} を選ぶと {@code EncryptedStringConverter} が結果の組み立て中に復号し、
     * 1人の復号失敗で照会全体が失敗するため、native query で生の値を取り、呼び出し側
     * （{@code UserAgeProfileQueryService}）が1件ずつ復号する。native query には
     * {@code @SQLRestriction} が掛からないので {@code deleted_at IS NULL} を明示する。</p>
     *
     * @return {@code [Number id, byte[] birth_date（暗号文）, String timezone]} の行
     */
    @Query(value = "SELECT u.id, u.birth_date, u.timezone FROM users u "
            + "WHERE u.id IN (:ids) AND u.birth_year <= :maxBirthYear AND u.birth_date IS NOT NULL "
            + "AND u.deleted_at IS NULL", nativeQuery = true)
    List<Object[]> findEncryptedAgeProfiles(@Param("ids") java.util.Collection<Long> ids,
                                            @Param("maxBirthYear") int maxBirthYear);

    /**
     * AGE_RANGE セグメント: birth_year が指定範囲（minBirthYear 以上 maxBirthYear 以下）のアクティブユーザーIDを取得する。
     *
     * <p>birth_date は AES-256-GCM 暗号化のため索引不可。
     * 平文で保持する birth_year カラム（V68.004 追加）を使用して範囲検索を行う。
     * 年齢 age から生年 birthYear への変換は呼び出し側で行うこと（例: 現在年 - age）。</p>
     *
     * @param minBirthYear 対象年齢範囲の最大生年（年齢の若い側: 例 age=39 なら currentYear-39）
     * @param maxBirthYear 対象年齢範囲の最小生年（年齢の高い側: 例 age=20 なら currentYear-20）
     * @return 一致したユーザーID リスト
     */
    @Query("SELECT u.id FROM UserEntity u WHERE u.birthYear BETWEEN :minBirthYear AND :maxBirthYear "
            + "AND u.deletedAt IS NULL AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    List<Long> findUserIdsByBirthYearBetween(@Param("minBirthYear") int minBirthYear,
                                             @Param("maxBirthYear") int maxBirthYear);

    /**
     * AGE_RANGE セグメントの件数のみを COUNT クエリ1本で取得する（{@link #findUserIdsByBirthYearBetween} の件数版）。
     */
    @Query("SELECT COUNT(u.id) FROM UserEntity u WHERE u.birthYear BETWEEN :minBirthYear AND :maxBirthYear "
            + "AND u.deletedAt IS NULL AND u.status = com.mannschaft.app.auth.entity.UserEntity.UserStatus.ACTIVE")
    long countUserIdsByBirthYearBetween(@Param("minBirthYear") int minBirthYear,
                                        @Param("maxBirthYear") int maxBirthYear);

    /**
     * F20.3 ベータ特典 Phase3 シスアド審査画面用: 指定 ID 集合の id → displayName（表示名）を一括取得する。
     *
     * <p>{@code display_name} は {@link com.mannschaft.app.common.EncryptedStringConverter} 非適用の平文カラムの
     * ため、暗号化を気にせず scalar 射影できる。{@code TeamRepository#findIdAndNameByIdIn} /
     * {@code OrganizationRepository#findIdAndNameByIdIn} と同型（N+1 回避の一括解決用）。</p>
     *
     * @param ids 取得対象のユーザー ID 集合
     * @return id → displayName の Object[] リスト（[0]=id Long, [1]=displayName String）
     */
    @Query("SELECT u.id AS id, u.displayName AS displayName FROM UserEntity u WHERE u.id IN :ids")
    List<Object[]> findIdAndDisplayNameByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * F20.3 ベータ特典 Phase3: ID → displayName（表示名）の Map を返すデフォルトメソッド。
     *
     * <p>{@link com.mannschaft.app.team.repository.TeamRepository#findNameMapByIdIn}/
     * {@link com.mannschaft.app.organization.repository.OrganizationRepository#findNameMapByIdIn} と同シグネチャ
     * （呼び出し側 {@code BetaPerkScopeNameResolver} が scopeKind に応じて差し替えて呼ぶための統一形）。</p>
     *
     * @param ids 取得対象のユーザー ID 集合
     * @return id → displayName の Map（論理削除済みは @SQLRestriction で自動除外）
     */
    default Map<Long, String> findNameMapByIdIn(Collection<Long> ids) {
        return findIdAndDisplayNameByIdIn(ids).stream()
                .collect(Collectors.toMap(
                        row -> (Long) row[0],
                        row -> (String) row[1]
                ));
    }

    /**
     * {@code birth_year} 埋め戻しバッチ用: {@code birth_year} が未設定かつ {@code birth_date} が
     * 設定済みの候補ユーザーを {@code id} 昇順のキーセットページングで取得する。
     *
     * <p>{@code birth_date} は {@link com.mannschaft.app.common.EncryptedStringConverter} により
     * 暗号化されているため SQL 側での年変換はできない。本クエリは「復号して埋めるべき対象」を
     * 絞り込むだけで、実際の年抽出は呼び出し側（エンティティのゲッターが復号済み値を返す）で行う。</p>
     *
     * @param cursor   直前ページの最終 {@code id}（初回は 0）
     * @param pageable ページング設定（サイズのみ使用。ページ番号は常に 0）
     * @return 対象ユーザーのリスト（id 昇順。論理削除済みは {@code @SQLRestriction} で自動除外）
     */
    @Query("SELECT u FROM UserEntity u WHERE u.birthYear IS NULL AND u.birthDate IS NOT NULL "
            + "AND u.id > :cursor ORDER BY u.id ASC")
    List<UserEntity> findBirthYearBackfillCandidates(@Param("cursor") Long cursor, Pageable pageable);

    /**
     * 地域コードのバックフィル用: 郵便番号か地域コードを持つユーザーの id を昇順キーセットで取得する
     * （郵便番号が無いのに地域が残る行は null に戻すため。CMP-261216-1824）。
     */
    @Query("SELECT u.id FROM UserEntity u WHERE (u.postalCode IS NOT NULL OR u.prefectureCodeHash IS NOT NULL "
            + "OR u.cityCodeHash IS NOT NULL) AND u.id > :cursor ORDER BY u.id ASC")
    List<Long> findRegionCodeBackfillCandidateIds(@Param("cursor") Long cursor, Limit limit);

    /**
     * 地域コードの書き込み用: 対象行を主キーで排他ロックし、郵便番号を暗号文のまま返す（CMP-261216-1824）。
     * 暗号文で受けるのは、1 行の復号失敗で問い合わせ全体が失敗しないようにするため。
     */
    @Query(value = "SELECT id AS id, postal_code AS postalCode, country_code AS countryCode, locale AS locale, "
            + "prefecture_code_hash AS prefectureCodeHash, city_code_hash AS cityCodeHash "
            + "FROM users WHERE id IN (:ids) AND deleted_at IS NULL ORDER BY id FOR UPDATE", nativeQuery = true)
    List<RegionCodeSourceRow> lockRegionCodeSourceRows(@Param("ids") Collection<Long> ids);

    /** {@link #lockRegionCodeSourceRows} のロックしない版（割り出しの元の値を読む）。 */
    @Query(value = "SELECT id AS id, postal_code AS postalCode, country_code AS countryCode, locale AS locale, "
            + "prefecture_code_hash AS prefectureCodeHash, city_code_hash AS cityCodeHash "
            + "FROM users WHERE id IN (:ids) AND deleted_at IS NULL", nativeQuery = true)
    List<RegionCodeSourceRow> findRegionCodeSourceRows(@Param("ids") Collection<Long> ids);

    /** 地域4列だけを更新する。値は暗号化済みのものを渡す（CMP-261216-1824）。 */
    @Modifying
    @Query(value = "UPDATE users SET prefecture_code = :prefectureCode, prefecture_code_hash = :prefectureCodeHash, "
            + "city_code = :cityCode, city_code_hash = :cityCodeHash WHERE id = :id", nativeQuery = true)
    int updateRegionCodeColumns(@Param("id") Long id,
                                @Param("prefectureCode") String prefectureCode,
                                @Param("prefectureCodeHash") String prefectureCodeHash,
                                @Param("cityCode") String cityCode,
                                @Param("cityCodeHash") String cityCodeHash);

    /** {@link #lockRegionCodeSourceRows} の行。 */
    interface RegionCodeSourceRow {
        Long getId();

        String getPostalCode();

        String getCountryCode();

        String getLocale();

        String getPrefectureCodeHash();

        String getCityCodeHash();
    }
}
