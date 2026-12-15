package com.mannschaft.app.moderation;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

/** 人通報の実 Security・MySQL を通す HTTP 契約（CMP-260929-2235）。 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PersonReportHttpContractIT extends AbstractMySqlIntegrationTest {
    private static final long ACTOR = 9312301L;
    private static final long TARGET = 9312302L;
    private long teamId;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired AuthTokenService tokens;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager txManager;

    @BeforeEach void seed() {
        new TransactionTemplate(txManager).executeWithoutResult(status -> seedInTransaction());
    }
    private void seedInTransaction() {
        MembershipTestHelper.insertActiveUser(em, ACTOR);
        MembershipTestHelper.insertActiveUser(em, TARGET);
        em.createNativeQuery("UPDATE users SET public_profile_enabled = true WHERE id = :id").setParameter("id", TARGET).executeUpdate();
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at) VALUES ('人通報試験', 'PUBLIC', 1, 0, 0, CONCAT('person-rpt-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        teamId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
        MembershipTestHelper.insertMembership(em, ACTOR, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, TARGET, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, ACTOR, "ADMIN", teamId, null);
        MembershipTestHelper.insertUserRole(em, TARGET, "ADMIN", teamId, null);
        em.flush();
    }
    @AfterEach void cleanup() {
        new TransactionTemplate(txManager).executeWithoutResult(status -> {
            Number table = (Number) em.createNativeQuery("select count(*) from information_schema.tables where table_schema = database() and table_name = 'person_reports'").getSingleResult();
            if (table.longValue() != 0) {
                em.createNativeQuery("delete from person_report_history where report_id in (select id from person_reports where reporter_user_id = :actor or target_user_id = :target)")
                    .setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
                em.createNativeQuery("delete from person_reports where reporter_user_id = :actor or target_user_id = :target")
                    .setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
            }
            em.createNativeQuery("delete from user_roles where user_id in (:actor, :target)").setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
            em.createNativeQuery("delete from memberships where user_id in (:actor, :target)").setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
            em.createNativeQuery("delete from teams where id = :team").setParameter("team", teamId).executeUpdate();
            em.createNativeQuery("delete from users where id in (:actor, :target)").setParameter("actor", ACTOR).setParameter("target", TARGET).executeUpdate();
        });
    }
    private String body() {
        return "{\"targetType\":\"USER\",\"targetKey\":\"" + TARGET
                + "\",\"scopeType\":\"TEAM\",\"scopeId\":\"" + teamId
                + "\",\"reason\":\"HARASSMENT\",\"description\":\"補足\"}";
    }
    @Test @DisplayName("公開対象と双方の現役所属から候補を表示")
    void commonActiveScopeIsEligible() throws Exception {
        mvc.perform(get("/api/v1/person-reports/eligible-scopes").header("Authorization", token())
                .param("targetType", "USER").param("targetKey", String.valueOf(TARGET)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].scopeType").value("TEAM"))
            .andExpect(jsonPath("$.data.content[0].scopeId").value(String.valueOf(teamId)));
    }
    @Test @DisplayName("公開をやめた対象は空候補")
    void privateTargetIsNotEligible() throws Exception {
        new TransactionTemplate(txManager).executeWithoutResult(status ->
                em.createNativeQuery("UPDATE users SET public_profile_enabled = false WHERE id = :id").setParameter("id", TARGET).executeUpdate());
        mvc.perform(get("/api/v1/person-reports/eligible-scopes").header("Authorization", token())
                .param("targetType", "USER").param("targetKey", String.valueOf(TARGET)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").isEmpty());
    }
    @Test @DisplayName("同一対象と宛先の未対応通報を重複受付しない")
    void duplicateOpenReportConflicts() throws Exception {
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.data.reporterUserId").doesNotExist());
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isConflict());
    }

    private String token() { return token(ACTOR); }
    private String token(long user) { return "Bearer " + tokens.issueAccessToken(user, List.of("USER")); }

    @Test @DisplayName("管理者は一覧から通報者IDを受け取らず対象本人は件数から除外")
    void administratorCannotSeeReporterAndTargetCannotSeeOwnReport() throws Exception {
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isCreated());
        String url = "/api/v1/teams/" + teamId + "/person-reports";
        String response = mvc.perform(get(url).header("Authorization", token()))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(1))
            .andExpect(jsonPath("$.data.content[0].reporterUserId").doesNotExist())
            .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("reportedBy", "reporterId");
        mvc.perform(get(url).header("Authorization", token(TARGET)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test @DisplayName("対象管理者は自分の通報の詳細直リンクを読めない")
    void targetAdminCannotOpenOwnReport() throws Exception {
        String created = mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = mapper.readTree(created).path("data").path("id").asText();
        mvc.perform(get("/api/v1/teams/" + teamId + "/person-reports/" + id).header("Authorization", token(TARGET)))
            .andExpect(status().isNotFound());
    }
    @Test @DisplayName("受付前に対象が脱退すれば404")
    void membershipLostBeforeSubmission() throws Exception {
        new TransactionTemplate(txManager).executeWithoutResult(status ->
                em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :user AND scope_type = 'TEAM' AND scope_id = :team")
                    .setParameter("user", TARGET).setParameter("team", teamId).executeUpdate());
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token()).contentType(MediaType.APPLICATION_JSON).content(body()))
            .andExpect(status().isNotFound());
    }

    @Test @DisplayName("不存在の対象は空ページで候補を漏らさない")
    void missingTargetReturnsEmptyPage() throws Exception {
        mvc.perform(get("/api/v1/person-reports/eligible-scopes")
                .header("Authorization", token()).param("targetType", "USER")
                .param("targetKey", "987654321").param("page", "0").param("size", "20"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.content").isEmpty())
            .andExpect(jsonPath("$.data.totalElements").value(0));
    }

    @Test @DisplayName("存在しない対象への受付は404")
    void missingTargetCannotBeReported() throws Exception {
        mvc.perform(post("/api/v1/person-reports").header("Authorization", token())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"targetType\":\"USER\",\"targetKey\":\"987654321\",\"scopeType\":\"TEAM\",\"scopeId\":\"123\",\"reason\":\"HARASSMENT\"}"))
            .andExpect(status().isNotFound());
    }
}
