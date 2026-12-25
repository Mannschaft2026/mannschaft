package com.mannschaft.app.billing;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 利用者向け課金 API 専用の認可 query。
 *
 * <p>ロール権限のキャッシュや {@code role_permissions} を経由せず、毎要求で現在の
 * scope ロールと permission group の明示付与を読み取る。403/404 の撃ち分けに使う在籍判定
 * （{@link #existsScopeMember}）は正準の {@code memberships} を読む。</p>
 */
@Repository
@RequiredArgsConstructor
public class BillingAccessRepository {

    private static final String ROLE_ROWS = """
              FROM user_roles ur
              JOIN roles r ON r.id = ur.role_id
            """;
    private static final String ACTIVE_ROLE_ROWS = ROLE_ROWS + " JOIN users u ON u.id = ur.user_id ";
    private static final String TEAM_ADMIN_SCOPE = """
             WHERE ur.user_id = ?
               AND ur.team_id = ?
               AND ur.organization_id IS NULL
               AND r.name = 'ADMIN'
            """;
    private static final String ORG_ADMIN_SCOPE = """
             WHERE ur.user_id = ?
               AND ur.organization_id = ?
               AND ur.team_id IS NULL
               AND r.name = 'ADMIN'
            """;
    private static final String ACTIVE_USER_FILTER = " AND u.deleted_at IS NULL AND u.status = 'ACTIVE'";

    private static final String DEPUTY_TEAM_PERMISSION_SQL = """
            SELECT COUNT(*)
              FROM user_roles ur
              JOIN roles r ON r.id = ur.role_id
              JOIN users u ON u.id = ur.user_id
              JOIN user_permission_groups upg ON upg.user_id = ur.user_id
              JOIN permission_groups pg ON pg.id = upg.group_id
              JOIN permission_group_permissions pgp ON pgp.group_id = pg.id
              JOIN permissions p ON p.id = pgp.permission_id
             WHERE ur.user_id = ?
               AND ur.team_id = ?
               AND ur.organization_id IS NULL
               AND r.name = 'DEPUTY_ADMIN'
               AND pg.team_id = ur.team_id
               AND pg.organization_id IS NULL
               AND pg.target_role = 'DEPUTY_ADMIN'
               AND pg.deleted_at IS NULL
               AND p.name = ?
               AND p.scope = 'TEAM'
               AND u.deleted_at IS NULL
               AND u.status = 'ACTIVE'
            """;

    private static final String DEPUTY_ORG_PERMISSION_SQL = """
            SELECT COUNT(*)
              FROM user_roles ur
              JOIN roles r ON r.id = ur.role_id
              JOIN users u ON u.id = ur.user_id
              JOIN user_permission_groups upg ON upg.user_id = ur.user_id
              JOIN permission_groups pg ON pg.id = upg.group_id
              JOIN permission_group_permissions pgp ON pgp.group_id = pg.id
              JOIN permissions p ON p.id = pgp.permission_id
             WHERE ur.user_id = ?
               AND ur.organization_id = ?
               AND ur.team_id IS NULL
               AND r.name = 'DEPUTY_ADMIN'
               AND pg.organization_id = ur.organization_id
               AND pg.team_id IS NULL
               AND pg.target_role = 'DEPUTY_ADMIN'
               AND pg.deleted_at IS NULL
               AND p.name = ?
               AND p.scope = 'ORGANIZATION'
               AND u.deleted_at IS NULL
               AND u.status = 'ACTIVE'
            """;

    /**
     * 当該 TEAM の「内側」に居る（＝存在を明かしてよい）か。403（権限不足）と 404（存在秘匿）を
     * 撃ち分けるためだけに使う（CMP-260919-1504）。
     *
     * <ul>
     *   <li>所属: 正準の {@code memberships}（{@code left_at IS NULL}）。MEMBER / SUPPORTER とも在籍者。
     *       所属ロールは V60.010 で memberships へ完全移行済みで、user_roles の MEMBER/SUPPORTER は見ない。</li>
     *   <li>権限ロール: {@code user_roles} の ADMIN / DEPUTY_ADMIN。権限ロールの正本は user_roles であり、
     *       memberships 行を持たない管理者を越境と誤判定しない（docs/security/01 §3.3.2 判定順 3 と同じ扱い）。</li>
     * </ul>
     * GUEST・SYSTEM_ADMIN の権限文字列は在籍の根拠にしない（共通の {@code ScopeConcealingAccessGate} と同じ）。
     */
    private static final String SCOPE_MEMBER_TEAM_SQL = """
            SELECT COUNT(*)
              FROM users u
             WHERE u.id = ?
               AND u.deleted_at IS NULL
               AND u.status = 'ACTIVE'
               AND (EXISTS (SELECT 1
                              FROM memberships m
                             WHERE m.user_id = u.id
                               AND m.scope_type = 'TEAM'
                               AND m.scope_id = ?
                               AND m.left_at IS NULL)
                    OR EXISTS (SELECT 1
                                 FROM user_roles ur
                                 JOIN roles r ON r.id = ur.role_id
                                WHERE ur.user_id = u.id
                                  AND ur.team_id = ?
                                  AND ur.organization_id IS NULL
                                  AND r.name IN ('ADMIN', 'DEPUTY_ADMIN')))
            """;

    /** {@link #SCOPE_MEMBER_TEAM_SQL} の ORG 版（memberships.scope_type は {@code ORGANIZATION}）。 */
    private static final String SCOPE_MEMBER_ORG_SQL = """
            SELECT COUNT(*)
              FROM users u
             WHERE u.id = ?
               AND u.deleted_at IS NULL
               AND u.status = 'ACTIVE'
               AND (EXISTS (SELECT 1
                              FROM memberships m
                             WHERE m.user_id = u.id
                               AND m.scope_type = 'ORGANIZATION'
                               AND m.scope_id = ?
                               AND m.left_at IS NULL)
                    OR EXISTS (SELECT 1
                                 FROM user_roles ur
                                 JOIN roles r ON r.id = ur.role_id
                                WHERE ur.user_id = u.id
                                  AND ur.organization_id = ?
                                  AND ur.team_id IS NULL
                                  AND r.name IN ('ADMIN', 'DEPUTY_ADMIN')))
            """;

    private static final String LOCK_TEAM_PERMISSION_GROUPS_SQL = """
            SELECT pg.id
              FROM user_permission_groups upg
              JOIN permission_groups pg ON pg.id = upg.group_id
             WHERE upg.user_id = ?
               AND pg.team_id = ?
               AND pg.organization_id IS NULL
               AND pg.deleted_at IS NULL
             ORDER BY pg.id
             FOR UPDATE
            """;

    private static final String LOCK_ORG_PERMISSION_GROUPS_SQL = """
            SELECT pg.id
              FROM user_permission_groups upg
              JOIN permission_groups pg ON pg.id = upg.group_id
             WHERE upg.user_id = ?
               AND pg.organization_id = ?
               AND pg.team_id IS NULL
               AND pg.deleted_at IS NULL
             ORDER BY pg.id
             FOR UPDATE
            """;

    private final JdbcTemplate jdbcTemplate;

    public boolean existsAdmin(Long userId, EntitlementScopeKind scopeKind, Long scopeId) {
        if (userId == null || scopeKind == null || scopeId == null) {
            return false;
        }
        return switch (scopeKind) {
            case TEAM -> count("SELECT COUNT(*) " + ACTIVE_ROLE_ROWS + TEAM_ADMIN_SCOPE + ACTIVE_USER_FILTER, userId, scopeId) > 0;
            case ORG -> count("SELECT COUNT(*) " + ACTIVE_ROLE_ROWS + ORG_ADMIN_SCOPE + ACTIVE_USER_FILTER, userId, scopeId) > 0;
            case USER -> false;
        };
    }

    /** users 行をロックした後、既存のMVCCスナップショットに依存せず現在のADMIN割当を読む。 */
    boolean existsCurrentAdminUnderLock(Long userId, EntitlementScopeKind scopeKind, Long scopeId) {
        String adminScope = switch (scopeKind) {
            case TEAM -> TEAM_ADMIN_SCOPE;
            case ORG -> ORG_ADMIN_SCOPE;
            case USER -> null;
        };
        return adminScope != null && !jdbcTemplate.queryForList(
                "SELECT ur.id " + ROLE_ROWS + adminScope + " FOR SHARE OF ur", Long.class, userId, scopeId).isEmpty();
    }

    public boolean existsDeputyPermissionGroup(
            Long userId,
            EntitlementScopeKind scopeKind,
            Long scopeId,
            String permissionName) {
        if (userId == null || scopeKind == null || scopeId == null || permissionName == null) {
            return false;
        }
        return switch (scopeKind) {
            case TEAM -> count(DEPUTY_TEAM_PERMISSION_SQL, userId, scopeId, permissionName) > 0;
            case ORG -> count(DEPUTY_ORG_PERMISSION_SQL, userId, scopeId, permissionName) > 0;
            case USER -> false;
        };
    }

    /**
     * 操作者が当該 scope の構成員（在籍者又は scope の管理者）かどうか。
     *
     * <p><b>用途は 403 と 404 の撃ち分けだけ</b>である（PR6a AC-51 / AC-52）。スコープの外の
     * 利用者には契約 ID の存在を悟らせない（404 で畳む）が、スコープの内側にいて権限だけが
     * 足りない利用者へ 404 を返すと「無い」と誤解させるため 403 を返す。許可判定そのものは
     * {@link #existsAdmin} / {@link #existsDeputyPermissionGroup} が行い、本メソッドは
     * <b>許可を一切与えない</b>。</p>
     *
     * <p>所属は正準の {@code memberships} で判定する（CMP-260919-1504。以前は user_roles だけを見ており、
     * memberships だけで所属する本番の一般メンバーを「スコープ外」として 404 に化けさせていた）。
     * 判定対象は {@link #SCOPE_MEMBER_TEAM_SQL} を参照。</p>
     *
     * @param userId    操作者
     * @param scopeKind scope 種別（USER は呼び出し元が本人判定するため常に false）
     * @param scopeId   scope ID
     * @return 当該 scope の構成員なら true
     */
    public boolean existsScopeMember(Long userId, EntitlementScopeKind scopeKind, Long scopeId) {
        if (userId == null || scopeKind == null || scopeId == null) {
            return false;
        }
        return switch (scopeKind) {
            case TEAM -> count(SCOPE_MEMBER_TEAM_SQL, userId, scopeId, scopeId) > 0;
            case ORG -> count(SCOPE_MEMBER_ORG_SQL, userId, scopeId, scopeId) > 0;
            case USER -> false;
        };
    }

    /** 契約変更txで、現在割当済みの同一scope permission group行を決定順にロックする。 */
    public void lockAssignedPermissionGroups(
            Long userId,
            EntitlementScopeKind scopeKind,
            Long scopeId) {
        if (userId == null || scopeKind == null || scopeId == null) {
            return;
        }
        switch (scopeKind) {
            case TEAM -> jdbcTemplate.queryForList(
                    LOCK_TEAM_PERMISSION_GROUPS_SQL, Long.class, userId, scopeId);
            case ORG -> jdbcTemplate.queryForList(
                    LOCK_ORG_PERMISSION_GROUPS_SQL, Long.class, userId, scopeId);
            case USER -> {
                // USER scopeにpermission group委譲はない。
            }
        }
    }

    private long count(String sql, Object... args) {
        Long result = jdbcTemplate.queryForObject(sql, Long.class, args);
        return result == null ? 0 : result;
    }
}
