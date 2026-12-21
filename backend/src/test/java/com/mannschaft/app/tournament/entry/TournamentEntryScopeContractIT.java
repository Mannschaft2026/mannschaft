package com.mannschaft.app.tournament.entry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * 認可根治戦役 Wave7 — tournament エントリー表／エントリーテンプレート API 契約テスト。
 *
 * <p><b>認可 scope の判定方針</b>: {@code TournamentEntryMemberService} と
 * {@code TournamentEntryTemplateService} の各操作は、Controller から渡される
 * {@code currentUserId} を参加チーム（<b>エンティティ由来</b> {@code participant.teamId}）
 * または主催組織（<b>エンティティ由来</b> {@code tournament.organizationId}）の scope に対して
 * {@code AccessControlService} で判定する。既存の {@code resolveParticipant} /
 * {@code validateTeamBelongsToOrg} は orgId↔tId↔divId↔pId の階層整合性検査であり、
 * この scope 認可とは独立した別の検証として両方を敷く。</p>
 *
 * <p><b>本テストの主眼</b>: 引数を足しただけで終わっていないこと ——
 * {@code currentUserId} が実際に認可判定に使われていることを、
 * 「非メンバーが 403 になる」「非 ADMIN メンバーが管理操作で 403 になる」ことによって
 * 機械的に証明する。同一 URL・同一 body で<b>認証主体だけを差し替えて</b>結果が変わることが、
 * 引数が生きている証拠になる。</p>
 *
 * <p>金型: {@code EquipmentScopeContractIT} / {@code TournamentScopeContractIT}
 * （{@code @AutoConfigureMockMvc(addFilters=false)} + 実 MySQL + 手動 SecurityContext +
 * {@code MembershipTestHelper}）。ADMIN 役は {@code checkAdminOrAbove}（user_roles）と
 * {@code isMember}（memberships）の別系統を両方満たすよう二重に seed する。</p>
 *
 * <p><b>象限</b>: 非メンバー（outsider）/ 別 scope ADMIN（BOLA: orgB の ADMIN が orgA の
 * エントリーへ）/ 非 ADMIN メンバー / 正当な権限。加えて他組織の {@code participantId} /
 * {@code templateId} を直接指定する越境（404 存在秘匿）を検証する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("tournament エントリー表・テンプレート 認可契約テスト（Wave7）")
class TournamentEntryScopeContractIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TournamentEntryTemplateRepository templateRepository;

    @Autowired
    private TournamentEntryMemberRepository entryMemberRepository;

    @Autowired
    private TournamentEntryTemplateService templateService;

    @Autowired
    private TournamentEntryMemberService entryMemberService;

    @Autowired
    private TournamentEntryTemplateMemberRepository templateMemberRepository;

    @PersistenceContext
    private EntityManager em;

    private Long orgAId;
    private Long orgBId;
    private Long teamAId;
    private Long teamBId;

    /** ORG A の ADMIN（主催者・正当） */
    private Long orgAdminAId;
    /** ORG B の ADMIN（別 scope からの越境検証用） */
    private Long orgAdminBId;
    /** TEAM A の ADMIN（参加チーム管理者・正当） */
    private Long teamAdminAId;
    /** TEAM A の非 ADMIN メンバー（閲覧可・管理不可） */
    private Long teamMemberAId;
    /** どこにも所属しない非メンバー */
    private Long outsiderId;

    private Long tAId;
    private Long tBId;
    private Long divAId;
    private Long divBId;
    /** orgA / teamA の参加チーム（被害者リソース） */
    private Long pAId;
    /** orgB / teamB の参加チーム（越境指定用） */
    private Long pBId;

    private UUID templateAId;
    private UUID templateBId;
    private UUID entryMemberAId;
    /** 同じ division A に居る別 participant（teamB）のエントリー（他 participant の entryMemberId 越境検証用） */
    private UUID entryMemberOtherParticipantId;

    @BeforeEach
    void setUp() {
        insertRoleIfAbsent("ADMIN", "管理者", 2);
        insertRoleIfAbsent("MEMBER", "メンバー", 4);

        orgAId = insertOrganization("W7ENTRY組織A");
        orgBId = insertOrganization("W7ENTRY組織B");
        teamAId = insertTeam("W7ENTRYチームA");
        teamBId = insertTeam("W7ENTRYチームB");

        // validateTeamBelongsToOrg（テンプレート系の org 束縛）の前提
        insertTeamOrgMembership(teamAId, orgAId);
        insertTeamOrgMembership(teamBId, orgBId);

        orgAdminAId = insertUser("w7entry-orgadmin-a@example.com");
        orgAdminBId = insertUser("w7entry-orgadmin-b@example.com");
        teamAdminAId = insertUser("w7entry-teamadmin-a@example.com");
        teamMemberAId = insertUser("w7entry-teammember-a@example.com");
        outsiderId = insertUser("w7entry-outsider@example.com");

        // ADMIN 役は user_roles（checkAdminOrAbove）と memberships（isMember）の両系統に seed
        MembershipTestHelper.insertUserRole(em, orgAdminAId, "ADMIN", null, orgAId);
        MembershipTestHelper.insertMembership(em, orgAdminAId, ScopeType.ORGANIZATION, orgAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, orgAdminBId, "ADMIN", null, orgBId);
        MembershipTestHelper.insertMembership(em, orgAdminBId, ScopeType.ORGANIZATION, orgBId, RoleKind.MEMBER);

        MembershipTestHelper.insertUserRole(em, teamAdminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, teamAdminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        MembershipTestHelper.insertMembership(em, teamMemberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);

        // outsiderId はどこにも所属させない

        tAId = insertTournament(orgAId, "W7ENTRY大会A", "PUBLIC", "OPEN", orgAdminAId);
        tBId = insertTournament(orgBId, "W7ENTRY大会B", "MEMBERS_AND_ABOVE", "OPEN", orgAdminBId);
        divAId = insertDivision(tAId, "W7ENTRY A1部");
        divBId = insertDivision(tBId, "W7ENTRY B1部");
        pAId = insertParticipant(divAId, teamAId);
        pBId = insertParticipant(divBId, teamBId);

        templateAId = templateRepository.save(TournamentEntryTemplateEntity.builder()
                .teamId(teamAId).name("W7ENTRYテンプレA").sortOrder((short) 0)
                .createdBy(orgAdminAId)
                .build()).getId();
        templateBId = templateRepository.save(TournamentEntryTemplateEntity.builder()
                .teamId(teamBId).name("W7ENTRYテンプレB").sortOrder((short) 0)
                .createdBy(orgAdminBId)
                .build()).getId();

        entryMemberAId = entryMemberRepository.save(TournamentEntryMemberEntity.builder()
                .participantId(pAId).userId(teamMemberAId).sortOrder((short) 0)
                .build()).getId();

        // 同一 division A に別 participant（teamB）を参加させ、そのエントリーを作る（CMP-260929-0654 IDOR 行列）
        Long pOtherId = insertParticipant(divAId, teamBId);
        entryMemberOtherParticipantId = entryMemberRepository.save(TournamentEntryMemberEntity.builder()
                .participantId(pOtherId).userId(orgAdminBId).sortOrder((short) 0)
                .build()).getId();

        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("テンプレート一覧は件数が増えても SQL 発行数が増えない")
    void テンプレート一覧のSQL発行数は件数に依存しない() {
        addTemplateMember(teamMemberAId, (short) 0);
        em.flush();
        em.clear();
        templateService.getTemplates(orgAId, teamAId, teamMemberAId); // キャッシュを温める
        em.clear();
        int oneQueries;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            var one = templateService.getTemplates(orgAId, teamAId, teamMemberAId);
            oneQueries = capture.totalCount();
            assertThat(one).hasSize(1);
            assertThat(one.get(0).getMemberCount()).isEqualTo(1);
        }

        for (short i = 1; i < 5; i++) {
            templateRepository.save(TournamentEntryTemplateEntity.builder()
                    .teamId(teamAId).name("SQL件数テンプレート" + i).sortOrder(i)
                    .createdBy(orgAdminAId).build());
        }
        em.flush();
        em.clear();
        templateService.getTemplates(orgAId, teamAId, teamMemberAId);
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            var many = templateService.getTemplates(orgAId, teamAId, teamMemberAId);
            assertThat(many).hasSize(5);
            assertThat(many).extracting(t -> t.getMemberCount()).containsExactly(1L, 0L, 0L, 0L, 0L);
            assertThat(oneQueries).as("SQL 捕捉が有効").isPositive();
            assertThat(capture.totalCount()).as("テンプレート1件と5件の SQL 発行数").isEqualTo(oneQueries);
        }
    }

    @Test
    @DisplayName("テンプレート詳細はメンバー数が増えても SQL 発行数が増えず表示順を保つ")
    void テンプレート詳細のSQL発行数はメンバー数に依存しない() {
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", "先頭").setParameter("id", teamMemberAId).executeUpdate();
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", "二番目").setParameter("id", orgAdminAId).executeUpdate();
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", "三番目").setParameter("id", outsiderId).executeUpdate();
        addTemplateMember(teamMemberAId, (short) 0);
        em.flush();
        em.clear();
        templateService.getTemplate(orgAId, teamAId, templateAId, teamMemberAId);
        em.clear();
        int oneQueries;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            var one = templateService.getTemplate(orgAId, teamAId, templateAId, teamMemberAId);
            oneQueries = capture.totalCount();
            assertThat(one.getMembers()).extracting(m -> m.getDisplayName()).containsExactly("先頭");
        }

        // 挿入順と表示順を変え、sort_order が維持されることも検証する。
        addTemplateMember(outsiderId, (short) 2);
        addTemplateMember(orgAdminAId, (short) 1);
        em.flush();
        em.clear();
        templateService.getTemplate(orgAId, teamAId, templateAId, teamMemberAId);
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            var many = templateService.getTemplate(orgAId, teamAId, templateAId, teamMemberAId);
            assertThat(many.getMembers()).extracting(m -> m.getUserId())
                    .containsExactly(teamMemberAId, orgAdminAId, outsiderId);
            assertThat(many.getMembers()).extracting(m -> m.getDisplayName())
                    .containsExactly("先頭", "二番目", "三番目");
            assertThat(oneQueries).as("SQL 捕捉が有効").isPositive();
            assertThat(capture.totalCount()).as("メンバー1件と3件の SQL 発行数").isEqualTo(oneQueries);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("エントリーメンバー取得は人数が増えても SQL 発行数が増えない")
    void エントリーメンバー取得のSQL発行数は人数に依存しない(boolean includeTeamMembers) {
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", "先頭").setParameter("id", teamMemberAId).executeUpdate();
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", "二番目").setParameter("id", orgAdminAId).executeUpdate();
        em.createNativeQuery("UPDATE users SET display_name = :name WHERE id = :id")
                .setParameter("name", "三番目").setParameter("id", outsiderId).executeUpdate();
        em.flush();
        em.clear();
        entryMemberService.getEntryMembers(orgAId, tAId, divAId, pAId, includeTeamMembers, teamMemberAId);
        em.clear();
        int oneQueries;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            var one = entryMemberService.getEntryMembers(orgAId, tAId, divAId, pAId, includeTeamMembers, teamMemberAId);
            oneQueries = capture.totalCount();
            assertThat(one.getEntryMembers()).extracting(m -> m.getDisplayName()).containsExactly("先頭");
            if (includeTeamMembers) {
                assertThat(one.getTeamMemberCandidates())
                        .extracting(c -> c.getUserId(), c -> c.getDisplayName(), c -> c.isAlreadyEntered())
                        .contains(tuple(teamMemberAId, "先頭", true), tuple(teamAdminAId, "W7ENTRY契約テスト", false));
            }
        }

        MembershipTestHelper.insertMembership(em, orgAdminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, outsiderId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        entryMemberRepository.save(TournamentEntryMemberEntity.builder()
                .participantId(pAId).userId(outsiderId).sortOrder((short) 2).build());
        entryMemberRepository.save(TournamentEntryMemberEntity.builder()
                .participantId(pAId).userId(orgAdminAId).sortOrder((short) 1).build());
        em.flush();
        em.clear();
        entryMemberService.getEntryMembers(orgAId, tAId, divAId, pAId, includeTeamMembers, teamMemberAId);
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            var many = entryMemberService.getEntryMembers(orgAId, tAId, divAId, pAId, includeTeamMembers, teamMemberAId);
            assertThat(many.getEntryMembers()).extracting(m -> m.getUserId())
                    .containsExactly(teamMemberAId, orgAdminAId, outsiderId);
            assertThat(many.getEntryMembers()).extracting(m -> m.getDisplayName())
                    .containsExactly("先頭", "二番目", "三番目");
            if (includeTeamMembers) {
                assertThat(many.getTeamMemberCandidates())
                        .extracting(c -> c.getUserId(), c -> c.getDisplayName(), c -> c.isAlreadyEntered())
                        .contains(tuple(teamMemberAId, "先頭", true), tuple(orgAdminAId, "二番目", true),
                                tuple(outsiderId, "三番目", true), tuple(teamAdminAId, "W7ENTRY契約テスト", false));
            }
            assertThat(oneQueries).as("SQL 捕捉が有効").isPositive();
            assertThat(capture.totalCount()).as("メンバー1名と3名の SQL 発行数").isEqualTo(oneQueries);
        }
    }

    private void addTemplateMember(Long userId, short sortOrder) {
        templateMemberRepository.save(TournamentEntryTemplateMemberEntity.builder()
                .templateId(templateAId).userId(userId).sortOrder(sortOrder).build());
    }

    // ═════════════════════════════════════════════════════════════════════
    // 1. GET entry-members（閲覧: 参加チーム MEMBER+ or 主催組織 ADMIN）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("1. GET entry-members（エントリー表一覧）")
    class GetEntryMembers {

        @Test
        @DisplayName("非メンバーは403（currentUserId が認可に使われている証拠）")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMIN（orgBのADMIN）は403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(get(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームの非ADMINメンバーは200（閲覧はMEMBER+）")
        void 非ADMINメンバーは200() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(get(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("主催組織ADMINは200")
        void 主催組織ADMINは200() throws Exception {
            setAuth(orgAdminAId);
            mockMvc.perform(get(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("他組織の大会IDを自組織パスに混ぜると404（org束縛・存在秘匿）")
        void 他組織大会は404() throws Exception {
            setAuth(orgAdminAId);
            mockMvc.perform(get(ENTRY_MEMBERS, orgAId, tBId, divBId, pBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("他組織のparticipantIdを直接指定しても404（div束縛・存在秘匿）")
        void 他組織participantは404() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(get(ENTRY_MEMBERS, orgAId, tAId, divAId, pBId))
                    .andExpect(status().isNotFound());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 2. POST load-from-team（編集: 参加チーム ADMIN or 主催組織 ADMIN）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("2. POST entry-members/load-from-team（一括ロード）")
    class LoadFromTeam {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/load-from-team", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("overwriteExisting", false))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームの非ADMINメンバーは403（閲覧はできるが編集は不可）")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/load-from-team", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("overwriteExisting", false))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/load-from-team", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("overwriteExisting", false))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームADMINは200")
        void 参加チームADMINは200() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/load-from-team", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("overwriteExisting", false))))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 3. PUT entry-members（全置換）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("3. PUT entry-members（全置換）")
    class UpsertEntryMembers {

        @Test
        @DisplayName("参加チームの非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(upsertBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(upsertBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームADMINは200")
        void 参加チームADMINは200() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(upsertBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> upsertBody() {
            Map<String, Object> member = new LinkedHashMap<>();
            member.put("userId", teamMemberAId);
            member.put("sortOrder", 0);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("members", List.of(member));
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 4. DELETE entry-members/{entryMemberId}（個別削除）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("4. DELETE entry-members/{entryMemberId}（個別削除）")
    class DeleteEntryMember {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgAId, tAId, divAId, pAId, entryMemberAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームの非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgAId, tAId, divAId, pAId, entryMemberAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームADMINは204")
        void 参加チームADMINは204() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgAId, tAId, divAId, pAId, entryMemberAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 5. GET entry-members/pdf（実名一覧の PDF 出力・閲覧系）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("5. GET entry-members/pdf（エントリー表PDF）")
    class GenerateEntryPdf {

        @Test
        @DisplayName("非メンバーは403（実名一覧のPDF吸い出しを遮断）")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(ENTRY_MEMBERS + "/pdf", orgAId, tAId, divAId, pAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(get(ENTRY_MEMBERS + "/pdf", orgAId, tAId, divAId, pAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームの非ADMINメンバーは200")
        void 非ADMINメンバーは200() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(get(ENTRY_MEMBERS + "/pdf", orgAId, tAId, divAId, pAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 6. GET entry-summary（主催者向け横断集計: 主催組織 ADMIN 限定）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("6. GET entry-summary（全チームサマリー・主催者向け）")
    class GetEntrySummary {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(ENTRY_SUMMARY, orgAId, tAId, divAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームADMINでも403（主催者向けのため主催組織ADMIN限定）")
        void 参加チームADMINは403() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(get(ENTRY_SUMMARY, orgAId, tAId, divAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(get(ENTRY_SUMMARY, orgAId, tAId, divAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("主催組織ADMINは200")
        void 主催組織ADMINは200() throws Exception {
            setAuth(orgAdminAId);
            mockMvc.perform(get(ENTRY_SUMMARY, orgAId, tAId, divAId))
                    .andExpect(status().isOk());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 7. GET/POST entry-templates（一覧・作成）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("7. GET/POST entry-templates（一覧・作成）")
    class TemplateListAndCreate {

        @Test
        @DisplayName("非メンバーは一覧403")
        void 非メンバーは一覧403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(TEMPLATES, orgAId, teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは一覧403（BOLA）")
        void 別scopeADMINは一覧403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(get(TEMPLATES, orgAId, teamAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チームの非ADMINメンバーは一覧200")
        void 非ADMINメンバーは一覧200() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(get(TEMPLATES, orgAId, teamAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("他組織パスに他組織チームを渡すと404（org束縛・存在秘匿）")
        void 他組織チームは404() throws Exception {
            setAuth(orgAdminAId);
            mockMvc.perform(get(TEMPLATES, orgAId, teamBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("チームの非ADMINメンバーは作成403")
        void 非ADMINメンバーは作成403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(post(TEMPLATES, orgAId, teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("新規テンプレ"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チームADMINは作成201")
        void チームADMINは作成201() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(post(TEMPLATES, orgAId, teamAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("新規テンプレ"))))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 8. GET/PUT/DELETE entry-templates/{templateId}（詳細・更新・削除）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("8. GET/PUT/DELETE entry-templates/{templateId}")
    class TemplateDetailUpdateDelete {

        @Test
        @DisplayName("非メンバーは詳細403（登録選手のuserId＋実名を遮断）")
        void 非メンバーは詳細403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(get(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チームの非ADMINメンバーは詳細200")
        void 非ADMINメンバーは詳細200() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(get(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("他組織のtemplateIdを直接指定しても404（team束縛・存在秘匿）")
        void 他組織テンプレは404() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(get(TEMPLATES + "/{tplId}", orgAId, teamAId, templateBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("チームの非ADMINメンバーは更新403（bodyは充足させ bind 400 を避ける）")
        void 非ADMINメンバーは更新403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(put(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("更新後テンプレ"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは更新403（BOLA）")
        void 別scopeADMINは更新403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(put(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("乗っ取り更新"))))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チームADMINは更新200")
        void チームADMINは更新200() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(put(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("更新後テンプレ"))))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("チームの非ADMINメンバーは削除403")
        void 非ADMINメンバーは削除403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(delete(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("チームADMINは削除204")
        void チームADMINは削除204() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(delete(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId))
                    .andExpect(status().isNoContent());
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 9. POST entry-members/apply-template（テンプレート適用・編集系）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("9. POST entry-members/apply-template（テンプレート適用）")
    class ApplyTemplate {

        @Test
        @DisplayName("非メンバーは403")
        void 非メンバーは403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/apply-template", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(applyBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームの非ADMINメンバーは403")
        void 非ADMINメンバーは403() throws Exception {
            setAuth(teamMemberAId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/apply-template", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(applyBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("別scope ADMINは403（BOLA）")
        void 別scopeADMINは403() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/apply-template", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(applyBody())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("参加チームADMINは200")
        void 参加チームADMINは200() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(post(ENTRY_MEMBERS + "/apply-template", orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(applyBody())))
                    .andExpect(status().isOk());
        }

        private Map<String, Object> applyBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("templateId", templateAId.toString());
            body.put("overwriteExisting", false);
            return body;
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 10. IDOR 行列（CMP-260929-0654 回帰: 認可ロジックは変えず、既存に無い操作を足す）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("10. IDOR 行列（他チームの templateId・他 participant の entryMemberId・階層不整合・権限不足）")
    class IdorMatrix {

        @Test
        @DisplayName("他チームの templateId での PUT は404（team 束縛・存在秘匿）")
        void 他チームのテンプレートPUTは404() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(put(TEMPLATES + "/{tplId}", orgAId, teamAId, templateBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("越境PUT"))))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("他チームの templateId での DELETE は404")
        void 他チームのテンプレートDELETEは404() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(delete(TEMPLATES + "/{tplId}", orgAId, teamAId, templateBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("他チームの templateId での GET は404")
        void 他チームのテンプレートGETは404() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(get(TEMPLATES + "/{tplId}", orgAId, teamAId, templateBId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("orgId と teamId の不整合（orgB のパスに teamA）は GET/PUT/DELETE すべて404")
        void org_team不整合は404() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(get(TEMPLATES + "/{tplId}", orgBId, teamAId, templateAId))
                    .andExpect(status().isNotFound());
            mockMvc.perform(put(TEMPLATES + "/{tplId}", orgBId, teamAId, templateAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("不整合PUT"))))
                    .andExpect(status().isNotFound());
            mockMvc.perform(delete(TEMPLATES + "/{tplId}", orgBId, teamAId, templateAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("他 participant の entryMemberId での DELETE は404（同じ division の別チームのエントリーを消せない）")
        void 他participantのentryMemberIdのDELETEは404() throws Exception {
            setAuth(teamAdminAId);
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgAId, tAId, divAId, pAId,
                            entryMemberOtherParticipantId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("orgId→tournamentId の不整合（orgB のパスに大会A）は PUT / DELETE とも404")
        void org_tournament不整合は404() throws Exception {
            setAuth(orgAdminBId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgBId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("members", List.of()))))
                    .andExpect(status().isNotFound());
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgBId, tAId, divAId, pAId, entryMemberAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("tournamentId→divisionId の不整合（大会A に division B）は PUT / DELETE とも404")
        void tournament_division不整合は404() throws Exception {
            setAuth(orgAdminAId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgAId, tAId, divBId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("members", List.of()))))
                    .andExpect(status().isNotFound());
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgAId, tAId, divBId, pAId, entryMemberAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("divisionId→participantId の不整合（division A に participant B）は PUT / DELETE とも404")
        void division_participant不整合は404() throws Exception {
            setAuth(orgAdminAId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgAId, tAId, divAId, pBId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("members", List.of()))))
                    .andExpect(status().isNotFound());
            mockMvc.perform(delete(ENTRY_MEMBERS + "/{emId}", orgAId, tAId, divAId, pBId, entryMemberAId))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("非メンバーは正しいリソースでも PUT（エントリー・テンプレート）/ DELETE（テンプレート）が403")
        void 権限不足は正しいリソースでも403() throws Exception {
            setAuth(outsiderId);
            mockMvc.perform(put(ENTRY_MEMBERS, orgAId, tAId, divAId, pAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("members", List.of()))))
                    .andExpect(status().isForbidden());
            mockMvc.perform(put(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(templateBody("権限不足PUT"))))
                    .andExpect(status().isForbidden());
            mockMvc.perform(delete(TEMPLATES + "/{tplId}", orgAId, teamAId, templateAId))
                    .andExpect(status().isForbidden());
        }
    }


    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private static final String ENTRY_MEMBERS =
            "/api/v1/organizations/{orgId}/tournaments/{tId}/divisions/{divId}/participants/{pId}/entry-members";
    private static final String ENTRY_SUMMARY =
            "/api/v1/organizations/{orgId}/tournaments/{tId}/divisions/{divId}/entry-summary";
    private static final String TEMPLATES =
            "/api/v1/organizations/{orgId}/teams/{teamId}/entry-templates";

    private Map<String, Object> templateBody(String name) {
        Map<String, Object> member = new LinkedHashMap<>();
        member.put("userId", teamMemberAId);
        member.put("sortOrder", 0);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("sortOrder", 0);
        body.put("members", List.of(member));
        return body;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    /** roles はグローバル参照テーブルのため deleteAll せず name で引く idempotent seed。 */
    private void insertRoleIfAbsent(String name, String displayName, int priority) {
        Number count = (Number) em.createNativeQuery("SELECT COUNT(*) FROM roles WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult();
        if (count.longValue() > 0) {
            return;
        }
        em.createNativeQuery(
                        "INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                                + "VALUES (:name, :dn, :priority, 0, NOW(), NOW())")
                .setParameter("name", name)
                .setParameter("dn", displayName)
                .setParameter("priority", priority)
                .executeUpdate();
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
                                + "VALUES (:email, :emailLookup, 'W7Entry', 'テスト', 'W7ENTRY契約テスト', 'ACTIVE', "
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

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('w7e-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('w7e-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /** テンプレート系の {@code validateTeamBelongsToOrg}（org 束縛）が ACTIVE 行を要求する。 */
    private void insertTeamOrgMembership(Long teamId, Long organizationId) {
        em.createNativeQuery(
                        "INSERT INTO team_org_memberships (team_id, organization_id, status, "
                                + "invited_at, created_at) "
                                + "VALUES (:teamId, :orgId, 'ACTIVE', NOW(), NOW())")
                .setParameter("teamId", teamId)
                .setParameter("orgId", organizationId)
                .executeUpdate();
    }

    /**
     * 大会を seed する。entity の NOT NULL 列（@Builder.Default は DDL デフォルトを生成しない）を
     * すべて明示指定する（TournamentScopeContractIT 踏襲）。
     */
    private Long insertTournament(Long orgId, String name, String visibility, String status, Long createdBy) {
        em.createNativeQuery(
                        "INSERT INTO tournaments (organization_id, name, format, sport, "
                                + "win_points, draw_points, loss_points, has_draw, has_sets, "
                                + "has_extra_time, has_penalties, score_unit_label, league_round_type, "
                                + "knockout_legs, visibility, status, version, created_by, created_at, updated_at) "
                                + "VALUES (:orgId, :name, 'LEAGUE', 'SOCCER', "
                                + "3, 1, 0, 1, 0, "
                                + "0, 0, '点', 'SINGLE', "
                                + "1, :vis, :status, 0, :createdBy, NOW(), NOW())")
                .setParameter("orgId", orgId)
                .setParameter("name", name)
                .setParameter("vis", visibility)
                .setParameter("status", status)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournaments WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertDivision(Long tournamentId, String name) {
        em.createNativeQuery(
                        "INSERT INTO tournament_divisions (tournament_id, name, level, promotion_slots, "
                                + "relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at) "
                                + "VALUES (:tid, :name, 1, 0, 0, 0, 0, NOW(), NOW())")
                .setParameter("tid", tournamentId)
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournament_divisions WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertParticipant(Long divisionId, Long teamId) {
        em.createNativeQuery(
                        "INSERT INTO tournament_participants (division_id, team_id, status, joined_at) "
                                + "VALUES (:divId, :teamId, 'REGISTERED', NOW())")
                .setParameter("divId", divisionId)
                .setParameter("teamId", teamId)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT MAX(id) FROM tournament_participants WHERE division_id = :divId")
                .setParameter("divId", divisionId)
                .getSingleResult()).longValue();
    }
}
