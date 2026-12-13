package com.mannschaft.app.admin.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.dto.UpdateFeatureFlagRequest;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 匿名で読める公開フラグ API {@code GET /api/v1/public/feature-flags} の契約テスト
 * （戦役 CMP-261201-2347 陣 A4-1 / 受け入れ条件 AC-1〜AC-3）。
 *
 * <p>フィクスチャ後始末: テストは {@code @Transactional} でロールバックされる。ロールバック対象外の
 * {@code featureFlags} / {@code featureFlagsPublicList} キャッシュは各テストの前後で必ずクリアする
 * （行を消したテストの false が他テストへ漏れないように）。閉鎖キーの行は全体リスナー
 * （{@code ExtendedScopeClosureTestExecutionListener}）が各テスト前に upsert する。</p>
 */
@AutoConfigureMockMvc
@Transactional
@DisplayName("匿名公開フラグ API 契約テスト（陣 A4-1）")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class PublicFeatureFlagControllerIT extends AbstractMySqlIntegrationTest {

    private static final String ENDPOINT = "/api/v1/public/feature-flags";
    private static final String CLOSURE_KEY = ExtendedScopeGate.CLOSURE_KEY;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FeatureFlagRepository featureFlagRepository;

    @Autowired
    private FeatureFlagService featureFlagService;

    @Autowired
    private CacheManager cacheManager;

    @BeforeEach
    void setUp() {
        clearFlagCaches();
    }

    @AfterEach
    void tearDown() {
        clearFlagCaches();
    }

    private void clearFlagCaches() {
        for (String name : List.of("featureFlagsPublicList", "featureFlags")) {
            if (cacheManager.getCache(name) != null) {
                cacheManager.getCache(name).clear();
            }
        }
    }

    private JsonNode data(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
    }

    private static UsernamePasswordAuthenticationToken auth(String userId, boolean pendingParentalConsent) {
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(userId, null, List.of());
        if (pendingParentalConsent) {
            token.setDetails(Map.of("ppc", true));
        }
        return token;
    }

    private void assertSingleClosureEntry(JsonNode data, boolean expectedEnabled) {
        assertThat(data.isArray()).isTrue();
        assertThat(data.size()).as("閉鎖キー 1 件だけ").isEqualTo(1);
        assertThat(data.get(0).get("flagKey").asText()).isEqualTo(CLOSURE_KEY);
        assertThat(data.get(0).get("enabled").asBoolean()).isEqualTo(expectedEnabled);
        assertThat(data.get(0).size()).as("flagKey/enabled の 2 キーのみ").isEqualTo(2);
    }

    // ── AC-1 ────────────────────────────────────────────────

    @Test
    @ExtendedScopeClosed
    @DisplayName("(AC-1) 未ログインで 200・閉鎖キーのみ・閉は false／他キーは含まない")
    void ac1_未ログイン閉() throws Exception {
        featureFlagRepository.save(FeatureFlagEntity.builder()
                .flagKey("FEATURE_SHIFT_ENABLED").isEnabled(true).description("他キー（漏洩したら失格）").build());
        clearFlagCaches();

        MvcResult result = mockMvc.perform(get(ENDPOINT)).andExpect(status().isOk()).andReturn();

        assertSingleClosureEntry(data(result), false);
        assertThat(result.getResponse().getContentAsString()).doesNotContain("FEATURE_SHIFT_ENABLED");
    }

    @Test
    @DisplayName("(AC-1) 未ログインで 200・開は true")
    void ac1_未ログイン開() throws Exception {
        MvcResult result = mockMvc.perform(get(ENDPOINT)).andExpect(status().isOk()).andReturn();

        assertSingleClosureEntry(data(result), true);
    }

    // ── AC-2 ────────────────────────────────────────────────

    @Test
    @DisplayName("(AC-2) 行が無いとき enabled:false を 1 件返す（fail-closed）")
    void ac2_行なしはfalse() throws Exception {
        featureFlagRepository.deleteAll();
        clearFlagCaches();

        MvcResult result = mockMvc.perform(get(ENDPOINT)).andExpect(status().isOk()).andReturn();

        assertSingleClosureEntry(data(result), false);
    }

    @Test
    @DisplayName("(AC-2) 管理更新で切り替えると直後の取得に反映される（evict）")
    void ac2_更新が直後に反映() throws Exception {
        // 全体リスナーが開で用意済み。1 回取得してキャッシュに載せる
        assertSingleClosureEntry(data(mockMvc.perform(get(ENDPOINT)).andReturn()), true);

        featureFlagService.updateFlag(CLOSURE_KEY, new UpdateFeatureFlagRequest(false, null), 1L);
        assertSingleClosureEntry(data(mockMvc.perform(get(ENDPOINT)).andReturn()), false);

        featureFlagService.updateFlag(CLOSURE_KEY, new UpdateFeatureFlagRequest(true, null), 1L);
        assertSingleClosureEntry(data(mockMvc.perform(get(ENDPOINT)).andReturn()), true);
    }

    // ── AC-3 ────────────────────────────────────────────────

    @Test
    @DisplayName("(AC-3) 未ログイン・一般・保護者同意待ち・他テナントのユーザーで同じ 200・同じ本文、Cache-Control: no-cache")
    void ac3_誰でも同じ本文() throws Exception {
        MvcResult anonymous = mockMvc.perform(get(ENDPOINT)).andExpect(status().isOk()).andReturn();
        String expected = anonymous.getResponse().getContentAsString();
        assertThat(anonymous.getResponse().getHeader("Cache-Control")).contains("no-cache");

        for (UsernamePasswordAuthenticationToken token : List.of(
                auth("1", false),           // 一般ユーザー
                auth("2", true),            // 保護者同意待ち
                auth("987654321", false))) { // 他テナント（所属無しの別ユーザー）
            // 本番は DispatcherServlet が "/" 配下のため servletPath にフルパスが入る（MockMvc は既定で空）
            MvcResult r = mockMvc.perform(get(ENDPOINT).servletPath(ENDPOINT).with(authentication(token)))
                    .andExpect(status().isOk()).andReturn();
            assertThat(r.getResponse().getContentAsString()).isEqualTo(expected);
            assertThat(r.getResponse().getHeader("Cache-Control")).contains("no-cache");
        }
    }

    @Test
    @DisplayName("(AC-3) POST は未ログインなら 401、ログイン済みなら 405")
    void ac3_POSTは401か405() throws Exception {
        mockMvc.perform(post(ENDPOINT)).andExpect(status().isUnauthorized());
        mockMvc.perform(post(ENDPOINT).with(authentication(auth("1", false))))
                .andExpect(status().isMethodNotAllowed());
    }
}
