package com.mannschaft.app.common;

import com.mannschaft.app.common.security.AccessGuard;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * CMP-261124-0159 PR-SA 試練: 共通基盤での一元是正（F00 §20.2 規則 6・§20.3・§20.4）。
 *
 * <ul>
 *   <li>A. 非公開チーム（{@code MEMBERS_AND_ABOVE}）で在籍（memberships）を失い、{@code user_roles} の ADMIN /
 *       DEPUTY_ADMIN だけが残った元管理者は、Resolver 経由・{@code @PreAuthorize} の管理者判定・秘匿ゲートの管理者短絡・
 *       門の管理権限照会のどれでも部外者と同一の結果になる。公開側のチームでは本戦役前と同一（ロールだけで通る）。</li>
 *   <li>B. 従来の判定（在籍確認・管理者ロール）を通過する SYSTEM_ADMIN には親チーム上限を課さない。
 *       非在籍・非ロールの SYSTEM_ADMIN は従来どおり在籍確認で拒否される（新たなバイパスを作らない）。</li>
 * </ul>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-SA: ロール残存の元管理者と SYSTEM_ADMIN の既存挙動（共通基盤）")
class TeamContentCapRoleResidueAndSystemAdminIT extends AbstractMySqlIntegrationTest {

    @Autowired private ScopeContentAccessGate gate;
    @Autowired private AccessGuard accessGuard;
    @Autowired private ScopeConcealingAccessGate concealingGate;
    @Autowired private ContentVisibilityChecker checker;
    @Autowired private com.mannschaft.app.shift.service.ShiftManageAccessGate shiftManageAccessGate;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    /** 在籍なし・チームの ADMIN ロールだけが残った元管理者。 */
    private Long roleOnlyAdmin;
    /** 在籍なし・チームの DEPUTY_ADMIN ロールだけが残った元副管理者。 */
    private Long roleOnlyDeputy;
    /** SYSTEM_ADMIN かつ非公開チームにサポーター在籍（是正前データ）。 */
    private Long systemAdminSupporter;
    /** SYSTEM_ADMIN かつチームの ADMIN ロールを兼任（在籍なし）。 */
    private Long systemAdminWithTeamAdminRole;
    private List<Long> extras;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        fixture = tx.execute(t -> ScopeContentFixture.create(em));
        // フィクスチャの利用者 ID は 20 刻みのブロックの先頭 10 個。残り 10 個の範囲を使う（他の IT と衝突しない）。
        Long base = fixture.user(Actor.ADMIN);
        roleOnlyAdmin = base + 10;
        roleOnlyDeputy = base + 11;
        systemAdminSupporter = base + 12;
        systemAdminWithTeamAdminRole = base + 13;
        extras = List.of(roleOnlyAdmin, roleOnlyDeputy, systemAdminSupporter, systemAdminWithTeamAdminRole);
        tx.executeWithoutResult(t -> {
            for (Long id : extras) {
                MembershipTestHelper.insertActiveUser(em, id);
            }
            MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", fixture.teamId, null);
            MembershipTestHelper.insertUserRole(em, roleOnlyDeputy, "DEPUTY_ADMIN", fixture.teamId, null);
            MembershipTestHelper.insertUserRole(em, systemAdminSupporter, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertMembership(em, systemAdminSupporter, ScopeType.TEAM, fixture.teamId,
                    RoleKind.SUPPORTER);
            MembershipTestHelper.insertUserRole(em, systemAdminWithTeamAdminRole, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, systemAdminWithTeamAdminRole, "ADMIN", fixture.teamId, null);
            em.flush();
        });
    }

