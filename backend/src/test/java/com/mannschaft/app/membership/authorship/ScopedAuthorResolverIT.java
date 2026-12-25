package com.mannschaft.app.membership.authorship;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 名無しさん第1弾（CMP-261222-2300）骨格: {@link ScopedAuthorResolver} の実 DB 試験。
 *
 * <p>在籍の判定（マスター裁定 R4・R5）と、解決 1 回あたりの SQL 本数（AC8: 空集合 0 本／単一種別 2 本以下／
 * 混在 3 本以下／配下チーム込み 4 本以下、件数で変わらない）を Hibernate 統計で固定する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 骨格: ScopedAuthorResolver 実DB（CMP-261222-2300）")
class ScopedAuthorResolverIT extends AbstractMySqlIntegrationTest {

    @Autowired private ScopedAuthorResolver resolver;
    @PersistenceContext private EntityManager em;

    private String nonce;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 在籍のパターン（R4）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("R4/AC1: MEMBER・SUPPORTER は本名・アバター鍵・userId、アーカイブ在籍も本名")
    void 在籍者は本名() {
        Long team = team();
        Long member = user();
        Long supporter = user();
        Long archived = user();
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, team, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, team, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, archived, ScopeType.TEAM, team, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET archived_at = NOW(3) WHERE user_id = :u")
                .setParameter("u", archived).executeUpdate();
        flush();

        AuthorScope scope = AuthorScope.team(team);
        AuthorDirectory dir = resolver.resolveInScope(scope, List.of(member, supporter, archived),
                NameStyle.DISPLAY_NAME);

        assertThat(dir.get(scope, member)).isEqualTo(AuthorView.named(member, name(member), null));
        assertThat(dir.get(scope, supporter).displayName()).isEqualTo(name(supporter));
        assertThat(dir.get(scope, archived).displayName()).as("archived_at は見ない").isEqualTo(name(archived));
        assertThat(resolver.resolveInScope(scope, List.of(member), NameStyle.FULL_NAME).get(scope, member)
                .displayName()).isEqualTo("名無 試験");
    }

