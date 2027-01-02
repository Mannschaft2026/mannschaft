package com.mannschaft.app.bulletin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.bulletin.entity.BulletinCategoryEntity;
import com.mannschaft.app.bulletin.entity.BulletinReactionEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinCategoryRepository;
import com.mannschaft.app.bulletin.repository.BulletinReactionRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261209-1521: 掲示板リアクションの一覧・集計・削除は、不正な {@code targetType} を 400 {@code COMMON_001} にする
 * （500 にしない）。正しい値の認可は従来どおり（権限あり・権限なし・他テナント）。
 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261209-1521 リアクションの不正な targetType は 400")
class BulletinReactionInvalidTargetTypeIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/bulletin/reactions";
    private static final String EMOJI = "👍";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private BulletinCategoryRepository categoryRepository;
    @Autowired private BulletinThreadRepository threadRepository;
    @Autowired private BulletinReactionRepository reactionRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private ScopeContentFixture fixture;
    private Long threadId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(t -> {
            fixture = ScopeContentFixture.create(em);
            Long categoryId = categoryRepository.save(BulletinCategoryEntity.builder()
                    .scopeType(ScopeType.TEAM).scopeId(fixture.teamId).name("1521").displayOrder(0)
                    .color("#3B82F6").postMinRole("MEMBER").createdBy(fixture.user(Actor.ADMIN)).build()).getId();
            threadId = threadRepository.save(BulletinThreadEntity.builder()
                    .categoryId(categoryId).scopeType(ScopeType.TEAM).scopeId(fixture.teamId)
                    .authorId(fixture.user(Actor.MEMBER)).title("1521").body("本文").priority(Priority.INFO)
                    .readTrackingMode(ReadTrackingMode.INDIVIDUAL).isArchived(false).build()).getId();
            reactionRepository.save(BulletinReactionEntity.builder().targetType(TargetType.THREAD)
                    .targetId(threadId).userId(fixture.user(Actor.MEMBER)).emoji(EMOJI).build());
        });
    }

    @AfterEach
    void tearDown() {
        if (fixture == null) {
            return;
        }
        tx.executeWithoutResult(t -> {
            em.createNativeQuery("DELETE FROM bulletin_reactions WHERE target_type = 'THREAD' AND target_id = :id")
                    .setParameter("id", threadId).executeUpdate();
            em.createNativeQuery("DELETE FROM bulletin_threads WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            em.createNativeQuery("DELETE FROM bulletin_categories WHERE scope_type = 'TEAM' AND scope_id = :id")
                    .setParameter("id", fixture.teamId).executeUpdate();
            fixture.delete(em);
        });
    }

    @Test
    @DisplayName("一覧・集計・削除は、未定義の targetType（空・小文字を含む）をどの主体にも 400 COMMON_001 で返す")
    void 不正な種別は400() throws Exception {
        for (String invalid : List.of("BOGUS", "thread", "")) {
            for (Actor actor : List.of(Actor.MEMBER, Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
                for (MockHttpServletRequestBuilder request : List.of(
                        get(BASE), get(BASE + "/summary"), delete(BASE).param("emoji", EMOJI))) {
                    MvcResult result = perform(actor, request, invalid);
                    assertThat(result.getResponse().getStatus()).as("%s %s", actor, invalid).isEqualTo(400);
                    assertThat(code(result)).isEqualTo("COMMON_001");
                }
            }
        }
        assertThat(reactionRepository.findByTargetTypeAndTargetId(TargetType.THREAD, threadId)).hasSize(1);
    }

    @Test
    @DisplayName("正しい targetType は、メンバーは成功し、部外者・他テナントは 403 COMMON_002 で行も消えない")
    void 正しい種別の認可は従来どおり() throws Exception {
        for (Actor actor : List.of(Actor.OUTSIDER, Actor.OTHER_TEAM_MEMBER)) {
            for (MockHttpServletRequestBuilder request : List.of(
                    get(BASE), get(BASE + "/summary"), delete(BASE).param("emoji", EMOJI))) {
                MvcResult result = perform(actor, request, "THREAD");
                assertThat(result.getResponse().getStatus()).as("%s", actor).isEqualTo(403);
                assertThat(code(result)).isEqualTo("COMMON_002");
            }
        }
        assertThat(reactionRepository.findByTargetTypeAndTargetId(TargetType.THREAD, threadId)).hasSize(1);

        assertThat(perform(Actor.MEMBER, get(BASE), "THREAD").getResponse().getStatus()).isEqualTo(200);
        assertThat(perform(Actor.MEMBER, get(BASE + "/summary"), "THREAD").getResponse().getStatus())
                .isEqualTo(200);
        assertThat(perform(Actor.MEMBER, delete(BASE).param("emoji", EMOJI), "THREAD").getResponse().getStatus())
                .isEqualTo(204);
        assertThat(reactionRepository.findByTargetTypeAndTargetId(TargetType.THREAD, threadId)).isEmpty();
    }

    private MvcResult perform(Actor actor, MockHttpServletRequestBuilder request, String targetType)
            throws Exception {
        return mvc.perform(request.param("targetType", targetType).param("targetId", String.valueOf(threadId))
                .with(user(String.valueOf(fixture.user(actor))))).andReturn();
    }

    private String code(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error").path("code").asText();
    }
}
