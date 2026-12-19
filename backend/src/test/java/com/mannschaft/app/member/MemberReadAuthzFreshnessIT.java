package com.mannschaft.app.member;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.dashboard.MinRole;
import com.mannschaft.app.member.dto.CopyMembersRequest;
import com.mannschaft.app.member.dto.PublishRequest;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.service.MemberProfileService;
import com.mannschaft.app.member.service.TeamPageService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/**
 * PR #3387 D-3T 根治 試練 — AC-D3T-9（軍議書 gungi-3387-d3t.md 第3版 §4.4・§7）。
 *
 * <p>判定に使う状態を<b>読む直前</b>で latch により止め、その間に別スレッド（本テストのスレッド。
 * JdbcTemplate の自動コミット）で権限の縮小を確定させてから再開すると、必ず拒否されることを固定する。
 * 「判定はその場で最新の状態を読む（member の読み取り TX のスナップショットや先取りに頼らない）」ことの
 * 固定であり、案A（裁可済み）で許容する範囲の外側の境界を守る。</p>
 *
 * <p>latch の位置（第3版で修正）:</p>
 * <ul>
 *   <li>①所属の離脱・②降格: {@code AccessControlService} の呼び出しの直前</li>
 *   <li>④min_role の引き上げ: {@code MemberSubtabVisibilityService#resolveMinRole} の直前</li>
 *   <li>⑤PUBLIC→MEMBERS_ONLY・⑥下書き化: {@code TeamPageRepository#findById} の実行前</li>
 * </ul>
 *
 * <p>ページ取得<b>後</b>の⑤⑥は案A の許容レース（§4.4・F06.6）であり、ここでは期待しない。
 * 案B 差分（AC-D3T-10）は裁可により対象外。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("PR #3387 D-3T 試練 AC-9: 閲覧の判定は最新の状態を読む（latch 並行・実 DB）")
class MemberReadAuthzFreshnessIT extends MemberTxBoundaryITSupport {

    @Autowired private TeamPageService pageService;
    @Autowired private MemberProfileService profileService;
    @Autowired private UserRepository users;

    private Long deputy;
    private Long target;
    private Long alternateOrg;
    private String trigger;


    /** 期待する拒否の形。 */
    enum Denial { NOT_FOUND, FORBIDDEN, DEFAULT_SETTINGS }

    /** 閲覧経路。 */
    enum ReadPath {
        GET_PAGE(Denial.NOT_FOUND),
        LIST_SECTIONS(Denial.NOT_FOUND),
        LIST_PROFILES(Denial.NOT_FOUND),
        GET_PROFILE(Denial.NOT_FOUND),
        LOOKUP(Denial.NOT_FOUND),
        LIST_ORG_PAGES(Denial.FORBIDDEN),
        GET_SETTINGS(Denial.DEFAULT_SETTINGS);

        final Denial denial;

        ReadPath(Denial denial) {
            this.denial = denial;
        }
    }

    private RequestBuilder request(ReadPath path) {
        return switch (path) {
            case GET_PAGE -> getPageRequest(pubPageId);
            case LIST_SECTIONS -> listSectionsRequest(pubPageId);
            case LIST_PROFILES -> listProfilesRequest(pubPageId);
            case GET_PROFILE -> getProfileRequest(visibleProfileId);
            case LOOKUP -> lookupRequest(pubPageId);
            case LIST_ORG_PAGES -> listOrgPagesRequest();
            case GET_SETTINGS -> getSettingsRequest();
        };
    }

    /**
     * 1回だけ止まる Answer。止まった時点で {@code reached} を倒し、{@code resume} を待ってから実体を呼ぶ。
     */
    private static Answer<Object> gateOnce(AtomicBoolean armed, CountDownLatch reached, CountDownLatch resume) {
        return inv -> {
            if (armed.compareAndSet(true, false)) {
                reached.countDown();
                if (!resume.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("AC-9 latch: 再開の合図が来ない");
                }
            }
            return callReal(inv);
        };
    }

    /**
     * 要求を別スレッドで走らせ、latch で止まった所で {@code reduction} をコミットしてから再開する。
     */
    private MvcResult runWithReductionAtGate(Long viewerId, RequestBuilder request,
                                             AtomicBoolean armed, CountDownLatch reached, CountDownLatch resume,
                                             Runnable reduction) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            armed.set(true);
            Future<MvcResult> future = worker.submit(() -> {
                setAuth(viewerId);
                try {
                    return mockMvc.perform(request).andReturn();
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            assertThat(reached.await(60, TimeUnit.SECONDS))
                    .as("latch の位置（判定に使う状態を読む直前）に到達すること").isTrue();
            reduction.run();
            resume.countDown();
            return future.get(120, TimeUnit.SECONDS);
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    private void assertDenied(ReadPath path, MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        switch (path.denial) {
            case NOT_FOUND -> assertThat(status).as("%s は縮小後に 404", path).isEqualTo(404);
            case FORBIDDEN -> assertThat(status).as("%s は縮小後に 403", path).isEqualTo(403);
            case DEFAULT_SETTINGS -> {
                // getSettings は拒否の代わりに既定値を返す（MEMBER 未満には実設定を見せない）
                assertThat(status).isEqualTo(200);
                String body = result.getResponse().getContentAsString();
                assertThat(objectMapper.readTree(body).at("/data/subtabs"))
                        .as("%s は縮小後に既定値のみ", path)
                        .isNotEmpty()
                        .allSatisfy(item -> {
                            // Lombok の boolean isDefault は Jackson 上 "default" になりうるため両方を見る
                            var flag = item.has("isDefault") ? item.get("isDefault") : item.get("default");
                            assertThat(flag).as("isDefault 相当の項目がある").isNotNull();
                            assertThat(flag.asBoolean()).isTrue();
                        });
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ①② 所属・ロール: AccessControlService の呼び出しの直前
    // ═════════════════════════════════════════════════════════════════════

    private void runMembershipReduction(ReadPath path, Runnable reduction) throws Exception {
        if (path == ReadPath.GET_SETTINGS) {
            // 実設定と既定値を見分けられるよう、既定（MEMBER）と異なる設定行を置いておく
            setProfilesSubtab(MinRole.SUPPORTER);
        }
        AtomicBoolean armed = new AtomicBoolean(false);
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        stubAccessControl(gateOnce(armed, reached, resume));

        MvcResult result = runWithReductionAtGate(memId, request(path), armed, reached, resume, reduction);
        assertDenied(path, result);
    }

    @ParameterizedTest(name = "① 所属の離脱 × {0}")
    @EnumSource(ReadPath.class)
    @DisplayName("AC-9 ①: 判定の直前に MEMBER が離脱を確定させたら拒否される")
    void 所属の離脱は判定に効く(ReadPath path) throws Exception {
        runMembershipReduction(path, () -> jdbc.update(
                "UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = ? AND scope_type = 'ORGANIZATION' AND scope_id = ?", memId, orgId));
    }

    @ParameterizedTest(name = "② 降格(MEMBER→SUPPORTER) × {0}")
    @EnumSource(ReadPath.class)
    @DisplayName("AC-9 ②: 判定の直前に MEMBER→SUPPORTER の降格を確定させたら拒否される")
    void 降格は判定に効く(ReadPath path) throws Exception {
        runMembershipReduction(path, () -> jdbc.update(
                "UPDATE memberships SET role_kind = 'SUPPORTER' "
                        + "WHERE user_id = ? AND scope_type = 'ORGANIZATION' AND scope_id = ?", memId, orgId));
    }

    // ═════════════════════════════════════════════════════════════════════
    // ④ min_role の引き上げ: resolveMinRole の直前
    // ═════════════════════════════════════════════════════════════════════

    /** ④ が効く経路（紹介サブタブの min_role で通していた非会員の閲覧）。 */
    enum MinRolePath {
        GET_PAGE, LIST_SECTIONS, LIST_PROFILES, GET_PROFILE, LIST_ORG_PAGES
    }

    @ParameterizedTest(name = "④ min_role PUBLIC→MEMBER × {0}")
    @EnumSource(MinRolePath.class)
    @DisplayName("AC-9 ④: resolveMinRole の直前に紹介サブタブを PUBLIC→MEMBER に引き上げたら非会員は拒否される")
    void min_roleの引き上げは判定に効く(MinRolePath minRolePath) throws Exception {
        setProfilesSubtab(MinRole.PUBLIC);
        ReadPath path = ReadPath.valueOf(minRolePath.name());
        AtomicBoolean armed = new AtomicBoolean(false);
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(gateOnce(armed, reached, resume))
                .when(memberSubtabVisibilityService).resolveMinRole(any(), any(), any());

        MvcResult result = runWithReductionAtGate(outId, request(path), armed, reached, resume, () -> jdbc.update(
                "UPDATE member_subtab_role_visibility SET min_role = 'MEMBER' "
                        + "WHERE scope_type = 'ORGANIZATION' AND scope_id = ? AND subtab_key = 'member_profiles'",
                orgId));
        assertDenied(path, result);
    }

    // ═════════════════════════════════════════════════════════════════════
    // ⑤⑥ ページの可視性・状態: TeamPageRepository#findById の実行前
    // ═════════════════════════════════════════════════════════════════════

    /** ⑤⑥ が効く経路。 */
    enum PagePath {
        GET_PAGE, LIST_SECTIONS, LIST_PROFILES
    }

    private void runPageReduction(PagePath pagePath, Long viewerId, String updateSql) throws Exception {
        ReadPath path = ReadPath.valueOf(pagePath.name());
        AtomicBoolean armed = new AtomicBoolean(false);
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(gateOnce(armed, reached, resume)).when(teamPageRepository).findById(any());

        MvcResult result = runWithReductionAtGate(viewerId, request(path), armed, reached, resume,
                () -> jdbc.update(updateSql, pubPageId));
        assertDenied(path, result);
    }

    @ParameterizedTest(name = "⑤ PUBLIC→MEMBERS_ONLY × {0}")
    @EnumSource(PagePath.class)
    @DisplayName("AC-9 ⑤: ページ取得の前に PUBLIC→MEMBERS_ONLY を確定させたら非会員は拒否される")
    void 非公開化は判定に効く(PagePath pagePath) throws Exception {
        setProfilesSubtab(MinRole.PUBLIC);
        runPageReduction(pagePath, outId, "UPDATE team_pages SET visibility = 'MEMBERS_ONLY' WHERE id = ?");
    }

    @ParameterizedTest(name = "⑥ 下書き化 × {0}")
    @EnumSource(PagePath.class)
    @DisplayName("AC-9 ⑥: ページ取得の前に公開→下書きを確定させたら組織の非管理者は拒否される")
    void 下書き化は判定に効く(PagePath pagePath) throws Exception {
        runPageReduction(pagePath, memId, "UPDATE team_pages SET status = 'DRAFT' WHERE id = ?");
    }

    // CMP-260926-0030: 認可先読み後の再読と member 内の原子性。
    // 既存の context・callReal を共有し、HTTP 契約は MemberOrganizationDraftAccessIT で検査する。
    // 保存途中の SQL 失敗2件は既存原子性の characterization（初回 green が正常）。
    /** CMP-260926-0030 の追加フィクスチャは、この8ケースの実行中だけ作成する。 */
    private void withDraftFixture(Runnable test) {
        try {
            draftFixture();
            test.run();
        } finally {
            cleanDraftFixture();
        }
    }

    private void draftFixture() {
        deputy = users.save(UserEntity.builder().email("draft-boundary-" + nonce + "@example.com")
                .lastName("試練").firstName("副管理者").displayName("副管理者").isSearchable(true).locale("ja")
                .timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build()).getId();
        inNewTx(() -> {
            MembershipTestHelper.insertMembership(em, deputy, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, orgId);
            alternateOrg = TeamOrgFixtureHelper.insertOrganization(em, "再読の別組織", "draft-race-" + nonce);
        });
        target = teamPageRepository.save(TeamPageEntity.builder().organizationId(orgId).title("コピー先")
                .slug("draft-target-" + nonce).pageType(PageType.YEARLY).status(PageStatus.PUBLISHED).build()).getId();
    }

    private void cleanDraftFixture() {
        if (trigger != null) jdbc.execute("DROP TRIGGER " + trigger);
        if (target != null) {
            jdbc.update("DELETE FROM member_profiles WHERE team_page_id = ?", target);
            jdbc.update("DELETE FROM team_pages WHERE id = ?", target);
        }
        if (deputy != null) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", deputy);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", deputy);
            jdbc.update("DELETE FROM users WHERE id = ?", deputy);
        }
        if (alternateOrg != null) jdbc.update("DELETE FROM organizations WHERE id = ?", alternateOrg);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 状態変更の先読後に下書き化またはscope変更が確定したら拒否する(boolean changeScope) {
        withDraftFixture(() -> {
            AtomicBoolean changed = new AtomicBoolean();
            doAnswer(inv -> {
                Object permitted = callReal(inv);
                if (deputy.equals(inv.getArgument(0)) && orgId.equals(inv.getArgument(1))
                        && changed.compareAndSet(false, true)) {
                    replacePageState(changeScope);
                }
                return permitted;
            }).when(accessControlService).isAdminOrAbove(any(), any(), any());

            assertThatThrownBy(() -> pageService.changeStatus(deputy, pubPageId, new PublishRequest("PUBLISHED")))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(MemberErrorCode.PAGE_NOT_FOUND);
            assertThat(changed).as("初回の親読取後・保存前に別TXの変更を確定した").isTrue();
            assertExternalChangeOnly(changeScope);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void コピー元の先読後に下書き化またはscope変更が確定したら複製しない(boolean changeScope) {
        withDraftFixture(() -> {
            AtomicBoolean changed = new AtomicBoolean();
            doAnswer(inv -> {
                Object permitted = callReal(inv);
                if (deputy.equals(inv.getArgument(0)) && orgId.equals(inv.getArgument(1))
                        && changed.compareAndSet(false, true)) {
                    replacePageState(changeScope);
                }
                return permitted;
            }).when(accessControlService).hasRoleOrAbove(any(), any(), any(), any());

            assertThatThrownBy(() -> profileService.copyMembers(deputy, target, new CopyMembersRequest(pubPageId)))
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getErrorCode()).isEqualTo(MemberErrorCode.PAGE_NOT_FOUND);
            assertThat(changed).as("コピー元の初回読取後・保存前に別TXの変更を確定した").isTrue();
            assertThat(targetCount()).isZero();
            assertExternalChangeOnly(changeScope);
        });
    }

    @Test
    void 状態変更の権限照会はmemberのTX外で行う() {
        withDraftFixture(() -> {
            observeAccessControlAndNameResolver();
            pageService.changeStatus(admId, pubPageId, new PublishRequest("DRAFT"));
            assertOutsideMemberTx(observations);
            assertThat(jdbc.queryForObject("SELECT status FROM team_pages WHERE id = ?", String.class, pubPageId))
                    .isEqualTo("DRAFT");
        });
    }

    @Test
    void コピー元と先の権限照会はmemberのTX外で行う() {
        withDraftFixture(() -> {
            observeAccessControlAndNameResolver();
            profileService.copyMembers(admId, target, new CopyMembersRequest(pubPageId));
            assertOutsideMemberTx(observations);
            assertThat(targetCount()).isEqualTo(1);
        });
    }

    @Test
    void 二件目のコピー保存が失敗したら一件目も残さない() {
        withDraftFixture(() -> {
            profileRepository.save(MemberProfileEntity.builder().teamPageId(pubPageId)
                    .displayName("copy-second-" + nonce).sortOrder(1).build());
            trigger = "draft_copy_fail_" + nonce;
            jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON member_profiles FOR EACH ROW BEGIN "
                    + "IF NEW.team_page_id = " + target + " AND NEW.display_name = 'copy-second-" + nonce + "' THEN "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'draft copy rollback probe'; END IF; END");

            assertThatThrownBy(() -> profileService.copyMembers(admId, target, new CopyMembersRequest(pubPageId)))
                    .hasStackTraceContaining("draft copy rollback probe");
            assertThat(targetCount()).as("別TXに分かれた一件目を残してはならない").isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_profiles WHERE team_page_id = ?",
                    Long.class, pubPageId)).isEqualTo(2);
        });
    }

    @Test
    void ステータス保存が失敗したら元の状態が残る() {
        withDraftFixture(() -> {
            trigger = "draft_status_fail_" + nonce;
            jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON team_pages FOR EACH ROW BEGIN "
                    + "IF NEW.id = " + pubPageId + " AND NEW.status = 'DRAFT' THEN "
                    + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'draft status rollback probe'; END IF; END");

            assertThatThrownBy(() -> pageService.changeStatus(admId, pubPageId, new PublishRequest("DRAFT")))
                    .hasStackTraceContaining("draft status rollback probe");
            assertThat(jdbc.queryForObject("SELECT status FROM team_pages WHERE id = ?", String.class, pubPageId))
                    .isEqualTo("PUBLISHED");
        });
    }

    private void replacePageState(boolean changeScope) {
        // 別TXでコミットする。呼出元のmember TXと同じスナップショットを更新する試験にしない。
        inNewTx(() -> {
            if (changeScope) {
                em.createQuery("UPDATE TeamPageEntity p SET p.organizationId = :org WHERE p.id = :id")
                        .setParameter("org", alternateOrg).setParameter("id", pubPageId).executeUpdate();
            } else {
                em.createQuery("UPDATE TeamPageEntity p SET p.status = :status WHERE p.id = :id")
                        .setParameter("status", PageStatus.DRAFT).setParameter("id", pubPageId).executeUpdate();
            }
        });
    }

    private void assertExternalChangeOnly(boolean changedScope) {
        assertThat(jdbc.queryForObject("SELECT status FROM team_pages WHERE id = ?", String.class, pubPageId))
                .isEqualTo(changedScope ? "PUBLISHED" : "DRAFT");
        assertThat(jdbc.queryForObject("SELECT organization_id FROM team_pages WHERE id = ?", Long.class, pubPageId))
                .isEqualTo(changedScope ? alternateOrg : orgId);
    }

    private long targetCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM member_profiles WHERE team_page_id = ?", Long.class, target);
    }
}