    @Test
    @DisplayName("R4/AC2: 抜けた人・user_roles だけの元管理者・GUEST・SYSTEM_ADMIN・他チームの在籍者は名無し")
    void 在籍していない人は名無し() {
        Long team = team();
        Long otherTeam = team();
        Long left = user();
        Long roleOnly = user();
        Long guest = user();
        Long sysAdmin = user();
        Long elsewhere = user();
        MembershipTestHelper.insertMembership(em, left, ScopeType.TEAM, team, RoleKind.MEMBER);
        leave(left, ScopeType.TEAM, team);
        MembershipTestHelper.insertUserRole(em, roleOnly, "ADMIN", team, null);
        MembershipTestHelper.insertUserRole(em, guest, "GUEST", team, null);
        MembershipTestHelper.insertUserRole(em, sysAdmin, "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.insertMembership(em, elsewhere, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
        flush();

        AuthorScope scope = AuthorScope.team(team);
        AuthorDirectory dir = resolver.resolveInScope(scope, List.of(left, roleOnly, guest, sysAdmin, elsewhere),
                NameStyle.DISPLAY_NAME);

        for (Long id : List.of(left, roleOnly, guest, sysAdmin, elsewhere)) {
            assertThat(dir.get(scope, id)).as("userId=%s は名無し", id).isEqualTo(AuthorView.ANONYMOUS);
        }
    }

    @Test
    @DisplayName("AC3: 退会受付中（users.deleted_at）は名無し、取り消せば戻る。存在しない userId も名無しで落ちない")
    void 退会者は名無し() {
        Long team = team();
        Long withdrawing = user();
        MembershipTestHelper.insertMembership(em, withdrawing, ScopeType.TEAM, team, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :u")
                .setParameter("u", withdrawing).executeUpdate();
        flush();
        AuthorScope scope = AuthorScope.team(team);

        assertThat(resolver.resolveInScope(scope, List.of(withdrawing, 987_654_321L), NameStyle.DISPLAY_NAME)
                .get(scope, withdrawing)).isEqualTo(AuthorView.ANONYMOUS);

        em.createNativeQuery("UPDATE users SET deleted_at = NULL WHERE id = :u")
                .setParameter("u", withdrawing).executeUpdate();
        flush();
        assertThat(resolver.resolveInScope(scope, List.of(withdrawing), NameStyle.DISPLAY_NAME)
                .get(scope, withdrawing).displayName()).isEqualTo(name(withdrawing));
    }

    @Test
    @DisplayName("AC4/AC5: 2 チーム所属で片方だけ抜けたら、抜けた側だけ名無し。再加入で戻る")
    void 片方だけ抜けた() {
        Long teamA = team();
        Long teamB = team();
        Long person = user();
        MembershipTestHelper.insertMembership(em, person, ScopeType.TEAM, teamA, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, person, ScopeType.TEAM, teamB, RoleKind.MEMBER);
        leave(person, ScopeType.TEAM, teamB);
        flush();
        AuthorScope a = AuthorScope.team(teamA);
        AuthorScope b = AuthorScope.team(teamB);

        AuthorDirectory dir = resolver.resolve(List.of(new AuthorRef(a, person), new AuthorRef(b, person)),
                NameStyle.DISPLAY_NAME);
        assertThat(dir.get(a, person).displayName()).isEqualTo(name(person));
        assertThat(dir.get(b, person)).isEqualTo(AuthorView.ANONYMOUS);

        MembershipTestHelper.insertMembership(em, person, ScopeType.TEAM, teamB, RoleKind.MEMBER);
        flush();
        assertThat(resolver.resolveInScope(b, List.of(person), NameStyle.DISPLAY_NAME).get(b, person).anonymous())
                .as("再加入で前の投稿も名前が戻る").isFalse();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 組織の配下（R5 / AC25）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("R5/AC25: 組織の直属・子孫組織の直属・配下チームの在籍者は本名。チームを抜けた人・配下に参加していないチーム・配下を外れたチームの在籍者は名無し")
    void 組織の配下() {
        Long org = organization(null);
        Long childOrg = organization(org);
        Long childTeam = team();
        Long detachedTeam = team();
        Long grandTeam = team();
        attach(childTeam, org, "ACTIVE");
        attach(detachedTeam, org, "PENDING");
        attach(grandTeam, childOrg, "ACTIVE");

        Long direct = user();
        Long childOrgMember = user();
        Long viaTeam = user();
        Long leftTeam = user();
        Long viaDetached = user();
        Long viaGrandTeam = user();
        Long twoTeamsOneLeft = user();
        MembershipTestHelper.insertMembership(em, direct, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, childOrgMember, ScopeType.ORGANIZATION, childOrg, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, viaTeam, ScopeType.TEAM, childTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, leftTeam, ScopeType.TEAM, childTeam, RoleKind.MEMBER);
        leave(leftTeam, ScopeType.TEAM, childTeam);
        MembershipTestHelper.insertMembership(em, viaDetached, ScopeType.TEAM, detachedTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, viaGrandTeam, ScopeType.TEAM, grandTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, twoTeamsOneLeft, ScopeType.TEAM, childTeam, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, twoTeamsOneLeft, ScopeType.TEAM, grandTeam, RoleKind.MEMBER);
        leave(twoTeamsOneLeft, ScopeType.TEAM, childTeam);
        flush();

        AuthorScope scope = AuthorScope.organization(org);
        AuthorDirectory dir = resolver.resolveInScope(scope, List.of(direct, childOrgMember, viaTeam, leftTeam,
                viaDetached, viaGrandTeam, twoTeamsOneLeft), NameStyle.DISPLAY_NAME);

        assertThat(dir.get(scope, direct).anonymous()).as("直属").isFalse();
        assertThat(dir.get(scope, childOrgMember).anonymous()).as("子孫組織の直属").isFalse();
        assertThat(dir.get(scope, viaTeam).displayName()).as("配下チームの在籍").isEqualTo(name(viaTeam));
        assertThat(dir.get(scope, leftTeam)).as("配下チームを抜けた").isEqualTo(AuthorView.ANONYMOUS);
        assertThat(dir.get(scope, viaDetached)).as("配下に参加していない（PENDING の）チーム")
                .isEqualTo(AuthorView.ANONYMOUS);
        assertThat(dir.get(scope, viaGrandTeam).anonymous()).as("子孫組織の配下チーム").isFalse();
        assertThat(dir.get(scope, twoTeamsOneLeft).anonymous()).as("もう片方の配下チームに在籍").isFalse();

        // チームが配下を外れた（加盟行が消えた）後は名無し
        em.createNativeQuery("DELETE FROM team_org_memberships WHERE team_id = :t")
                .setParameter("t", childTeam).executeUpdate();
        flush();
        assertThat(resolver.resolveInScope(scope, List.of(viaTeam), NameStyle.DISPLAY_NAME).get(scope, viaTeam))
                .isEqualTo(AuthorView.ANONYMOUS);
        // 配下チームの在籍は、そのチーム自身のスコープの判定には影響しない（チームでは引き続き本名）
        AuthorScope teamScope = AuthorScope.team(childTeam);
        assertThat(resolver.resolveInScope(teamScope, List.of(viaTeam), NameStyle.DISPLAY_NAME)
                .get(teamScope, viaTeam).anonymous()).isFalse();
    }

    @Test
    @DisplayName("R5: 組織の在籍はチームのスコープには波及しない（組織直属でもチームに在籍していなければ名無し）")
    void 組織直属はチームでは名無し() {
        Long org = organization(null);
        Long childTeam = team();
        attach(childTeam, org, "ACTIVE");
        Long orgOnly = user();
        MembershipTestHelper.insertMembership(em, orgOnly, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        flush();
        AuthorScope teamScope = AuthorScope.team(childTeam);
        AuthorScope orgScope = AuthorScope.organization(org);

        AuthorDirectory dir = resolver.resolve(List.of(new AuthorRef(teamScope, orgOnly),
                new AuthorRef(orgScope, orgOnly)), NameStyle.DISPLAY_NAME);

        assertThat(dir.get(teamScope, orgOnly)).isEqualTo(AuthorView.ANONYMOUS);
        assertThat(dir.get(orgScope, orgOnly).anonymous()).isFalse();
    }

    // ═════════════════════════════════════════════════════════════════════
    // SQL 本数（AC8）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC8: 空集合は 0 本")
    void 空集合は0本() {
        assertThat(count(() -> resolver.resolve(List.of(), NameStyle.DISPLAY_NAME))).isZero();
        assertThat(count(() -> resolver.resolveInScope(AuthorScope.team(1L), List.of(), NameStyle.DISPLAY_NAME)))
                .isZero();
    }

    @Test
    @DisplayName("AC8: TEAM のみは 2 本以下で、1 人と 30 人で同じ")
    void TEAMのみ() {
        long one = count(teamRefs(1));
        long many = count(teamRefs(30));
        assertThat(one).isLessThanOrEqualTo(2);
        assertThat(many).isEqualTo(one);
    }

    @Test
    @DisplayName("AC8: ORG のみ（配下チーム込み）は 4 本以下で、1 人と 30 人で同じ")
    void ORGのみ() {
        long one = count(orgRefs(1));
        long many = count(orgRefs(30));
        assertThat(one).isLessThanOrEqualTo(4);
        assertThat(many).isEqualTo(one);
    }

    @Test
    @DisplayName("AC8: TEAM と ORG の混在（配下チーム込み）は 4 本以下、配下チームなしの混在は 3 本以下。件数で変わらない")
    void 混在() {
        long one = count(mixedRefs(1, true));
        long many = count(mixedRefs(30, true));
        assertThat(one).isLessThanOrEqualTo(4);
        assertThat(many).isEqualTo(one);
        assertThat(count(mixedRefs(30, false))).isLessThanOrEqualTo(3);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private Supplier<AuthorDirectory> teamRefs(int n) {
        Long team = team();
        List<Long> ids = authors(ScopeType.TEAM, team, n);
        flush();
        return () -> resolver.resolveInScope(AuthorScope.team(team), ids, NameStyle.DISPLAY_NAME);
    }

    private Supplier<AuthorDirectory> orgRefs(int n) {
        Long org = organization(null);
        Long child = team();
        attach(child, org, "ACTIVE");
        List<Long> ids = new ArrayList<>(authors(ScopeType.ORGANIZATION, org, n));
        ids.addAll(authors(ScopeType.TEAM, child, n));
        flush();
        return () -> resolver.resolveInScope(AuthorScope.organization(org), ids, NameStyle.DISPLAY_NAME);
    }

    private Supplier<AuthorDirectory> mixedRefs(int n, boolean withChildTeam) {
        Long team = team();
        Long org = organization(null);
        if (withChildTeam) {
            attach(team(), org, "ACTIVE");
        }
        List<AuthorRef> refs = new ArrayList<>();
        authors(ScopeType.TEAM, team, n).forEach(id -> refs.add(new AuthorRef(AuthorScope.team(team), id)));
        authors(ScopeType.ORGANIZATION, org, n)
                .forEach(id -> refs.add(new AuthorRef(AuthorScope.organization(org), id)));
        flush();
        return () -> resolver.resolve(refs, NameStyle.DISPLAY_NAME);
    }

    /** 偶数番は在籍、奇数番は脱退済み。 */
    private List<Long> authors(ScopeType type, Long scopeId, int n) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Long id = user();
            MembershipTestHelper.insertMembership(em, id, type, scopeId, RoleKind.MEMBER);
            if (i % 2 == 1) {
                leave(id, type, scopeId);
            }
            ids.add(id);
        }
        return ids;
    }

    private long count(Supplier<AuthorDirectory> call) {
        em.clear();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        call.get();
        return stats.getPrepareStatementCount();
    }

    private void leave(Long userId, ScopeType type, Long scopeId) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u AND scope_type = :t "
                        + "AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", type.name()).setParameter("s", scopeId)
                .executeUpdate();
    }

    private void attach(Long teamId, Long orgId, String status) {
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                        + "created_at) VALUES (:t, :o, :st, NOW(), NOW())")
                .setParameter("t", teamId).setParameter("o", orgId).setParameter("st", status).executeUpdate();
    }

    private void flush() {
        em.flush();
        em.clear();
    }

    private String name(Long userId) {
        return "名無SA" + userId + "-" + nonce;
    }

    private Long user() {
        UserEntity entity = UserEntity.builder().email("nnsa-" + UUID.randomUUID() + "@example.com")
                .lastName("名無").firstName("試験").displayName("仮").status(UserEntity.UserStatus.ACTIVE)
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(entity);
        em.flush();
        em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                .setParameter("n", name(entity.getId())).setParameter("id", entity.getId()).executeUpdate();
        return entity.getId();
    }

    private Long team() {
        String slug = "nnsa-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES ('骨格試験', 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long organization(Long parentId) {
        String slug = "nnsao-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, parent_organization_id, created_at, updated_at) "
                        + "VALUES ('骨格試験', 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, :parent, NOW(), NOW())")
                .setParameter("slug", slug).setParameter("parent", parentId).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