    @AfterEach
    void tearDown() {
        tx.executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM memberships WHERE user_id IN (:ids)").setParameter("ids", extras)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE user_id IN (:ids)").setParameter("ids", extras)
                    .executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)").setParameter("ids", extras).executeUpdate();
            fixture.delete(em);
        });
    }

    private void teamVisibility(String visibility) {
        tx.executeWithoutResult(t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
    }

    private static Authentication auth(Long userId) {
        return new UsernamePasswordAuthenticationToken(String.valueOf(userId), "N/A", List.of());
    }

    private ErrorCode concealDenial(Long userId) {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> concealingGate.requireAdminOrConceal(
                userId, fixture.teamId, "TEAM", CommonErrorCode.COMMON_005));
        return e == null ? null : e.getErrorCode();
    }

    @Nested
    @DisplayName("A. ロールだけ残った元管理者（非公開チーム）は部外者と同一")
    class RoleResidue {

        @Test
        @DisplayName("V-PR-SA-A1: Resolver 経由（チーム本体）でロール残存の元管理者・元副管理者は部外者と同一、在籍管理者は可視")
        void Resolver経由のチーム本体() {
            Long outsider = fixture.user(Actor.OUTSIDER);
            boolean outsiderResult = checker.canView(ReferenceType.TEAM, fixture.teamId, outsider);

            assertThat(outsiderResult).isFalse();
            assertThat(checker.canView(ReferenceType.TEAM, fixture.teamId, roleOnlyAdmin)).isEqualTo(outsiderResult);
            assertThat(checker.canView(ReferenceType.TEAM, fixture.teamId, roleOnlyDeputy)).isEqualTo(outsiderResult);
            assertThat(checker.canView(ReferenceType.TEAM, fixture.teamId, fixture.user(Actor.ADMIN))).isTrue();
            assertThat(checker.filterAccessible(ReferenceType.TEAM, List.of(fixture.teamId), roleOnlyAdmin))
                    .isEqualTo(checker.filterAccessible(ReferenceType.TEAM, List.of(fixture.teamId), outsider));
        }

        @Test
        @DisplayName("V-PR-SA-A2: 読み取りの @PreAuthorize の管理者判定（isScopeAdmin / isScopeStrictAdmin）はロール残存を通さない")
        void PreAuthorizeの管理者判定() {
            assertThat(accessGuard.isScopeAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).isFalse();
            assertThat(accessGuard.isScopeAdmin(auth(roleOnlyDeputy), fixture.teamId, "TEAM")).isFalse();
            assertThat(accessGuard.isScopeStrictAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).isFalse();
            assertThat(accessGuard.isScopeAdmin(auth(fixture.user(Actor.OUTSIDER)), fixture.teamId, "TEAM")).isFalse();
            // 在籍のある管理者は従来どおり
            assertThat(accessGuard.isScopeAdmin(auth(fixture.user(Actor.ADMIN)), fixture.teamId, "TEAM")).isTrue();
            assertThat(accessGuard.isScopeAdmin(auth(fixture.user(Actor.DEPUTY_ADMIN)), fixture.teamId, "TEAM"))
                    .isTrue();
            assertThat(accessGuard.isScopeStrictAdmin(auth(fixture.user(Actor.ADMIN)), fixture.teamId, "TEAM"))
                    .isTrue();
        }

        @Test
        @DisplayName("V-PR-SA-A3: 読み取りの秘匿ゲートの管理者短絡はロール残存を通さず、拒否は部外者と同一（不在と同一コード）")
        void 秘匿ゲートの管理者短絡() {
            ErrorCode outsider = concealDenial(fixture.user(Actor.OUTSIDER));
            assertThat(outsider).isEqualTo(CommonErrorCode.COMMON_005);
            assertThat(concealDenial(roleOnlyAdmin)).isEqualTo(outsider);
            assertThat(concealDenial(roleOnlyDeputy)).isEqualTo(outsider);
            assertThat(concealDenial(fixture.user(Actor.ADMIN))).isNull();
        }

        @Test
        @DisplayName("V-PR-SA-A4: 門の管理権限照会（下書き等）はロール残存を管理者扱いしない")
        void 門の管理権限照会() {
            assertThat(gate.isScopeAdminOrAbove(roleOnlyAdmin, fixture.teamId, "TEAM")).isFalse();
            assertThat(gate.isScopeAdmin(roleOnlyAdmin, fixture.teamId, "TEAM")).isFalse();
            assertThat(gate.hasScopeAdminOrPermission(roleOnlyAdmin, fixture.teamId, "TEAM", "MANAGE_SURVEYS"))
                    .isFalse();
            assertThat(gate.isScopeAdminOrAbove(fixture.user(Actor.ADMIN), fixture.teamId, "TEAM")).isTrue();
        }

        @Test
        @DisplayName("V-PR-SA-A6: 書き込みの要求（POST 等）の管理者判定は本戦役前と同一（在籍の無いロールも管理者として通る既存契約）")
        void 書き込みの管理者判定は従来どおり() {
            for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
                org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                        new org.springframework.web.context.request.ServletRequestAttributes(
                                new org.springframework.mock.web.MockHttpServletRequest(method, "/api/v1/teams")));
                try {
                    assertThat(accessGuard.isScopeAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).as(method).isTrue();
                    assertThat(accessGuard.isScopeStrictAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).as(method)
                            .isTrue();
                    assertThat(concealDenial(roleOnlyAdmin)).as(method).isNull();
                } finally {
                    org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
                }
            }
            // 読み取りの要求（GET）では上限を課す
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(
                            new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/teams")));
            try {
                assertThat(accessGuard.isScopeAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).isFalse();
                assertThat(concealDenial(roleOnlyAdmin)).isEqualTo(CommonErrorCode.COMMON_005);
            } finally {
                org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            }
        }

        @Test
        @DisplayName("V-PR-SA-A7: 横断の管理候補（掲示板の横断検索・未読集計）は上限を一括判定し、候補チーム数で照会が増えない")
        void 横断の管理候補は上限を一括判定する() {
            List<Long> extraTeams = new java.util.ArrayList<>();
            tx.executeWithoutResult(t -> {
                for (int i = 0; i < 3; i++) {
                    String suffix = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 10);
                    Long team = com.mannschaft.app.support.test.TeamOrgFixtureHelper.insertTeam(em,
                            "上限横断" + suffix, "c59sa-" + suffix);
                    ScopeContentFixture.setTeamVisibility(em, team, i == 0 ? "PUBLIC" : "MEMBERS_AND_ABOVE");
                    MembershipTestHelper.insertUserRole(em, roleOnlyAdmin, "ADMIN", team, null);
                    extraTeams.add(team);
                }
            });
            try {
                List<Long> two = List.of(fixture.teamId, extraTeams.get(0));
                List<Long> all = new java.util.ArrayList<>(two);
                all.addAll(extraTeams.subList(1, 3));
                List<Long> ids;
                long capQueriesTwo;
                long capQueriesAll;
                try (com.mannschaft.app.common.visibility.perf.SqlIntentCounter.CurrentThreadCapture capture =
                             com.mannschaft.app.common.visibility.perf.SqlIntentCounter.captureCurrentThread()) {
                    com.mannschaft.app.bulletin.service.BulletinSurveyDraftGate.manageScopeIds(gate, roleOnlyAdmin,
                            com.mannschaft.app.bulletin.ScopeType.TEAM, two);
                    capQueriesTwo = capture.capturedSqls().stream().filter(s -> s.contains("MEMBERS_AND_ABOVE")).count();
                }
                try (com.mannschaft.app.common.visibility.perf.SqlIntentCounter.CurrentThreadCapture capture =
                             com.mannschaft.app.common.visibility.perf.SqlIntentCounter.captureCurrentThread()) {
                    ids = com.mannschaft.app.bulletin.service.BulletinSurveyDraftGate.manageScopeIds(gate, roleOnlyAdmin,
                            com.mannschaft.app.bulletin.ScopeType.TEAM, all);
                    capQueriesAll = capture.capturedSqls().stream().filter(s -> s.contains("MEMBERS_AND_ABOVE")).count();
                }
                // 非公開チームのロール残存は管理候補から外れ、公開チームだけが残る
                assertThat(ids).containsExactly(extraTeams.get(0));
                assertThat(capQueriesAll).isEqualTo(1L).isEqualTo(capQueriesTwo);
            } finally {
                tx.executeWithoutResult(t -> {
                    em.createNativeQuery("DELETE FROM user_roles WHERE team_id IN (:ids)").setParameter("ids", extraTeams)
                            .executeUpdate();
                    em.createNativeQuery("DELETE FROM teams WHERE id IN (:ids)").setParameter("ids", extraTeams)
                            .executeUpdate();
                });
            }
        }

        @Test
        @DisplayName("V-PR-SA-A5: 公開側のチームでは本戦役前と同一（ロールだけで管理者として通る）")
        void 公開チームは従来どおり() {
            for (String visibility : List.of("SUPPORTERS_AND_ABOVE", "PUBLIC")) {
                teamVisibility(visibility);
                assertThat(checker.canView(ReferenceType.TEAM, fixture.teamId, roleOnlyAdmin)).as(visibility).isTrue();
                assertThat(accessGuard.isScopeAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).as(visibility)
                        .isTrue();
                assertThat(accessGuard.isScopeStrictAdmin(auth(roleOnlyAdmin), fixture.teamId, "TEAM")).as(visibility)
                        .isTrue();
                assertThat(concealDenial(roleOnlyAdmin)).as(visibility).isNull();
                assertThat(gate.isScopeAdminOrAbove(roleOnlyAdmin, fixture.teamId, "TEAM")).as(visibility).isTrue();
            }
        }
    }

    @Nested
    @DisplayName("B. 従来の判定を通過する SYSTEM_ADMIN には上限を課さない")
    class SystemAdmin {

        @Test
        @DisplayName("V-PR-SA-B1: サポーター在籍の SYSTEM_ADMIN は従来どおり読める（checkMembership を通過していた）")
        void サポーター在籍のSYSTEM_ADMIN() {
            assertThat(gate.canAccessScopeContent(systemAdminSupporter, fixture.teamId, "TEAM")).isTrue();
            assertThatCode(() -> gate.checkScopeContentAccess(systemAdminSupporter, fixture.teamId, "TEAM"))
                    .doesNotThrowAnyException();
            assertThatCode(() -> gate.checkScopeContentAccessOrDescendant(systemAdminSupporter, fixture.teamId, "TEAM",
                    true)).doesNotThrowAnyException();
            // 区分 (a)（閲覧者本人の読み取り）は免除、区分 (b)（本人以外・書き込み資格・シフト・トークン）は免除しない
            assertThat(gate.isBeyondTeamContentCapUnlessSystemAdmin(systemAdminSupporter, fixture.teamId, "TEAM")).isFalse();
            assertThat(gate.isBeyondTeamContentCap(systemAdminSupporter, fixture.teamId, "TEAM")).isTrue();
            assertThat(gate.canAccessScopeContentWithoutExemption(systemAdminSupporter, fixture.teamId, "TEAM")).isFalse();
            assertThat(gate.filterAccessibleTeamIds(systemAdminSupporter, List.of(fixture.teamId)))
                    .containsExactly(fixture.teamId);
            assertThat(gate.findTeamIdsBeyondContentCap(systemAdminSupporter, List.of(fixture.teamId))).isEmpty();
            // 区分 (b) の一括版（担当行など在籍を保証しない母集団）は免除しない。非在籍の SYSTEM_ADMIN も同じ
            assertThat(gate.findTeamIdsBeyondContentCapWithoutExemption(systemAdminSupporter, List.of(fixture.teamId)))
                    .containsExactly(fixture.teamId);
            assertThat(gate.findTeamIdsBeyondContentCapWithoutExemption(fixture.user(Actor.SYSTEM_ADMIN),
                    List.of(fixture.teamId))).containsExactly(fixture.teamId);
        }

        @Test
        @DisplayName("V-PR-SA-B6: 書き込みの要求（POST 等）では閲覧用の SYSTEM_ADMIN 免除を効かせない（書き込み資格へ広げない）")
        void 書き込みの要求では免除しない() {
            for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
                org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                        new org.springframework.web.context.request.ServletRequestAttributes(
                                new org.springframework.mock.web.MockHttpServletRequest(method, "/api/v1/teams")));
                try {
                    assertThat(gate.canAccessScopeContent(systemAdminSupporter, fixture.teamId, "TEAM")).as(method).isFalse();
                    assertThat(gate.isBeyondTeamContentCapUnlessSystemAdmin(systemAdminSupporter, fixture.teamId, "TEAM"))
                            .as(method).isTrue();
                    assertThat(gate.filterAccessibleTeamIds(systemAdminSupporter, List.of(fixture.teamId))).as(method)
                            .isEmpty();
                    assertThat(gate.findTeamIdsBeyondContentCap(systemAdminSupporter, List.of(fixture.teamId)))
                            .as(method).containsExactly(fixture.teamId);
                } finally {
                    org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
                }
            }
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(
                            new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/v1/teams")));
            try {
                assertThat(gate.canAccessScopeContent(systemAdminSupporter, fixture.teamId, "TEAM")).isTrue();
            } finally {
                org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            }
        }

        @Test
        @DisplayName("V-PR-SA-B2: 非在籍の SYSTEM_ADMIN は従来どおり在籍確認で拒否（新たなバイパスを作らない）")
        void 非在籍のSYSTEM_ADMINは拒否のまま() {
            Long systemAdmin = fixture.user(Actor.SYSTEM_ADMIN);
            assertThat(gate.canAccessScopeContent(systemAdmin, fixture.teamId, "TEAM")).isFalse();
            assertThat(gate.canAccessScopeContent(systemAdminWithTeamAdminRole, fixture.teamId, "TEAM")).isFalse();
            assertThat(gate.filterAccessibleTeamIds(systemAdmin, List.of(fixture.teamId))).isEmpty();
        }

        @Test
        @DisplayName("V-PR-SA-B3: 管理者ロール兼任の SYSTEM_ADMIN は管理者判定を従来どおり通る")
        void 管理者ロール兼任のSYSTEM_ADMIN() {
            assertThat(gate.isScopeAdminOrAbove(systemAdminWithTeamAdminRole, fixture.teamId, "TEAM")).isTrue();
            assertThat(gate.isScopeAdmin(systemAdminWithTeamAdminRole, fixture.teamId, "TEAM")).isTrue();
            assertThat(accessGuard.isScopeAdmin(auth(systemAdminWithTeamAdminRole), fixture.teamId, "TEAM")).isTrue();
            assertThat(concealDenial(systemAdminWithTeamAdminRole)).isNull();
        }

        @Test
        @DisplayName("V-PR-SA-B4: 宛先（本人以外）の一括判定は免除なしの単体判定と一致し、SYSTEM_ADMIN でも上限を免除しない")
        void 宛先の一括判定() {
            List<Long> all = new java.util.ArrayList<>(fixture.users.values());
            all.addAll(extras);
            Set<Long> accessible = gate.filterAccessibleUserIdsInTeam(fixture.teamId, all);
            for (Long userId : all) {
                assertThat(accessible.contains(userId)).as("userId=%d", userId)
                        .isEqualTo(gate.canAccessScopeContentWithoutExemption(userId, fixture.teamId, "TEAM"));
            }
            assertThat(accessible).contains(fixture.user(Actor.ADMIN), fixture.user(Actor.MEMBER))
                    .doesNotContain(systemAdminSupporter, fixture.user(Actor.SYSTEM_ADMIN), roleOnlyAdmin,
                            fixture.user(Actor.SUPPORTER));
            // 閲覧者本人の読み取り（区分 (a)）ではサポーター在籍の SYSTEM_ADMIN の従来の許可を回復する
            assertThat(gate.canAccessScopeContent(systemAdminSupporter, fixture.teamId, "TEAM")).isTrue();
        }

        @Test
        @DisplayName("V-PR-SA-B5: シフトの本人操作は SYSTEM_ADMIN でも上限を免除しない（離脱した提出者は部外者と同一の不在応答）")
        void シフトの本人操作は免除しない() {
            ErrorCode outsider = shiftOwnerDenial(fixture.user(Actor.OUTSIDER));
            assertThat(outsider).isEqualTo(CommonErrorCode.COMMON_005);
            assertThat(shiftOwnerDenial(fixture.user(Actor.SYSTEM_ADMIN))).isEqualTo(outsider);
            assertThat(shiftOwnerDenial(systemAdminSupporter)).isEqualTo(outsider);
            assertThat(shiftOwnerDenial(fixture.user(Actor.MEMBER))).isNull();
        }

        private ErrorCode shiftOwnerDenial(Long userId) {
            BusinessException e = catchThrowableOfType(BusinessException.class,
                    () -> shiftManageAccessGate.requireOwnerOrManageOrConceal(userId, fixture.teamId, userId,
                            CommonErrorCode.COMMON_005));
            return e == null ? null : e.getErrorCode();
        }
    }
}
