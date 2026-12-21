package com.mannschaft.app.circulation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261126-2258 試練: 回覧板の下書き（DRAFT）は作成者本人と管理権限者（DEPUTY_ADMIN 以上）だけが見られる
 * （MC-261201-1917 回答 (a)）。
 *
 * <p>権限別（作成者 / 同チーム一般メンバー / 同チーム ADMIN / 同チーム DEPUTY_ADMIN / 他テナント）に HTTP レベルで固定する。
 * 「不在と同一応答」は、存在しない ID を同じ URL 形で叩いた応答と status・error.code・error.message が
 * 一致することで確認する。</p>
 *
 * <ul>
 *   <li>AC-3: 一覧・詳細とも、非著者かつ管理権限なしに他人の DRAFT を見せない（個別 GET の 403 VISIBILITY_001 も不在と同一へ）</li>
 *   <li>AC-4: 作成者本人と管理権限者（DEPUTY_ADMIN 以上）は他人の DRAFT を一覧・詳細で見られる</li>
 *   <li>AC-5: 他テナントは DRAFT も公開済みも取得できない（不在と同一応答）</li>
 *   <li>AC-6 / AC-7: 下書きのみ → 空・total=0、ページング総数</li>
 *   <li>AC-9: 受信者・添付・コメント・PDF 出力・管理操作も不在と同一応答</li>
 *   <li>AC-10: 組織スコープでも同様</li>
 * </ul>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261126-2258: 回覧板の下書きは作成者と管理権限者のみ（権限別 IT）")
class CirculationDraftVisibilityIT extends AbstractMySqlIntegrationTest {

    private static final long MISSING_ID = 999_999_999L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private CirculationDocumentRepository documentRepository;
    @Autowired private com.mannschaft.app.circulation.repository.CirculationRecipientRepository recipientRepository;
    @PersistenceContext private EntityManager em;

    private Long teamAId;
    private Long teamBId;
    private Long teamEmptyId;
    private Long orgOId;

    private Long authorId;
    private Long memberId;
    private Long adminId;
    private Long deputyId;
    private Long outsiderAdminId;
    private Long orgAuthorId;
    private Long orgMemberId;
    private Long orgAdminId;

