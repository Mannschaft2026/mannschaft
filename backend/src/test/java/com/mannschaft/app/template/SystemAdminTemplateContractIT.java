package com.mannschaft.app.template;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.TeamTemplateEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.TeamTemplateRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * SYSTEM_ADMIN テンプレート管理 API の契約テスト（CMP-261224-1648）。
 * 認可はセキュリティフィルタを有効にしたまま確かめる。
 */
@AutoConfigureMockMvc
@WithMockUser(username = "1", roles = "SYSTEM_ADMIN")
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("SYSTEM_ADMIN テンプレート管理 API 契約テスト")
class SystemAdminTemplateContractIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/system-admin/templates";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TeamTemplateRepository teamTemplateRepository;
    @Autowired
    private ModuleDefinitionRepository moduleDefinitionRepository;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private Long moduleA;
    private Long moduleB;

    @BeforeEach
    void setUp() {
        moduleA = module("a", 901);
        moduleB = module("b", 902);
    }

    private Long module(String key, int number) {
        return moduleDefinitionRepository.save(ModuleDefinitionEntity.builder()
                .name("TMPL 契約 " + key)
                .slug("tmpl-contract-" + key + "-" + System.nanoTime())
                .moduleType(ModuleDefinitionEntity.ModuleType.OPTIONAL)
                .moduleNumber(number)
                .requiresPaidPlan(false)
                .isActive(true)
                .build()).getId();
    }

    private ResultActions create(Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions update(long id, Map<String, Object> body) throws Exception {
        return mockMvc.perform(patch(BASE + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private long createdId(Map<String, Object> body) throws Exception {
        String json = create(body).andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(json).get("data").get("id").asLong();
    }

    private JsonNode list() throws Exception {
        String json = mockMvc.perform(get(BASE)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(json).get("data");
    }

    private JsonNode find(long id) throws Exception {
        for (JsonNode node : list()) {
            if (node.get("id").asLong() == id) {
                return node;
            }
        }
        return null;
    }

    private void flushAndClear() {
        entityManager.flush();
        entityManager.clear();
    }

    @Test
    @DisplayName("一覧は無効なテンプレートもモジュール込みで返し、論理削除済みは返さない")
    void 一覧() throws Exception {
        long active = createdId(Map.of("name", "有効", "slug", "it-active", "moduleIds", List.of(moduleA, moduleB)));
        long inactive = createdId(Map.of("name", "無効", "slug", "it-inactive"));
        long deleted = createdId(Map.of("name", "削除", "slug", "it-deleted"));
        update(inactive, Map.of("isActive", false)).andExpect(status().isOk());
        mockMvc.perform(delete(BASE + "/{id}", deleted)).andExpect(status().isNoContent());
        flushAndClear();

        assertThat(find(active).get("modules")).extracting(m -> m.get("id").asLong())
                .containsExactly(moduleA, moduleB);
        assertThat(find(active).get("slug").asText()).isEqualTo("it-active");
        assertThat(find(inactive).get("isActive").asBoolean()).isFalse();
        assertThat(find(inactive).get("modules")).isEmpty();
        assertThat(find(deleted)).isNull();
    }

    @Test
    @DisplayName("テンプレートが0件なら空配列を返す")
    void 空一覧() throws Exception {
        entityManager.createNativeQuery("UPDATE team_templates SET deleted_at = NOW() WHERE deleted_at IS NULL")
                .executeUpdate();
        JsonNode data = list();
        assertThat(data.isArray()).isTrue();
        assertThat(data).isEmpty();
    }

    @Test
    @DisplayName("一覧の SQL 本数はテンプレート数に比例しない")
    void 一覧はNプラス1を起こさない() throws Exception {
        createdId(Map.of("name", "n1", "slug", "it-n1", "moduleIds", List.of(moduleA)));
        long before = countListStatements();
        for (int i = 2; i <= 5; i++) {
            createdId(Map.of("name", "n" + i, "slug", "it-n" + i, "moduleIds", List.of(moduleA, moduleB)));
        }
        assertThat(countListStatements()).isEqualTo(before);
    }

    private long countListStatements() throws Exception {
        flushAndClear();
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean enabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            list();
            return stats.getPrepareStatementCount();
        } finally {
            stats.setStatisticsEnabled(enabled);
        }
    }

    @Test
    @WithMockUser(username = "1", roles = "USER")
    @DisplayName("SYSTEM_ADMIN 以外は一覧も作成も 403")
    void 権限なし() throws Exception {
        mockMvc.perform(get(BASE)).andExpect(status().isForbidden());
        create(Map.of("name", "x", "slug", "it-forbidden")).andExpect(status().isForbidden());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("未認証は 401")
    void 未認証() throws Exception {
        mockMvc.perform(get(BASE)).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("slug 重複は 409（論理削除済みの slug の再利用も同じ）")
    void slug重複() throws Exception {
        long id = createdId(Map.of("name", "元", "slug", "it-dup"));
        create(Map.of("name", "重複", "slug", "it-dup")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TMPL_007"));
        mockMvc.perform(delete(BASE + "/{id}", id)).andExpect(status().isNoContent());
        flushAndClear();
        create(Map.of("name", "再利用", "slug", "it-dup")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TMPL_007"));
    }

    @Test
    @DisplayName("同時作成で現れる UNIQUE 違反の例外は制約名を含む")
    void 一意制約名() {
        teamTemplateRepository.saveAndFlush(TeamTemplateEntity.builder()
                .name("y").slug("it-uq").isActive(true).build());
        assertThatThrownBy(() -> teamTemplateRepository.saveAndFlush(TeamTemplateEntity.builder()
                .name("x").slug("it-uq").isActive(true).build()))
                .hasStackTraceContaining("uq_team_templates_slug");
    }

    @Test
    @DisplayName("作成の入力検証: 必須・形式・列幅の違反は 400")
    void 作成の検証() throws Exception {
        create(Map.of("name", "x")).andExpect(status().isBadRequest());
        create(Map.of("slug", "it-v0")).andExpect(status().isBadRequest());
        create(Map.of("name", "\u3000", "slug", "it-v4")).andExpect(status().isBadRequest());
        create(Map.of("name", "x", "slug", "Bad Slug")).andExpect(status().isBadRequest());
        create(Map.of("name", "x", "slug", "a".repeat(51))).andExpect(status().isBadRequest());
        create(Map.of("name", "a".repeat(101), "slug", "it-v1")).andExpect(status().isBadRequest());
        create(Map.of("name", "x", "slug", "it-v2", "description", "a".repeat(501)))
                .andExpect(status().isBadRequest());
        create(Map.of("name", "x", "slug", "it-v3", "category", "a".repeat(51)))
                .andExpect(status().isBadRequest());
        create(Map.of("name", "a".repeat(100), "slug", "a".repeat(50))).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("更新の入力検証: 空文字の name と列幅超過は 400")
    void 更新の検証() throws Exception {
        long id = createdId(Map.of("name", "元の名前", "slug", "it-patch"));
        update(id, Map.of("name", "")).andExpect(status().isBadRequest());
        update(id, Map.of("name", "   ")).andExpect(status().isBadRequest());
        update(id, Map.of("name", "\u3000")).andExpect(status().isBadRequest());
        update(id, Map.of("name", "a".repeat(101))).andExpect(status().isBadRequest());
        update(id, Map.of("description", "a".repeat(501))).andExpect(status().isBadRequest());
        update(id, Map.of("category", "a".repeat(51))).andExpect(status().isBadRequest());
        assertThat(find(id).get("name").asText()).isEqualTo("元の名前");
    }

    @Test
    @DisplayName("存在しないモジュールIDは 404（TMPL_002）で、何も保存しない")
    void 不明なモジュール() throws Exception {
        create(Map.of("name", "x", "slug", "it-nomodule", "moduleIds", List.of(moduleA, 999_999_999L)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("TMPL_002"));
        flushAndClear();
        assertThat(teamTemplateRepository.findBySlug("it-nomodule")).isEmpty();

        long id = createdId(Map.of("name", "元", "slug", "it-keep", "moduleIds", List.of(moduleA)));
        update(id, Map.of("name", "変更", "moduleIds", List.of(999_999_999L))).andExpect(status().isNotFound());
        flushAndClear();
        assertThat(find(id).get("name").asText()).isEqualTo("元");
        assertThat(find(id).get("modules")).hasSize(1);
    }

    @Test
    @DisplayName("重複したモジュールIDと、変更のないモジュール構成の再送で壊れない")
    void モジュールの重複と再送() throws Exception {
        long id = createdId(Map.of("name", "x", "slug", "it-resend", "moduleIds", List.of(moduleA, moduleA)));
        flushAndClear();
        update(id, Map.of("moduleIds", List.of(moduleA, moduleB, moduleB))).andExpect(status().isOk());
        flushAndClear();
        assertThat(find(id).get("modules")).extracting(m -> m.get("id").asLong())
                .containsExactly(moduleA, moduleB);
    }
}
