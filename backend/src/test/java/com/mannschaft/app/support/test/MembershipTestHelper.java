package com.mannschaft.app.support.test;

import com.mannschaft.app.auth.entity.UserEmailConverter;
import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.common.visibility.RolePriority;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.entity.PermissionGroupEntity;
import com.mannschaft.app.role.entity.PermissionGroupPermissionEntity;
import com.mannschaft.app.role.entity.UserPermissionGroupEntity;
import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * 統合テスト用 memberships / user_roles INSERT ヘルパー。
 *
 * <p>F09.13 Phase 2-α-1 で Disabled テスト 2 件（{@code exportSinglePdf/Xlsx}）を再有効化する
 * にあたり、各統合テストで散発的にコピペされていた INSERT パターンを集約した。</p>
 *
 * <h3>2 系統の所属テーブル</h3>
 * <ul>
 *   <li>{@code memberships} — F00.5 で導入された「メンバーシップそのもの」テーブル
 *       （誰が・どのスコープに・いつ入退会したか）。{@link RoleKind} は MEMBER/SUPPORTER のみ。</li>
 *   <li>{@code user_roles} — 既存の権限ロール割当テーブル。
 *       {@code roles} を JOIN して role_name (ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER/SYSTEM_ADMIN) を解決する。
 *       {@link com.mannschaft.app.common.visibility.MembershipBatchQueryService} の判定はこちら。</li>
 * </ul>
 *
 * <p>マスキング判定（{@code PropertyWorkPackageMaskingService}）や F00 共通可視性基盤は
 * <strong>user_roles 側の role_name</strong> を見ている。よって ADMIN 相当の権限を要する
 * 統合テストでは {@link #insertUserRole} で {@code roles.id} の参照を作る必要がある。
 * {@link #insertMembership} だけでは MEMBER/SUPPORTER の所属は作れるが、ADMIN 判定は通らない。</p>
 *
 * <p>本ヘルパーは {@code @PersistenceContext EntityManager} を引数で受け取る static method 群
 * とし、テストクラス側からは {@code MembershipTestHelper.insertMembership(em, ...)} の形で呼ぶ。</p>
 */
public final class MembershipTestHelper {

    private MembershipTestHelper() {
        // util
    }

    /**
     * 認可契約テスト用に、固定 ID の ACTIVE ユーザーを作成する。
     *
     * <p>F09.14 以降、権限ロールだけが残った退会・停止ユーザーを認可しないため、
     * 実効ロール解決は users の ACTIVE 行も要求する。固定 userId だけで所属・権限を
     * 組み立てる契約テストは、このヘルパーで認証主体の実在も明示する。</p>
     */
    public static void insertActiveUser(EntityManager em, Long userId) {
        Number activeCount = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM users WHERE id = :id AND deleted_at IS NULL AND status = 'ACTIVE'")
                .setParameter("id", userId)
                .getSingleResult();
        if (activeCount.longValue() > 0) {
            return;
        }
        Number existingCount = (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id = :id")
                .setParameter("id", userId)
                .getSingleResult();
        if (existingCount.longValue() > 0) {
            Object row = em.createNativeQuery(
                            "SELECT CONCAT_WS(' / ', status, deleted_at, display_name, created_at) FROM users WHERE id = :id")
                    .setParameter("id", userId)
                    .getSingleResult();
            throw new IllegalStateException("認可契約の固定ユーザーが ACTIVE ではありません: userId=" + userId + " row=" + row);
        }
        String email = "auth-contract-" + userId + "@example.com";
        // 固定 ID は IDENTITY の JPA persist で指定できないため、同じ暗号化・照合 API を使う。
        UserEmailColumns columns = userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "id, email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:id, :ciphertext, :lookup, '契約', 'テスト', :displayName, 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("id", userId)
                .setParameter("ciphertext", columns.ciphertext())
                .setParameter("lookup", columns.lookup())
                .setParameter("displayName", "認可契約" + userId)
                .executeUpdate();
    }

    /** native INSERT 用に、製品と同じメール暗号列と照合列を生成する。 */
    public static UserEmailColumns userEmailColumns(EntityManager em, String email) {
        return new UserEmailColumns(new UserEmailConverter().convertToDatabaseColumn(email), emailLookup(em, email));
    }

    /** JDBC フィクスチャ用。呼び出し側のトランザクションに紐づく接続を使う。 */
    public static UserEmailColumns userEmailColumns(JdbcTemplate jdbc, String email) {
        return new UserEmailColumns(new UserEmailConverter().convertToDatabaseColumn(email),
                new UserEmailLookup(jdbc, com.mannschaft.app.auth.service.UserEmailKeySetHolder.get()).key(email));
    }

    public record UserEmailColumns(String ciphertext, String lookup) {
    }

    /** 論理削除済みも含め、メールに一致するユーザー ID を 1 件取得する。 */
    public static Long findUserIdByEmail(EntityManager em, String email) {
        String lookup = emailLookup(em, email);
        return ((Number) em.createNativeQuery("SELECT id FROM users WHERE email_lookup = :lookup")
                .setParameter("lookup", lookup).getSingleResult()).longValue();
    }

    private static String emailLookup(EntityManager em, String email) {
        return em.unwrap(Session.class).doReturningWork(connection ->
                new UserEmailLookup(new JdbcTemplate(new SingleConnectionDataSource(connection, true)),
                        com.mannschaft.app.auth.service.UserEmailKeySetHolder.get()).key(email));
    }

    /**
     * memberships へアクティブメンバーシップを 1 行 INSERT する。
     *
     * <p>{@code joined_at = NOW()}, {@code left_at = NULL}（アクティブ）, {@code created_at/updated_at = NOW()}
     * を自動で埋める。{@code invited_by} は NULL 固定（自己登録扱い）。</p>
     *
     * @param em         EntityManager（テストクラスの {@code @PersistenceContext} を渡す）
     * @param userId     所属ユーザー ID
     * @param scopeType  ORGANIZATION / TEAM
     * @param scopeId    teams.id または organizations.id
     * @param roleKind   MEMBER または SUPPORTER
     */
    public static void insertMembership(EntityManager em, Long userId,
                                        ScopeType scopeType, Long scopeId, RoleKind roleKind) {
        // roles テーブルへ role_kind に対応する行（MEMBER / SUPPORTER）を冪等 seed する。
        // 本番では Flyway V2.014 が roles を必ず投入するが、統合テスト環境（application-test.yml で
        // flyway.enabled=false・ddl-auto=create-drop）では roles が空。かつて所属フィクスチャは
        // insertUserRole("MEMBER"/"SUPPORTER") の副作用で roles 行を seed していたが、CMP-027 で
        // 所属を memberships-only へ移行し insertUserRole の MEMBER/SUPPORTER を禁じたため、
        // ここで seed しないと AccessControlService.resolveEffectiveRole /
        // hasRoleOrAbove が roleRepository.findByName("MEMBER") 空で priority を解決できず、
        // memberships のみのメンバーが権限判定で素通りに落ちる（本番と乖離した偽陰性）。
        // priority は正準表 RolePriority（V2.014 と一致）から採る。
        resolveRoleIdByName(em, roleKind.name());
        em.createNativeQuery(
                "INSERT INTO memberships ("
                        + "user_id, scope_type, scope_id, role_kind, "
                        + "joined_at, left_at, leave_reason, invited_by, "
                        + "created_at, updated_at) "
                        + "VALUES (:uid, :st, :sid, :rk, "
                        + "NOW(), NULL, NULL, NULL, "
                        + "NOW(), NOW())")
                .setParameter("uid", userId)
                .setParameter("st", scopeType.name())
                .setParameter("sid", scopeId)
                .setParameter("rk", roleKind.name())
                .executeUpdate();
        rejectDuplicateJoinedAt(em, userId, scopeType, scopeId);
    }

    /**
     * 直前に {@link #insertMembership} で作った行と同じ (user_id, scope_type, scope_id, joined_at) の在籍が他にあれば、
     * 分かりやすい例外で止める（CMP-261226-2306）。
     *
     * <p>本番の一意索引 {@code uq_memberships_history (user_id, scope_type, scope_id, joined_at)}（V60.004）は、
     * 統合テストのスキーマ（{@code ddl-auto=create}）には無い。同じ人・同じスコープの在籍を同じ秒に 2 行作ると
     * （加入 → 脱退 → 再加入を 1 秒以内に行う等。joined_at は秒精度）、本番では作れない行が共有 DB に残り、
     * 同じ JVM で後に走る、本番の索引を写して作る IT（{@code RoleChangeMembershipKindIT}）が Duplicate entry で落ちる。
     * 2 行目を作るときは、先の在籍行の joined_at と left_at を過去へずらしてから作ること。</p>
     *
     * <p>照合は INSERT の後に、作った行（{@code LAST_INSERT_ID()}）の joined_at そのものと比べる。INSERT の前に
     * 別の文の {@code NOW()} で照合すると秒の境目で誤検知・見逃しが起きるため。ロックを取らない普通の SELECT にして、
     * 競合を再現するテスト（別トランザクションで在籍を作るフック等）にロック待ちを持ち込まない。例外は呼び出し側の
     * トランザクションを巻き戻すので、作った行は残らない。</p>
     */
    private static void rejectDuplicateJoinedAt(EntityManager em, Long userId, ScopeType scopeType, Long scopeId) {
        Number sameKeyRows = (Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM memberships m JOIN memberships created ON created.id = LAST_INSERT_ID() "
                                + "WHERE m.user_id = created.user_id AND m.scope_type = created.scope_type "
                                + "AND m.scope_id = created.scope_id AND m.joined_at = created.joined_at")
                .getSingleResult();
        if (sameKeyRows.longValue() > 1) {
            throw new IllegalStateException("同じ人・同じスコープ・同じ joined_at の在籍を 2 行作ろうとしました（本番の一意索引 "
                    + "uq_memberships_history に反する）。再加入などで 2 行目を作るときは、先の在籍行の joined_at と "
                    + "left_at を過去へずらしてから作ること: userId=" + userId + " scopeType=" + scopeType
                    + " scopeId=" + scopeId);
        }
    }

    /**
     * user_roles へ権限ロール割当を 1 行 INSERT する。
     *
     * <p>{@code roles.name = roleName} の id を解決し、それを {@code role_id} に投入する。
     * roles テーブルには Flyway V2.014 で SYSTEM_ADMIN/ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER/GUEST が
     * seed 投入済の前提。</p>
     *
     * <p>SYSTEM_ADMIN を付与する場合は {@code teamId == null && organizationId == null} で呼ぶ
     * （プラットフォームレベル割当）。チーム ADMIN なら {@code teamId != null && organizationId == null}、
     * 組織 ADMIN なら {@code teamId == null && organizationId != null}。</p>
     *
     * @param em             EntityManager
     * @param userId         対象ユーザー
     * @param roleName       roles.name（"ADMIN" / "DEPUTY_ADMIN" / "MEMBER" / "SUPPORTER" / "SYSTEM_ADMIN"）
     * @param teamId         所属チーム（不要なら null）
     * @param organizationId 所属組織（不要なら null）
     */
    public static void insertUserRole(EntityManager em, Long userId, String roleName,
                                      Long teamId, Long organizationId) {
        // 所属ロール（MEMBER / SUPPORTER）を user_roles へ張ることは V60.010 以降の本番で
        // 成立しえない状態（memberships へ完全移行済）。これを許すとフィクスチャが「死んだ機能を
        // 永久に緑」に固定し、下向き再帰の memberships 取りこぼし（CMP-027）のような欠陥を隠す。
        // 所属は必ず {@link #insertMembership} で表現すること。ADMIN/DEPUTY_ADMIN/GUEST/SYSTEM_ADMIN
        // は権限ロールであり user_roles が正しい系統なので従来どおり許可する。
        if ("MEMBER".equals(roleName) || "SUPPORTER".equals(roleName)) {
            throw new IllegalArgumentException(
                    "所属ロール(MEMBER/SUPPORTER)は memberships で表現せよ。"
                            + "user_roles へ張るのは本番(V60.010移行後)で成立しえない: roleName=" + roleName);
        }
        Long roleId = resolveRoleIdByName(em, roleName);
        em.createNativeQuery(
                "INSERT INTO user_roles ("
                        + "user_id, role_id, team_id, organization_id, "
                        + "created_at, updated_at) "
                        + "VALUES (:uid, :rid, :tid, :oid, NOW(), NOW())")
                .setParameter("uid", userId)
                .setParameter("rid", roleId)
                .setParameter("tid", teamId)
                .setParameter("oid", organizationId)
                .executeUpdate();
    }

    /**
     * チームの DEPUTY_ADMIN に、権限グループ経由で指定の Permission を付与する（CMP-261125-2114）。
     *
     * <p>シフト管理は「ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN」だけに許可されるため、DEPUTY_ADMIN を
     * 管理者として使うテストはこのメソッドで {@code MANAGE_SHIFTS} を付ける。{@code permissions} 行が無ければ作り、
     * 対象チームの DEPUTY_ADMIN 向け権限グループを新規に作って付与する（既存のグループには触れない）。
     * 事前に {@link #insertUserRole} で当該チームの DEPUTY_ADMIN にしておくこと。</p>
     *
     * @param em             EntityManager
     * @param userId         付与先ユーザー
     * @param teamId         チーム ID
     * @param permissionName 付与する Permission 名（例: {@code "MANAGE_SHIFTS"}）
     */
    public static void grantTeamDeputyPermission(EntityManager em, Long userId, Long teamId, String permissionName) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT :pn, :pn, 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :pn)")
                .setParameter("pn", permissionName).executeUpdate();
        String groupName = "test-pg-" + java.util.UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, NULL, 'DEPUTY_ADMIN', :name, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("name", groupName).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                        + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = :pn")
                .setParameter("gid", groupId).setParameter("pn", permissionName).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) "
                        + "VALUES (:uid, :gid, NOW())")
                .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
    }

    /**
     * 任意のスコープ・対象ロールの権限グループを新規に作り、指定の Permission 群を含めて利用者に割り当てる
     * （CMP-261216-1048。担当スタッフの権限 SERVE_AS_STAFF の総当たり用）。
     *
     * <p>{@code permissions} 行が無ければ作る（{@code ddl-auto=create} の統合テストでは権限カタログが空のため）。
     * {@code teamId} と {@code organizationId} はどちらか一方だけを渡す。{@code userId} が null なら割り当てない。</p>
     *
     * @return 作成した権限グループの ID
     */
    public static Long assignPermissionGroup(EntityManager em, Long userId, Long teamId, Long organizationId,
                                             String targetRole, String... permissionNames) {
        String groupName = "test-pg-" + java.util.UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, :oid, :role, :name, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("oid", organizationId)
                .setParameter("role", targetRole).setParameter("name", groupName).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        for (String permissionName : permissionNames) {
            em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                            + "SELECT :pn, :pn, 'TEAM', NOW(), NOW() FROM DUAL "
                            + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = :pn)")
                    .setParameter("pn", permissionName).executeUpdate();
            em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                            + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = :pn")
                    .setParameter("gid", groupId).setParameter("pn", permissionName).executeUpdate();
        }
        if (userId != null) {
            em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) "
                            + "VALUES (:uid, :gid, NOW())")
                    .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
        }
        return groupId;
    }

    /**
     * 組織の DEPUTY_ADMIN に、権限グループ経由で指定の Permission を付与する
     * （{@link #grantTeamDeputyPermission} の組織版）。
     *
     * <p>エンティティを {@code em.persist} して作る（手書き INSERT で列定義を複製しない）。
     * 対象 Permission は {@code permissions} に登録済みであること（無ければ {@link IllegalStateException}）。
     * 対象組織の DEPUTY_ADMIN 向け権限グループを新規に作って付与する（既存のグループには触れない）。
     * 事前に {@link #insertUserRole} で当該組織の DEPUTY_ADMIN にしておくこと。</p>
     */
    public static void grantOrganizationDeputyPermission(EntityManager em, Long userId, Long organizationId,
                                                         String permissionName) {
        java.util.List<Long> permissionIds = em.createQuery(
                        "SELECT p.id FROM PermissionEntity p WHERE p.name = :name", Long.class)
                .setParameter("name", permissionName).getResultList();
        if (permissionIds.isEmpty()) {
            throw new IllegalStateException("permissions に未登録の Permission です: " + permissionName);
        }
        PermissionGroupEntity group = PermissionGroupEntity.builder()
                .organizationId(organizationId)
                .targetRole(PermissionGroupEntity.TargetRole.DEPUTY_ADMIN)
                .name("test-pg-" + java.util.UUID.randomUUID())
                .build();
        em.persist(group);
        em.persist(PermissionGroupPermissionEntity.builder()
                .groupId(group.getId()).permissionId(permissionIds.get(0)).build());
        em.persist(UserPermissionGroupEntity.builder().userId(userId).groupId(group.getId()).build());
        em.flush();
    }

    /**
     * roles.name から id を 1 SQL で解決する。
     *
     * <p>未投入ならオンデマンドで INSERT してから再取得する。priority は正準表
     * {@link RolePriority}（{@code V2.014__seed_roles.sql} の seed と一致）から採る。
     * かつて全ロールに固定値 {@code priority = 99} を割り当てていたため、
     * {@code AccessControlService.hasRoleOrAbove(...)} の優先度比較が全ロール同点になり、
     * 下位ロールが上位ロールの閾値を素通りしていた（例: SUPPORTER が MEMBER 相当と判定される）。
     * 値を写経すると再び drift するため、本番と同じ定数表を直接参照する。</p>
     */
    private static Long resolveRoleIdByName(EntityManager em, String roleName) {
        if (RolePriority.priority(roleName) == Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "未知の role 名です（RolePriority に定義がありません）: " + roleName);
        }
        // 既存行があっても priority を正準値へ直す（誤った priority の行が先に commit されて
        // 残っていると hasRoleOrAbove の判定が壊れる。CMP-261126-0906）。
        RoleSeedSupport.ensureCanonical(em, roleName);
        Object result = em.createNativeQuery("SELECT id FROM roles WHERE name = :name")
                .setParameter("name", roleName)
                .getSingleResult();
        return ((Number) result).longValue();
    }
}
