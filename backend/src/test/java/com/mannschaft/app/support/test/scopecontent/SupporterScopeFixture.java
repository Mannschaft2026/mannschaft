package com.mannschaft.app.support.test.scopecontent;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * CMP-261010-1127: 公開範囲・サポーター受け入れ（supporterEnabled）の試練の共通フィクスチャ。
 *
 * <p>公開（PUBLIC）・受け入れ ON のチームと組織を 1 つずつ作り、それぞれに閲覧者区分ごとの利用者を置く
 * （チームと組織で利用者を分け、片方のロールがもう片方の判定に混ざらないようにする）。別チーム・別組織には
 * 「他のチーム・組織の ADMIN」を置く。</p>
 *
 * <ul>
 *   <li>{@link Actor#GUEST}: GUEST の割当だけ（在籍なし）。</li>
 *   <li>{@link Actor#GUEST_ENROLLED}: GUEST の割当＋在籍（role_kind=MEMBER。RoleService#changeRole が作る形）。</li>
 *   <li>{@link Actor#SUPPORTER}: SUPPORTER の在籍。</li>
 *   <li>{@link Actor#SYSTEM_ADMIN}: SYSTEM_ADMIN の割当だけ（どのスコープにも所属しない運営アカウント）。</li>
 * </ul>
 *
 * <p>呼び出し側のトランザクション内で {@link #create} し、終了時に {@link #delete} で作成した行だけを消す
 * （テスト作成データの後始末。既存データに触れない）。</p>
 */
public final class SupporterScopeFixture {

    /** 閲覧者区分。 */
    public enum Actor {
        ADMIN, DEPUTY_ADMIN, MEMBER, SUPPORTER, GUEST, GUEST_ENROLLED, OUTSIDER, OTHER_ADMIN, SYSTEM_ADMIN
    }

    /** 対象スコープ。 */
    public enum Scope {
        TEAM, ORGANIZATION;

        /** API のパスの区分（teams / organizations）。 */
        public String path() {
            return this == TEAM ? "teams" : "organizations";
        }
    }

    public final Long teamId;
    public final String teamSlug;
    public final Long orgId;
    public final String orgSlug;
    public final Long otherTeamId;
    public final Long otherOrgId;
    private final Map<Scope, Map<Actor, Long>> users;
    /** 試練の中で追加した利用者（申請者など）。後始末の対象。 */
    public final List<Long> extraUsers = new ArrayList<>();

    private SupporterScopeFixture(Long teamId, String teamSlug, Long orgId, String orgSlug, Long otherTeamId,
                                  Long otherOrgId, Map<Scope, Map<Actor, Long>> users) {
        this.teamId = teamId;
        this.teamSlug = teamSlug;
        this.orgId = orgId;
        this.orgSlug = orgSlug;
        this.otherTeamId = otherTeamId;
        this.otherOrgId = otherOrgId;
        this.users = users;
    }

    public Long user(Scope scope, Actor actor) {
        return users.get(scope).get(actor);
    }

    public Long scopeId(Scope scope) {
        return scope == Scope.TEAM ? teamId : orgId;
    }

    public String slug(Scope scope) {
        return scope == Scope.TEAM ? teamSlug : orgSlug;
    }

    /** 公開・受け入れ ON のチームと組織を作る。 */
    public static SupporterScopeFixture create(EntityManager em) {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        String teamSlug = "c27t-" + suffix;
        String orgSlug = "c27o-" + suffix;
        Long team = TeamOrgFixtureHelper.insertTeam(em, "受け入れ試練チーム" + suffix, teamSlug);
        Long org = TeamOrgFixtureHelper.insertOrganization(em, "受け入れ試練組織" + suffix, orgSlug);
        Long otherTeam = TeamOrgFixtureHelper.insertTeam(em, "受け入れ試練他チーム" + suffix, "c27x-" + suffix);
        Long otherOrg = TeamOrgFixtureHelper.insertOrganization(em, "受け入れ試練他組織" + suffix, "c27y-" + suffix);

        long base = 9_271_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L) * 40;
        Map<Scope, Map<Actor, Long>> users = new EnumMap<>(Scope.class);
        for (Scope scope : Scope.values()) {
            Map<Actor, Long> byActor = new EnumMap<>(Actor.class);
            for (Actor actor : Actor.values()) {
                Long id = base + scope.ordinal() * 20L + actor.ordinal();
                MembershipTestHelper.insertActiveUser(em, id);
                byActor.put(actor, id);
            }
            users.put(scope, byActor);
            boolean isTeam = scope == Scope.TEAM;
            Long scopeId = isTeam ? team : org;
            ScopeType scopeType = isTeam ? ScopeType.TEAM : ScopeType.ORGANIZATION;
            Long teamArg = isTeam ? scopeId : null;
            Long orgArg = isTeam ? null : scopeId;
            MembershipTestHelper.insertMembership(em, byActor.get(Actor.ADMIN), scopeType, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, byActor.get(Actor.ADMIN), "ADMIN", teamArg, orgArg);
            MembershipTestHelper.insertMembership(em, byActor.get(Actor.DEPUTY_ADMIN), scopeType, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, byActor.get(Actor.DEPUTY_ADMIN), "DEPUTY_ADMIN", teamArg, orgArg);
            MembershipTestHelper.insertMembership(em, byActor.get(Actor.MEMBER), scopeType, scopeId, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, byActor.get(Actor.SUPPORTER), scopeType, scopeId, RoleKind.SUPPORTER);
            MembershipTestHelper.insertUserRole(em, byActor.get(Actor.GUEST), "GUEST", teamArg, orgArg);
            MembershipTestHelper.insertUserRole(em, byActor.get(Actor.GUEST_ENROLLED), "GUEST", teamArg, orgArg);
            MembershipTestHelper.insertMembership(em, byActor.get(Actor.GUEST_ENROLLED), scopeType, scopeId,
                    RoleKind.MEMBER);
            Long otherScope = isTeam ? otherTeam : otherOrg;
            MembershipTestHelper.insertMembership(em, byActor.get(Actor.OTHER_ADMIN), scopeType, otherScope,
                    RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, byActor.get(Actor.OTHER_ADMIN), "ADMIN",
                    isTeam ? otherScope : null, isTeam ? null : otherScope);
            MembershipTestHelper.insertUserRole(em, byActor.get(Actor.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        }
        em.flush();
        return new SupporterScopeFixture(team, teamSlug, org, orgSlug, otherTeam, otherOrg, users);
    }

    /** 試練の中で利用者を足す（申請者など）。呼び出し側のトランザクション内で呼ぶ。 */
    public Long newUser(EntityManager em) {
        Long id = 9_279_000_000L + ThreadLocalRandom.current().nextLong(0, 900_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        extraUsers.add(id);
        return id;
    }

    /** 作成した行だけを消す（テスト作成データの後始末）。 */
    public void delete(EntityManager em) {
        List<Long> allUsers = new ArrayList<>(extraUsers);
        users.values().forEach(m -> allUsers.addAll(m.values()));
        for (Long scope : List.of(teamId, otherTeamId)) {
            deleteScopeRows(em, "TEAM", scope);
            em.createNativeQuery("DELETE FROM user_roles WHERE team_id = :id").setParameter("id", scope).executeUpdate();
            em.createNativeQuery("DELETE FROM invite_tokens WHERE team_id = :id").setParameter("id", scope)
                    .executeUpdate();
        }
        for (Long scope : List.of(orgId, otherOrgId)) {
            deleteScopeRows(em, "ORGANIZATION", scope);
            em.createNativeQuery("DELETE FROM user_roles WHERE organization_id = :id").setParameter("id", scope)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM invite_tokens WHERE organization_id = :id").setParameter("id", scope)
                    .executeUpdate();
        }
        em.createNativeQuery("DELETE FROM notifications WHERE user_id IN (:ids)").setParameter("ids", allUsers)
                .executeUpdate();
        em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", allUsers)
                .executeUpdate();
        em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)").setParameter("ids", allUsers)
                .executeUpdate();
        em.createNativeQuery("DELETE FROM teams WHERE id IN (:ids)").setParameter("ids", List.of(teamId, otherTeamId))
                .executeUpdate();
        em.createNativeQuery("DELETE FROM organizations WHERE id IN (:ids)")
                .setParameter("ids", List.of(orgId, otherOrgId)).executeUpdate();
        em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", allUsers).executeUpdate();
    }

    private static void deleteScopeRows(EntityManager em, String scopeType, Long scopeId) {
        for (String table : List.of("memberships", "supporter_applications", "supporter_settings",
                "role_permission_cache_generations")) {
            em.createNativeQuery("DELETE FROM " + table + " WHERE scope_type = :st AND scope_id = :id")
                    .setParameter("st", scopeType).setParameter("id", scopeId).executeUpdate();
        }
    }
}
