package com.mannschaft.app.team.repository;

import com.mannschaft.app.membership.query.ScopeMemberCountSql;
import com.mannschaft.app.team.entity.TeamOrgMembershipEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;


/**
 * チーム−組織所属リポジトリ。
 */
public interface TeamOrgMembershipRepository extends JpaRepository<TeamOrgMembershipEntity, Long> {

    @Query(value = ScopeMemberCountSql.ORGANIZATION, nativeQuery = true)
    List<Object[]> countLiveOrganizationMembersByScopeIds(@Param("scopeIds") Collection<Long> scopeIds);

    Optional<TeamOrgMembershipEntity> findByTeamIdAndOrganizationId(Long teamId, Long organizationId);

    List<TeamOrgMembershipEntity> findByOrganizationIdAndStatus(Long organizationId, TeamOrgMembershipEntity.Status status);

    /** 閲覧者の候補チームだけについて現在の組織加盟を一括確認する。 */
    List<TeamOrgMembershipEntity> findByOrganizationIdAndTeamIdInAndStatus(
            Long organizationId, java.util.Collection<Long> teamIds, TeamOrgMembershipEntity.Status status);

    /**
     * チームが所属する全組織を取得する。
     */
    List<TeamOrgMembershipEntity> findByTeamIdAndStatus(Long teamId, TeamOrgMembershipEntity.Status status);

    /**
     * 物理削除バッチ用: 指定ユーザーが招待者のレコードのinvitedByをNULL化する。
     */
    @Modifying
    @Query("UPDATE TeamOrgMembershipEntity m SET m.invitedBy = NULL WHERE m.invitedBy = :userId")
    int nullifyInvitedBy(@Param("userId") Long userId);

    /**
     * 物理削除バッチ用: 指定ユーザーが承認者のレコードのrespondedByをNULL化する。
     */
    @Modifying
    @Query("UPDATE TeamOrgMembershipEntity m SET m.respondedBy = NULL WHERE m.respondedBy = :userId")
    int nullifyRespondedBy(@Param("userId") Long userId);

    // =================================================================
    // Phase D-3: AccountPurgedEvent 処理漏れの孤児補正（夜次バッチ用）
    //
    // TeamPurgeEventListener が失敗した場合、退会済みユーザーへの参照が残存する。
    // 以下の 2 クエリは孤児を検出して NULL 化する。users テーブルとの LEFT JOIN で
    // 物理削除済みユーザー（u.id IS NULL）を特定する。
    // ========================================================================

    /**
     * 孤児補正バッチ用: 退会済みユーザー（物理削除済み）への invited_by 参照を NULL 化する。
     *
     * <p>{@code team_org_memberships.invited_by} が {@code users.id} に存在しない（LEFT JOIN 後 NULL）
     * 場合を孤児と判定し、まとめて NULL 化する。冪等な更新なので複数回実行しても安全。</p>
     *
     * @return 補正件数
     */
    @Modifying
    @Query(value = """
            UPDATE team_org_memberships m
            LEFT JOIN users u ON m.invited_by = u.id
            SET m.invited_by = NULL
            WHERE m.invited_by IS NOT NULL AND u.id IS NULL
            """, nativeQuery = true)
    int nullifyOrphanInvitedBy();

    /**
     * 孤児補正バッチ用: 退会済みユーザー（物理削除済み）への responded_by 参照を NULL 化する。
     *
     * <p>{@code team_org_memberships.responded_by} が {@code users.id} に存在しない（LEFT JOIN 後 NULL）
     * 場合を孤児と判定し、まとめて NULL 化する。冪等な更新なので複数回実行しても安全。</p>
     *
     * @return 補正件数
     */
    @Modifying
    @Query(value = """
            UPDATE team_org_memberships m
            LEFT JOIN users u ON m.responded_by = u.id
            SET m.responded_by = NULL
            WHERE m.responded_by IS NOT NULL AND u.id IS NULL
            """, nativeQuery = true)
    int nullifyOrphanRespondedBy();

    // ========================================================================
    // F00 ContentVisibilityResolver 基盤拡張 (Phase A-3b)
    //
    // ScopeAncestorResolver.resolveParentOrgIds() からバルク親 ORG 解決で利用される。
    // 設計書 docs/features/F00_content_visibility_resolver.md §5.1.1 / §10.2 参照。
    // ========================================================================

    /**
     * チーム ID 集合に対応する ACTIVE な親組織 ID を、チームごとに<strong>全件</strong>バルク取得する
     * （F01.2.1 §9.2 #1。複数組織への同時加盟に対応する）。
     *
     * <p>F00 基盤の {@code ScopeAncestorResolver} から呼ばれ、{@code ORGANIZATION_WIDE} 公開判定および
     * §11.6 親 ORG 連鎖チェックの土台となる。旧 {@code findOrganizationIdByTeamIdIn}（{@code Map<Long, Long>}・
     * {@code HashMap.put} の後勝ちで任意の1件に潰れる）は 3-F で削除した。チーム→組織を {@code Map<Long, Long>} で
     * 返す形は {@code TeamOrgSingleParentAssumptionGuardTest} が禁じる。</p>
     *
     * <p>SQL は 1 本（IN 句）で、親組織の数に比例して増えない。親組織が0件のチームは entry に含めない。</p>
     *
     * @param teamIds 対象チーム ID 集合（空・null なら SQL を発行せず空 Map）
     * @return チーム ID → ACTIVE な親組織 ID 集合のマップ
     */
    default Map<Long, Set<Long>> findOrganizationIdsByTeamIdIn(Set<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Set<Long>> result = new HashMap<>();
        for (TeamOrgIdProjection p : findTeamOrgIdProjectionsByTeamIdIn(teamIds)) {
            result.computeIfAbsent(p.getTeamId(), k -> new java.util.HashSet<>()).add(p.getOrganizationId());
        }
        return result;
    }

