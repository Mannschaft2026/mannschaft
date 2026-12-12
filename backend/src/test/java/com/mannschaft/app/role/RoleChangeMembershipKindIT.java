package com.mannschaft.app.role;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.dto.RoleChangeRequest;
import com.mannschaft.app.role.event.MembershipChangedEvent;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.service.RolePermissionCacheGenerationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.team.TeamErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * CMP-261124-0159 PR-RC: ロール変更（{@code PATCH /teams/{slug}/members/{userId}/role}・{@link RoleService#changeRole}）が
 * 所属の区分（{@code memberships.role_kind}）とそろうことの実 MySQL 結合テスト。
 *
 * <p>欠陥: MEMBER・DEPUTY_ADMIN を SUPPORTER / GUEST へ降格しても {@code user_roles} だけが書き換わり、在籍の
 * {@code role_kind='MEMBER'} が残るため、実効ロールの解決（F00.5 §8.3。所属側の MEMBER が優先）でメンバー限定の閲覧権限が
 * 残っていた。逆に、所属だけのサポーター（{@code user_roles} 行が無い）を昇格すると ROLE_001 で必ず拒否されていた。</p>
 *
 * <p>区分の変更は新しい在籍行として扱う（F00.5 EC-10: 旧行を {@code leave_reason=TRANSFER} で終え、新しい行を作る）。
 * GUEST は在籍を持たない（{@code user_roles} の GUEST 行だけ）。SUPPORTER は在籍だけで、{@code user_roles} 行を持たない
 * （V60.010 で SUPPORTER 行は廃止済み）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@RecordApplicationEvents
@DisplayName("CMP-261124-0159 PR-RC ロール変更と所属の区分の整合（降格・昇格）")
class RoleChangeMembershipKindIT extends AbstractMySqlIntegrationTest {

    @Autowired private RoleService roleService;
    @Autowired private RoleRepository roleRepository;
    @Autowired private AccessControlService accessControlService;
    @Autowired private ScopeContentAccessGate scopeContentAccessGate;
    @Autowired private RolePermissionCacheGenerationService generationService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ApplicationEvents events;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> fixture.delete(em));
    }

    // ───────── (a)(b) 公開チームでの降格: 在籍の区分も変わり、非公開にしたチームの中身を読めない ─────────

    @Test
    @DisplayName("(a) 公開チームで MEMBER（user_roles に MEMBER 行あり）を SUPPORTER に降格すると在籍が SUPPORTER になり、非公開にしたチームの中身を読めない")
    void MEMBERをSUPPORTERへ降格すると在籍もSUPPORTER() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long member = user(Actor.MEMBER);
        insertMemberRoleRow(member);
        long generationBefore = generation();
        events.clear();

        roleService.changeRole(fixture.teamId, "TEAM", member, new RoleChangeRequest(roleId("SUPPORTER")),
                user(Actor.ADMIN));

        assertThat(snapshot(member)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
        assertThat(endedRows(member)).as("旧 MEMBER 在籍は TRANSFER で終わる（新しい在籍行として扱う）")
                .containsExactly("MEMBER:TRANSFER");
        assertThat(accessControlService.resolveEffectiveRoleName(member, fixture.teamId, "TEAM")).isEqualTo("SUPPORTER");
        assertThat(generation()).as("認可キャッシュの世代が進む").isGreaterThan(generationBefore);
        assertThat(changeTypes(member)).as("在籍の終了と開始のイベント")
                .contains(MembershipChangedEvent.ChangeType.REMOVED, MembershipChangedEvent.ChangeType.ASSIGNED);
        assertThat(memberCount()).as("member_count は在籍実勢と一致").isEqualTo(liveMemberCount());

        setVisibility("MEMBERS_AND_ABOVE");
        assertThat(scopeContentAccessGate.canAccessScopeContent(member, fixture.teamId, "TEAM"))
                .as("降格したサポーターは非公開チームの中身を読めない").isFalse();
    }

    @Test
    @DisplayName("(a) 所属だけの MEMBER（user_roles 行なし）・DEPUTY_ADMIN を SUPPORTER に降格しても在籍が SUPPORTER になり、中身を読めない")
    void 所属だけのMEMBERとDEPUTY_ADMINもSUPPORTERへ降格できる() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.MEMBER, Actor.DEPUTY_ADMIN)) {
            Long target = user(actor);
            roleService.changeRole(fixture.teamId, "TEAM", target, new RoleChangeRequest(roleId("SUPPORTER")),
                    user(Actor.ADMIN));

            assertThat(snapshot(target)).as("actor=%s", actor)
                    .isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
            assertThat(accessControlService.resolveEffectiveRoleName(target, fixture.teamId, "TEAM"))
                    .as("actor=%s", actor).isEqualTo("SUPPORTER");
        }
        setVisibility("MEMBERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.MEMBER, Actor.DEPUTY_ADMIN)) {
            assertThat(scopeContentAccessGate.canAccessScopeContent(user(actor), fixture.teamId, "TEAM"))
                    .as("actor=%s", actor).isFalse();
        }
    }

    @Test
    @DisplayName("(b) 公開チームで MEMBER・DEPUTY_ADMIN を GUEST に降格すると在籍が終わり（GUEST は在籍を持たない）、中身を読めない")
    void GUESTへの降格は在籍を終える() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long member = user(Actor.MEMBER);
        Long deputy = user(Actor.DEPUTY_ADMIN);
        insertMemberRoleRow(member);
        long generationBefore = generation();
        events.clear();

        for (Long target : List.of(member, deputy)) {
            roleService.changeRole(fixture.teamId, "TEAM", target, new RoleChangeRequest(roleId("GUEST")),
                    user(Actor.ADMIN));

            assertThat(snapshot(target)).isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of("GUEST")));
            assertThat(endedRows(target)).containsExactly("MEMBER:TRANSFER");
            assertThat(accessControlService.resolveEffectiveRoleName(target, fixture.teamId, "TEAM")).isEqualTo("GUEST");
            assertThat(changeTypes(target)).contains(MembershipChangedEvent.ChangeType.REMOVED);
        }
        assertThat(generation()).isGreaterThan(generationBefore);
        assertThat(memberCount()).isEqualTo(liveMemberCount());

        setVisibility("MEMBERS_AND_ABOVE");
        for (Long target : List.of(member, deputy)) {
            assertThat(scopeContentAccessGate.canAccessScopeContent(target, fixture.teamId, "TEAM")).isFalse();
        }
    }

    // ───────── (c) 非公開チームでは SUPPORTER・GUEST への変更は TEAM_073（既存の契約） ─────────

    @Test
    @DisplayName("(c) 非公開チームでは SUPPORTER・GUEST への変更が TEAM_073 で、在籍・user_roles は不変（user_roles 行の有無に依らない）")
    void 非公開チームでは降格がTEAM_073() {
        Long withRow = user(Actor.MEMBER);
        Long deputy = user(Actor.DEPUTY_ADMIN);
        insertMemberRoleRow(withRow);
        for (Long target : List.of(withRow, deputy)) {
            for (String role : List.of("SUPPORTER", "GUEST")) {
                Map<String, List<String>> before = snapshot(target);
                BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", target,
                        new RoleChangeRequest(roleId(role)), user(Actor.ADMIN)));
                assertThat(e.getErrorCode()).as("role=%s", role).isEqualTo(TeamErrorCode.TEAM_073);
                assertThat(snapshot(target)).isEqualTo(before);
            }
        }
        // 所属だけの MEMBER（user_roles 行なし）
        Long membershipOnly = tx.execute(t -> {
            Long id = fixture.user(Actor.OTHER_TEAM_MEMBER);
            MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, fixture.teamId, RoleKind.MEMBER);
            return id;
        });
        BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", membershipOnly,
                new RoleChangeRequest(roleId("SUPPORTER")), user(Actor.ADMIN)));
        assertThat(e.getErrorCode()).isEqualTo(TeamErrorCode.TEAM_073);
        assertThat(snapshot(membershipOnly).get("memberships")).containsExactly("MEMBER");
    }

    // ───────── (d) 所属だけのサポーターの昇格 ─────────

    @Test
    @DisplayName("(d) 所属だけのサポーター（user_roles 行なし）を MEMBER に昇格できる: user_roles に MEMBER 行・在籍は MEMBER（旧 SUPPORTER 在籍は TRANSFER で終わる）")
    void 所属だけのサポーターをMEMBERへ昇格できる() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long supporter = user(Actor.SUPPORTER);
        long generationBefore = generation();
        events.clear();

        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("MEMBER")),
                user(Actor.ADMIN));

        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("MEMBER")));
        assertThat(endedRows(supporter)).containsExactly("SUPPORTER:TRANSFER");
        assertThat(accessControlService.resolveEffectiveRoleName(supporter, fixture.teamId, "TEAM")).isEqualTo("MEMBER");
        assertThat(generation()).isGreaterThan(generationBefore);
        assertThat(changeTypes(supporter))
                .contains(MembershipChangedEvent.ChangeType.REMOVED, MembershipChangedEvent.ChangeType.ASSIGNED);
        assertThat(memberCount()).isEqualTo(liveMemberCount());

        setVisibility("MEMBERS_AND_ABOVE");
        assertThat(scopeContentAccessGate.canAccessScopeContent(supporter, fixture.teamId, "TEAM")).isTrue();
    }

    @Test
    @DisplayName("(d) 昇格・降格を往復しても在籍中の行は常に 1 行で、区分は最後のロールに一致する")
    void 往復しても在籍は1行() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long supporter = user(Actor.SUPPORTER);
        Long admin = user(Actor.ADMIN);

        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("DEPUTY_ADMIN")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("DEPUTY_ADMIN")));
        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("SUPPORTER")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("GUEST")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of("GUEST")));
        roleService.changeRole(fixture.teamId, "TEAM", supporter, new RoleChangeRequest(roleId("MEMBER")), admin);
        assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("MEMBER"), "userRoles", List.of("MEMBER")));
        assertThat(memberCount()).isEqualTo(liveMemberCount());
    }

    @Test
    @DisplayName("範囲外: 当該チームに在籍もロールも無い利用者（部外者・他チームのメンバー）は ROLE_001 で、在籍・ロールは作られない")
    void 範囲外の利用者はROLE_001() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        for (Actor actor : List.of(Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER, Actor.OTHER_ORG_MEMBER)) {
            Long target = user(actor);
            BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", target,
                    new RoleChangeRequest(roleId("MEMBER")), user(Actor.ADMIN)));
            assertThat(e.getErrorCode()).as("actor=%s", actor).isEqualTo(RoleErrorCode.ROLE_001);
            assertThat(snapshot(target)).as("actor=%s", actor)
                    .isEqualTo(Map.of("memberships", List.of(), "userRoles", List.of()));
        }
    }

    @Test
    @DisplayName("範囲外: 権限の無い操作者（MEMBER・サポーター・部外者・他チームの ADMIN）は所属だけのサポーターを昇格できない（従来の拒否）")
    void 権限なしは昇格できない() {
        setVisibility("SUPPORTERS_AND_ABOVE");
        Long supporter = user(Actor.SUPPORTER);
        for (Actor operator : List.of(Actor.MEMBER, Actor.SUPPORTER, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            BusinessException e = business(() -> roleService.changeRole(fixture.teamId, "TEAM", supporter,
                    new RoleChangeRequest(roleId("MEMBER")), user(operator)));
            assertThat(e.getErrorCode()).as("operator=%s", operator).isNotEqualTo(RoleErrorCode.ROLE_001);
            assertThat(snapshot(supporter)).isEqualTo(Map.of("memberships", List.of("SUPPORTER"), "userRoles", List.of()));
        }
    }

    // ───────── 組織でも同じ ─────────

    @Test
    @DisplayName("組織: MEMBER を SUPPORTER に降格すると在籍が SUPPORTER になる（実効ロール SUPPORTER）")
    void 組織でも降格で在籍がSUPPORTER() {
        Long orgMember = user(Actor.OTHER_TEAM_MEMBER);
        tx.executeWithoutResult(t -> MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION,
                fixture.parentOrgId, RoleKind.MEMBER));

        roleService.changeRole(fixture.parentOrgId, "ORGANIZATION", orgMember,
                new RoleChangeRequest(roleId("SUPPORTER")), user(Actor.PARENT_ORG_ADMIN));

        List<String> kinds = tx.execute(t -> stringList(em.createNativeQuery("SELECT role_kind FROM memberships "
                + "WHERE user_id = :u AND scope_type = 'ORGANIZATION' AND scope_id = :o AND left_at IS NULL")
                .setParameter("u", orgMember).setParameter("o", fixture.parentOrgId).getResultList()));
        assertThat(kinds).containsExactly("SUPPORTER");
        assertThat(accessControlService.resolveEffectiveRoleName(orgMember, fixture.parentOrgId, "ORGANIZATION"))
                .isEqualTo("SUPPORTER");
    }

    // ───────── helpers ─────────

    /**
     * 招待・参加申請の承認・ロール変更が作る暫定の MEMBER 行（F01.2 03「暫定で MEMBER 行を作る」・CMP-261020-1558）を置く。
     * {@link MembershipTestHelper#insertUserRole} は所属ロールの行を禁じているため、本番の経路が作る形を直接置く。
     */
    private void insertMemberRoleRow(Long userId) {
        tx.executeWithoutResult(t -> em.createNativeQuery("INSERT INTO user_roles (user_id, role_id, team_id, "
                        + "organization_id, created_at, updated_at) VALUES (:u, :r, :t, NULL, UTC_TIMESTAMP(), UTC_TIMESTAMP())")
                .setParameter("u", userId).setParameter("r", roleId("MEMBER")).setParameter("t", fixture.teamId)
                .executeUpdate());
    }

    private void setVisibility(String visibility) {
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
    }

    private Long roleId(String name) {
        return roleRepository.findByName(name).orElseThrow().getId();
    }

    private Long user(Actor actor) {
        return fixture.user(actor);
    }

    private long generation() {
        return generationService.currentGeneration("TEAM", fixture.teamId);
    }

    private List<MembershipChangedEvent.ChangeType> changeTypes(Long userId) {
        return events.stream(MembershipChangedEvent.class)
                .filter(ev -> userId.equals(ev.userId()) && "TEAM".equals(ev.scopeType())
                        && fixture.teamId.equals(ev.scopeId()))
                .map(MembershipChangedEvent::changeType).toList();
    }

    private long memberCount() {
        return tx.execute(t -> ((Number) em.createNativeQuery("SELECT member_count FROM teams WHERE id = :t")
                .setParameter("t", fixture.teamId).getSingleResult()).longValue());
    }

    private long liveMemberCount() {
        return tx.execute(t -> ((Number) em.createNativeQuery("SELECT COUNT(*) FROM ("
                        + "SELECT ur.user_id AS user_id FROM user_roles ur WHERE ur.team_id = :t UNION "
                        + "SELECT ms.user_id AS user_id FROM memberships ms WHERE ms.scope_type = 'TEAM' "
                        + "AND ms.scope_id = :t AND ms.left_at IS NULL) cand JOIN users u ON u.id = cand.user_id "
                        + "WHERE u.deleted_at IS NULL AND u.status = 'ACTIVE'")
                .setParameter("t", fixture.teamId).getSingleResult()).longValue());
    }

    /** 対象者の当該チームでの状態（在籍中の role_kind 一覧・user_roles のロール名一覧）。 */
    private Map<String, List<String>> snapshot(Long userId) {
        return tx.execute(t -> Map.of(
                "memberships", stringList(em.createNativeQuery("SELECT role_kind FROM memberships WHERE user_id = :u "
                        + "AND scope_type = 'TEAM' AND scope_id = :t AND left_at IS NULL ORDER BY id")
                        .setParameter("u", userId).setParameter("t", fixture.teamId).getResultList()),
                "userRoles", stringList(em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r "
                        + "ON r.id = ur.role_id WHERE ur.user_id = :u AND ur.team_id = :t ORDER BY ur.id")
                        .setParameter("u", userId).setParameter("t", fixture.teamId).getResultList())));
    }

    /** 終わった在籍行（role_kind:leave_reason）。 */
    private List<String> endedRows(Long userId) {
        return tx.execute(t -> stringList(em.createNativeQuery("SELECT CONCAT(role_kind, ':', leave_reason) "
                        + "FROM memberships WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :t "
                        + "AND left_at IS NOT NULL ORDER BY id")
                .setParameter("u", userId).setParameter("t", fixture.teamId).getResultList()));
    }

    private static List<String> stringList(List<?> rows) {
        return rows.stream().map(String::valueOf).toList();
    }

    private static BusinessException business(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e;
        }
        return fail("BusinessException が投げられなかった");
    }
}
