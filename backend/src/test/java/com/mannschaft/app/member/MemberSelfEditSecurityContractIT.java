package com.mannschaft.app.member;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.MemberProfileFieldEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.member.entity.TeamPageSectionEntity;
import com.mannschaft.app.member.repository.MemberProfileFieldRepository;
import com.mannschaft.app.member.repository.MemberProfileRepository;
import com.mannschaft.app.member.repository.TeamPageRepository;
import com.mannschaft.app.member.repository.TeamPageSectionRepository;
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
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberSelfEditSecurityContractIT extends AbstractMySqlIntegrationTest {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TeamPageRepository pageRepository;

    @Autowired
    private TeamPageSectionRepository sectionRepository;

    @Autowired
    private MemberProfileRepository profileRepository;

    @Autowired
    private MemberProfileFieldRepository fieldRepository;

    @PersistenceContext
    private EntityManager em;

    private Long teamAId;
    private Long teamBId;

    private Long adminAId;   // teamA の ADMIN（正当）
    private Long adminBId;   // teamB の ADMIN（別 scope の越境攻撃者）
    private Long memberAId;  // teamA の非 ADMIN メンバー
    private Long outsiderId; // どこにも所属しない非メンバー

    private Long pageAId;    // teamA の MAIN ページ
    private Long pageA2Id;   // teamA の YEARLY ページ（copyMembers のコピー先用）
    private Long pageBId;    // teamB の MAIN ページ

    private Long sectionAId; // pageA 配下のセクション
    private Long profileAId; // pageA 配下のプロフィール
    private Long profileBId; // pageB 配下のプロフィール（reorder 越境書き込みテスト用）
    private Long fieldAId;   // teamA のフィールド定義

    @Autowired private AuthTokenService tokens;

    @BeforeEach
    void setUp() {
        teamAId = insertTeam("MBAUTHZ チームA");
        teamBId = insertTeam("MBAUTHZ チームB");

        adminAId = insertUser("mbauthz-admin-a@example.com");
        adminBId = insertUser("mbauthz-admin-b@example.com");
        memberAId = insertUser("mbauthz-member-a@example.com");
        outsiderId = insertUser("mbauthz-outsider@example.com");

        // checkAdminOrAbove（user_roles）と checkMembership/isMember（memberships）は別系統のため
        // ADMIN ユーザーにも memberships 行を張る（Wave 踏襲の既知の地雷）。
        MembershipTestHelper.insertMembership(em, adminAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminAId, "ADMIN", teamAId, null);
        MembershipTestHelper.insertMembership(em, adminBId, ScopeType.TEAM, teamBId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, adminBId, "ADMIN", teamBId, null);
        MembershipTestHelper.insertMembership(em, memberAId, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        // outsiderId はどこにも所属させない。

        TeamPageEntity pageA = pageRepository.save(TeamPageEntity.builder()
                .teamId(teamAId).title("MBAUTHZ チームAメイン").slug("mbauthz-a-" + System.nanoTime())
                .pageType(PageType.MAIN).build());
        pageAId = pageA.getId();

        TeamPageEntity pageA2 = pageRepository.save(TeamPageEntity.builder()
                .teamId(teamAId).title("MBAUTHZ チームA年度").slug("mbauthz-a2-" + System.nanoTime())
                .pageType(PageType.YEARLY).year((short) 2024).build());
        pageA2Id = pageA2.getId();

        TeamPageEntity pageB = pageRepository.save(TeamPageEntity.builder()
                .teamId(teamBId).title("MBAUTHZ チームBメイン").slug("mbauthz-b-" + System.nanoTime())
                .pageType(PageType.MAIN).build());
        pageBId = pageB.getId();

        TeamPageSectionEntity sectionA = sectionRepository.save(TeamPageSectionEntity.builder()
                .teamPageId(pageAId).sectionType(SectionType.HEADING).title("MBAUTHZ 見出し").build());
        sectionAId = sectionA.getId();

        MemberProfileEntity profileA = profileRepository.save(MemberProfileEntity.builder()
                .teamPageId(pageAId).displayName("MBAUTHZ 選手A").build());
        profileAId = profileA.getId();

        MemberProfileEntity profileB = profileRepository.save(MemberProfileEntity.builder()
                .teamPageId(pageBId).displayName("MBAUTHZ 選手B").build());
        profileBId = profileB.getId();

        MemberProfileFieldEntity fieldA = fieldRepository.save(MemberProfileFieldEntity.builder()
                .teamId(teamAId).fieldName("MBAUTHZ ポジション").build());
        fieldAId = fieldA.getId();

        em.flush();
        em.clear();
    }

    @Nested
    @DisplayName("CMP-260918-0508: 本人による紹介の部分更新")
    class SelfEdit {
        private Long 自分の紹介を用意する(boolean enabled) {
            TeamPageEntity page = pageRepository.findById(pageAId).orElseThrow();
            page.update(page.getTitle(), page.getSlug(), page.getDescription(), page.getCoverImageS3Key(),
                    page.getVisibility(), enabled, page.getSortOrder());
            page.changeStatus(PageStatus.PUBLISHED);
            pageRepository.saveAndFlush(page);
            MemberProfileEntity profile = profileRepository.saveAndFlush(MemberProfileEntity.builder()
                    .teamPageId(pageAId).userId(memberAId).displayName("変更不可")
                    .position("役職").photoS3Key("owned/original.jpg").bio("変更前")
                    .customFieldValues("{\"legacy\":\"維持\"}").isVisible(true).build());
            em.clear();
            return profile.getId();
        }

        @Test
        @DisplayName("許可ONの本人は自己紹介文のみ部分更新し未指定を維持できる")
        void 本人は許可された項目だけ更新できる() throws Exception {
            Long id = 自分の紹介を用意する(true);
            mockMvc.perform(patch("/api/v1/team/members/{id}/self", id)
                            .header("Authorization", "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER")))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"bio\":\"更新後\"}"))
                    .andExpect(status().isOk());
            em.flush();
            em.clear();
            MemberProfileEntity saved = profileRepository.findById(id).orElseThrow();
            assertThat(saved.getBio()).isEqualTo("更新後");
            assertThat(saved.getDisplayName()).isEqualTo("変更不可");
            assertThat(saved.getPosition()).isEqualTo("役職");
            assertThat(saved.getPhotoS3Key()).isEqualTo("owned/original.jpg");
            assertThat(saved.getCustomFieldValues()).contains("維持");
        }

        @Test
        @DisplayName("本人でも許可OFFなら更新できない")
        void 許可OFFでは本人も更新できない() throws Exception {
            Long id = 自分の紹介を用意する(false);
            mockMvc.perform(patch("/api/v1/team/members/{id}/self", id)
                            .header("Authorization", "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER")))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"bio\":\"更新後\"}"))
                    .andExpect(status().is4xxClientError());
            em.clear();
            assertThat(profileRepository.findById(id).orElseThrow().getBio()).isEqualTo("変更前");
        }

        @Test
        @DisplayName("別人や他チーム管理者は本人編集できない")
        void 本人以外は更新できない() throws Exception {
            Long id = 自分の紹介を用意する(true);
            for (Long actor : List.of(adminAId, adminBId, outsiderId)) {
                mockMvc.perform(patch("/api/v1/team/members/{id}/self", id)
                                .header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"bio\":\"更新後\"}"))
                        .andExpect(status().is4xxClientError());
            }
            em.clear();
            assertThat(profileRepository.findById(id).orElseThrow().getBio()).isEqualTo("変更前");
        }

        @Test
        void 同チーム有効項目だけ変更し他の値を保持する() throws Exception {
            Long id = 自分の紹介を用意する(true);
            Long foreignField = fieldRepository.saveAndFlush(MemberProfileFieldEntity.builder()
                    .teamId(teamBId).fieldName("他チーム").build()).getId();
            String token = "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER"));
            String body = objectMapper.writeValueAsString(Map.of("customFieldValues",
                    objectMapper.writeValueAsString(Map.of(fieldAId.toString(), "新しい値"))));
            mockMvc.perform(patch("/api/v1/team/members/{id}/self", id).header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
            em.flush(); em.clear();
            String saved = profileRepository.findById(id).orElseThrow().getCustomFieldValues();
            assertThat(objectMapper.readTree(saved).get(fieldAId.toString()).asText()).isEqualTo("新しい値");
            assertThat(objectMapper.readTree(saved).get("legacy").asText()).isEqualTo("維持");
            String invalid = objectMapper.writeValueAsString(Map.of("customFieldValues",
                    objectMapper.writeValueAsString(Map.of(foreignField.toString(), "越境"))));
            mockMvc.perform(patch("/api/v1/team/members/{id}/self", id).header("Authorization", token)
                    .contentType(MediaType.APPLICATION_JSON).content(invalid)).andExpect(status().isBadRequest());
            em.clear();
            assertThat(profileRepository.findById(id).orElseThrow().getCustomFieldValues()).isEqualTo(saved);
        }

        @Test
        void カスタム項目の型と必須と選択肢を検証する() throws Exception {
            Long id = 自分の紹介を用意する(true);
            MemberProfileFieldEntity number = fieldRepository.saveAndFlush(MemberProfileFieldEntity.builder()
                    .teamId(teamAId).fieldName("数値").fieldType(FieldType.NUMBER).isRequired(true).build());
            MemberProfileFieldEntity date = fieldRepository.saveAndFlush(MemberProfileFieldEntity.builder()
                    .teamId(teamAId).fieldName("日付").fieldType(FieldType.DATE).build());
            MemberProfileFieldEntity select = fieldRepository.saveAndFlush(MemberProfileFieldEntity.builder()
                    .teamId(teamAId).fieldName("選択").fieldType(FieldType.SELECT).options("[\"A\",\"B\"]").build());
            String token = "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER"));
            for (Map<String, String> invalid : List.of(Map.of(number.getId().toString(), ""),
                    Map.of(number.getId().toString(), "abc"), Map.of(date.getId().toString(), "2026-02-30"),
                    Map.of(select.getId().toString(), "C"))) {
                String body = objectMapper.writeValueAsString(Map.of("customFieldValues", objectMapper.writeValueAsString(invalid)));
                mockMvc.perform(patch("/api/v1/team/members/{id}/self", id).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
            }
        }

        @Test
        void 下書きページは本人でも編集できない() throws Exception {
            Long id = 自分の紹介を用意する(true);
            TeamPageEntity page = pageRepository.findById(pageAId).orElseThrow();
            page.changeStatus(PageStatus.DRAFT);
            em.flush(); em.clear();
            mockMvc.perform(patch("/api/v1/team/members/{id}/self", id)
                    .header("Authorization", "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER")))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"bio\":\"不許可\"}"))
                    .andExpect(status().isNotFound());
            em.clear();
            assertThat(profileRepository.findById(id).orElseThrow().getBio()).isEqualTo("変更前");
        }

        @Test
        void 非表示プロフィールは本人でも編集できない() throws Exception {
            Long id = 自分の紹介を用意する(true);
            MemberProfileEntity profile = profileRepository.findById(id).orElseThrow();
            profile.update(profile.getDisplayName(), profile.getMemberNumber(), profile.getPhotoS3Key(),
                    profile.getBio(), profile.getPosition(), profile.getCustomFieldValues(), profile.getSortOrder(), false);
            em.flush(); em.clear();
            mockMvc.perform(patch("/api/v1/team/members/{id}/self", id)
                    .header("Authorization", "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER")))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"bio\":\"不許可\"}"))
                    .andExpect(status().isNotFound());
            em.clear();
            assertThat(profileRepository.findById(id).orElseThrow().getBio()).isEqualTo("変更前");
        }

        @Test
        @DisplayName("本人は表示名と任意の写真キーを指定できない")
        void 管理項目と任意画像キーは拒否される() throws Exception {
            Long id = 自分の紹介を用意する(true);
            for (String body : List.of("{\"displayName\":\"偽名\"}",
                    "{\"photoS3Key\":\"other-team/private.jpg\"}")) {
                mockMvc.perform(patch("/api/v1/team/members/{id}/self", id)
                                .header("Authorization", "Bearer " + tokens.issueAccessToken(memberAId, List.of("MEMBER")))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isBadRequest());
            }
            em.clear();
            MemberProfileEntity saved = profileRepository.findById(id).orElseThrow();
            assertThat(saved.getDisplayName()).isEqualTo("変更不可");
            assertThat(saved.getPhotoS3Key()).isEqualTo("owned/original.jpg");
        }
    }

    @Test
    void 対象チームの管理者は削除でき委任なし副管理者は削除できない() throws Exception {
        Long deputy = insertUser("self-edit-deputy@example.com");
        MembershipTestHelper.insertMembership(em, deputy, ScopeType.TEAM, teamAId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", teamAId, null);
        em.flush();
        mockMvc.perform(delete("/api/v1/team/members/{id}", profileAId)
                .header("Authorization", "Bearer " + tokens.issueAccessToken(deputy, List.of("MEMBER"))))
                .andExpect(status().isNotFound());
        assertThat(profileRepository.existsById(profileAId)).isTrue();
        mockMvc.perform(delete("/api/v1/team/members/{id}", profileAId)
                .header("Authorization", "Bearer " + tokens.issueAccessToken(adminAId, List.of("MEMBER"))))
                .andExpect(status().isNoContent());
        em.flush();
        assertThat(profileRepository.existsById(profileAId)).isFalse();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 10. POST /api/v1/team/members（作成）・/bulk（一括登録）
    // ═════════════════════════════════════════════════════════════════════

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
                                + "VALUES (:email, :emailLookup, 'MBAUTHZ', 'テスト', 'MBAUTHZ テスト', 'ACTIVE', "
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

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }
}
