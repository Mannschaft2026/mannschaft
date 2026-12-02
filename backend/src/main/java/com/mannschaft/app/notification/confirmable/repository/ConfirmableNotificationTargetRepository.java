package com.mannschaft.app.notification.confirmable.repository;

import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationTargetEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/**
 * CMP-260920-1040 F04.9 確認通知の送信時点の宛先ターゲットリポジトリ。
 */
public interface ConfirmableNotificationTargetRepository
        extends JpaRepository<ConfirmableNotificationTargetEntity, UUID> {

    /**
     * 確認通知 1 件の宛先ターゲットを「今の所属関係」で展開する共通の CTE 群（{@code WITH RECURSIVE ... }）。
     *
     * <p>配信のキーセット展開（{@link #findConfirmableTargetRecipientsKeyset}）・総数（{@link #countConfirmableTargetRecipients}）・
     * 脱退時と受信者本人の読み取り時の「今も宛先になれるか」（{@link #countCurrentTargetRecipient}）・
     * 「脱退で見せなくするべきか」（{@link #countHiddenByLeaving}）が、同じ 1 つの定義を使う
     * （CMP-261002-1602。配信と脱退の判定がずれないようにするため、展開の定義はここだけに置く）。
     * パラメータは {@code :notificationId} と {@code :maxDepth}。定義する CTE は {@code org_tree}（ORGANIZATION
     * ターゲットを根とする現在の組織ツリー）・{@code team_targets}（採用された TEAM ターゲット）・
     * {@code active_org_teams}（ツリー内の組織に今 ACTIVE で所属するチーム）ほか。</p>
     */
    String TARGET_EXPANSION_CTES =
            "WITH RECURSIVE send_org_tree (id, depth) AS ( "
            + "    SELECT o0.id, 0 FROM organizations o0 "
            + "      JOIN confirmable_notifications n ON n.scope_id = o0.id "
            + "      WHERE n.id = :notificationId AND n.scope_type = 'ORGANIZATION' AND o0.deleted_at IS NULL "
            + "  UNION ALL "
            + "    SELECT c0.id, p0.depth + 1 FROM organizations c0 "
            + "      JOIN send_org_tree p0 ON c0.parent_organization_id = p0.id "
            + "      WHERE c0.deleted_at IS NULL AND p0.depth < :maxDepth "
            + "), send_active_org_teams (team_id) AS ( "
            + "    SELECT DISTINCT tom0.team_id FROM team_org_memberships tom0 "
            + "      WHERE tom0.organization_id IN (SELECT id FROM send_org_tree) AND tom0.status = 'ACTIVE' "
            + "), valid_org_target_ids (id) AS ( "
            // CMP-260920-1040是正（Codex P1・§8.1）: ORGANIZATION ターゲットは「送信組織を頂点とする現在のツリー」
            // に含まれるものだけを採用する（ターゲット自身が別の親の下へ移った場合は0人として扱う・AC-38）。
            + "    SELECT t.target_id FROM confirmable_notification_targets t "
            + "      WHERE t.confirmable_notification_id = :notificationId AND t.target_type = 'ORGANIZATION' "
            + "        AND t.target_id IN (SELECT id FROM send_org_tree) "
            + "), valid_team_target_ids (id) AS ( "
            // TEAM ターゲットは、組織スコープの送信では「送信組織ツリー内のいずれかの組織に現時点で ACTIVE
            // 所属している」チームだけ、チームスコープの送信では自チームだけを採用する（§8.1・AC-37・AC-39）。
            + "    SELECT t2.target_id FROM confirmable_notification_targets t2 "
            + "      JOIN confirmable_notifications n2 ON n2.id = t2.confirmable_notification_id "
            + "      WHERE t2.confirmable_notification_id = :notificationId AND t2.target_type = 'TEAM' "
            + "        AND ( "
            + "          (n2.scope_type = 'ORGANIZATION' AND t2.target_id IN (SELECT team_id FROM send_active_org_teams)) "
            + "          OR (n2.scope_type = 'TEAM' AND t2.target_id = n2.scope_id) "
            + "        ) "
            + "), org_tree (id, depth) AS ( "
            + "    SELECT o.id, 0 FROM organizations o "
            + "      JOIN valid_org_target_ids v ON v.id = o.id "
            + "      WHERE o.deleted_at IS NULL "
            + "  UNION ALL "
            + "    SELECT c.id, p.depth + 1 FROM organizations c "
            + "      JOIN org_tree p ON c.parent_organization_id = p.id "
            + "      WHERE c.deleted_at IS NULL AND p.depth < :maxDepth "
            + "), team_targets (team_id) AS ( "
            + "    SELECT id FROM valid_team_target_ids "
            + "), active_org_teams (team_id) AS ( "
            + "    SELECT DISTINCT tom.team_id FROM team_org_memberships tom "
            + "      WHERE tom.organization_id IN (SELECT id FROM org_tree) AND tom.status = 'ACTIVE' "
            + ") ";

    /**
     * 確認通知IDに紐づくターゲット一覧を取得する。
     *
     * @param confirmableNotificationId 確認通知ID
     * @return ターゲット一覧
     */
    List<ConfirmableNotificationTargetEntity> findByConfirmableNotificationId(Long confirmableNotificationId);

    /**
     * 指定した組織を根とする組織ツリー（自身＋全子孫）の ID 一覧を取得する（AC-12・AC-35）。
     *
     * <p>{@code ConfirmableTargetAuthorizationValidator} の認可検証専用。{@code OrgFanoutRecipientSource}
     * / {@code UserRoleRepository#findDistributionUserIdsForOrganizationRecursiveKeyset} と同じ
     * 再帰 CTE 構造・深さ上限（{@code maxDepth}）を用いる。N（ターゲット件数）に依らず 1 クエリで完結する
     * （AC-35）。</p>
     */
    @Query(value =
            "WITH RECURSIVE org_tree (id, depth) AS ( "
            + "    SELECT o.id, 0 FROM organizations o "
            + "      WHERE o.id = :rootOrganizationId AND o.deleted_at IS NULL "
            + "  UNION ALL "
            + "    SELECT c.id, p.depth + 1 FROM organizations c "
            + "      JOIN org_tree p ON c.parent_organization_id = p.id "
            + "      WHERE c.deleted_at IS NULL AND p.depth < :maxDepth "
            + ") SELECT id FROM org_tree",
            nativeQuery = true)
    List<Long> findOrganizationTreeIds(
            @Param("rootOrganizationId") long rootOrganizationId, @Param("maxDepth") int maxDepth);

    /**
     * 指定したチームID集合のうち、指定した組織ID集合（通常は組織ツリーのID一覧）のいずれかに
     * {@code ACTIVE} で所属しているチームIDだけを返す（AC-13・AC-35）。
     *
     * <p>{@code teamIds} の件数に関わらず 1 クエリで完結する（IN 句のサイズは増えるが往復回数は増えない）。</p>
     */
    @Query(value =
            "SELECT DISTINCT tom.team_id FROM team_org_memberships tom "
            + "WHERE tom.team_id IN (:teamIds) AND tom.status = 'ACTIVE' "
            + "AND tom.organization_id IN (:organizationIds)",
            nativeQuery = true)
    List<Long> findActiveTeamIdsWithinOrganizations(
            @Param("teamIds") List<Long> teamIds, @Param("organizationIds") List<Long> organizationIds);

    /**
     * 確認通知の宛先ターゲット（{@code confirmable_notification_targets}）を「ワーカーが処理する時点の
     * 所属関係」で展開し、受信者をキーセットページングで返す（軍議第8版確定稿 §3.2・§8.1・AC-1〜7・
     * AC-37〜39）。
     *
     * <p>ORGANIZATION ターゲットは、そのターゲット群を根とする組織ツリー（子孫組織まで、現時点の
     * {@code parent_organization_id} で再計算。§8.1・AC-38）の直属メンバー ∪ ツリー内組織に現時点で
     * ACTIVE 所属するチームのメンバー（§8.1・AC-37・AC-39）を展開する。TEAM ターゲットは、そのチームの
     * 現在の在籍メンバーを（組織の所属状態に関わらず）展開する。純 SUPPORTER は除外し（{@code includeSupporters}
     * トグル）、生存ユーザーに限り、送信者本人（{@code confirmable_notifications.created_by}）を除外し、
     * DISTINCT で一意化する（AC-2〜4）。</p>
     *
     * <p>{@code UserRoleRepository#findDistributionUserIdsForOrganizationRecursiveKeyset} と同型の
     * 「候補集合を枝内で {@code LIMIT :chunk} し、外側で DISTINCT する」keyset 構造を踏襲する。</p>
     */
    @Query(value =
            TARGET_EXPANSION_CTES
            + "SELECT DISTINCT CAST(cand.user_id AS SIGNED) AS uid, cand.locale AS locale FROM ( "
            + "  ( SELECT DISTINCT ur.user_id AS user_id, u.locale AS locale FROM user_roles ur "
            + "      JOIN users u ON u.id = ur.user_id "
            + "      WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE' "
            + "        AND ur.user_id > :cursor "
            + "        AND ur.user_id <> COALESCE((SELECT n.created_by FROM confirmable_notifications n WHERE n.id = :notificationId), 0) "
            + "        AND ( ur.organization_id IN (SELECT id FROM org_tree) "
            + "              OR ur.team_id IN (SELECT team_id FROM active_org_teams) "
            + "              OR ur.team_id IN (SELECT team_id FROM team_targets) ) "
            + "        AND ( :includeSupporters = TRUE OR NOT ( "
            + "          EXISTS ( SELECT 1 FROM memberships ms WHERE ms.user_id = ur.user_id "
            + "            AND ms.left_at IS NULL AND ms.role_kind = 'SUPPORTER' AND ( "
            + "              (ms.scope_type = 'ORGANIZATION' AND ms.scope_id IN (SELECT id FROM org_tree)) "
            + "              OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "              OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "          AND NOT EXISTS ( SELECT 1 FROM memberships ms2 WHERE ms2.user_id = ur.user_id "
            + "            AND ms2.left_at IS NULL AND ms2.role_kind = 'MEMBER' AND ( "
            + "              (ms2.scope_type = 'ORGANIZATION' AND ms2.scope_id IN (SELECT id FROM org_tree)) "
            + "              OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "              OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "        ) ) "
            + "      ORDER BY user_id ASC LIMIT :chunk ) "
            + "  UNION "
            + "  ( SELECT DISTINCT ms0.user_id AS user_id, u2.locale AS locale FROM memberships ms0 "
            + "      JOIN users u2 ON u2.id = ms0.user_id "
            + "      WHERE u2.deleted_at IS NULL AND u2.status = 'ACTIVE' "
            + "        AND ms0.left_at IS NULL AND ms0.user_id > :cursor "
            + "        AND ms0.user_id <> COALESCE((SELECT n2.created_by FROM confirmable_notifications n2 WHERE n2.id = :notificationId), 0) "
            + "        AND ( (ms0.scope_type = 'ORGANIZATION' AND ms0.scope_id IN (SELECT id FROM org_tree)) "
            + "              OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "              OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM team_targets)) ) "
            + "        AND ( :includeSupporters = TRUE OR NOT ( "
            + "          EXISTS ( SELECT 1 FROM memberships ms3 WHERE ms3.user_id = ms0.user_id "
            + "            AND ms3.left_at IS NULL AND ms3.role_kind = 'SUPPORTER' AND ( "
            + "              (ms3.scope_type = 'ORGANIZATION' AND ms3.scope_id IN (SELECT id FROM org_tree)) "
            + "              OR (ms3.scope_type = 'TEAM' AND ms3.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "              OR (ms3.scope_type = 'TEAM' AND ms3.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "          AND NOT EXISTS ( SELECT 1 FROM memberships ms4 WHERE ms4.user_id = ms0.user_id "
            + "            AND ms4.left_at IS NULL AND ms4.role_kind = 'MEMBER' AND ( "
            + "              (ms4.scope_type = 'ORGANIZATION' AND ms4.scope_id IN (SELECT id FROM org_tree)) "
            + "              OR (ms4.scope_type = 'TEAM' AND ms4.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "              OR (ms4.scope_type = 'TEAM' AND ms4.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "        ) ) "
            + "      ORDER BY user_id ASC LIMIT :chunk ) "
            + ") cand "
            + "ORDER BY uid ASC",
            nativeQuery = true)
    List<Object[]> findConfirmableTargetRecipientsKeyset(
            @Param("notificationId") long notificationId,
            @Param("includeSupporters") boolean includeSupporters,
            @Param("maxDepth") int maxDepth,
            @Param("cursor") long cursor,
            @Param("chunk") int chunk,
            Pageable pageable);

    /**
     * {@link #findConfirmableTargetRecipientsKeyset} と同一母集団の総数を返す（プレビュー・AC-20）。
     */
    @Query(value =
            TARGET_EXPANSION_CTES
            + "SELECT COUNT(DISTINCT cand.user_id) FROM ( "
            + "  SELECT ur.user_id AS user_id FROM user_roles ur "
            + "    WHERE ur.user_id <> COALESCE((SELECT n.created_by FROM confirmable_notifications n WHERE n.id = :notificationId), 0) "
            + "      AND ( ur.organization_id IN (SELECT id FROM org_tree) "
            + "            OR ur.team_id IN (SELECT team_id FROM active_org_teams) "
            + "            OR ur.team_id IN (SELECT team_id FROM team_targets) ) "
            + "  UNION "
            + "  SELECT ms0.user_id AS user_id FROM memberships ms0 "
            + "    WHERE ms0.left_at IS NULL "
            + "      AND ms0.user_id <> COALESCE((SELECT n2.created_by FROM confirmable_notifications n2 WHERE n2.id = :notificationId), 0) "
            + "      AND ( (ms0.scope_type = 'ORGANIZATION' AND ms0.scope_id IN (SELECT id FROM org_tree)) "
            + "            OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "            OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM team_targets)) ) "
            + ") cand "
            + "JOIN users u ON u.id = cand.user_id "
            + "WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE' "
            + "  AND ( "
            + "    :includeSupporters = TRUE "
            + "    OR NOT ( "
            + "      EXISTS ( SELECT 1 FROM memberships ms WHERE ms.user_id = cand.user_id "
            + "        AND ms.left_at IS NULL AND ms.role_kind = 'SUPPORTER' AND ( "
            + "          (ms.scope_type = 'ORGANIZATION' AND ms.scope_id IN (SELECT id FROM org_tree)) "
            + "          OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "          OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "      AND NOT EXISTS ( SELECT 1 FROM memberships ms2 WHERE ms2.user_id = cand.user_id "
            + "        AND ms2.left_at IS NULL AND ms2.role_kind = 'MEMBER' AND ( "
            + "          (ms2.scope_type = 'ORGANIZATION' AND ms2.scope_id IN (SELECT id FROM org_tree)) "
            + "          OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "          OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "    ) "
            + "  )",
            nativeQuery = true)
    long countConfirmableTargetRecipients(
            @Param("notificationId") long notificationId,
            @Param("includeSupporters") boolean includeSupporters,
            @Param("maxDepth") int maxDepth);

    /**
     * まだ永続化されていないターゲット候補（プレビュー・AC-20・AC-35）の見込み受信者数を返す。
     *
     * <p>{@link #countConfirmableTargetRecipients} と同じ母集団規則を用いるが、種となる ORGANIZATION /
     * TEAM のターゲットIDをテーブル参照ではなくパラメータのリストで受け取る点だけが異なる
     * （送信前のプレビューでは {@code confirmable_notification_targets} 行がまだ存在しないため）。</p>
     *
     * @param sendScopeType         送信スコープ種別（{@code ORGANIZATION}/{@code TEAM}。§8.1 と同じ判定に揃える）
     * @param sendScopeId           送信スコープID
     * @param organizationTargetIds ORGANIZATION ターゲットのID一覧（空でも可）
     * @param teamTargetIds         TEAM ターゲットのID一覧（空でも可）
     * @param excludeUserId         除外するユーザーID（送信者本人。AC-3 相当）
     */
    @Query(value =
            "WITH RECURSIVE send_org_tree (id, depth) AS ( "
            + "    SELECT o0.id, 0 FROM organizations o0 "
            + "      WHERE o0.id = :sendScopeId AND :sendScopeType = 'ORGANIZATION' AND o0.deleted_at IS NULL "
            + "  UNION ALL "
            + "    SELECT c0.id, p0.depth + 1 FROM organizations c0 "
            + "      JOIN send_org_tree p0 ON c0.parent_organization_id = p0.id "
            + "      WHERE c0.deleted_at IS NULL AND p0.depth < :maxDepth "
            + "), send_active_org_teams (team_id) AS ( "
            + "    SELECT DISTINCT tom0.team_id FROM team_org_memberships tom0 "
            + "      WHERE tom0.organization_id IN (SELECT id FROM send_org_tree) AND tom0.status = 'ACTIVE' "
            + "), org_tree (id, depth) AS ( "
            + "    SELECT o.id, 0 FROM organizations o "
            + "      WHERE o.id IN (:organizationTargetIds) AND o.deleted_at IS NULL "
            + "        AND o.id IN (SELECT id FROM send_org_tree) "
            + "  UNION ALL "
            + "    SELECT c.id, p.depth + 1 FROM organizations c "
            + "      JOIN org_tree p ON c.parent_organization_id = p.id "
            + "      WHERE c.deleted_at IS NULL AND p.depth < :maxDepth "
            + "), team_targets (team_id) AS ( "
            + "    SELECT :sendScopeId AS team_id "
            + "      WHERE :sendScopeType = 'TEAM' AND :sendScopeId IN (:teamTargetIds) "
            + "    UNION "
            + "    SELECT sat.team_id FROM send_active_org_teams sat "
            + "      WHERE :sendScopeType = 'ORGANIZATION' AND sat.team_id IN (:teamTargetIds) "
            + "), active_org_teams (team_id) AS ( "
            + "    SELECT DISTINCT tom.team_id FROM team_org_memberships tom "
            + "      WHERE tom.organization_id IN (SELECT id FROM org_tree) AND tom.status = 'ACTIVE' "
            + ") "
            + "SELECT COUNT(DISTINCT cand.user_id) FROM ( "
            + "  SELECT ur.user_id AS user_id FROM user_roles ur "
            + "    WHERE ur.user_id <> COALESCE(:excludeUserId, 0) "
            + "      AND ( ur.organization_id IN (SELECT id FROM org_tree) "
            + "            OR ur.team_id IN (SELECT team_id FROM active_org_teams) "
            + "            OR ur.team_id IN (SELECT team_id FROM team_targets) ) "
            + "  UNION "
            + "  SELECT ms0.user_id AS user_id FROM memberships ms0 "
            + "    WHERE ms0.left_at IS NULL "
            + "      AND ms0.user_id <> COALESCE(:excludeUserId, 0) "
            + "      AND ( (ms0.scope_type = 'ORGANIZATION' AND ms0.scope_id IN (SELECT id FROM org_tree)) "
            + "            OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "            OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM team_targets)) ) "
            + ") cand "
            + "JOIN users u ON u.id = cand.user_id "
            + "WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE' "
            + "  AND ( "
            + "    :includeSupporters = TRUE "
            + "    OR NOT ( "
            + "      EXISTS ( SELECT 1 FROM memberships ms WHERE ms.user_id = cand.user_id "
            + "        AND ms.left_at IS NULL AND ms.role_kind = 'SUPPORTER' AND ( "
            + "          (ms.scope_type = 'ORGANIZATION' AND ms.scope_id IN (SELECT id FROM org_tree)) "
            + "          OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "          OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "      AND NOT EXISTS ( SELECT 1 FROM memberships ms2 WHERE ms2.user_id = cand.user_id "
            + "        AND ms2.left_at IS NULL AND ms2.role_kind = 'MEMBER' AND ( "
            + "          (ms2.scope_type = 'ORGANIZATION' AND ms2.scope_id IN (SELECT id FROM org_tree)) "
            + "          OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "          OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "    ) "
            + "  )",
            nativeQuery = true)
    long countAdHocTargetRecipients(
            @Param("sendScopeType") String sendScopeType,
            @Param("sendScopeId") Long sendScopeId,
            @Param("organizationTargetIds") List<Long> organizationTargetIds,
            @Param("teamTargetIds") List<Long> teamTargetIds,
            @Param("includeSupporters") boolean includeSupporters,
            @Param("maxDepth") int maxDepth,
            @Param("excludeUserId") Long excludeUserId);

    /**
     * CMP-261002-1602: 「{@code users u} の 1 行が、今この確認通知の宛先に入る」ことを表す WHERE 条件
     * （{@link #TARGET_EXPANSION_CTES} の後に使う。パラメータは {@code :userId}・{@code :notificationId}・
     * {@code :includeSupporters}）。
     *
     * <p>{@link #findConfirmableTargetRecipientsKeyset} と同じ母集団規則（直属・ツリー内チーム・TEAM ターゲットの在籍
     * （{@code user_roles} と {@code memberships} の両経路）、生存ユーザー、送信者本人を除く、純 SUPPORTER の除外）を
     * 1 人について評価する。{@link #countCurrentTargetRecipient} と {@link #countHiddenByLeaving} が共有する
     * （判定の定義をここだけに置くため）。</p>
     */
    String CURRENT_TARGET_USER_CONDITION =
            "u.id = :userId AND u.deleted_at IS NULL AND u.status = 'ACTIVE' "
            + "  AND u.id <> COALESCE((SELECT n.created_by FROM confirmable_notifications n WHERE n.id = :notificationId), 0) "
            + "  AND ( "
            + "    EXISTS ( SELECT 1 FROM user_roles ur WHERE ur.user_id = u.id "
            + "      AND ( ur.organization_id IN (SELECT id FROM org_tree) "
            + "            OR ur.team_id IN (SELECT team_id FROM active_org_teams) "
            + "            OR ur.team_id IN (SELECT team_id FROM team_targets) ) ) "
            + "    OR EXISTS ( SELECT 1 FROM memberships ms0 WHERE ms0.user_id = u.id AND ms0.left_at IS NULL "
            + "      AND ( (ms0.scope_type = 'ORGANIZATION' AND ms0.scope_id IN (SELECT id FROM org_tree)) "
            + "            OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "            OR (ms0.scope_type = 'TEAM' AND ms0.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "  ) "
            + "  AND ( :includeSupporters = TRUE OR NOT ( "
            + "    EXISTS ( SELECT 1 FROM memberships ms WHERE ms.user_id = u.id "
            + "      AND ms.left_at IS NULL AND ms.role_kind = 'SUPPORTER' AND ( "
            + "        (ms.scope_type = 'ORGANIZATION' AND ms.scope_id IN (SELECT id FROM org_tree)) "
            + "        OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "        OR (ms.scope_type = 'TEAM' AND ms.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "    AND NOT EXISTS ( SELECT 1 FROM memberships ms2 WHERE ms2.user_id = u.id "
            + "      AND ms2.left_at IS NULL AND ms2.role_kind = 'MEMBER' AND ( "
            + "        (ms2.scope_type = 'ORGANIZATION' AND ms2.scope_id IN (SELECT id FROM org_tree)) "
            + "        OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM active_org_teams)) "
            + "        OR (ms2.scope_type = 'TEAM' AND ms2.scope_id IN (SELECT team_id FROM team_targets)) ) ) "
            + "  ) ) ";

    /**
     * CMP-261002-1602: 指定ユーザーが<b>今も</b>この確認通知の宛先になれるかを返す（なれるなら 1、なれなければ 0）。
     *
     * <p>{@link #TARGET_EXPANSION_CTES}（配信と同じ展開）と {@link #CURRENT_TARGET_USER_CONDITION} で 1 人を評価する。
     * 宛先ターゲットの行が無い確認通知（受信者を明示した同期送信）は、展開が空なので常に 0。</p>
     *
     * @param notificationId    確認通知ID（親）
     * @param userId            判定するユーザーID
     * @param includeSupporters 純 SUPPORTER を含めるか（配信ジョブと同じ値。確認通知は false）
     * @param maxDepth          組織ツリーの深さ上限（配信と同じ値）
     * @return 宛先になれるなら 1、なれなければ 0
     */
    @Query(value =
            TARGET_EXPANSION_CTES
            + "SELECT COUNT(*) FROM users u WHERE " + CURRENT_TARGET_USER_CONDITION,
            nativeQuery = true)
    long countCurrentTargetRecipient(
            @Param("notificationId") long notificationId,
            @Param("userId") long userId,
            @Param("includeSupporters") boolean includeSupporters,
            @Param("maxDepth") int maxDepth);

    /**
     * CMP-261002-1602: 脱退によって、本人にこの確認通知を見せなくするべきかを 1 本の SQL で返す（べきなら 1、でなければ 0）。
     *
     * <p>条件は「指定した組織・チームのどれかが、この確認通知の宛先の展開（{@link #TARGET_EXPANSION_CTES}）に<b>今</b>
     * 含まれる」かつ「本人が今は宛先に入らない（{@link #CURRENT_TARGET_USER_CONDITION} を満たさない）」。
     * 組織は {@code org_tree}（ORGANIZATION ターゲットを根とするツリー）、チームは {@code active_org_teams}
     * （ツリー内の組織に ACTIVE 所属）か {@code team_targets}（採用された TEAM ターゲット）に入っていれば経路とみなす。
     * 抜けたスコープが経路に無い（脱退と関係のない理由で宛先から外れた）人は巻き込まない。展開は 1 回だけ行う
     * （経路の判定と宛先の判定で CTE を共有する）。空の ID 一覧は渡さない（呼び出し側が実在しない ID {@code 0} を詰める）。</p>
     *
     * @param notificationId    確認通知ID（親）
     * @param userId            本人
     * @param organizationIds   脱退した組織ID（空にしない）
     * @param teamIds           脱退したチームID（空にしない）
     * @param includeSupporters 純 SUPPORTER を含めるか（配信ジョブと同じ値。確認通知は false）
     * @param maxDepth          組織ツリーの深さ上限（配信と同じ値）
     * @return 見せなくするべきなら 1、でなければ 0
     */
    @Query(value =
            TARGET_EXPANSION_CTES
            + "SELECT CASE WHEN ( "
            + "    EXISTS (SELECT 1 FROM org_tree WHERE id IN (:organizationIds)) "
            + "    OR EXISTS (SELECT 1 FROM active_org_teams WHERE team_id IN (:teamIds)) "
            + "    OR EXISTS (SELECT 1 FROM team_targets WHERE team_id IN (:teamIds)) "
            + "  ) AND NOT EXISTS (SELECT 1 FROM users u WHERE " + CURRENT_TARGET_USER_CONDITION + ") "
            + "THEN 1 ELSE 0 END",
            nativeQuery = true)
    long countHiddenByLeaving(
            @Param("notificationId") long notificationId,
            @Param("userId") long userId,
            @Param("organizationIds") List<Long> organizationIds,
            @Param("teamIds") List<Long> teamIds,
            @Param("includeSupporters") boolean includeSupporters,
            @Param("maxDepth") int maxDepth);
}
