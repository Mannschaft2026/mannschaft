package com.mannschaft.app.billing.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.billing.PlanEntity;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 割引キャンペーンの運営下書きを実認可・実 MySQL に対して検証する。 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class DiscountCampaignAdminApiIT extends AbstractMySqlIntegrationTest {
    private static final String CAMPAIGNS = "/api/v1/system-admin/discount-campaigns";
    private static final String SYSTEM_ADMIN_ID = "1";
    private static final String DRAFT = """
            {
              "name": "予約の新規加入割引",
              "products": [{"productKind": "PLAN", "productKey": "FULL"}],
              "scopeKinds": ["TEAM", "ORG"],
              "startsAt": "2028-02-01T00:00:00Z",
              "endsAt": "2028-03-01T00:00:00Z",
              "discountBps": 1,
              "duration": "FIRST_INVOICE"
            }
            """;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private PlanRepository plans;
    @Autowired private FeatureFlagRepository flags;
    @Autowired private CacheManager cacheManager;

    @BeforeEach
    void seedDraftPrerequisites() {
        if (!plans.existsById("FULL")) {
            plans.save(PlanEntity.builder().planKey("FULL").displayNameKey("test.full")
                    .descriptionKey("test.full.description").baseMonthlyPriceJpy(1_250).enabled(true).build());
        }
        flags.findByFlagKey(ExtendedScopeGate.CLOSURE_KEY).ifPresentOrElse(
                flag -> flag.updateFlag(true, 1L),
                () -> flags.save(FeatureFlagEntity.builder()
                        .flagKey(ExtendedScopeGate.CLOSURE_KEY).isEnabled(true).build()));
        evictFlag();
    }

    @AfterEach
    void evictFlag() {
        Cache cache = cacheManager.getCache("featureFlags");
        if (cache != null) {
            cache.evict(ExtendedScopeGate.CLOSURE_KEY);
        }
    }

    @Test
    void onlySystemAdminsCanListCampaigns() throws Exception {
        mvc.perform(get(CAMPAIGNS)).andExpect(status().isUnauthorized());
        mvc.perform(get(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("ADMIN")))
                .andExpect(status().isForbidden());
        mvc.perform(get(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray());
    }

    @Test
    void createAndUpdateDraftRejectsStaleVersion() throws Exception {
        String created = mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.discountBps").value(1))
                .andReturn().getResponse().getContentAsString();
        var campaign = json.readTree(created).path("data");
        String path = CAMPAIGNS + "/" + campaign.path("id").asText();
        ObjectNode update = (ObjectNode) json.readTree(DRAFT);
        update.put("expectedVersion", campaign.path("version").asLong())
                .put("discountBps", 2_000);

        mvc.perform(put(path).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(update.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.discountBps").value(2_000));
        mvc.perform(put(path).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(update.toString()))
                .andExpect(status().isConflict());
        mvc.perform(get(path).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.products[0].productKey").value("FULL"))
                .andExpect(jsonPath("$.data.scopeKinds").isArray())
                .andExpect(jsonPath("$.data.scopeKinds.length()").value(2))
                .andExpect(jsonPath("$.data.discountBps").value(2_000));
    }
}