    /**
     * チームの ACTIVE な加盟を {@code responded_at} 昇順（NULL は {@code created_at} で代替）・{@code organization_id} 昇順で取得する
     * （代表親組織 §9.3 の決定用。{@code findFirstBy...} を増やさないため List で返し先頭を使う）。
     */
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.teamId = :teamId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "ORDER BY COALESCE(m.respondedAt, m.createdAt) ASC, m.organizationId ASC")
    List<TeamOrgMembershipEntity> findActiveByTeamIdOrderByRespondedAtAndOrganizationId(@Param("teamId") Long teamId);

    /**
     * 複数チームの ACTIVE な親組織 ID を、チームごとに代表親組織の規則順
     * （{@code COALESCE(responded_at, created_at)} 昇順 → {@code organization_id} 昇順）の List で返す
     * （F01.2.1 §9.2 #7・#8。先頭が代表親組織 §9.3）。SQL は 1 本。親組織が 0 件のチームは entry に含めない。
     *
     * @param teamIds 対象チーム ID 集合（空・null なら SQL を発行せず空 Map）
     * @return チーム ID → 親組織 ID（代表親組織が先頭・重複なし）
     */
    default Map<Long, List<Long>> findOrganizationIdsInPrimaryOrderByTeamIdIn(Set<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<Long>> result = new java.util.LinkedHashMap<>();
        for (TeamOrgIdProjection p : findTeamOrgIdProjectionsInPrimaryOrderByTeamIdIn(teamIds)) {
            List<Long> orgIds = result.computeIfAbsent(p.getTeamId(), k -> new java.util.ArrayList<>());
            if (!orgIds.contains(p.getOrganizationId())) {
                orgIds.add(p.getOrganizationId());
            }
        }
        return result;
    }

    /**
     * {@link #findOrganizationIdsInPrimaryOrderByTeamIdIn(Set)} の内部 JPQL 実装（teamIds は非空）。
     */
    @Query("SELECT m.teamId AS teamId, m.organizationId AS organizationId "
        + "FROM TeamOrgMembershipEntity m "
        + "WHERE m.teamId IN :teamIds "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "ORDER BY m.teamId ASC, COALESCE(m.respondedAt, m.createdAt) ASC, m.organizationId ASC")
    List<TeamOrgIdProjection> findTeamOrgIdProjectionsInPrimaryOrderByTeamIdIn(@Param("teamIds") Set<Long> teamIds);

    /**
     * {@link #findOrganizationIdsByTeamIdIn(Set)} の内部 JPQL 実装。
     * 空集合チェックは default メソッド側で行うため、本メソッドは {@code teamIds}
     * 非空でのみ呼び出される。
     */
    @Query("SELECT m.teamId AS teamId, m.organizationId AS organizationId "
        + "FROM TeamOrgMembershipEntity m "
        + "WHERE m.teamId IN :teamIds "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE")
    List<TeamOrgIdProjection> findTeamOrgIdProjectionsByTeamIdIn(@Param("teamIds") Set<Long> teamIds);

    /**
     * チームID集合に対応するACTIVEな所属組織IDを重複なく一括取得する。
     *
     * @param teamIds 対象チームID集合（空集合は呼び出し側で除外する）
     * @return 所属組織ID一覧
     */
    @Query("SELECT DISTINCT m.organizationId FROM TeamOrgMembershipEntity m "
        + "WHERE m.teamId IN :teamIds "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE")
    List<Long> findDistinctOrganizationIdsByTeamIdIn(@Param("teamIds") Set<Long> teamIds);

    // ========================================================================
    // F01.2.1 2-B1: チーム側の加盟申請（§6.1・§6.4・§10.6）
    //
    // 「チーム側から引くクエリは必ず team_id を条件に含め、ID 指定の取得は (id, team_id) の組でだけ行う」
    // （§5.1。AbstractTenantAwareRepository を継承しない代わりの規約。TeamAffiliationScopeContractIT が担保）。
    // ========================================================================

    /**
     * 加盟 ID とチーム ID の組で1件引く（越境した ID・存在しない ID・削除済みはすべて空になる）。
     */
    Optional<TeamOrgMembershipEntity> findByIdAndTeamId(Long id, Long teamId);

    /**
     * {@link #findByIdAndTeamId} の {@code SELECT ... FOR UPDATE} 版。承認・取下げの競合を行ロックで直列化し、
     * ロック取得後は REPEATABLE READ でも最新のコミット済みの状態を読む（§6.4 の判定表を一意に決める）。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.teamId = :teamId")
    Optional<TeamOrgMembershipEntity> findByIdAndTeamIdForUpdate(@Param("id") Long id, @Param("teamId") Long teamId);

    /**
     * チームの PENDING な加盟を向き別に数える（同時申請数の上限 §6.1 step 9）。
     */
    @Query("SELECT COUNT(m) FROM TeamOrgMembershipEntity m "
        + "WHERE m.teamId = :teamId AND m.status = :status AND m.direction = :direction")
    long countByTeamIdAndStatusAndDirection(
            @Param("teamId") Long teamId,
            @Param("status") TeamOrgMembershipEntity.Status status,
            @Param("direction") com.mannschaft.app.team.entity.TeamOrgAffiliationDirection direction);

    /**
     * チームの申請中一覧（PENDING / TEAM_APPLY）を申請日時の降順で引く（§10.6）。
     *
     * <p>同時刻の行の並びを決定的にするため ID の降順を副キーにする。</p>
     */
    @Query(value = "SELECT m FROM TeamOrgMembershipEntity m "
            + "WHERE m.teamId = :teamId AND m.status = :status AND m.direction = :direction "
            + "ORDER BY m.invitedAt DESC, m.id DESC",
            countQuery = "SELECT COUNT(m) FROM TeamOrgMembershipEntity m "
            + "WHERE m.teamId = :teamId AND m.status = :status AND m.direction = :direction")
    org.springframework.data.domain.Page<TeamOrgMembershipEntity> findPageByTeamIdAndStatusAndDirection(
            @Param("teamId") Long teamId,
            @Param("status") TeamOrgMembershipEntity.Status status,
            @Param("direction") com.mannschaft.app.team.entity.TeamOrgAffiliationDirection direction,
            org.springframework.data.domain.Pageable pageable);

    /**
     * チーム側の取下げ: 条件付き DELETE（{@code id, team_id, PENDING, TEAM_APPLY}。§4.1・§6.4）。
     *
     * <p>状態を変える更新は必ず条件付きで行い、影響行数 0 のときの応答は §6.4 の判定表で決める。
     * 承認（条件付き UPDATE）と競合したとき、ちょうど一方だけが成功する。</p>
     *
     * @return 削除した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.teamId = :teamId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.PENDING "
        + "AND m.direction = com.mannschaft.app.team.entity.TeamOrgAffiliationDirection.TEAM_APPLY")
    int deletePendingApplication(@Param("id") Long id, @Param("teamId") Long teamId);

    // ========================================================================
    // F01.2.1 チームグループ（4-A）: 件数集計と、グループ削除後の付け替え
    // ========================================================================

    /**
     * 組織の ACTIVE な加盟数を返す（チームグループ一覧の unassignedTeamCount の母数）。
     */
    long countByOrganizationIdAndStatus(Long organizationId, TeamOrgMembershipEntity.Status status);

    /**
     * 組織の ACTIVE な加盟を、グループ ID ごとに数える（グループ一覧の teamCount。SQL は 1 本）。
     *
     * <p>{@code group_id} が NULL（未分類）の行は含めない。削除済みグループを指す行も本クエリには
     * 含まれて返るため、呼び出し側が生存グループの ID だけを拾い、残りを未分類として数える
     * （リスナーによる付け替えが非同期であるため。§5.1）。PENDING は数えない。</p>
     */
    @Query("SELECT m.groupId AS groupId, COUNT(m) AS teamCount "
        + "FROM TeamOrgMembershipEntity m "
        + "WHERE m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "AND m.groupId IS NOT NULL "
        + "GROUP BY m.groupId")
    List<GroupTeamCountProjection> countActiveGroupByOrganizationId(@Param("organizationId") Long organizationId);

    /**
     * 削除されたグループを指す {@code group_id} を NULL（未分類）へ戻す。ステータスを問わない（PENDING も含む）。
     *
     * @return 更新した行数
     */
    @Modifying
    @Query("UPDATE TeamOrgMembershipEntity m SET m.groupId = NULL, m.updatedAt = :now "
        + "WHERE m.organizationId = :organizationId AND m.groupId = :groupId")
    int clearGroupId(@Param("organizationId") Long organizationId,
                     @Param("groupId") java.util.UUID groupId,
                     @Param("now") java.time.Instant now);

    // ========================================================================
    // F01.2.1 告知の宛先解決（6-A）: ACTIVE の加盟だけを候補にする
    // ========================================================================

    /**
     * 指定チームのうち、組織に ACTIVE で加盟しているチーム ID を返す（「チームを選ぶ」の候補の検証。§8.3・AC-K07）。
     * PENDING・加盟行の無いチーム（離脱済み・他組織）と、アーカイブ済み・論理削除済みのチームは返らない。
     */
    @Query("SELECT m.teamId FROM TeamOrgMembershipEntity m "
        + "JOIN TeamEntity t ON t.id = m.teamId "
        + "WHERE m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "AND t.archivedAt IS NULL AND t.deletedAt IS NULL "
        + "AND m.teamId IN :teamIds")
    List<Long> findActiveTeamIdsByOrganizationIdAndTeamIdIn(@Param("organizationId") Long organizationId,
                                                            @Param("teamIds") java.util.Collection<Long> teamIds);

    /**
     * 組織に ACTIVE で加盟しているチームと、その所属グループ ID（未分類は NULL）を team_id 昇順で返す
     * （グループ宛ての展開。§8.2）。アーカイブ済み・論理削除済みのチームは返らない。
     */
    @Query("SELECT m.teamId AS teamId, m.groupId AS groupId FROM TeamOrgMembershipEntity m "
        + "JOIN TeamEntity t ON t.id = m.teamId "
        + "WHERE m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "AND t.archivedAt IS NULL AND t.deletedAt IS NULL "
        + "ORDER BY m.teamId ASC")
    List<TeamGroupAssignmentProjection> findActiveTeamGroupAssignments(@Param("organizationId") Long organizationId);

    // ========================================================================
    // F01.2.1 2-C: 組織からの招待・承諾・辞退・取消（§6.5）
    //
    // 組織側から引くクエリは必ず organization_id を、チーム側から引くクエリは必ず team_id を条件に含める
    // （越境した ID は存在しない ID と同じく空・0件になる。§5.1）。
    // =================================================================
    /**
     * (チーム, 組織) の組の行を {@code SELECT ... FOR UPDATE} で取得する（招待の取消。承諾・別の取消と直列化する）。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.teamId = :teamId AND m.organizationId = :organizationId")
    Optional<TeamOrgMembershipEntity> findByTeamIdAndOrganizationIdForUpdate(
            @Param("teamId") Long teamId, @Param("organizationId") Long organizationId);

    /**
     * 組織の PENDING な加盟を向き別に、作成日時の降順で引く（組織側の送信済み招待一覧。§10.6）。
     *
     * <p>同時刻の行の並びを決定的にするため ID の降順を副キーにする。</p>
     */
    @Query(value = "SELECT m FROM TeamOrgMembershipEntity m "
            + "WHERE m.organizationId = :organizationId AND m.status = :status AND m.direction = :direction "
            + "ORDER BY m.invitedAt DESC, m.id DESC",
            countQuery = "SELECT COUNT(m) FROM TeamOrgMembershipEntity m "
            + "WHERE m.organizationId = :organizationId AND m.status = :status AND m.direction = :direction")
    org.springframework.data.domain.Page<TeamOrgMembershipEntity> findPageByOrganizationIdAndStatusAndDirection(
            @Param("organizationId") Long organizationId,
            @Param("status") TeamOrgMembershipEntity.Status status,
            @Param("direction") com.mannschaft.app.team.entity.TeamOrgAffiliationDirection direction,
            org.springframework.data.domain.Pageable pageable);

    /**
     * 招待の作成: PENDING / ORG_INVITE の行を INSERT する（§6.5）。
     *
     * <p>{@code invited_at} / {@code created_at} / {@code updated_at} は UTC 壁時計の DATETIME（JPA 経路と同じ格納基準）。
     * Java の日時型をプレースホルダへ束縛すると JDBC のタイムゾーン変換に依存するため、招待の瞬間をエポック秒で渡し、
     * {@code TIMESTAMPADD} で UTC 壁時計へ戻す（2-B2 の承認・{@code TeamOrgAffiliationRestrictionRepository} と同じ作法）。
     * 作成した行の ID は {@link #lastInsertId()} で読む。</p>
     *
     * <p>作成時点の組織・チームの閉鎖の世代（{@code org_closure_generation}・{@code team_closure_generation}）を記録する
     * （F01.2.1 §4.5・{@code TeamOrgClosureGeneration}）。</p>
     *
     * @param groupId 加盟後に所属させるグループ（未分類なら {@link #insertPendingInviteUnassigned} を使う）
     * @return 挿入した行数（1）
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO team_org_memberships
                (team_id, organization_id, status, direction, group_id, message, invited_by,
                 invited_at, created_at, updated_at, org_closure_generation, team_closure_generation)
            VALUES
                (:teamId, :organizationId, 'PENDING', 'ORG_INVITE', :groupId, :message, :invitedBy,
                 TIMESTAMPADD(SECOND, :invitedAtEpochSecond, '1970-01-01 00:00:00'),
                 TIMESTAMPADD(SECOND, :invitedAtEpochSecond, '1970-01-01 00:00:00'),
                 TIMESTAMPADD(SECOND, :invitedAtEpochSecond, '1970-01-01 00:00:00'),
                 :orgClosureGeneration, :teamClosureGeneration)
            """, nativeQuery = true)
    int insertPendingInvite(@Param("teamId") Long teamId,
                            @Param("organizationId") Long organizationId,
                            @Param("groupId") java.util.UUID groupId,
                            @Param("message") String message,
                            @Param("invitedBy") Long invitedBy,
                            @Param("invitedAtEpochSecond") long invitedAtEpochSecond,
                            @Param("orgClosureGeneration") long orgClosureGeneration,
                            @Param("teamClosureGeneration") long teamClosureGeneration);

    /**
     * {@link #insertPendingInvite} の未分類（{@code group_id = NULL}）版。型のない null のバインドを避けるため分けている。
     *
     * @return 挿入した行数（1）
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO team_org_memberships
                (team_id, organization_id, status, direction, group_id, message, invited_by,
                 invited_at, created_at, updated_at, org_closure_generation, team_closure_generation)
            VALUES
                (:teamId, :organizationId, 'PENDING', 'ORG_INVITE', NULL, :message, :invitedBy,
                 TIMESTAMPADD(SECOND, :invitedAtEpochSecond, '1970-01-01 00:00:00'),
                 TIMESTAMPADD(SECOND, :invitedAtEpochSecond, '1970-01-01 00:00:00'),
                 TIMESTAMPADD(SECOND, :invitedAtEpochSecond, '1970-01-01 00:00:00'),
                 :orgClosureGeneration, :teamClosureGeneration)
            """, nativeQuery = true)
    int insertPendingInviteUnassigned(@Param("teamId") Long teamId,
                                      @Param("organizationId") Long organizationId,
                                      @Param("message") String message,
                                      @Param("invitedBy") Long invitedBy,
                                      @Param("invitedAtEpochSecond") long invitedAtEpochSecond,
                                      @Param("orgClosureGeneration") long orgClosureGeneration,
                                      @Param("teamClosureGeneration") long teamClosureGeneration);

    /**
     * 同じ接続で直前に INSERT した行の AUTO_INCREMENT 値（{@link #insertPendingInvite} の直後に同じトランザクションで呼ぶ）。
     */
    @Query(value = "SELECT LAST_INSERT_ID()", nativeQuery = true)
    long lastInsertId();

    /**
     * 招待の承諾: 条件付き UPDATE（{@code id, team_id, PENDING, ORG_INVITE}。§4.1・§6.5）。
     *
     * <p>ACTIVE にし、確定グループを書き、添え書きを NULL に戻す（PII を残さない。§5.3・AC-G104）。
     * {@code responded_at} / {@code updated_at} は承諾の瞬間をエポック秒で渡し、{@code TIMESTAMPADD} で UTC 壁時計へ戻す
     * （{@link #insertPendingInvite} と同じ作法）。</p>
     *
     * @param groupId 確定グループ（未分類なら {@link #acceptPendingInviteUnassigned} を使う）
     * @return 更新した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE team_org_memberships
               SET status = 'ACTIVE', group_id = :groupId, message = NULL, responded_by = :respondedBy,
                   responded_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00'),
                   updated_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00')
             WHERE id = :id AND team_id = :teamId
               AND status = 'PENDING' AND direction = 'ORG_INVITE'
            """, nativeQuery = true)
    int acceptPendingInvite(@Param("id") Long id,
                            @Param("teamId") Long teamId,
                            @Param("groupId") java.util.UUID groupId,
                            @Param("respondedBy") Long respondedBy,
                            @Param("respondedAtEpochSecond") long respondedAtEpochSecond);

    /**
     * {@link #acceptPendingInvite} の未分類（{@code group_id = NULL}）版。型のない null のバインドを避けるため分けている。
     *
     * @return 更新した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE team_org_memberships
               SET status = 'ACTIVE', group_id = NULL, message = NULL, responded_by = :respondedBy,
                   responded_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00'),
                   updated_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00')
             WHERE id = :id AND team_id = :teamId
               AND status = 'PENDING' AND direction = 'ORG_INVITE'
            """, nativeQuery = true)
    int acceptPendingInviteUnassigned(@Param("id") Long id,
                                      @Param("teamId") Long teamId,
                                      @Param("respondedBy") Long respondedBy,
                                      @Param("respondedAtEpochSecond") long respondedAtEpochSecond);

    /**
     * 招待の辞退: 条件付き DELETE（{@code id, team_id, PENDING, ORG_INVITE}。§4.1・§6.5）。
     *
     * @return 削除した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.teamId = :teamId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.PENDING "
        + "AND m.direction = com.mannschaft.app.team.entity.TeamOrgAffiliationDirection.ORG_INVITE")
    int deletePendingInviteByTeam(@Param("id") Long id, @Param("teamId") Long teamId);

    /**
     * 招待の取消: 条件付き DELETE（{@code id, organization_id, PENDING, ORG_INVITE}。§4.1・§6.5）。
     *
     * @return 削除した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.PENDING "
        + "AND m.direction = com.mannschaft.app.team.entity.TeamOrgAffiliationDirection.ORG_INVITE")
    int deletePendingInviteByOrganization(@Param("id") Long id, @Param("organizationId") Long organizationId);

    // ========================================================================
    // F01.2.1 4-B: グループ割当（単体・一括）
    // ========================================================================

    /**
     * 組織の、指定チームの加盟を、状態を指定して一括で引く（一括割当の事前検証用。SQL は 1 本）。
     */
    List<TeamOrgMembershipEntity> findByOrganizationIdAndStatusAndTeamIdIn(
            Long organizationId, TeamOrgMembershipEntity.Status status, java.util.Collection<Long> teamIds);

    /**
     * 組織の ACTIVE な加盟のうち、指定チームの {@code group_id} をまとめて設定する（条件付き UPDATE。§4.1）。
     *
     * <p>PENDING は対象にしない。影響行数が {@code teamIds} の件数と一致しなければ、検証の後に加盟が消えた（離脱・除名）
     * ということなので、呼び出し側が全体を巻き戻す。</p>
     *
     * @return 更新した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE TeamOrgMembershipEntity m SET m.groupId = :groupId, m.updatedAt = :now "
        + "WHERE m.organizationId = :organizationId AND m.teamId IN :teamIds "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE")
    int assignGroupToActive(@Param("organizationId") Long organizationId,
                            @Param("teamIds") java.util.Collection<Long> teamIds,
                            @Param("groupId") java.util.UUID groupId,
                            @Param("now") java.time.Instant now);

    /**
     * {@link #assignGroupToActive} の未分類へ戻す版（{@code group_id} を NULL にする。型のない null のバインドを避けるため別クエリ）。
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE TeamOrgMembershipEntity m SET m.groupId = NULL, m.updatedAt = :now "
        + "WHERE m.organizationId = :organizationId AND m.teamId IN :teamIds "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE")
    int clearGroupOfActive(@Param("organizationId") Long organizationId,
                           @Param("teamIds") java.util.Collection<Long> teamIds,
                           @Param("now") java.time.Instant now);

    /**
     * チームが ACTIVE で加盟している組織と、その所属グループ ID（未分類は NULL）を返す（告知の表示判定。§8.2）。
     */
    @Query("SELECT m.organizationId AS organizationId, m.groupId AS groupId FROM TeamOrgMembershipEntity m "
        + "JOIN TeamEntity t ON t.id = m.teamId "
        + "WHERE m.teamId = :teamId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "AND t.archivedAt IS NULL AND t.deletedAt IS NULL")
    List<TeamOrgGroupProjection> findActiveOrgGroupsByTeamId(@Param("teamId") Long teamId);

    /**
     * 組織に ACTIVE で加盟している指定チームと所属グループ ID（未分類は NULL）を、チーム数に依らず 1 本の SQL で返す
     * （組織告知の宛先資格 Qa の判定。F01.2.1 §8.2・ALIC-1 §2.7）。アーカイブ済み・論理削除済みのチームは返らない（M3）。
     */
    @Query("SELECT m.teamId AS teamId, m.groupId AS groupId FROM TeamOrgMembershipEntity m "
        + "JOIN TeamEntity t ON t.id = m.teamId "
        + "WHERE m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "AND t.archivedAt IS NULL AND t.deletedAt IS NULL "
        + "AND m.teamId IN :teamIds ORDER BY m.teamId ASC")
    List<TeamGroupAssignmentProjection> findActiveTeamGroupAssignmentsByOrganizationIdAndTeamIdIn(
            @Param("organizationId") Long organizationId, @Param("teamIds") java.util.Collection<Long> teamIds);

    /**
     * {@link #findActiveTeamGroupAssignmentsByOrganizationIdAndTeamIdIn} の複数組織版（CMP-261231-1620。チームのダッシュボードの組織告知は
     * 加盟している複数の組織の告知が混ざるため）。組織 ID・チーム ID・所属グループ ID（未分類は NULL）の組を、組織の数・チームの数に
     * 依らず 1 本の SQL で返す。同じチームが組織ごとに別のグループに属しうるので、組織 ID を必ず持たせる。
     */
    @Query("SELECT m.organizationId AS organizationId, m.teamId AS teamId, m.groupId AS groupId "
        + "FROM TeamOrgMembershipEntity m "
        + "JOIN TeamEntity t ON t.id = m.teamId "
        + "WHERE m.organizationId IN :organizationIds "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE "
        + "AND t.archivedAt IS NULL AND t.deletedAt IS NULL "
        + "AND m.teamId IN :teamIds ORDER BY m.organizationId ASC, m.teamId ASC")
    List<OrgTeamGroupAssignmentProjection> findActiveTeamGroupAssignmentsByOrganizationIdInAndTeamIdIn(
            @Param("organizationIds") java.util.Collection<Long> organizationIds,
            @Param("teamIds") java.util.Collection<Long> teamIds);

    // ========================================================================
    // F01.2.1 2-B2: 組織側の受信申請一覧・承認・拒否（§6.2・§6.3・§6.4・§10.6）
    //
    // 組織側から引くクエリは必ず organization_id を条件に含め、ID 指定の取得は (id, organization_id) の組でだけ行う
    // （他組織の membershipId は存在しない ID と同じ空になる。存在オラクルを作らない。AC-K04）。
    // 状態を変える一括更新は clearAutomatically で永続化コンテキストを捨てる。直前に FOR UPDATE で読んだ加盟行が
    // 古い状態（PENDING）のまま管理下に残ると、同じコンテキストで続けてロック付きの読み取りをしたとき
    // （同じトランザクションでの取下げなど）に、DB の最新の状態ではなく古いインスタンスが返るため。
    // ========================================================================

    /**
     * 加盟 ID と組織 ID の組で1件引く（越境した ID・存在しない ID・削除済みはすべて空になる）。
     */
    Optional<TeamOrgMembershipEntity> findByIdAndOrganizationId(Long id, Long organizationId);

    /**
     * {@link #findByIdAndOrganizationId} の {@code SELECT ... FOR UPDATE} 版。承認・拒否・取下げの競合を行ロックで直列化し、
     * ロック取得後は REPEATABLE READ でも最新のコミット済みの状態を読む（§6.4 の判定表を一意に決める）。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.organizationId = :organizationId")
    Optional<TeamOrgMembershipEntity> findByIdAndOrganizationIdForUpdate(
            @Param("id") Long id, @Param("organizationId") Long organizationId);

    /**
     * {@link #findPageByOrganizationIdAndStatusAndDirection} を希望グループで絞り込む版（§10.6 {@code teamGroupId}）。
     */
    @Query(value = "SELECT m FROM TeamOrgMembershipEntity m "
            + "WHERE m.organizationId = :organizationId AND m.status = :status AND m.direction = :direction "
            + "AND m.groupId = :groupId "
            + "ORDER BY m.invitedAt DESC, m.id DESC",
            countQuery = "SELECT COUNT(m) FROM TeamOrgMembershipEntity m "
            + "WHERE m.organizationId = :organizationId AND m.status = :status AND m.direction = :direction "
            + "AND m.groupId = :groupId")
    org.springframework.data.domain.Page<TeamOrgMembershipEntity> findPageByOrganizationIdAndStatusAndDirectionAndGroupId(
            @Param("organizationId") Long organizationId,
            @Param("status") TeamOrgMembershipEntity.Status status,
            @Param("direction") com.mannschaft.app.team.entity.TeamOrgAffiliationDirection direction,
            @Param("groupId") java.util.UUID groupId,
            org.springframework.data.domain.Pageable pageable);

    /**
     * 組織側の承認: 条件付き UPDATE（{@code id, organization_id, PENDING, TEAM_APPLY}。§4.1・§6.2 step 5）。
     * 確定グループを書き、添え書きは NULL に戻す（PII を残さない。§5.3）。
     *
     * <p>{@code responded_at} / {@code updated_at} は UTC 壁時計の DATETIME（JPA 経路と同じ格納基準）。
     * Java の日時型をプレースホルダへ束縛すると JDBC のタイムゾーン変換に依存するため、承認の瞬間をエポック秒で渡し、
     * {@code TIMESTAMPADD} で UTC 壁時計へ戻す（{@code TeamOrgAffiliationRestrictionRepository} と同じ作法。
     * 時刻はアプリの時計から渡すので、IT で固定できる）。</p>
     *
     * @param groupId 確定グループ（未分類なら {@link #approvePendingApplicationUnassigned} を使う）
     * @return 更新した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE team_org_memberships
               SET status = 'ACTIVE', group_id = :groupId, message = NULL, responded_by = :respondedBy,
                   responded_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00'),
                   updated_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00')
             WHERE id = :id AND organization_id = :organizationId
               AND status = 'PENDING' AND direction = 'TEAM_APPLY'
            """, nativeQuery = true)
    int approvePendingApplication(@Param("id") Long id,
                                  @Param("organizationId") Long organizationId,
                                  @Param("groupId") java.util.UUID groupId,
                                  @Param("respondedBy") Long respondedBy,
                                  @Param("respondedAtEpochSecond") long respondedAtEpochSecond);

    /**
     * {@link #approvePendingApplication} の未分類（{@code group_id = NULL}）版。型のない null のバインドを避けるため分けている。
     *
     * @return 更新した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
            UPDATE team_org_memberships
               SET status = 'ACTIVE', group_id = NULL, message = NULL, responded_by = :respondedBy,
                   responded_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00'),
                   updated_at = TIMESTAMPADD(SECOND, :respondedAtEpochSecond, '1970-01-01 00:00:00')
             WHERE id = :id AND organization_id = :organizationId
               AND status = 'PENDING' AND direction = 'TEAM_APPLY'
            """, nativeQuery = true)
    int approvePendingApplicationUnassigned(@Param("id") Long id,
                                            @Param("organizationId") Long organizationId,
                                            @Param("respondedBy") Long respondedBy,
                                            @Param("respondedAtEpochSecond") long respondedAtEpochSecond);

    /**
     * 組織側の拒否: 条件付き DELETE（{@code id, organization_id, PENDING, TEAM_APPLY}。§4.1・§6.3 step 3）。
     *
     * @return 削除した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.PENDING "
        + "AND m.direction = com.mannschaft.app.team.entity.TeamOrgAffiliationDirection.TEAM_APPLY")
    int deletePendingApplicationOfOrganization(@Param("id") Long id, @Param("organizationId") Long organizationId);

    // ========================================================================
    // F01.2.1 2-D: 離脱・除名（§6.6）と、アーカイブ・削除の片付け（§4.5・§6.9）
    // ========================================================================

    /**
     * 離脱・除名: 条件付き DELETE（{@code id, team_id, organization_id, ACTIVE}。§4.1・§6.6）。
     *
     * @return 削除した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM TeamOrgMembershipEntity m WHERE m.id = :id AND m.teamId = :teamId "
        + "AND m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.ACTIVE")
    int deleteActiveMembership(@Param("id") Long id, @Param("teamId") Long teamId,
                               @Param("organizationId") Long organizationId);

    /**
     * 組織の PENDING（申請・招待の両方向）を {@code SELECT ... FOR UPDATE} で ID 昇順に引く
     * （組織のアーカイブ・論理削除の片付け。消す行と通知する行を一致させるため、ロックしてから消す）。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.organizationId = :organizationId "
        + "AND m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.PENDING "
        + "ORDER BY m.id ASC")
    List<TeamOrgMembershipEntity> findPendingByOrganizationIdForUpdate(@Param("organizationId") Long organizationId);

    /**
     * チームの加盟（{@code status} 指定なしなら PENDING・ACTIVE とも）を {@code SELECT ... FOR UPDATE} で ID 昇順に引く
     * （チームのアーカイブ・論理削除の片付け）。
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.teamId = :teamId ORDER BY m.id ASC")
    List<TeamOrgMembershipEntity> findAllByTeamIdForUpdate(@Param("teamId") Long teamId);

    /**
     * 片付けで、ロック済みの行を ID 集合で物理削除する（呼び出し側が先に {@code FOR UPDATE} で引いた行だけを渡す）。
     *
     * @return 削除した行数
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM TeamOrgMembershipEntity m WHERE m.id IN :ids")
    int deleteByIdIn(@Param("ids") java.util.Collection<Long> ids);

    /**
     * 招待の受信通知を outbox に予約した瞬間を記録する（F01.2.1 2-D・§4.5）。呼び出し側が同じ tx で
     * 行を {@code FOR UPDATE} で確かめ、通知を予約するときだけ呼ぶ。時刻はエポック秒で渡し UTC 壁時計へ戻す（§4.6）。
     *
     * @return 更新した行数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE team_org_memberships SET invite_notified_at = "
            + "TIMESTAMPADD(SECOND, :epochSecond, '1970-01-01 00:00:00') "
            + "WHERE id = :id AND status = 'PENDING' AND direction = 'ORG_INVITE'", nativeQuery = true)
    int markInviteNotified(@Param("id") Long id, @Param("epochSecond") long epochSecond);

    /**
     * 片付けの回復バッチ（{@code TeamOrgLifecycleCleanupBatch}）: PENDING の行がある組織ごとに、PENDING が記録した組織の
     * 閉鎖の世代の最小値を組織 ID の昇順に返す（組織の状態は organization ドメインのポートで確かめる。組織の表は team ドメインから
     * JOIN しない）。「閉鎖より前に作られた PENDING が残っている」組織（最小値 &lt; 組織のいまの世代）を、アーカイブ解除済みでも
     * 拾うのに使う（§4.5）。
     */
    @Query("SELECT m.organizationId AS organizationId, MIN(m.orgClosureGeneration) AS oldestOrgClosureGeneration "
        + "FROM TeamOrgMembershipEntity m "
        + "WHERE m.status = com.mannschaft.app.team.entity.TeamOrgMembershipEntity$Status.PENDING "
        + "GROUP BY m.organizationId ORDER BY m.organizationId")
    List<PendingClosureGenerationByOrganizationRow> findOldestPendingOrgClosureGenerationByOrganization();

    /**
     * 片付けの回復バッチ: 片付けが残っているチームの ID を昇順に返す。アーカイブ済みのチームの PENDING と、
     * 論理削除済み（または行の無い）チームの加盟（PENDING・ACTIVE とも）と、アーカイブ解除・復元済みのチームに残った
     * 閉鎖より前に作られた PENDING（記録したチームの世代 &lt; {@code teams.closure_generation}）が対象（チームの表は同じ
     * team ドメイン。{@code @SQLRestriction} を通さず削除済みを見るためネイティブで読む）。
     */
    @Query(value = "SELECT DISTINCT m.team_id FROM team_org_memberships m "
            + "LEFT JOIN teams t ON t.id = m.team_id "
            + "WHERE t.id IS NULL OR t.deleted_at IS NOT NULL "
            + "OR (t.archived_at IS NOT NULL AND m.status = 'PENDING') "
            + "OR (m.status = 'PENDING' AND m.team_closure_generation < t.closure_generation) ORDER BY m.team_id",
            nativeQuery = true)
    List<Number> findTeamIdsNeedingLifecycleCleanup();

    // ========================================================================
    // F01.2.1 7-A: PENDING の期限切れバッチ（§6.8）と孤児 group_id の修復バッチ（§7.3）
    // ========================================================================

    /**
     * 期限切れバッチの候補: 作成日時（{@code invited_at}。UTC の壁時計）が期限より前の PENDING（申請・招待の両方向）の ID を
     * 昇順に返す（ロックしない。最終の判定は {@link #findExpiredPendingByIdForUpdate} がロックの下で行う）。
     * 期限はエポック秒で渡し、{@code TIMESTAMPADD} で UTC の壁時計へ戻す（§4.6。JDBC のタイムゾーン変換に依存しない）。
     * 索引 {@code (status, invited_at)} を使う。
     */
    @Query(value = "SELECT m.id FROM team_org_memberships m WHERE m.status = 'PENDING' "
            + "AND m.invited_at < TIMESTAMPADD(SECOND, :thresholdEpochSecond, '1970-01-01 00:00:00') ORDER BY m.id",
            nativeQuery = true)
    List<Number> findExpiredPendingIds(@Param("thresholdEpochSecond") long thresholdEpochSecond);

    /**
     * 加盟行のチーム ID だけを読む（期限切れでチーム行 → 加盟行の順にロックするため。Entity を永続化コンテキストに載せない）。
     */
    @Query("SELECT m.teamId FROM TeamOrgMembershipEntity m WHERE m.id = :id")
    Optional<Long> findTeamIdById(@Param("id") Long id);

    /**
     * 期限切れの再確認: 加盟行を {@code SELECT ... FOR UPDATE} で取り、ロックの下でまだ PENDING で作成日時が期限より前のときだけ
     * 返す（承認・承諾・拒否・取下げ・片付けが先に確定していれば空。§6.8）。
     */
    @Query(value = "SELECT * FROM team_org_memberships WHERE id = :id AND status = 'PENDING' "
            + "AND invited_at < TIMESTAMPADD(SECOND, :thresholdEpochSecond, '1970-01-01 00:00:00') FOR UPDATE",
            nativeQuery = true)
    Optional<TeamOrgMembershipEntity> findExpiredPendingByIdForUpdate(
            @Param("id") Long id, @Param("thresholdEpochSecond") long thresholdEpochSecond);

    /**
     * 孤児修復バッチの候補: グループが割り当てられている (組織, グループ) の組を重複なく返す（ACTIVE・PENDING とも。ロックしない）。
     * グループの生存は organization ドメインのポートで確かめる（グループの表は team ドメインから JOIN しない）。
     */
    @Query("SELECT DISTINCT m.organizationId AS organizationId, m.groupId AS groupId FROM TeamOrgMembershipEntity m "
        + "WHERE m.groupId IS NOT NULL")
    List<TeamOrgGroupProjection> findDistinctOrganizationGroupPairs();

    /**
     * GDPR の個人データ収集（F01.2.1 §15・AC-G127）: そのユーザーが起こした（{@code invited_by}）か応答した
     * （{@code responded_by}）加盟を ID 昇順に返す。
     */
    @Query("SELECT m FROM TeamOrgMembershipEntity m WHERE m.invitedBy = :userId OR m.respondedBy = :userId "
        + "ORDER BY m.id ASC")
    List<TeamOrgMembershipEntity> findByOperatorUserId(@Param("userId") Long userId);
}
