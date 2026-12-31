package com.mannschaft.app.activity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.activity.entity.ActivityTemplateEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261209-1521: 活動記録の一覧・作成・下書き作成は、不正な {@code scope_type} を 400 {@code COMMON_001} にする
 * （500 にしない）。正しい値の認可は従来どおり（権限あり・権限なし・他テナント）。
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261209-1521 活動記録の不正な scope_type は 400")
class ActivityInvalidScopeTypeIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/activities";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    private Long templateId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(t -> {
            fixture = ScopeContentFixture.create(em);
            ActivityTemplateEntity template = ActivityTemplateEntity.builder().scopeType(ActivityScopeType.TEAM)
                    .scopeId(fixture.teamId).name("1521").createdBy(fixture.user(Actor.ADMIN)).build();
            em.persist(template);
            em.flush();
            templateId = template.getId();
        });
    }

    @AfterEach
    void tearDown() {
        if (fixture == null) {
            return;
        }
        tx.executeWithoutResult(t -> {
            for (String table : new String[]{"activity_results", "activity_templates"}) {
                em.createNativeQuery("DELETE FROM " + table + " WHERE scope_type = 'TEAM' AND scope_id = :id")
                        .setParameter("id", fixture.teamId).executeUpdate();
            }
            fixture.delete(em);
        });
    }

    @Test
    @DisplayName("一覧・作成・下書き作成は、未定義の scope_type（空・小文字を含む）をどの主体にも 400 COMMON_001 で返し、何も作らない")
    void 不正な種別は400() throws Exception {
        for (String invalid : List.of("BOGUS", "team", "")) {
            for (Actor actor : List.of(Actor.MEMBER, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
                for (MockHttpServletRequestBuilder request : List.of(get(BASE), create(), draft())) {
                    MvcResult result = perform(actor, request, invalid);
                    assertThat(result.getResponse().getStatus()).as("%s %s", actor, invalid).isEqualTo(400);
                    assertThat(code(result)).isEqualTo("COMMON_001");
                }
            }
        }
        assertThat(recordCount()).isZero();
    }

    @Test
    @DisplayName("正しい scope_type は、メンバーは成功し、部外者・他テナントは 403 COMMON_002 で何も作らない")
    void 正しい種別の認可は従来どおり() throws Exception {
        for (Actor actor : List.of(Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            for (MockHttpServletRequestBuilder request : List.of(get(BASE), create(), draft())) {
                MvcResult result = perform(actor, request, "TEAM");
                assertThat(result.getResponse().getStatus()).as("%s", actor).isEqualTo(403);
                assertThat(code(result)).isEqualTo("COMMON_002");
            }
        }
        assertThat(recordCount()).isZero();

        assertThat(perform(Actor.MEMBER, get(BASE), "TEAM").getResponse().getStatus()).isEqualTo(200);
        assertThat(perform(Actor.MEMBER, create(), "TEAM").getResponse().getStatus()).isEqualTo(201);
        assertThat(perform(Actor.MEMBER, draft(), "TEAM").getResponse().getStatus()).isEqualTo(201);
        assertThat(recordCount()).isEqualTo(2);
    }

    private MockHttpServletRequestBuilder create() {
        return post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateId\":" + templateId + ",\"title\":\"1521\",\"activityDate\":\"2026-03-01\"}");
    }

    private MockHttpServletRequestBuilder draft() {
        return post(BASE + "/draft").contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"1521\",\"activityDate\":\"2026-03-01\"}");
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder request, String scopeType)
            throws Exception {
        return mvc.perform(request.param("scope_type", scopeType).param("scope_id", String.valueOf(fixture.teamId))
                .with(user(String.valueOf(fixture.user(actor))))).andReturn();
    }

    private long recordCount() {
        return tx.execute(t -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM activity_results WHERE scope_type = 'TEAM' AND scope_id = :id")
                .setParameter("id", fixture.teamId).getSingleResult()).longValue());
    }

    private String code(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error").path("code").asText();
    }
}
