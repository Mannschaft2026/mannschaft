package com.mannschaft.app.circulation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.repository.CirculationRecipientRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.seal.SealVariant;
import com.mannschaft.app.seal.entity.ElectronicSealEntity;
import com.mannschaft.app.seal.repository.ElectronicSealRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261206-0222 試練: 回覧板の閲覧範囲を一覧と詳細で同一にする（2026-12-06 マスター裁可）。
 *
 * <p>閲覧できるのは、作成者・あて先（下書きを除く）・スコープの管理権限者（ADMIN / DEPUTY_ADMIN。あて先でなくても、
 * 下書きを含む）。それ以外のスコープ所属者には一覧に出さず（題名も本文も返さない）、詳細・付随 API は
 * 存在しない ID と同一の応答にする。他テナントは従来どおり拒否。押印は従来どおりあて先のみ。</p>
 *
 * <ul>
 *   <li>AC-1: 一覧に出る文書と、詳細を読める文書が、閲覧者ごとに一致する（チーム・組織）</li>
 *   <li>AC-2: ADMIN・DEPUTY_ADMIN はあて先でなくても一覧・詳細・受信者・コメント・添付を読める</li>
 *   <li>AC-3: 一般メンバーはあて先・作成者の文書だけが一覧に出て読める。それ以外は一覧に出ず、詳細等は不在と同一応答</li>
 *   <li>AC-4: 他テナントは一覧・詳細とも拒否（詳細は不在と同一応答）</li>
 *   <li>AC-5: 取消（CANCELLED）も一覧と詳細の範囲が一致する</li>
 *   <li>AC-6: 押印はあて先のみ（管理権限者でもあて先でなければ押印できない）</li>
 *   <li>AC-7: 閲覧にはスコープの中身を読めること（在籍・配下所属。非公開チームの MEMBER 未満は不可）が要る。
 *       あて先でも退団者・非公開チームのサポーターは、一覧に出ず詳細・付随 API も不在と同一（一覧と詳細の集合が一致）</li>
 *   <li>AC-8: コメント投稿は DRAFT / ACTIVE（IN_PROGRESS）のみ。COMPLETED / CANCELLED は 409（CIRCULATION_005）。
 *       読めない相手には状態より先に不在と同一応答</li>
 *   <li>AC-9: SYSTEM_ADMIN（所属あり・管理権限なし・あて先でない）は同じ立場の一般メンバーと一覧・詳細・付随 API が完全一致する
 *       （戦役 Z-A PR4 で回覧の SYSTEM_ADMIN 素通しを撤去。docs/security/03 §3.6）</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261206-0222: 回覧板の閲覧範囲は一覧と詳細で同一（権限別 IT）")
class CirculationReadScopeConsistencyIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CirculationDocumentRepository documentRepository;
    @Autowired private CirculationRecipientRepository recipientRepository;
    @Autowired private ElectronicSealRepository sealRepository;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long otherTeamId;
    private Long orgId;

    private Long authorId;
    private Long adminId;
    private Long deputyId;
    private Long recipientId;
    private Long nonRecipientId;
    private Long outsiderId;

    private Long orgAuthorId;
    private Long orgAdminId;
    private Long orgDeputyId;
    private Long orgRecipientId;
    private Long orgNonRecipientId;

    /** チーム: 作成者 author・あて先 recipient の公開済み文書。 */
    private Long active;
    /** チーム: 作成者 author の下書き。 */
    private Long draft;
    /** チーム: 作成者 author・あて先 recipient の取消済み文書。 */
    private Long cancelled;
    /** 組織: 作成者 orgAuthor・あて先 orgRecipient の公開済み文書。 */
    private Long orgActive;
    /** 組織: 作成者 orgAuthor の下書き。 */
    private Long orgDraft;
    /** チーム: 作成者 author・あて先 recipient の完了済み文書。 */
    private Long completed;
    /** 組織: 作成者 orgAuthor・あて先 orgRecipient の完了済み／取消済み文書。 */
    private Long orgCompleted;
    private Long orgCancelled;

    /** チーム（公開）のサポーター。active のあて先。 */
    private Long supporterId;
    /** チームの退団者。退団前に active のあて先へ登録された。 */
    private Long leftMemberId;
    /** SYSTEM_ADMIN かつチームの一般メンバー（管理権限なし・あて先でない）。 */
    private Long sysAdminMemberId;

    /** 非公開チーム（MEMBERS_AND_ABOVE）。 */
    private Long privateTeamId;
    private Long privAuthorId;
    private Long privSupporterRecipientId;
    private Long privMemberRecipientId;
    private Long privActive;

    /** 親組織が論理削除されたチーム。 */
    private Long deletedOrgTeamId;
    private Long deletedOrgRecipientId;
    private Long deletedOrgActive;

    @BeforeEach
    void setUp() {
        teamId = insertTeam("CIRCREAD チーム", "circread-team");
        otherTeamId = insertTeam("CIRCREAD 他チーム", "circread-other-team");
        orgId = insertOrganization("CIRCREAD 組織", "circread-org");
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", teamId).setParameter("o", orgId).executeUpdate();

        authorId = insertUser("circread-author@example.com");
        adminId = insertUser("circread-admin@example.com");
        deputyId = insertUser("circread-deputy@example.com");
        recipientId = insertUser("circread-recipient@example.com");
        nonRecipientId = insertUser("circread-nonrecipient@example.com");
        outsiderId = insertUser("circread-outsider@example.com");
        orgAuthorId = insertUser("circread-org-author@example.com");
        orgAdminId = insertUser("circread-org-admin@example.com");
        orgDeputyId = insertUser("circread-org-deputy@example.com");
        orgRecipientId = insertUser("circread-org-recipient@example.com");
        orgNonRecipientId = insertUser("circread-org-nonrecipient@example.com");

        for (Long u : List.of(authorId, adminId, deputyId, recipientId, nonRecipientId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, outsiderId, "ADMIN", otherTeamId, null);

        for (Long u : List.of(orgAuthorId, orgAdminId, orgDeputyId, orgRecipientId, orgNonRecipientId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, orgId);

        active = insertDoc("TEAM", teamId, "CIRCREAD 公開", CirculationStatus.ACTIVE, authorId);
        draft = insertDoc("TEAM", teamId, "CIRCREAD 下書き", CirculationStatus.DRAFT, authorId);
        cancelled = insertDoc("TEAM", teamId, "CIRCREAD 取消", CirculationStatus.CANCELLED, authorId);
        insertRecipient(active, recipientId);
        insertRecipient(cancelled, recipientId);

        orgActive = insertDoc("ORGANIZATION", orgId, "CIRCREAD 組織公開", CirculationStatus.ACTIVE, orgAuthorId);
        orgDraft = insertDoc("ORGANIZATION", orgId, "CIRCREAD 組織下書き", CirculationStatus.DRAFT, orgAuthorId);
        insertRecipient(orgActive, orgRecipientId);
        // 配下チームの一般メンバー recipient は組織回覧のあて先、nonRecipient はあて先でない
        insertRecipient(orgActive, recipientId);
        orgCompleted = insertDoc("ORGANIZATION", orgId, "CIRCREAD 組織完了", CirculationStatus.COMPLETED, orgAuthorId);
        orgCancelled = insertDoc("ORGANIZATION", orgId, "CIRCREAD 組織取消", CirculationStatus.CANCELLED, orgAuthorId);
        insertRecipient(orgCompleted, orgRecipientId);
        insertRecipient(orgCancelled, orgRecipientId);

        completed = insertDoc("TEAM", teamId, "CIRCREAD 完了", CirculationStatus.COMPLETED, authorId);
        insertRecipient(completed, recipientId);

        supporterId = insertUser("circread-supporter@example.com");
        MembershipTestHelper.insertMembership(em, supporterId, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        insertRecipient(active, supporterId);

        leftMemberId = insertUser("circread-left@example.com");
        MembershipTestHelper.insertMembership(em, leftMemberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        insertRecipient(active, leftMemberId);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u")
                .setParameter("u", leftMemberId).executeUpdate();

        sysAdminMemberId = insertUser("circread-sysadmin@example.com");
        MembershipTestHelper.insertMembership(em, sysAdminMemberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, sysAdminMemberId, "SYSTEM_ADMIN", null, null);

        privateTeamId = insertTeam("CIRCREAD 非公開チーム", "circread-private", "MEMBERS_AND_ABOVE");
        privAuthorId = insertUser("circread-priv-author@example.com");
        privSupporterRecipientId = insertUser("circread-priv-supporter@example.com");
        privMemberRecipientId = insertUser("circread-priv-member@example.com");
        MembershipTestHelper.insertMembership(em, privAuthorId, ScopeType.TEAM, privateTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, privSupporterRecipientId, ScopeType.TEAM, privateTeamId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, privMemberRecipientId, ScopeType.TEAM, privateTeamId,
                RoleKind.MEMBER);
        privActive = insertDoc("TEAM", privateTeamId, "CIRCREAD 非公開公開済み", CirculationStatus.ACTIVE, privAuthorId);
        insertRecipient(privActive, privSupporterRecipientId);
        insertRecipient(privActive, privMemberRecipientId);

        Long deletedOrgId = insertOrganization("CIRCREAD 削除済み組織", "circread-deleted-org");
        deletedOrgTeamId = insertTeam("CIRCREAD 削除済み組織配下", "circread-deleted-org-team");
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", deletedOrgTeamId).setParameter("o", deletedOrgId).executeUpdate();
        em.createNativeQuery("UPDATE organizations SET deleted_at = NOW() WHERE id = :o")
                .setParameter("o", deletedOrgId).executeUpdate();
        deletedOrgRecipientId = insertUser("circread-deleted-org-recipient@example.com");
        MembershipTestHelper.insertMembership(em, deletedOrgRecipientId, ScopeType.TEAM, deletedOrgTeamId,
                RoleKind.MEMBER);
        deletedOrgActive = insertDoc("TEAM", deletedOrgTeamId, "CIRCREAD 削除済み組織配下の回覧",
                CirculationStatus.ACTIVE, deletedOrgRecipientId);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // チーム
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("チームスコープ")
    class TeamScope {

        private String listUrl() {
            return "/api/v1/teams/" + teamId + "/circulations";
        }

        private Function<Long, MockHttpServletRequestBuilder> detail() {
            return id -> get("/api/v1/teams/{t}/circulations/{id}", teamId, id);
        }

        @Test
        @DisplayName("AC-2: ADMIN（非あて先）は公開済み・下書き・取消とも一覧に出て、詳細を読める")
        void admin_listAndDetail() throws Exception {
            assertThat(listIds(adminId, listUrl())).contains(active, draft, cancelled);
            assertReadable(adminId, detail(), active, draft, cancelled);
        }

        @Test
        @DisplayName("AC-2: DEPUTY_ADMIN（非あて先）は公開済み・下書き・取消とも一覧に出て、詳細を読める")
        void deputy_listAndDetail() throws Exception {
            assertThat(listIds(deputyId, listUrl())).contains(active, draft, cancelled);
            assertReadable(deputyId, detail(), active, draft, cancelled);
        }

        @Test
        @DisplayName("AC-3: 一般メンバー（あて先）はあて先の文書だけが一覧に出て詳細を読める。他人の下書きは出ない")
        void recipient_listAndDetail() throws Exception {
            assertThat(listIds(recipientId, listUrl())).containsExactlyInAnyOrder(active, cancelled, completed);
            assertReadable(recipientId, detail(), active, cancelled, completed);
            assertSameAsAbsent(recipientId, detail(), draft);
        }

        @Test
        @DisplayName("AC-3: 一般メンバー（非あて先）の一覧には何も出ず（題名・本文を返さない）、詳細は不在と同一応答")
        void nonRecipient_listAndDetail() throws Exception {
            setAuth(nonRecipientId);
            mockMvc.perform(get(listUrl()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0))
                    .andExpect(jsonPath("$.meta.total").value(0));
            for (Long id : List.of(active, draft, cancelled)) {
                assertSameAsAbsent(nonRecipientId, detail(), id);
            }
        }

        @Test
        @DisplayName("AC-3: status で絞っても非あて先の一般メンバーには出ない")
        void nonRecipient_statusFilter() throws Exception {
            assertThat(listIds(nonRecipientId, listUrl() + "?status=ACTIVE")).isEmpty();
            assertThat(listIds(recipientId, listUrl() + "?status=ACTIVE")).containsExactly(active);
            assertThat(listIds(adminId, listUrl() + "?status=ACTIVE")).containsExactly(active);
        }

        @Test
        @DisplayName("AC-1: 作成者はあて先でなくても自分の文書が一覧に出て詳細を読める")
        void author_listAndDetail() throws Exception {
            assertThat(listIds(authorId, listUrl())).containsExactlyInAnyOrder(active, draft, cancelled, completed);
            assertReadable(authorId, detail(), active, draft, cancelled, completed);
        }

        @Test
        @DisplayName("AC-1/AC-7: 一覧に出る文書の集合と、詳細を読める文書の集合が閲覧者ごとに一致する（公開済み・下書き・取消・完了 × 全ロール）")
        void listEqualsDetail() throws Exception {
            for (Long u : List.of(authorId, adminId, deputyId, recipientId, nonRecipientId, supporterId,
                    sysAdminMemberId, leftMemberId, outsiderId)) {
                assertListEqualsDetail(u, listUrl(), detail(), List.of(active, draft, cancelled, completed));
            }
        }

        @Test
        @DisplayName("AC-4: 他テナントは一覧を拒否され、詳細は公開済み・下書きとも不在と同一応答")
        void outsider() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(listUrl())).andExpect(status().isForbidden());
            for (Long id : List.of(active, draft)) {
                assertSameAsAbsent(outsiderId, detail(), id);
            }
        }

        @Test
        @DisplayName("AC-2: ADMIN・DEPUTY_ADMIN（非あて先）は受信者一覧・コメント一覧・添付一覧を読め、コメントを投稿できる")
        void managers_relatedEndpoints() throws Exception {
            for (Long u : List.of(adminId, deputyId)) {
                setAuth(u);
                mockMvc.perform(get("/api/v1/circulations/{id}/recipients", active)).andExpect(status().isOk());
                mockMvc.perform(get("/api/v1/circulations/{id}/comments", active)).andExpect(status().isOk());
                mockMvc.perform(get("/api/v1/circulations/{id}/attachments", active)).andExpect(status().isOk());
                mockMvc.perform(post("/api/v1/circulations/{id}/comments", active)
                                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"管理者コメント\"}"))
                        .andExpect(status().isCreated());
            }
        }

        @Test
        @DisplayName("AC-3: 非あて先の一般メンバーには受信者一覧・コメント一覧・添付一覧・コメント投稿も不在と同一応答")
        void nonRecipient_relatedEndpoints() throws Exception {
            assertSameAsAbsent(nonRecipientId, id -> get("/api/v1/circulations/{id}/recipients", id), active);
            assertSameAsAbsent(nonRecipientId, id -> get("/api/v1/circulations/{id}/comments", id), active);
            assertSameAsAbsent(nonRecipientId, id -> get("/api/v1/circulations/{id}/attachments", id), active);
            assertSameAsAbsent(nonRecipientId, id -> post("/api/v1/circulations/{id}/comments", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"), active);
        }

        @Test
        @DisplayName("AC-3: あて先の一般メンバーは受信者一覧・コメント一覧・添付一覧を従来どおり読める（回帰）")
        void recipient_relatedEndpoints() throws Exception {
            setAuth(recipientId);
            mockMvc.perform(get("/api/v1/circulations/{id}/recipients", active)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/circulations/{id}/comments", active)).andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/circulations/{id}/attachments", active)).andExpect(status().isOk());
        }

        @Test
        @DisplayName("AC-6: 押印はあて先のみ（あて先でない ADMIN は押印できない）")
        void stampRecipientOnly() throws Exception {
            setAuth(adminId);
            mockMvc.perform(post("/api/v1/circulations/{id}/stamp", active)
                            .contentType(MediaType.APPLICATION_JSON).content(stampBody(adminId)))
                    .andExpect(status().is4xxClientError());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 組織
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("組織スコープ")
    class OrgScope {

        private String listUrl() {
            return "/api/v1/organizations/" + orgId + "/circulations";
        }

        private Function<Long, MockHttpServletRequestBuilder> detail() {
            return id -> get("/api/v1/organizations/{o}/circulations/{id}", orgId, id);
        }

        @Test
        @DisplayName("AC-2: 組織 ADMIN・DEPUTY_ADMIN（非あて先）は公開済み・下書きとも一覧に出て詳細を読める")
        void managers() throws Exception {
            for (Long u : List.of(orgAdminId, orgDeputyId)) {
                assertThat(listIds(u, listUrl())).contains(orgActive, orgDraft);
                assertReadable(u, detail(), orgActive, orgDraft);
            }
        }

        @Test
        @DisplayName("AC-3: 組織の一般メンバー（あて先）はあて先の文書だけが一覧に出て読める")
        void recipient() throws Exception {
            assertThat(listIds(orgRecipientId, listUrl())).containsExactlyInAnyOrder(orgActive, orgCompleted, orgCancelled);
            assertReadable(orgRecipientId, detail(), orgActive, orgCompleted, orgCancelled);
            assertSameAsAbsent(orgRecipientId, detail(), orgDraft);
        }

        @Test
        @DisplayName("AC-3: 組織の一般メンバー（非あて先）・配下チームの ADMIN（組織の管理権限なし）には一覧に出ず、詳細は不在と同一応答")
        void nonRecipient() throws Exception {
            for (Long u : List.of(orgNonRecipientId, adminId)) {
                assertThat(listIds(u, listUrl())).as("userId=%d", u).isEmpty();
                assertSameAsAbsent(u, detail(), orgActive);
            }
        }

        @Test
        @DisplayName("AC-1: 作成者は自分の文書が一覧に出て詳細を読める")
        void author() throws Exception {
            assertThat(listIds(orgAuthorId, listUrl()))
                    .containsExactlyInAnyOrder(orgActive, orgDraft, orgCompleted, orgCancelled);
            assertReadable(orgAuthorId, detail(), orgActive, orgDraft);
        }

        @Test
        @DisplayName("AC-4: 他テナントは一覧を拒否され、詳細は不在と同一応答")
        void outsider() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(listUrl())).andExpect(status().isForbidden());
            assertSameAsAbsent(outsiderId, detail(), orgActive);
        }

        @Test
        @DisplayName("AC-1: 組織でも一覧と詳細の集合が閲覧者ごとに一致する（配下チームのあて先／非あて先・完了・取消を含む）")
        void listEqualsDetail() throws Exception {
            assertThat(listIds(recipientId, listUrl())).containsExactly(orgActive);
            assertThat(listIds(nonRecipientId, listUrl())).isEmpty();
            for (Long u : List.of(orgAuthorId, orgAdminId, orgDeputyId, orgRecipientId, orgNonRecipientId,
                    recipientId, nonRecipientId, adminId, outsiderId)) {
                assertListEqualsDetail(u, listUrl(), detail(),
                        List.of(orgActive, orgDraft, orgCompleted, orgCancelled));
            }
        }

        @Test
        @DisplayName("AC-2/AC-3: 組織の付随 API（受信者・コメント・添付）も詳細と同じ範囲")
        void relatedEndpoints() throws Exception {
            for (Long u : List.of(orgAdminId, orgDeputyId, orgRecipientId, recipientId)) {
                assertRelatedReadable(u, orgActive);
            }
            for (Long u : List.of(orgNonRecipientId, nonRecipientId, adminId, outsiderId)) {
                assertRelatedAbsent(u, orgActive);
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // スコープの中身を読めること（在籍・非公開チーム上限）— AC-7
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("スコープの読取要件（AC-7）")
    class ScopeRequirement {

        @Test
        @DisplayName("AC-7: 退団者はあて先でも一覧を拒否され、詳細・付随 API は不在と同一応答")
        void leftMember() throws Exception {
            setAuth(leftMemberId);
            mockMvc.perform(get("/api/v1/teams/" + teamId + "/circulations")).andExpect(status().isForbidden());
            assertSameAsAbsent(leftMemberId, id -> get("/api/v1/teams/{t}/circulations/{id}", teamId, id), active);
            assertRelatedAbsent(leftMemberId, active);
        }

        @Test
        @DisplayName("AC-7: 公開チームのサポーターはあて先の回覧を一覧・詳細・付随 API で読める")
        void publicTeamSupporter() throws Exception {
            assertThat(listIds(supporterId, "/api/v1/teams/" + teamId + "/circulations")).containsExactly(active);
            assertReadable(supporterId, id -> get("/api/v1/teams/{t}/circulations/{id}", teamId, id), active);
            assertRelatedReadable(supporterId, active);
        }

        @Test
        @DisplayName("AC-7: 非公開チームのサポーターはあて先でも一覧に出ず（拒否）、詳細・付随 API は不在と同一応答。MEMBER のあて先は読める")
        void privateTeamSupporter() throws Exception {
            String url = "/api/v1/teams/" + privateTeamId + "/circulations";
            Function<Long, MockHttpServletRequestBuilder> detail =
                    id -> get("/api/v1/teams/{t}/circulations/{id}", privateTeamId, id);
            setAuth(privSupporterRecipientId);
            mockMvc.perform(get(url)).andExpect(status().isForbidden());
            assertSameAsAbsent(privSupporterRecipientId, detail, privActive);
            assertRelatedAbsent(privSupporterRecipientId, privActive);

            assertThat(listIds(privMemberRecipientId, url)).containsExactly(privActive);
            assertReadable(privMemberRecipientId, detail, privActive);
            assertRelatedReadable(privMemberRecipientId, privActive);
            for (Long u : List.of(privAuthorId, privSupporterRecipientId, privMemberRecipientId)) {
                assertListEqualsDetail(u, url, detail, List.of(privActive));
            }
        }

        @Test
        @DisplayName("AC-7: 親組織が論理削除されたチームでも、一覧と詳細の集合は一致する")
        void deletedParentOrg() throws Exception {
            assertListEqualsDetail(deletedOrgRecipientId, "/api/v1/teams/" + deletedOrgTeamId + "/circulations",
                    id -> get("/api/v1/teams/{t}/circulations/{id}", deletedOrgTeamId, id), List.of(deletedOrgActive));
        }

        @Test
        @DisplayName("AC-4: 他テナントの付随 API は不在 ID と status・code・message まで一致（チーム・組織）")
        void outsiderRelated() throws Exception {
            assertRelatedAbsent(outsiderId, active);
            assertRelatedAbsent(outsiderId, draft);
            assertRelatedAbsent(outsiderId, orgActive);
        }

        @Test
        @DisplayName("AC-9: SYSTEM_ADMIN（所属あり・管理権限なし・あて先でない）は、同じ立場の一般メンバー（非あて先）と一覧・詳細・付随 API が完全一致する（戦役 Z-A PR4・§3.6）")
        void systemAdminMember() throws Exception {
            String url = "/api/v1/teams/" + teamId + "/circulations";
            Function<Long, MockHttpServletRequestBuilder> detail =
                    id -> get("/api/v1/teams/{t}/circulations/{id}", teamId, id);
            // 一覧: 同じ立場の一般メンバーと同一（SYSTEM_ADMIN だからといってあて先でない文書は出ない）
            assertThat(listIds(sysAdminMemberId, url)).isEqualTo(listIds(nonRecipientId, url));
            assertThat(listIds(sysAdminMemberId, url)).doesNotContain(active, draft, cancelled, completed);
            for (String status : List.of("ACTIVE", "CANCELLED", "COMPLETED", "DRAFT")) {
                assertThat(listIds(sysAdminMemberId, url + "?status=" + status))
                        .isEqualTo(listIds(nonRecipientId, url + "?status=" + status));
            }
            // 詳細・付随 API: 一般メンバーと同じく不在と status・code・message まで一致
            for (Long id : List.of(active, draft, cancelled, completed)) {
                assertSameAsAbsent(sysAdminMemberId, detail, id);
                assertSameAsAbsent(nonRecipientId, detail, id);
            }
            assertRelatedAbsent(sysAdminMemberId, active);
            assertRelatedAbsent(sysAdminMemberId, cancelled);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // コメント投稿の状態制限（AC-8）・押印（AC-6）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("コメント投稿の状態制限・押印")
    class CommentAndStamp {

        @Test
        @DisplayName("AC-8: 完了・取消済みへのコメント投稿は 409（CIRCULATION_005）。公開中・自分の下書きは 201")
        void commentStatus() throws Exception {
            setAuth(recipientId);
            for (Long id : List.of(cancelled, completed)) {
                mockMvc.perform(commentPost(id))
                        .andExpect(status().isConflict())
                        .andExpect(jsonPath("$.error.code").value("CIRCULATION_005"));
            }
            mockMvc.perform(commentPost(active)).andExpect(status().isCreated());
            setAuth(authorId);
            mockMvc.perform(commentPost(draft)).andExpect(status().isCreated());
            setAuth(adminId);
            mockMvc.perform(commentPost(cancelled))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("CIRCULATION_005"));
        }

        @Test
        @DisplayName("AC-8: 読めない相手には状態（409）より先に不在と同一応答")
        void commentStatusHiddenFromNonReader() throws Exception {
            assertSameAsAbsent(nonRecipientId, this::commentPost, cancelled);
            assertSameAsAbsent(outsiderId, this::commentPost, completed);
        }

        @Test
        @DisplayName("AC-6: あて先は押印できる")
        void recipientCanStamp() throws Exception {
            setAuth(recipientId);
            mockMvc.perform(post("/api/v1/circulations/{id}/stamp", active)
                            .contentType(MediaType.APPLICATION_JSON).content(stampBody(recipientId)))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("AC-6: 読めない相手（非あて先の一般メンバー・他テナント）とあて先でない ADMIN の押印は拒否（現状の応答を固定）")
        void nonRecipientCannotStamp() throws Exception {
            for (Long u : List.of(nonRecipientId, outsiderId, adminId)) {
                setAuth(u);
                mockMvc.perform(post("/api/v1/circulations/{id}/stamp", active)
                                .contentType(MediaType.APPLICATION_JSON).content(stampBody(u)))
                        .andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.error.code").value("CIRCULATION_002"));
            }
        }

        private MockHttpServletRequestBuilder commentPost(Long id) {
            return post("/api/v1/circulations/{id}/comments", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"コメント\"}");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 押印の本文。操作者本人の有効な印鑑を作って渡す（先行リリース 陣 A4-5 T9: 押印は受信者行の所有者の印鑑だけを受け付ける。
     * 拒否のケースでも本人の有効な印鑑を渡し、印鑑の不一致で誤って拒否に合格しないようにする）。
     */
    private String stampBody(Long userId) {
        Long sealId = sealRepository.findByUserIdAndVariant(userId, SealVariant.LAST_NAME)
                .orElseGet(() -> sealRepository.saveAndFlush(ElectronicSealEntity.builder()
                        .userId(userId).variant(SealVariant.LAST_NAME).displayText("印").svgData("<svg/>")
                        .sealHash("h-" + System.nanoTime()).build()))
                .getId();
        return "{\"sealId\":" + sealId + ",\"tiltAngle\":0,\"isFlipped\":false}";
    }

    /** 一覧に出る文書（候補内）と、詳細を 200 で読める文書（候補内）が一致する。一覧が拒否なら読める文書も無いこと。 */
    private void assertListEqualsDetail(Long userId, String listUrl,
                                        Function<Long, MockHttpServletRequestBuilder> detail, List<Long> candidates)
            throws Exception {
        setAuth(userId);
        MvcResult list = mockMvc.perform(get(listUrl + "?size=100")).andReturn();
        List<Long> listed = new ArrayList<>();
        if (list.getResponse().getStatus() == 200) {
            for (JsonNode n : objectMapper.readTree(list.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .path("data")) {
                if (candidates.contains(n.path("id").asLong())) {
                    listed.add(n.path("id").asLong());
                }
            }
        } else {
            assertThat(list.getResponse().getStatus()).as("userId=%d の一覧拒否は 403", userId).isEqualTo(403);
        }
        List<Long> readable = new ArrayList<>();
        for (Long id : candidates) {
            if (mockMvc.perform(detail.apply(id)).andReturn().getResponse().getStatus() == 200) {
                readable.add(id);
            }
        }
        assertThat(listed).as("userId=%d の一覧と詳細の閲覧範囲", userId).containsExactlyInAnyOrderElementsOf(readable);
    }

    /** 受信者一覧・コメント一覧・添付一覧を読める。 */
    private void assertRelatedReadable(Long userId, Long documentId) throws Exception {
        setAuth(userId);
        for (String path : List.of("recipients", "comments", "attachments")) {
            mockMvc.perform(get("/api/v1/circulations/{id}/" + path, documentId))
                    .andExpect(status().isOk());
        }
    }

    /** 受信者一覧・コメント一覧・添付一覧・コメント投稿が不在 ID と同一応答。 */
    private void assertRelatedAbsent(Long userId, Long documentId) throws Exception {
        for (String path : List.of("recipients", "comments", "attachments")) {
            assertSameAsAbsent(userId, id -> get("/api/v1/circulations/{id}/" + path, id), documentId);
        }
        assertSameAsAbsent(userId, id -> post("/api/v1/circulations/{id}/comments", id)
                .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"), documentId);
    }

    private void assertReadable(Long userId, Function<Long, MockHttpServletRequestBuilder> request, Long... ids)
            throws Exception {
        setAuth(userId);
        for (Long id : ids) {
            mockMvc.perform(request.apply(id))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(id));
        }
    }

    /** 同じ URL 形で「存在しない ID」を叩いた応答と、指定 ID の応答が status・code・message まで一致する。 */
    private void assertSameAsAbsent(Long userId, Function<Long, MockHttpServletRequestBuilder> request, Long targetId)
            throws Exception {
        setAuth(userId);
        MvcResult absent = mockMvc.perform(request.apply(MISSING_ID)).andReturn();
        MvcResult actual = mockMvc.perform(request.apply(targetId)).andReturn();
        assertThat(absent.getResponse().getStatus())
                .as("前提: 不在 ID は 404 であること（テスト自体の健全性）").isEqualTo(404);
        assertThat(summary(actual)).as("userId=%d・documentId=%d への応答は不在と一致すること", userId, targetId)
                .isEqualTo(summary(absent));
    }

    private String summary(MvcResult r) throws Exception {
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode node = body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        return r.getResponse().getStatus() + "|" + node.path("error").path("code").asText()
                + "|" + node.path("error").path("message").asText();
    }

    private List<Long> listIds(Long userId, String url) throws Exception {
        setAuth(userId);
        String sep = url.contains("?") ? "&" : "?";
        String body = mockMvc.perform(get(url + sep + "size=100"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Long> ids = new ArrayList<>();
        for (JsonNode n : objectMapper.readTree(body).path("data")) {
            ids.add(n.path("id").asLong());
        }
        return ids;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertDoc(String scopeType, Long scopeId, String title, CirculationStatus status, Long createdBy) {
        return documentRepository.save(CirculationDocumentEntity.builder()
                .scopeType(scopeType).scopeId(scopeId).createdBy(createdBy)
                .title(title).body("本文").status(status).build()).getId();
    }

    private void insertRecipient(Long documentId, Long userId) {
        recipientRepository.save(CirculationRecipientEntity.builder()
                .documentId(documentId).userId(userId).build());
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'CIRCREAD', 'テスト', 'CIRCREAD テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name, String slug) {
        return insertTeam(name, slug, "PUBLIC");
    }

    private Long insertTeam(String name, String slug, String visibility) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, :visibility, 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("visibility", visibility)
                .setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long insertOrganization(String name, String slug) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
