package com.mannschaft.app.publicview.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261124-0159 PR-Z3: 公開 slug 解決 API（{@code PublicSlugResolveController}）の契約テスト（F00 §20.5.3・対象外の根拠）。
 *
 * <p>組織・チームとも未ログインで呼べ、応答は {@code status} と {@code canonicalSlug} の 2 キー以外を返さない
 * （名称など実データを含めない）。slug の実在は非機密として対象外（2026-08-04 確定）。実 Security フィルタ・実 MySQL。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261124-0159 PR-Z3 公開 slug 解決の契約")
class PublicSlugResolveContractIT extends AbstractMySqlIntegrationTest {

    private static final String ORG_PATH = "/api/v1/public/organizations/slug-resolve";
    private static final String TEAM_PATH = "/api/v1/public/teams/slug-resolve";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private String orgName;
    private String orgSlug;
    private String teamName;
    private String teamSlug;

    @BeforeEach
    void setUp() {
        nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        orgName = "解決組織" + nonce;
        orgSlug = "res-org-" + nonce;
        teamName = "解決チーム" + nonce;
        teamSlug = "res-team-" + nonce;
        TeamOrgFixtureHelper.insertOrganization(em, orgName, orgSlug);
        TeamOrgFixtureHelper.insertTeam(em, teamName, teamSlug);
        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("組織: 現行 slug は CURRENT・不在は NOT_FOUND。キーは status と canonicalSlug に限り、組織名を返さない（未ログイン）")
    void 組織のslug解決() throws Exception {
        assertContract(ORG_PATH, orgSlug, "CURRENT", orgName);
        assertContract(ORG_PATH, "absent-" + orgSlug, "NOT_FOUND", orgName);
    }

    @Test
    @DisplayName("チーム: 現行 slug は CURRENT・不在は NOT_FOUND。キーは status と canonicalSlug に限り、チーム名を返さない（未ログイン）")
    void チームのslug解決() throws Exception {
        assertContract(TEAM_PATH, teamSlug, "CURRENT", teamName);
        assertContract(TEAM_PATH, "absent-" + teamSlug, "NOT_FOUND", teamName);
    }

    private void assertContract(String path, String slug, String expectedStatus, String mustNotLeak) throws Exception {
        var result = mockMvc.perform(get(path).param("slug", slug)).andReturn();
        assertThat(result.getResponse().getStatus()).as("%s %s", path, slug).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode json = objectMapper.readTree(body);
        List<String> keys = new ArrayList<>();
        json.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).as("%s キー", path).isNotEmpty().isSubsetOf("status", "canonicalSlug");
        assertThat(json.path("status").asText()).as("%s %s", path, slug).isEqualTo(expectedStatus);
        assertThat(body).doesNotContain(mustNotLeak);
    }
}