    private Long draftA;
    private Long activeA;
    private Long draftOrg;
    private Long activeOrg;
    private Long draftOnlyTeam;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("CIRCDRAFT チームA", "circdraft-team-a");
        teamBId = insertTeam("CIRCDRAFT チームB", "circdraft-team-b");
        teamEmptyId = insertTeam("CIRCDRAFT 下書きのみ", "circdraft-team-empty");
        orgOId = insertOrganization("CIRCDRAFT 組織O", "circdraft-org-o");
        em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, created_at) "
                        + "VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", teamAId).setParameter("o", orgOId).executeUpdate();

        authorId = insertUser("circdraft-author@example.com");
        memberId = insertUser("circdraft-member@example.com");
        adminId = insertUser("circdraft-admin@example.com");
        deputyId = insertUser("circdraft-deputy@example.com");
        outsiderAdminId = insertUser("circdraft-outsider-admin@example.com");
        orgAuthorId = insertUser("circdraft-org-author@example.com");
        orgMemberId = insertUser("circdraft-org-member@example.com");
        orgAdminId = insertUser("circdraft-org-admin@example.com");

        for (Long u : List.of(authorId, memberId, adminId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, deputyId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputyId, "DEPUTY_ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, outsiderAdminId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, outsiderAdminId, "ADMIN", teamBId, null);
        for (Long u : List.of(memberId, authorId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamEmptyId, RoleKind.MEMBER);
        }
        for (Long u : List.of(orgAuthorId, orgMemberId, orgAdminId)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.ORGANIZATION, orgOId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertUserRole(em, orgAdminId, "ADMIN", null, orgOId);

        draftA = insertDoc("TEAM", teamAId, "CIRCDRAFT 下書きA", CirculationStatus.DRAFT, authorId);
        activeA = insertDoc("TEAM", teamAId, "CIRCDRAFT 公開A", CirculationStatus.ACTIVE, authorId);
        draftOrg = insertDoc("ORGANIZATION", orgOId, "CIRCDRAFT 組織下書き", CirculationStatus.DRAFT, orgAuthorId);
        activeOrg = insertDoc("ORGANIZATION", orgOId, "CIRCDRAFT 組織公開", CirculationStatus.ACTIVE, orgAuthorId);
        draftOnlyTeam = insertDoc("TEAM", teamEmptyId, "CIRCDRAFT 下書きのみ", CirculationStatus.DRAFT, authorId);
        // 受信者: 一般メンバーを公開済みの受信者にする（従来どおり詳細を見られること）
        insertRecipient(activeA, memberId);

        em.flush();
        em.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 一覧
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("一覧（AC-3 / AC-4 / AC-6 / AC-7 / AC-10）")
    class ListDocuments {

        @Test
        @DisplayName("AC-3: 一般メンバーの一覧に他人の DRAFT は含まれない")
        void ac3_nonAuthorDoesNotSeeDraft() throws Exception {
            assertThat(listIds(memberId, "/api/v1/teams/" + teamAId + "/circulations"))
                    .contains(activeA).doesNotContain(draftA);
        }

        @Test
        @DisplayName("AC-4: ADMIN・DEPUTY_ADMIN は他人の DRAFT を一覧で見られる")
        void ac4_managersSeeOthersDraft() throws Exception {
            for (Long u : List.of(adminId, deputyId)) {
                assertThat(listIds(u, "/api/v1/teams/" + teamAId + "/circulations"))
                        .contains(activeA, draftA);
            }
        }

        @Test
        @DisplayName("AC-3: 他テナントの ADMIN には自スコープの一覧に他人の DRAFT は出ない（管理権限は当該スコープに限る）")
        void ac3_otherTenantAdminDoesNotSeeDraft() throws Exception {
            // outsiderAdmin は teamB の ADMIN。teamA の一覧は所属ガードで拒否されるため、teamB 側に下書きを足して確認する
            Long draftB = insertDoc("TEAM", teamBId, "CIRCDRAFT B下書き", CirculationStatus.DRAFT, authorId);
            em.flush();
            em.clear();
            assertThat(listIds(outsiderAdminId, "/api/v1/teams/" + teamBId + "/circulations")).contains(draftB);
            assertThat(listIds(memberId, "/api/v1/teams/" + teamAId + "/circulations")).doesNotContain(draftB);
        }

        @Test
        @DisplayName("AC-4: 作成者本人は自分の DRAFT を一覧で見られる")
        void ac4_authorSeesOwnDraft() throws Exception {
            assertThat(listIds(authorId, "/api/v1/teams/" + teamAId + "/circulations"))
                    .contains(activeA, draftA);
        }

        @Test
        @DisplayName("AC-3/AC-4: status=DRAFT で絞っても一般メンバーには他人の DRAFT が出ず、管理権限者・作成者には出る")
        void ac3_statusFilterDraft() throws Exception {
            assertThat(listIds(memberId, "/api/v1/teams/" + teamAId + "/circulations?status=DRAFT")).isEmpty();
            assertThat(listIds(adminId, "/api/v1/teams/" + teamAId + "/circulations?status=DRAFT"))
                    .containsExactly(draftA);
            assertThat(listIds(deputyId, "/api/v1/teams/" + teamAId + "/circulations?status=DRAFT"))
                    .containsExactly(draftA);
            assertThat(listIds(authorId, "/api/v1/teams/" + teamAId + "/circulations?status=DRAFT"))
                    .containsExactly(draftA);
        }

        @Test
        @DisplayName("AC-6: 下書きしか無いチームを非著者が一覧すると 200・空・total=0")
        void ac6_onlyDraftsEmpty() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{id}/circulations", teamEmptyId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(0))
                    .andExpect(jsonPath("$.meta.total").value(0));
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{id}/circulations", teamEmptyId))
                    .andExpect(jsonPath("$.meta.total").value(1));
        }

        @Test
        @DisplayName("AC-7: 除外は DB 側。ページング総数・ページ内件数が正しい")
        void ac7_paginationCounts() throws Exception {
            for (int i = 0; i < 4; i++) {
                insertDoc("TEAM", teamAId, "CIRCDRAFT 追加下書き" + i, CirculationStatus.DRAFT, authorId);
            }
            // CMP-261206-0222: 一般メンバーの一覧に出るのはあて先の文書だけなので、追加の公開済みにもあて先として登録する
            insertRecipient(insertDoc("TEAM", teamAId, "CIRCDRAFT 追加公開1", CirculationStatus.ACTIVE, authorId), memberId);
            insertRecipient(insertDoc("TEAM", teamAId, "CIRCDRAFT 追加公開2", CirculationStatus.ACTIVE, authorId), memberId);
            em.flush();
            em.clear();

            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{id}/circulations?page=0&size=2", teamAId))
                    .andExpect(jsonPath("$.data.length()").value(2))
                    .andExpect(jsonPath("$.meta.total").value(3))
                    .andExpect(jsonPath("$.meta.totalPages").value(2));
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{id}/circulations?page=0&size=2", teamAId))
                    .andExpect(jsonPath("$.meta.total").value(8));
        }

        @Test
        @DisplayName("AC-10: 組織スコープの一覧も同様（一般メンバー・子チーム所属者には出ず、組織 ADMIN・作成者には出る）")
        void ac10_orgScopeList() throws Exception {
            // CMP-261206-0222: 一般メンバー・子チーム所属者の一覧に出るのはあて先の文書だけなので、公開済みのあて先にする
            insertRecipient(activeOrg, orgMemberId);
            insertRecipient(activeOrg, memberId);
            em.flush();
            em.clear();
            for (Long u : List.of(orgMemberId, memberId)) {
                assertThat(listIds(u, "/api/v1/organizations/" + orgOId + "/circulations"))
                        .contains(activeOrg).doesNotContain(draftOrg);
            }
            for (Long u : List.of(orgAdminId, orgAuthorId)) {
                assertThat(listIds(u, "/api/v1/organizations/" + orgOId + "/circulations"))
                        .contains(activeOrg, draftOrg);
            }
        }

        @Test
        @DisplayName("統計の下書き件数は管理権限者の閲覧では他人の下書きも数える（統計 EP 自体が管理者向け）")
        void stats_countsDraftsForManager() throws Exception {
            setAuth(adminId);
            mockMvc.perform(get("/api/v1/teams/{id}/circulations/stats", teamAId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.draft").value(1));
            insertDoc("TEAM", teamAId, "CIRCDRAFT 管理者の下書き", CirculationStatus.DRAFT, adminId);
            em.flush();
            em.clear();
            setAuth(deputyId);
            mockMvc.perform(get("/api/v1/teams/{id}/circulations/stats", teamAId))
                    .andExpect(jsonPath("$.data.draft").value(2));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 詳細
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("詳細（AC-3 / AC-4 / AC-5）")
    class Detail {

        @Test
        @DisplayName("AC-3: 一般メンバーの DRAFT 詳細は不在と同一応答（403 VISIBILITY_001 を返さない）")
        void ac3_nonAuthorGetsAbsentResponse() throws Exception {
            assertSameAsAbsent(memberId, id -> get("/api/v1/teams/{t}/circulations/{id}", teamAId, id), draftA);
        }

        @Test
        @DisplayName("AC-4: ADMIN・DEPUTY_ADMIN は他人の DRAFT 詳細を取得できる（受信者でなくても）")
        void ac4_managersSeeOthersDraftDetail() throws Exception {
            for (Long u : List.of(adminId, deputyId)) {
                setAuth(u);
                mockMvc.perform(get("/api/v1/teams/{t}/circulations/{id}", teamAId, draftA))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.id").value(draftA));
            }
        }

        @Test
        @DisplayName("AC-4: 作成者本人は自分の DRAFT 詳細を取得できる")
        void ac4_authorSeesOwnDraft() throws Exception {
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/teams/{t}/circulations/{id}", teamAId, draftA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(draftA));
        }

        @Test
        @DisplayName("AC-4: 受信者は公開済みの詳細を従来どおり取得できる（回帰）")
        void activeStillVisibleToRecipient() throws Exception {
            setAuth(memberId);
            mockMvc.perform(get("/api/v1/teams/{t}/circulations/{id}", teamAId, activeA))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("AC-5: 他テナントは DRAFT・公開済みとも不在と同一応答（自スコープ URL・相手スコープ URL とも）")
        void ac5_otherTenantGetsAbsentResponse() throws Exception {
            for (Long id : List.of(draftA, activeA)) {
                assertSameAsAbsent(outsiderAdminId,
                        x -> get("/api/v1/teams/{t}/circulations/{id}", teamBId, x), id);
                assertSameAsAbsent(outsiderAdminId,
                        x -> get("/api/v1/teams/{t}/circulations/{id}", teamAId, x), id);
            }
        }

        @Test
        @DisplayName("AC-10: 組織スコープの DRAFT 詳細は、管理権限なし（組織一般メンバー・子チーム所属者）は不在と同一応答、組織 ADMIN・作成者は取得できる")
        void ac10_orgDraftDetail() throws Exception {
            for (Long u : List.of(orgMemberId, memberId)) {
                assertSameAsAbsent(u, id -> get("/api/v1/organizations/{o}/circulations/{id}", orgOId, id), draftOrg);
            }
            setAuth(orgAdminId);
            mockMvc.perform(get("/api/v1/organizations/{o}/circulations/{id}", orgOId, draftOrg))
                    .andExpect(status().isOk());
            setAuth(orgAuthorId);
            mockMvc.perform(get("/api/v1/organizations/{o}/circulations/{id}", orgOId, draftOrg))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 受信者・添付・コメント・PDF・管理操作
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("関連 EP・出力・管理操作（AC-9）")
    class Related {

        @Test
        @DisplayName("AC-9: 受信者一覧・コメント一覧・添付一覧は一般メンバーに不在と同一応答、管理権限者には不在応答でない")
        void recipientsAndComments() throws Exception {
            assertSameAsAbsent(memberId, id -> get("/api/v1/circulations/{id}/recipients", id), draftA);
            assertSameAsAbsent(memberId, id -> get("/api/v1/circulations/{id}/comments", id), draftA);
            assertSameAsAbsent(memberId, id -> get("/api/v1/circulations/{id}/attachments", id), draftA);
            assertSameAsAbsent(memberId, id -> post("/api/v1/circulations/{id}/comments", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"body\":\"x\"}"), draftA);
            for (Long u : List.of(adminId, deputyId)) {
                setAuth(u);
                mockMvc.perform(get("/api/v1/circulations/{id}/recipients", draftA)).andExpect(status().isOk());
                mockMvc.perform(get("/api/v1/circulations/{id}/comments", draftA)).andExpect(status().isOk());
                mockMvc.perform(get("/api/v1/circulations/{id}/attachments", draftA)).andExpect(status().isOk());
            }
        }

        @Test
        @DisplayName("AC-9: PDF 出力（要求・状況）は一般メンバー・他テナントに不在と同一応答（CIRCULATION_021 を返さない）")
        void pdfExport() throws Exception {
            for (Long u : List.of(memberId, outsiderAdminId)) {
                assertSameAsAbsent(u, id -> get("/api/v1/circulations/{id}/export", id), draftA);
                assertSameAsAbsent(u, id -> get("/api/v1/circulations/{id}/export/status", id), draftA);
            }
        }

        @Test
        @DisplayName("AC-9: 管理者向け EP（状況・督促・複製・強制完了）は他テナントの管理者に他人の DRAFT を不在と同一応答にする")
        void adminEndpoints() throws Exception {
            assertSameAsAbsent(outsiderAdminId, id -> get("/api/v1/circulation-documents/{id}/status", id), draftA);
            assertSameAsAbsent(outsiderAdminId, id -> post("/api/v1/circulation-documents/{id}/remind", id), draftA);
            assertSameAsAbsent(outsiderAdminId, id -> post("/api/v1/circulation-documents/{id}/duplicate", id), draftA);
            assertSameAsAbsent(outsiderAdminId, id -> post("/api/v1/circulation-documents/{id}/force-complete", id), draftA);
        }

        @Test
        @DisplayName("AC-9: 管理操作（更新・公開・削除）も他人の DRAFT は一般メンバーに不在と同一応答。作成者は従来どおり")
        void lifecycleOperations() throws Exception {
            assertSameAsAbsent(memberId, id -> patch("/api/v1/teams/{t}/circulations/{id}", teamAId, id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"x\"}"), draftA);
            assertSameAsAbsent(memberId, id -> post("/api/v1/teams/{t}/circulations/{id}/activate", teamAId, id), draftA);
            assertSameAsAbsent(memberId, id -> delete("/api/v1/teams/{t}/circulations/{id}", teamAId, id), draftA);
            assertSameAsAbsent(memberId, id -> post("/api/v1/circulations/{id}/recipients", id)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"recipients\":[]}"), draftA);
        }

        @Test
        @DisplayName("AC-9: 作成者本人は自分の DRAFT の受信者一覧を取得できる（回帰）")
        void authorSeesOwnRecipients() throws Exception {
            setAuth(authorId);
            mockMvc.perform(get("/api/v1/circulations/{id}/recipients", draftA)).andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /** 同じ URL 形で「存在しない ID」を叩いた応答と、指定 ID の応答が status・code・message まで一致する。 */
    private void assertSameAsAbsent(Long userId, Function<Long, MockHttpServletRequestBuilder> request, Long targetId)
            throws Exception {
        setAuth(userId);
        MvcResult absent = mockMvc.perform(request.apply(MISSING_ID)).andReturn();
        MvcResult actual = mockMvc.perform(request.apply(targetId)).andReturn();
        assertThat(absent.getResponse().getStatus())
                .as("前提: 不在 ID は 4xx であること（テスト自体の健全性）").isGreaterThanOrEqualTo(400);
        assertThat(summary(actual)).as("非著者への応答は不在と一致すること").isEqualTo(summary(absent));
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
        recipientRepository.save(com.mannschaft.app.circulation.entity.CirculationRecipientEntity.builder()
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
                                + "VALUES (:email, :emailLookup, 'CIRCDRAFT', 'テスト', 'CIRCDRAFT テスト', 'ACTIVE', "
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
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("name", name).setParameter("slug", slug).executeUpdate();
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
