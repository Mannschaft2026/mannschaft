package com.mannschaft.app.billing.campaign;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.billing.FeatureCatalogEntity;
import com.mannschaft.app.billing.FeatureCatalogRepository;
import com.mannschaft.app.billing.FeatureCategory;
import com.mannschaft.app.billing.PlanEntity;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeRepository;
import com.mannschaft.app.common.token.SecretTokenVault;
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
import jakarta.persistence.EntityManager;

import java.util.UUID;
import java.time.Instant;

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
    private static final String PROMOTION_FLAG = "FEATURE_PROMOTION_ENABLED";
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
    @Autowired private FeatureCatalogRepository featureCatalog;
    @Autowired private FeatureFlagRepository flags;
    @Autowired private CacheManager cacheManager;
    @Autowired private EntityManager entityManager;
    @Autowired private CampaignPurchaseRepository purchases;
    @Autowired private DiscountCampaignRepository campaigns;
    @Autowired private DiscountCampaignCodeRepository codes;
    @Autowired private SecretTokenVault vault;

    @BeforeEach
    void seedDraftPrerequisites() {
        if (!plans.existsById("FULL")) {
            plans.save(PlanEntity.builder().planKey("FULL").displayNameKey("test.full")
                    .descriptionKey("test.full.description").baseMonthlyPriceJpy(1_250).enabled(true).build());
        }
        setFlag(ExtendedScopeGate.CLOSURE_KEY, true);
        setFlag(PROMOTION_FLAG, true);
        evictFlag();
    }

    private void setFlag(String key, boolean enabled) {
        flags.findByFlagKey(key).ifPresentOrElse(
                flag -> flag.updateFlag(enabled, 1L),
                () -> flags.save(FeatureFlagEntity.builder()
                        .flagKey(key).isEnabled(enabled).build()));
    }

    @AfterEach
    void evictFlag() {
        Cache cache = cacheManager.getCache("featureFlags");
        if (cache != null) {
            cache.evict(ExtendedScopeGate.CLOSURE_KEY);
            cache.evict(PROMOTION_FLAG);
        }
    }

    @Test
    void disablingPromotionRejectsDraftCreation() throws Exception {
        setFlag(PROMOTION_FLAG, false);
        evictFlag();
        mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FEATURE_GATE_001"));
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
        UUID key = UUID.randomUUID();
        String created = mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("DRAFT"))
                .andExpect(jsonPath("$.data.discountBps").value(1))
                .andReturn().getResponse().getContentAsString();
        var campaign = json.readTree(created).path("data");
        String path = CAMPAIGNS + "/" + campaign.path("id").asText();
        mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(campaign.path("id").asText()));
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

    @Test
    void reusingCreateKeyWithDifferentTermsIsRejected() throws Exception {
        UUID key = UUID.randomUUID();
        mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isCreated());
        ObjectNode different = (ObjectNode) json.readTree(DRAFT);
        different.put("discountBps", 2_000);
        mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content(different.toString()))
                .andExpect(status().isConflict());
    }

    @Test
    void freeAddonCannotBeDiscounted() throws Exception {
        String key = "test.campaign.free-addon";
        featureCatalog.save(FeatureCatalogEntity.builder().featureKey(key).category(FeatureCategory.INTERNAL)
                .displayNameKey(key).descriptionKey(key).addonAvailable(true).addonPriceJpy(0).enabled(true).build());
        ObjectNode request = (ObjectNode) json.readTree(DRAFT);
        request.putArray("products").addObject().put("productKind", "ADDON").put("productKey", key);
        mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isBadRequest());
    }

    @Test
    void lifecycleRoutesRespectRolesAndBothFlags() throws Exception {
        String path = CAMPAIGNS + "/" + UUID.randomUUID();
        String body = lifecycleBody(0, UUID.randomUUID());
        for (String action : new String[]{"publish", "stop"}) {
            mvc.perform(post(path + "/" + action).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized());
            mvc.perform(post(path + "/" + action).with(user(SYSTEM_ADMIN_ID).roles("ADMIN")).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        }
        mvc.perform(get(path + "/usages")).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/usages").with(user(SYSTEM_ADMIN_ID).roles("ADMIN"))).andExpect(status().isForbidden());
        for (String flag : new String[]{PROMOTION_FLAG, ExtendedScopeGate.CLOSURE_KEY}) {
            setFlag(flag, false);
            evictFlag();
            for (String action : new String[]{"publish", "stop"}) {
                mvc.perform(post(path + "/" + action).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            }
            mvc.perform(get(path + "/usages").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN"))).andExpect(status().isForbidden());
            setFlag(flag, true);
            evictFlag();
        }
    }

    @Test
    void publicationFailsClosedAndPersistedPublicationAndStopReplay() throws Exception {
        var created = createDraft();
        String path = CAMPAIGNS + "/" + created.path("id").asText();
        long version = created.path("version").asLong();
        UUID publishKey = UUID.randomUUID();
        String publishBody = lifecycleBody(version, publishKey);
        mvc.perform(post(path + "/publish").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(publishBody))
                .andExpect(status().isServiceUnavailable());
        // 公開済みの購入経路を外部決済なしで再現し、API の再送と停止を実 DB で照合する。
        var campaign = campaigns.findById(UUID.fromString(created.path("id").asText())).orElseThrow();
        Instant publishedAt = Instant.now();
        var token = vault.issueBase64Url();
        codes.save(DiscountCampaignCodeEntity.builder().revisionId(campaign.getCurrentRevisionId())
                .codeHash(token.hash()).maskedCode("***TEST").publishKey(publishKey).publishActor(1L)
                .publishVersion(version).publishedAt(publishedAt).build());
        campaign.changeLifecycle("DRAFT", "PUBLISHED", 1L, publishedAt);
        entityManager.flush();
        entityManager.clear();
        mvc.perform(post(path + "/publish").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(publishBody))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.code").doesNotExist())
                .andExpect(jsonPath("$.data.maskedCode").value("***TEST"));
        mvc.perform(post(path + "/publish").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(lifecycleBody(version, UUID.randomUUID())))
                .andExpect(status().isConflict());
        long publishedVersion = json.readTree(mvc.perform(get(path).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).path("data").path("version").asLong();
        String stopBody = lifecycleBody(publishedVersion, UUID.randomUUID());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(path + "/stop").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                            .contentType(MediaType.APPLICATION_JSON).content(stopBody))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("STOPPED"));
            entityManager.flush();
            entityManager.clear();
        }
        mvc.perform(post(path + "/stop").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(lifecycleBody(publishedVersion, UUID.randomUUID())))
                .andExpect(status().isConflict());
    }

    @Test
    void usagesRejectsBadCursorAndReportsEmptyPage() throws Exception {
        var draft = createDraft();
        String path = CAMPAIGNS + "/" + draft.path("id").asText() + "/usages";
        mvc.perform(get(path).param("limit", "1").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(0))
                .andExpect(jsonPath("$.meta.hasNext").value(false)).andExpect(jsonPath("$.meta.limit").value(1));
        mvc.perform(get(path).param("cursor", "bad").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path).param("limit", "0").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isBadRequest());
        UUID campaignId = UUID.fromString(draft.path("id").asText());
        UUID revisionId = campaigns.findById(campaignId).orElseThrow().getCurrentRevisionId();
        Instant now = Instant.now();
        for (int i = 0; i < 2; i++) {
            purchases.save(CampaignPurchaseEntity.builder().campaignId(campaignId).revisionId(revisionId)
                    .quoteId(UUID.randomUUID()).actorId(1L).scopeKind("USER").scopeId(1L)
                    .productKind("PLAN").productKey("FULL").status("QUOTED").quoteSnapshot("{}")
                    .currency("JPY").expectedAmount(100).payBefore(now.plusSeconds(600))
                    .operationKey(UUID.randomUUID().toString()).createdAt(now).updatedAt(now).build());
        }
        entityManager.flush();
        String first = mvc.perform(get(path).param("limit", "1").with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.meta.hasNext").value(true)).andReturn().getResponse().getContentAsString();
        String cursor = json.readTree(first).path("meta").path("nextCursor").asText();
        mvc.perform(get(path).param("limit", "1").param("cursor", cursor)
                        .with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.meta.hasNext").value(false));
    }

    @Test
    void codeHashIsStoredAsBytesAndFoundThroughJpa() throws Exception {
        var draft = createDraft();
        UUID campaignId = UUID.fromString(draft.path("id").asText());
        UUID revisionId = campaigns.findById(campaignId).orElseThrow().getCurrentRevisionId();
        String hash = "a".repeat(64);
        codes.save(DiscountCampaignCodeEntity.builder().revisionId(revisionId).codeHash(hash)
                .maskedCode("***aaaa").publishKey(UUID.randomUUID()).publishActor(1L)
                .publishVersion(0L).publishedAt(Instant.now()).build());
        entityManager.flush();
        entityManager.clear();
        org.junit.jupiter.api.Assertions.assertEquals(hash, codes.findByCodeHash(hash).orElseThrow().getCodeHash());
        org.junit.jupiter.api.Assertions.assertTrue(codes.findByCodeHash("b".repeat(64)).isEmpty());
        byte[] stored = (byte[]) entityManager.createNativeQuery(
                "SELECT code_hash FROM discount_campaign_codes WHERE revision_id = :revision")
                .setParameter("revision", revisionId).getSingleResult();
        org.junit.jupiter.api.Assertions.assertArrayEquals(hash.getBytes(java.nio.charset.StandardCharsets.US_ASCII), stored);
    }

    private com.fasterxml.jackson.databind.JsonNode createDraft() throws Exception {
        return json.readTree(mvc.perform(post(CAMPAIGNS).with(user(SYSTEM_ADMIN_ID).roles("SYSTEM_ADMIN")).with(csrf())
                        .header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(DRAFT))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString()).path("data");
    }

    private String lifecycleBody(long version, UUID key) {
        return json.createObjectNode().put("expectedVersion", version).put("idempotencyKey", key.toString()).toString();
    }
}
