package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import jakarta.persistence.EntityManager;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 主体隊が足す主体（戦役 CMP-261216-0851 第2段、AC-14・AC-16・AC-17）。組（shard）ごとに作り、{@link PatrolSandbox} に記録する。
 *
 * <ul>
 *   <li>{@link Subject#SUPPORTER}: テナント A（チーム A・組織 A）の {@code memberships(role_kind=SUPPORTER)} だけ（MEMBER 行なし）。</li>
 *   <li>{@link Subject#GUEST}: テナント A の {@code user_roles(GUEST)} だけ（{@code memberships} なし。本番の GUEST の形）。</li>
 *   <li>{@link Subject#DEPUTY_ADMIN}: 在籍（MEMBER）＋ {@code user_roles(DEPUTY_ADMIN)}。権限グループなし（「権限なし DEPUTY」）。</li>
 *   <li>{@link Subject#DEPUTY_ADMIN_DELEGATED}: 同じ形で、委譲の契約表（{@link PatrolDelegations#allPermissions}）の権限名を
 *       チーム A・組織 A の DEPUTY_ADMIN 向け権限グループで付与（「必要権限ありの DEPUTY」）。</li>
 * </ul>
 * <p>あわせて、個別契約 T12（通常投稿へのリアクション）の前提資源として、組織 A の通常投稿（作成者は ADMIN）を 1 件作る
 * （契約隊 §4.3 の勧めどおり組織 A の投稿で可視性を成立させる）。</p>
 */
final class PatrolPrincipals {

    /** 組のチーム A の ID → その組の主体（{@code Fixture#userOf} から引く。Fixture の成分は増やさない）。 */
    private static final Map<Long, PatrolPrincipals> BY_TEAM_A = new ConcurrentHashMap<>();

    final long supporter;
    final long guest;
    final long deputy;
    final long deputyDelegated;
    /** T12 の前提: 組織 A の通常投稿（PUBLISHED・作成者 ADMIN）。 */
    final long orgAPostId;

    private PatrolPrincipals(long supporter, long guest, long deputy, long deputyDelegated, long orgAPostId) {
        this.supporter = supporter;
        this.guest = guest;
        this.deputy = deputy;
        this.deputyDelegated = deputyDelegated;
        this.orgAPostId = orgAPostId;
    }

    /** 組の主体（{@code teamA} はその組のチーム A の ID）。作っていなければ例外。 */
    static PatrolPrincipals of(long teamA) {
        PatrolPrincipals p = BY_TEAM_A.get(teamA);
        if (p == null) {
            throw new IllegalStateException("この組の追加主体を作っていない（createPrincipals を通っていない）: teamA=" + teamA);
        }
        return p;
    }

    long userOf(Subject s) {
        return switch (s) {
            case SUPPORTER -> supporter;
            case GUEST -> guest;
            case DEPUTY_ADMIN -> deputy;
            case DEPUTY_ADMIN_DELEGATED -> deputyDelegated;
            default -> throw new IllegalArgumentException("主体隊の主体ではない: " + s);
        };
    }

    /**
     * 追加主体を作る（試験データと同じトランザクションの中）。利用者の ID は {@link PatrolIds} の帯から取り、作る前に {@code sb} に記録する。
     *
     * @param userFloor 利用者の ID の下限（巡回の利用者の帯）
     */
    static PatrolPrincipals create(EntityManager em, long teamA, long orgA, long admin, PatrolSandbox sb, long userFloor,
                                   Collection<String> delegatedPermissions) {
        long maxUser = ((Number) em.createNativeQuery("SELECT COALESCE(MAX(id), 0) FROM users").getSingleResult()).longValue();
        long u = PatrolIds.JVM.allocate("users", maxUser, userFloor, 10);
        long supporter = u;
        long guest = u + 1;
        long deputy = u + 2;
        long deputyDelegated = u + 3;
        for (long user : new long[]{supporter, guest, deputy, deputyDelegated}) {
            sb.recordUser(user);
        }
        // 権限グループの権限（group_id しか持たない表）は、巡回のスコープの権限グループに紐づく行を後始末・状態比較の対象にする
        sb.registerOwned("permission_group_permissions",
                "group_id IN (SELECT id FROM permission_groups WHERE team_id IN ({teams}) OR organization_id IN ({orgs}))");
        // 正常対照・個別契約の書き込みが作る行（要求ごとに PatrolStateGuard が要求前へ戻す）
        sb.registerOwned("timeline_posts", "(scope_type = 'TEAM' AND scope_id IN ({teams})) "
                + "OR (scope_type = 'ORGANIZATION' AND scope_id IN ({orgs})) OR user_id IN ({users})");
        sb.registerOwned("timeline_post_reactions", "user_id IN ({users})");
        sb.registerOwned("bulletin_threads", "(scope_type = 'TEAM' AND scope_id IN ({teams})) "
                + "OR (scope_type = 'ORGANIZATION' AND scope_id IN ({orgs}))");
        // 委譲の正常対照（ADMIN・委譲 DEPUTY の PUT/POST）が成功すると作られる行（実測の rowchange で見つけたもの）
        for (String table : new String[]{"confirmable_notification_settings", "confirmable_notification_drafts"}) {
            sb.registerOwned(table, "(scope_type = 'TEAM' AND scope_id IN ({teams})) "
                    + "OR (scope_type = 'ORGANIZATION' AND scope_id IN ({orgs}))");
        }
        for (long user : new long[]{supporter, guest, deputy, deputyDelegated}) {
            MembershipTestHelper.insertActiveUser(em, user);
        }
        // SUPPORTER: memberships だけ（MEMBER 行なし）
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamA, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.ORGANIZATION, orgA, RoleKind.SUPPORTER);
        // GUEST: user_roles だけ（memberships なし）
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", teamA, null);
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", null, orgA);
        // DEPUTY_ADMIN（権限なし・委譲権限つき）: 在籍＋権限ロール
        for (long d : new long[]{deputy, deputyDelegated}) {
            MembershipTestHelper.insertMembership(em, d, ScopeType.TEAM, teamA, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, d, ScopeType.ORGANIZATION, orgA, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, d, "DEPUTY_ADMIN", teamA, null);
            MembershipTestHelper.insertUserRole(em, d, "DEPUTY_ADMIN", null, orgA);
        }
        grantGroup(em, deputyDelegated, teamA, null, delegatedPermissions);
        grantGroup(em, deputyDelegated, null, orgA, delegatedPermissions);
        TimelinePostEntity post = TimelinePostEntity.builder()
                .scopeType(PostScopeType.ORGANIZATION)
                .scopeId(orgA)
                .userId(admin)
                .postedAsType(PostedAsType.USER)
                .content("巡回 T12")
                .status(PostStatus.PUBLISHED)
                .build();
        em.persist(post);
        em.flush();
        PatrolPrincipals p = new PatrolPrincipals(supporter, guest, deputy, deputyDelegated, post.getId());
        BY_TEAM_A.put(teamA, p);
        return p;
    }

    /** DEPUTY_ADMIN 向けの権限グループを 1 つ作り、権限名をまとめて付ける（{@code permissions} に登録済みの名前だけ）。 */
    private static void grantGroup(EntityManager em, long user, Long teamId, Long orgId, Collection<String> permissions) {
        String name = "azp-pg-" + PatrolIds.JVM.slug("dg");
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, created_at, updated_at) "
                        + "VALUES (:tid, :oid, 'DEPUTY_ADMIN', :name, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("oid", orgId).setParameter("name", name).executeUpdate();
        long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        int granted = 0;
        for (String permission : permissions) {
            granted += em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                            + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = :pn")
                    .setParameter("gid", groupId).setParameter("pn", permission).executeUpdate();
        }
        if (granted != permissions.size()) {
            throw new IllegalStateException("委譲権限の一部が permissions に無い（権限の seed を先に入れること）: " + permissions);
        }
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (:uid, :gid, NOW())")
                .setParameter("uid", user).setParameter("gid", groupId).executeUpdate();
    }
}
