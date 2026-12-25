package com.mannschaft.app.role;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

/**
 * CMP-261225-1332（P1・2026-12-25 マスター裁定「規則 B」）: 副管理者（DEPUTY_ADMIN）は、管理者（ADMIN）と、自分以外の
 * 副管理者を、除名も降格もできない。チーム・組織とも同じ。拒否は 403 {@code ROLE_022}。
 *
 * <p>是正前は {@code RoleService#removeMember} が対象のロールを見ておらず、ADMIN が 2 人いると DEPUTY_ADMIN がもう 1 人の
 * ADMIN を除名できた（204。1 人のときは 409 ROLE_004 で止まり、ADMIN の人数が漏れていた）。DEPUTY_ADMIN は別の
 * DEPUTY_ADMIN も除名・降格できた。本 IT は実フィルタ・実判定（モックなし）で次を固定する。</p>
 * <ul>
 *   <li>判定の順: 部外者・他テナント（COMMON_002）→ 対象の不在（ROLE_001）→ 割当を持つ対象（ROLE_021）→ 規則 B（ROLE_022）
 *       → 最後の管理者（ROLE_004）。ADMIN への昇格の拒否は COMMON_002 のまま（別の責務）</li>
 *   <li>自分自身の降格・除名・自主退会は規則 B の対象外（退会と同じ扱い）</li>
 *   <li>拒否のときにロール・在籍・割当は変わらない</li>
 * </ul>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-1332 副管理者は管理者・別の副管理者を除名・降格できない（規則 B・ROLE_022）")
class DeputyCannotRemovePeersContractIT extends AbstractMySqlIntegrationTest {

    /** 他の IT のユーザー ID と重ならない帯。 */
    private static final AtomicLong USER_SEQ = new AtomicLong(961_225_000L);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    /** ロールの上書き付与（assignRole）は HTTP の入口を持たないため、サービスを直接呼んで検査する。 */
    @Autowired
    private RoleService roleService;

    @PersistenceContext
    private EntityManager em;

    enum Scope { TEAM, ORGANIZATION }

    /**
     * 1 スコープ分のフィクスチャ。
     *
     * @param admin2  2 人目の ADMIN（1 人のフィクスチャでは null）
     * @param guest   user_roles に GUEST 行を持つ（在籍なし）
     * @param member  在籍だけ（user_roles 行なし）の MEMBER
     * @param outsider 他テナント（別スコープ）の ADMIN
     */
    private record Fx(Scope scope, long scopeId, String base, long admin, Long admin2, long deputy, long deputy2,
                      long guest, long member, long outsider, long stranger) {
        String scopeType() {
            return scope.name();
        }

        String column() {
            return scope == Scope.TEAM ? "team_id" : "organization_id";
        }
    }

    private long sysOnly;

    @BeforeEach
    void setUp() {
        for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
            RoleSeedSupport.ensureCanonical(em, role);
        }
        sysOnly = newUser();
        MembershipTestHelper.insertUserRole(em, sysOnly, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    private Fx fx(Scope scope, boolean twoAdmins) {
        return fx(scope, twoAdmins, "PUBLIC");
    }

    private Fx fx(Scope scope, boolean twoAdmins, String teamVisibility) {
        long scopeId;
        String base;
        long otherScopeId;
        if (scope == Scope.TEAM) {
            String slug = newSlug("dcr-t");
            scopeId = insertTeam(slug, teamVisibility);
            base = "/api/v1/teams/" + slug;
            otherScopeId = insertTeam(newSlug("dcr-t-other"), "PUBLIC");
        } else {
            String slug = newSlug("dcr-o");
            scopeId = insertOrg(slug);
            base = "/api/v1/organizations/" + slug;
            otherScopeId = insertOrg(newSlug("dcr-o-other"));
        }
        long admin = join(scope, scopeId, "ADMIN");
        Long admin2 = twoAdmins ? join(scope, scopeId, "ADMIN") : null;
        long deputy = join(scope, scopeId, "DEPUTY_ADMIN");
        long deputy2 = join(scope, scopeId, "DEPUTY_ADMIN");
        long guest = newUser();
        MembershipTestHelper.insertUserRole(em, guest, "GUEST",
                scope == Scope.TEAM ? scopeId : null, scope == Scope.ORGANIZATION ? scopeId : null);
        long member = join(scope, scopeId, null);
        long outsider = join(scope, otherScopeId, "ADMIN");
        long stranger = newUser();
        em.flush();
        em.clear();
        return new Fx(scope, scopeId, base, admin, admin2, deputy, deputy2, guest, member, outsider, stranger);
    }

    static Stream<Arguments> scopesAndAdminCounts() {
        return Stream.of(Scope.values()).flatMap(s -> Stream.of(Arguments.of(s, true), Arguments.of(s, false)));
    }

    // =====================================================================
    // AC-1・AC-2: DEPUTY_ADMIN による ADMIN の除名
    // =====================================================================

    @Nested
    @DisplayName("AC-1・AC-2: DEPUTY_ADMIN は ADMIN を除名できない（ADMIN の人数に依らず ROLE_022）")
    class DeputyRemovesAdmin {

        @ParameterizedTest(name = "{0} 管理者2人={1}")
        @MethodSource("com.mannschaft.app.role.DeputyCannotRemovePeersContractIT#scopesAndAdminCounts")
        @DisplayName("DEPUTY_ADMIN が ADMIN を除名すると 403 ROLE_022 で、user_roles・在籍・割当は変わらない（1 人のときも ROLE_004 にしない）")
        void deputyRemovesAdmin_role022(Scope scope, boolean twoAdmins) throws Exception {
            Fx f = fx(scope, twoAdmins);
            long target = twoAdmins ? f.admin2() : f.admin();
            String before = snapshot(f);

            assertCode(removeMember(f, f.deputy(), target), 403, "ROLE_022");

            assertThat(roleName(f, target)).isEqualTo("ADMIN");
            assertThat(hasActiveMembership(f, target)).isTrue();
            assertThat(snapshot(f)).isEqualTo(before);
        }
    }

    // =====================================================================
    // AC-3: DEPUTY_ADMIN による別の DEPUTY_ADMIN の除名・降格
    // =====================================================================

    @Nested
    @DisplayName("AC-3: DEPUTY_ADMIN は別の DEPUTY_ADMIN を除名・降格できない")
    class DeputyVsDeputy {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("除名は 403 ROLE_022 で何も変わらない")
        void deputyRemovesPeerDeputy_role022(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String before = snapshot(f);

            assertCode(removeMember(f, f.deputy(), f.deputy2()), 403, "ROLE_022");

            assertThat(roleName(f, f.deputy2())).isEqualTo("DEPUTY_ADMIN");
            assertThat(hasActiveMembership(f, f.deputy2())).isTrue();
            assertThat(snapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("PATCH の入口での降格（MEMBER・GUEST・SUPPORTER）は 403 ROLE_022 で何も変わらない")
        void deputyDemotesPeerDeputy_role022(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String before = snapshot(f);

            for (String role : List.of("MEMBER", "GUEST", "SUPPORTER")) {
                assertCode(changeRole(f, f.deputy(), f.deputy2(), role), 403, "ROLE_022");
            }

            assertThat(roleName(f, f.deputy2())).isEqualTo("DEPUTY_ADMIN");
            assertThat(activeRoleKind(f, f.deputy2())).isEqualTo("MEMBER");
            assertThat(snapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("旧管理画面の入口（PATCH /api/v1/admin/dashboard/users/{userId}/role）でも 403 ROLE_022 で何も変わらない")
        void deputyDemotesPeerDeputyViaAdminDashboard_role022(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String before = snapshot(f);

            assertCode(adminDashboardChangeRole(f, f.deputy(), f.deputy2(), "MEMBER"), 403, "ROLE_022");
            assertCode(adminDashboardChangeRole(f, f.deputy(), f.admin(), "MEMBER"), 403, "ROLE_022");

            assertThat(roleName(f, f.deputy2())).isEqualTo("DEPUTY_ADMIN");
            assertThat(roleName(f, f.admin())).isEqualTo("ADMIN");
            assertThat(snapshot(f)).isEqualTo(before);
        }
    }

    // =====================================================================
    // AC-4: ADMIN の操作は従来どおり
    // =====================================================================

    @Nested
    @DisplayName("AC-4（守る契約）: ADMIN による除名・降格は従来どおり")
    class AdminStillCan {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN が 2 人いるとき、ADMIN は別の ADMIN を除名できる（204）")
        void adminRemovesOtherAdmin_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(removeMember(f, f.admin(), f.admin2()))).isEqualTo(204);
            assertThat(roleName(f, f.admin2())).isNull();
            assertThat(hasActiveMembership(f, f.admin2())).isFalse();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN は DEPUTY_ADMIN を降格（200）・除名（204）できる")
        void adminDemotesAndRemovesDeputy_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(changeRole(f, f.admin(), f.deputy2(), "MEMBER"))).isEqualTo(200);
            assertThat(activeRoleKind(f, f.deputy2())).isEqualTo("MEMBER");
            assertThat(status(removeMember(f, f.admin(), f.deputy()))).isEqualTo(204);
            assertThat(roleName(f, f.deputy())).isNull();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN が 1 人のとき、その ADMIN の自分の除名・降格は 409 ROLE_004 のまま")
        void lastAdmin_role004(Scope scope) throws Exception {
            Fx f = fx(scope, false);
            assertCode(removeMember(f, f.admin(), f.admin()), 409, "ROLE_004");
            assertCode(changeRole(f, f.admin(), f.admin(), "DEPUTY_ADMIN"), 409, "ROLE_004");
            assertThat(roleName(f, f.admin())).isEqualTo("ADMIN");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("ADMIN が 2 人のとき、ADMIN は別の ADMIN を降格できる（200）")
        void adminDemotesOtherAdmin_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(changeRole(f, f.admin(), f.admin2(), "DEPUTY_ADMIN"))).isEqualTo(200);
            assertThat(roleName(f, f.admin2())).isEqualTo("DEPUTY_ADMIN");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN は一般の対象（GUEST 行の除名・在籍だけの MEMBER の降格）を従来どおり操作できる")
        void deputyOnNonPrivilegedTargets_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(removeMember(f, f.deputy(), f.guest()))).isEqualTo(204);
            assertThat(roleName(f, f.guest())).isNull();
            assertThat(status(changeRole(f, f.deputy(), f.member(), "GUEST"))).isEqualTo(200);
            assertThat(roleName(f, f.member())).isEqualTo("GUEST");
        }
    }

    // =====================================================================
    // AC-5: 部外者・不在は手前の応答のまま
    // =====================================================================

    @Nested
    @DisplayName("AC-5（守る契約）: MEMBER・部外者・他テナント・不在の応答は従来どおり")
    class OutsidersUnchanged {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("操作者が MEMBER・他テナントの ADMIN・所属のない利用者・SYSTEM_ADMIN 単独なら、ADMIN・DEPUTY_ADMIN への除名・降格は 403 COMMON_002")
        void nonAdminActors_common002(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            String before = snapshot(f);
            for (long actor : new long[] {f.member(), f.outsider(), f.stranger(), sysOnly}) {
                for (long target : new long[] {f.admin2(), f.deputy2()}) {
                    assertCode(removeMember(f, actor, target), 403, "COMMON_002");
                    assertCode(changeRole(f, actor, target, "MEMBER"), 403, "COMMON_002");
                }
            }
            assertThat(snapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("対象が所属していないときは 404 ROLE_001（除名・降格とも）")
        void targetNotAffiliated_role001(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertCode(removeMember(f, f.deputy(), f.stranger()), 404, "ROLE_001");
            assertCode(changeRole(f, f.deputy(), f.stranger(), "MEMBER"), 404, "ROLE_001");
            // 他テナントの ADMIN を対象にしても、当該スコープでは不在と同じ
            assertCode(removeMember(f, f.deputy(), f.outsider()), 404, "ROLE_001");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("対象が在籍だけでロールの行が無いとき: 除名は 404 ROLE_001（従来どおり）、降格は 200")
        void targetMembershipOnly(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertCode(removeMember(f, f.deputy(), f.member()), 404, "ROLE_001");
            assertThat(hasActiveMembership(f, f.member())).isTrue();
            assertThat(status(changeRole(f, f.deputy(), f.member(), "MEMBER"))).isEqualTo(200);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("変更先のロールが存在しないときは 404 ROLE_001（対象が ADMIN でも、規則 B より先）")
        void unknownRole_role001(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            MvcResult r = call(patch(f.base() + "/members/{u}/role", f.admin2())
                    .contentType(MediaType.APPLICATION_JSON).content("{\"roleId\":987654321}"), f.deputy());
            assertCode(r, 404, "ROLE_001");
            assertThat(roleName(f, f.admin2())).isEqualTo("ADMIN");
        }
    }

    // =====================================================================
    // AC-6: 割当を持つ対象は ROLE_021 を優先
    // =====================================================================

    @Nested
    @DisplayName("AC-6: 権限グループの割当を持つ対象は ROLE_021 を優先する")
    class AssignmentFirst {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("割当を持つ DEPUTY_ADMIN・ADMIN を DEPUTY_ADMIN が除名・降格すると 403 ROLE_021 で、何も変わらない")
        void assignedTargets_role021(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assign(f, f.deputy2());
            assign(f, f.admin2());
            em.flush();
            em.clear();
            String before = snapshot(f);

            for (long target : new long[] {f.deputy2(), f.admin2()}) {
                assertCode(removeMember(f, f.deputy(), target), 403, "ROLE_021");
                assertCode(changeRole(f, f.deputy(), target, "MEMBER"), 403, "ROLE_021");
            }
            assertThat(snapshot(f)).isEqualTo(before);
        }
    }

    // =====================================================================
    // AC-7: ADMIN の降格
    // =====================================================================

    @Nested
    @DisplayName("AC-7: DEPUTY_ADMIN は ADMIN を降格できない（ADMIN の人数に依らず ROLE_022）")
    class DeputyDemotesAdmin {

        @ParameterizedTest(name = "{0} 管理者2人={1}")
        @MethodSource("com.mannschaft.app.role.DeputyCannotRemovePeersContractIT#scopesAndAdminCounts")
        @DisplayName("DEPUTY_ADMIN・MEMBER・GUEST・SUPPORTER への変更はすべて 403 ROLE_022 で、状態は変わらない")
        void deputyDemotesAdmin_role022(Scope scope, boolean twoAdmins) throws Exception {
            Fx f = fx(scope, twoAdmins);
            long target = twoAdmins ? f.admin2() : f.admin();
            String before = snapshot(f);

            for (String role : List.of("DEPUTY_ADMIN", "MEMBER", "GUEST", "SUPPORTER")) {
                assertCode(changeRole(f, f.deputy(), target, role), 403, "ROLE_022");
            }

            assertThat(roleName(f, target)).isEqualTo("ADMIN");
            assertThat(snapshot(f)).isEqualTo(before);
        }
    }

    // =====================================================================
    // AC-8: assignRole
    // =====================================================================

    @Nested
    @DisplayName("AC-8: assignRole（上書き・新規・在籍だけ）を区別する")
    class AssignRole {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN による ADMIN・別の DEPUTY_ADMIN の既存ロールの上書きは ROLE_022 で、何も変わらない")
        void overwritePrivileged_role022(Scope scope) {
            Fx f = fx(scope, true);
            String before = snapshot(f);
            for (long target : new long[] {f.admin2(), f.deputy2()}) {
                for (String role : List.of("DEPUTY_ADMIN", "GUEST")) {
                    assertThatThrownBy(() -> roleService.assignRole(
                            f.scopeId(), f.scopeType(), target, roleId(role), f.deputy()))
                            .as("target=" + target + " role=" + role)
                            .isInstanceOf(BusinessException.class)
                            .extracting(e -> ((BusinessException) e).getErrorCode().getCode())
                            .isEqualTo("ROLE_022");
                }
            }
            em.flush();
            assertThat(snapshot(f)).isEqualTo(before);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("守る契約: 新しく付ける場合（未所属の利用者）と、在籍だけでロールの行が無い場合は、DEPUTY_ADMIN でもできる")
        void newAndMembershipOnly_ok(Scope scope) {
            Fx f = fx(scope, true);
            roleService.assignRole(f.scopeId(), f.scopeType(), f.stranger(), roleId("DEPUTY_ADMIN"), f.deputy());
            roleService.assignRole(f.scopeId(), f.scopeType(), f.member(), roleId("DEPUTY_ADMIN"), f.deputy());
            em.flush();
            assertThat(roleName(f, f.stranger())).isEqualTo("DEPUTY_ADMIN");
            assertThat(roleName(f, f.member())).isEqualTo("DEPUTY_ADMIN");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("守る契約: ADMIN は別の DEPUTY_ADMIN の既存ロールを上書きできる")
        void adminOverwrite_ok(Scope scope) {
            Fx f = fx(scope, true);
            roleService.assignRole(f.scopeId(), f.scopeType(), f.deputy2(), roleId("GUEST"), f.admin());
            em.flush();
            assertThat(roleName(f, f.deputy2())).isEqualTo("GUEST");
        }
    }

    // =====================================================================
    // AC-9・AC-10: 昇格と自分自身
    // =====================================================================

    @Nested
    @DisplayName("AC-9・AC-10（守る契約）: ADMIN への昇格の拒否と、自分自身の操作は従来どおり")
    class PromotionAndSelf {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN による ADMIN への昇格（他人・自分）は 403 COMMON_002 のまま。MEMBER→DEPUTY_ADMIN の昇格は 200")
        void promotion(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertCode(changeRole(f, f.deputy(), f.member(), "ADMIN"), 403, "COMMON_002");
            assertCode(changeRole(f, f.deputy(), f.deputy(), "ADMIN"), 403, "COMMON_002");
            assertCode(changeRole(f, f.deputy(), f.deputy2(), "ADMIN"), 403, "COMMON_002");
            assertThat(roleName(f, f.deputy())).isEqualTo("DEPUTY_ADMIN");
            assertThat(status(changeRole(f, f.deputy(), f.member(), "DEPUTY_ADMIN"))).isEqualTo(200);
            assertThat(roleName(f, f.member())).isEqualTo("DEPUTY_ADMIN");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN は自分を降格できる（200）")
        void selfDemote_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(changeRole(f, f.deputy(), f.deputy(), "MEMBER"))).isEqualTo(200);
            assertThat(activeRoleKind(f, f.deputy())).isEqualTo("MEMBER");
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN は管理操作で自分を除名できる（204）")
        void selfRemove_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(removeMember(f, f.deputy(), f.deputy()))).isEqualTo(204);
            assertThat(roleName(f, f.deputy())).isNull();
            assertThat(hasActiveMembership(f, f.deputy())).isFalse();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("DEPUTY_ADMIN は自主退会できる（204）")
        void selfLeave_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assertThat(status(call(delete(f.base() + "/me"), f.deputy()))).isEqualTo(204);
            assertThat(roleName(f, f.deputy())).isNull();
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("割当を持つ DEPUTY_ADMIN の自分の降格は従来どおり 403 ROLE_021（割当は ADMIN だけが剥がせる）")
        void selfDemoteWithAssignment_role021(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            assign(f, f.deputy());
            em.flush();
            em.clear();
            assertCode(changeRole(f, f.deputy(), f.deputy(), "MEMBER"), 403, "ROLE_021");
            assertThat(roleName(f, f.deputy())).isEqualTo("DEPUTY_ADMIN");
        }
    }

    // =====================================================================
    // AC-11: チームの公開範囲の判定との優先順位
    // =====================================================================

    @Nested
    @DisplayName("AC-11: 非公開チームの関所（TEAM_073）より規則 B（ROLE_022）が先")
    class TeamVisibilityOrder {

        @Test
        @DisplayName("非公開チームで DEPUTY_ADMIN が別の DEPUTY_ADMIN・ADMIN を GUEST・SUPPORTER へ変えると ROLE_022（TEAM_073 ではない）")
        void privilegedTarget_role022BeforeTeam073() throws Exception {
            Fx f = fx(Scope.TEAM, true, "MEMBERS_AND_ABOVE");
            String before = snapshot(f);
            for (long target : new long[] {f.deputy2(), f.admin2()}) {
                for (String role : List.of("GUEST", "SUPPORTER")) {
                    assertCode(changeRole(f, f.deputy(), target, role), 403, "ROLE_022");
                }
            }
            assertThat(snapshot(f)).isEqualTo(before);
        }

        @Test
        @DisplayName("守る契約: 同じ操作を ADMIN が行うと TEAM_073、DEPUTY_ADMIN が一般の対象に行うと TEAM_073")
        void allowedActor_team073() throws Exception {
            Fx f = fx(Scope.TEAM, true, "MEMBERS_AND_ABOVE");
            assertCode(changeRole(f, f.admin(), f.deputy2(), "GUEST"), 403, "TEAM_073");
            assertCode(changeRole(f, f.deputy(), f.member(), "GUEST"), 403, "TEAM_073");
            assertCode(changeRole(f, f.deputy(), f.deputy(), "GUEST"), 403, "TEAM_073");
        }
    }

    // =====================================================================
    // AC-14: SYSTEM_ADMIN 兼任
    // =====================================================================

    @Nested
    @DisplayName("AC-14（守る契約）: SYSTEM_ADMIN の兼任（DB に直接書いた状態）")
    class SystemAdminConcurrent {

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("SYSTEM_ADMIN を兼任するスコープ ADMIN は、割当の無い DEPUTY_ADMIN を従来どおり除名できる（新しい分岐を足さない）")
        void sysAdminAlsoAdmin_removeDeputy_ok(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            MembershipTestHelper.insertUserRole(em, f.admin(), "SYSTEM_ADMIN", null, null);
            em.flush();
            em.clear();
            assertThat(status(removeMember(f, f.admin(), f.deputy2()))).isEqualTo(204);
        }

        @ParameterizedTest
        @EnumSource(Scope.class)
        @DisplayName("SYSTEM_ADMIN を兼任する DEPUTY_ADMIN は、ほかの DEPUTY_ADMIN と同じく ROLE_022")
        void sysAdminAlsoDeputy_role022(Scope scope) throws Exception {
            Fx f = fx(scope, true);
            MembershipTestHelper.insertUserRole(em, f.deputy(), "SYSTEM_ADMIN", null, null);
            em.flush();
            em.clear();
            assertCode(removeMember(f, f.deputy(), f.admin2()), 403, "ROLE_022");
            assertThat(roleName(f, f.admin2())).isEqualTo("ADMIN");
        }
    }

    // =====================================================================
    // フィクスチャ
    // =====================================================================

    private long newUser() {
        long id = USER_SEQ.incrementAndGet();
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    /** 在籍（MEMBER 区分）＋権限ロール（null なら user_roles 行なし）。 */
    private long join(Scope scope, long scopeId, String roleName) {
        long id = newUser();
        MembershipTestHelper.insertMembership(em, id,
                scope == Scope.TEAM ? ScopeType.TEAM : ScopeType.ORGANIZATION, scopeId, RoleKind.MEMBER);
        if (roleName != null) {
            MembershipTestHelper.insertUserRole(em, id, roleName,
                    scope == Scope.TEAM ? scopeId : null, scope == Scope.ORGANIZATION ? scopeId : null);
        }
        return id;
    }

    private void assign(Fx f, long userId) {
        MembershipTestHelper.assignPermissionGroup(em, userId,
                f.scope() == Scope.TEAM ? f.scopeId() : null, f.scope() == Scope.ORGANIZATION ? f.scopeId() : null,
                "DEPUTY_ADMIN", "IT1332_PERM");
    }

    private static String newSlug(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private long insertTeam(String slug, String visibility) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "lifecycle_status, created_at, updated_at) "
                        + "VALUES (:name, :visibility, 1, 0, 0, :slug, 'ACTIVE', NOW(), NOW())")
                .setParameter("name", "規則B " + slug)
                .setParameter("visibility", visibility)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private long insertOrg(String slug) {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, lifecycle_status, "
                        + "team_application_enabled, team_groups_enabled, team_application_group_mode, "
                        + "created_at, updated_at) "
                        + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, 'ACTIVE', 0, 0, 'OFF', NOW(), NOW())")
                .setParameter("name", "規則B " + slug)
                .setParameter("slug", slug)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    // =====================================================================
    // DB の観測
    // =====================================================================

    private long roleId(String name) {
        return ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = :n")
                .setParameter("n", name).getSingleResult()).longValue();
    }

    private String roleName(Fx f, long userId) {
        em.flush();
        em.clear();
        List<?> rows = em.createNativeQuery("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                        + "WHERE ur.user_id = :u AND ur." + f.column() + " = :s")
                .setParameter("u", userId).setParameter("s", f.scopeId()).getResultList();
        return rows.isEmpty() ? null : (String) rows.get(0);
    }

    private boolean hasActiveMembership(Fx f, long userId) {
        return activeRoleKind(f, userId) != null;
    }

    private String activeRoleKind(Fx f, long userId) {
        em.flush();
        em.clear();
        List<?> rows = em.createNativeQuery("SELECT role_kind FROM memberships WHERE user_id = :u "
                        + "AND scope_type = :t AND scope_id = :s AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", f.scopeType()).setParameter("s", f.scopeId())
                .getResultList();
        return rows.isEmpty() ? null : String.valueOf(rows.get(0));
    }

    /** スコープの user_roles・在籍・権限グループ割当の全状態（拒否で何も変わらないことの確認用）。 */
    private String snapshot(Fx f) {
        em.flush();
        em.clear();
        List<String> parts = new ArrayList<>();
        for (Object row : em.createNativeQuery("SELECT CONCAT(ur.user_id, ':', ur.role_id) FROM user_roles ur WHERE ur."
                        + f.column() + " = :s ORDER BY ur.user_id")
                .setParameter("s", f.scopeId()).getResultList()) {
            parts.add("ur=" + row);
        }
        for (Object row : em.createNativeQuery("SELECT CONCAT(m.id, ':', m.user_id, ':', m.role_kind, ':', "
                        + "COALESCE(m.left_at, '-')) FROM memberships m WHERE m.scope_type = :t AND m.scope_id = :s "
                        + "ORDER BY m.id")
                .setParameter("t", f.scopeType()).setParameter("s", f.scopeId()).getResultList()) {
            parts.add("m=" + row);
        }
        for (Object row : em.createNativeQuery("SELECT CONCAT(upg.user_id, ':', upg.group_id) FROM user_permission_groups upg "
                        + "JOIN permission_groups g ON g.id = upg.group_id WHERE g." + f.column() + " = :s "
                        + "ORDER BY upg.user_id, upg.group_id")
                .setParameter("s", f.scopeId()).getResultList()) {
            parts.add("pg=" + row);
        }
        return String.join(",", parts);
    }

    // =====================================================================
    // HTTP
    // =====================================================================

    private MvcResult call(MockHttpServletRequestBuilder request, long actor) throws Exception {
        return mockMvc.perform(request.with(user(String.valueOf(actor)))).andReturn();
    }

    private MvcResult removeMember(Fx f, long actor, long target) throws Exception {
        return call(delete(f.base() + "/members/{u}", target), actor);
    }

    private MvcResult changeRole(Fx f, long actor, long target, String role) throws Exception {
        return call(patch(f.base() + "/members/{u}/role", target).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("roleId", roleId(role)))), actor);
    }

    private MvcResult adminDashboardChangeRole(Fx f, long actor, long target, String role) throws Exception {
        return call(patch("/api/v1/admin/dashboard/users/{u}/role", target)
                .param("scopeType", f.scopeType())
                .param("scopeId", String.valueOf(f.scopeId()))
                .param("roleId", String.valueOf(roleId(role))), actor);
    }

    private static int status(MvcResult result) {
        return result.getResponse().getStatus();
    }

    private void assertCode(MvcResult result, int expectedStatus, String expectedCode) throws Exception {
        String body = result.getResponse().getContentAsString();
        assertThat(status(result)).as(body).isEqualTo(expectedStatus);
        JsonNode error = objectMapper.readTree(body).get("error");
        assertThat(error == null ? null : error.get("code").asText()).as(body).isEqualTo(expectedCode);
    }
}
