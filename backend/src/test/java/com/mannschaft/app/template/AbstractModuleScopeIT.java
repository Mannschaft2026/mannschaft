package com.mannschaft.app.template;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.ModuleLevelAvailabilityEntity;
import com.mannschaft.app.template.entity.ModuleRecommendationEntity;
import com.mannschaft.app.template.entity.OrganizationEnabledModuleEntity;
import com.mannschaft.app.template.entity.TeamEnabledModuleEntity;
import com.mannschaft.app.template.entity.TeamTemplateEntity;
import com.mannschaft.app.template.entity.TemplateModuleEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.ModuleLevelAvailabilityRepository;
import com.mannschaft.app.template.repository.ModuleRecommendationRepository;
import com.mannschaft.app.template.repository.OrganizationEnabledModuleRepository;
import com.mannschaft.app.template.repository.TeamEnabledModuleRepository;
import com.mannschaft.app.template.repository.TeamTemplateRepository;
import com.mannschaft.app.template.repository.TemplateModuleRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

/**
 * 陣 A4-7 T1（モジュールの閉鎖）の IT が共有する準備と補助。
 *
 * <p>テストの既定は開放（全体リスナー）。閉鎖は {@link ExtendedScopeClosed} 札か、テストの途中で {@link #setOpen(boolean)} で作る。
 * test プロファイルは Flyway を流さないので、使うモジュール定義は自分で置く（slug は分類表 {@link ModuleExtendedScope} の実在の名前を使う）。
 * 構成キーを増やさないため、注釈・{@code @MockitoBean} は足さない（{@code AbstractPermissionScopeIT} と同じ構成）。</p>
 */
public abstract class AbstractModuleScopeIT extends AbstractMySqlIntegrationTest {

    /** モジュール・テンプレートの 7 つのキャッシュ（陣立て書 AC-4）。 */
    protected static final List<String> MODULE_CACHES = List.of(
            "moduleCatalog", "moduleDetail", "teamModules", "orgModules", com.mannschaft.app.template.service.TemplateService.TEMPLATE_CATALOG_CACHE, "templateDetail", "templateModules");

    @Autowired
    protected MockMvc mockMvc;
    @Autowired
    protected FeatureFlagRepository featureFlagRepository;
    @Autowired
    protected CacheManager cacheManager;
    @Autowired
    protected ModuleDefinitionRepository moduleDefinitionRepository;
    @Autowired
    protected TeamEnabledModuleRepository teamEnabledModuleRepository;
    @Autowired
    protected OrganizationEnabledModuleRepository organizationEnabledModuleRepository;
    @Autowired
    protected TeamTemplateRepository teamTemplateRepository;
    @Autowired
    protected TemplateModuleRepository templateModuleRepository;
    @Autowired
    protected ModuleLevelAvailabilityRepository moduleLevelAvailabilityRepository;
    @Autowired
    protected ModuleRecommendationRepository moduleRecommendationRepository;
    @PersistenceContext
    protected EntityManager em;

    // ── 開閉・キャッシュ ──

    /** テストの途中で開閉を切り替える（閉鎖キーの行を書き、featureFlags キャッシュを落とす）。 */
    protected void setOpen(boolean open) {
        FeatureFlagEntity flag = featureFlagRepository.findByFlagKey(ExtendedScopeClosed.CLOSURE_KEY).orElseThrow();
        flag.updateFlag(open, null);
        featureFlagRepository.saveAndFlush(flag);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    /** モジュール・テンプレートの 7 つのキャッシュを空にする（ほかの試験の結果を持ち込まない）。 */
    protected void clearModuleCaches() {
        for (String name : MODULE_CACHES) {
            Cache cache = cacheManager.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        }
    }

    // ── 準備 ──

    protected Long team(String slug) {
        return TeamOrgFixtureHelper.insertTeam(em, "A47T1 " + slug, slug);
    }

    protected Long organization(String slug) {
        return TeamOrgFixtureHelper.insertOrganization(em, "A47T1 " + slug, slug);
    }

    protected Long user(long id) {
        MembershipTestHelper.insertActiveUser(em, id);
        return id;
    }

    /** スコープの ADMIN（在籍＋user_roles）。 */
    protected Long admin(long id, ScopeType scopeType, Long scopeId) {
        user(id);
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        return adminRoleOnly(id, scopeType, scopeId);
    }

    /** 在籍していない ADMIN（user_roles だけ。在籍を失ってロールだけが残った元管理者の再現）。 */
    protected Long adminRoleOnly(long id, ScopeType scopeType, Long scopeId) {
        if (((Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id = :id").setParameter("id", id)
                .getSingleResult()).longValue() == 0) {
            user(id);
        }
        MembershipTestHelper.insertUserRole(em, id, "ADMIN",
                scopeType == ScopeType.TEAM ? scopeId : null, scopeType == ScopeType.ORGANIZATION ? scopeId : null);
        return id;
    }

    /** スコープの DEPUTY_ADMIN（在籍＋user_roles）。 */
    protected Long deputy(long id, ScopeType scopeType, Long scopeId) {
        user(id);
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, "DEPUTY_ADMIN",
                scopeType == ScopeType.TEAM ? scopeId : null, scopeType == ScopeType.ORGANIZATION ? scopeId : null);
        return id;
    }

    /** スコープの一般メンバー（在籍だけ）。 */
    protected Long member(long id, ScopeType scopeType, Long scopeId) {
        user(id);
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        return id;
    }

    protected Long optionalModule(String slug, int number) {
        return module(slug, ModuleDefinitionEntity.ModuleType.OPTIONAL, number, false, 14);
    }

    protected Long defaultModule(String slug, int number) {
        return module(slug, ModuleDefinitionEntity.ModuleType.DEFAULT, number, false, 0);
    }

    protected Long module(String slug, ModuleDefinitionEntity.ModuleType type, int number, boolean paid, Integer trialDays) {
        return moduleDefinitionRepository.save(ModuleDefinitionEntity.builder()
                .name("A47T1 " + slug)
                .slug(slug)
                .moduleType(type)
                .moduleNumber(number)
                .requiresPaidPlan(paid)
                .trialDays(trialDays)
                .isActive(true)
                .build()).getId();
    }

    protected void levelUnavailable(Long moduleId, ModuleLevelAvailabilityEntity.Level level) {
        moduleLevelAvailabilityRepository.save(ModuleLevelAvailabilityEntity.builder()
                .moduleId(moduleId).level(level).isAvailable(false).build());
    }

    protected void recommend(Long moduleId, Long recommendedModuleId) {
        moduleRecommendationRepository.save(ModuleRecommendationEntity.builder()
                .moduleId(moduleId).recommendedModuleId(recommendedModuleId).sortOrder(1)
                .createdAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5)).build());
    }

    protected void enableForTeam(Long teamId, Long moduleId) {
        teamEnabledModuleRepository.save(TeamEnabledModuleEntity.builder()
                .teamId(teamId).moduleId(moduleId).isEnabled(true)
                .enabledAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5)).trialUsed(false).build());
    }

    protected void enableForOrganization(Long orgId, Long moduleId) {
        organizationEnabledModuleRepository.save(OrganizationEnabledModuleEntity.builder()
                .organizationId(orgId).moduleId(moduleId).isEnabled(true)
                .enabledAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5)).build());
    }

    protected Long template(String slug, Long... moduleIds) {
        Long templateId = teamTemplateRepository.save(TeamTemplateEntity.builder()
                .name("A47T1 " + slug).slug(slug).category("SPORTS").isActive(true).build()).getId();
        for (Long moduleId : moduleIds) {
            templateModuleRepository.save(TemplateModuleEntity.builder()
                    .templateId(templateId).moduleId(moduleId)
                    .createdAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5)).build());
        }
        return templateId;
    }

    protected void flushAndClear() {
        em.flush();
        em.clear();
    }

    // ── 照会 ──

    /** チームのモジュール有効化行（moduleId → "有効/有効化日時/無効化日時"）。行の不変を見るための指紋。 */
    protected Map<Long, String> teamRows(Long teamId) {
        Map<Long, String> rows = new TreeMap<>();
        teamEnabledModuleRepository.findByTeamId(teamId).forEach(r ->
                rows.put(r.getModuleId(), r.getIsEnabled() + "/" + r.getEnabledAt() + "/" + r.getDisabledAt()));
        return rows;
    }

    /** 組織のモジュール有効化行（moduleId → "有効/有効化日時/無効化日時"）。 */
    protected Map<Long, String> orgRows(Long orgId) {
        Map<Long, String> rows = new TreeMap<>();
        organizationEnabledModuleRepository.findByOrganizationId(orgId).forEach(r ->
                rows.put(r.getModuleId(), r.getIsEnabled() + "/" + r.getEnabledAt() + "/" + r.getDisabledAt()));
        return rows;
    }

    // ── HTTP ──

    protected static RequestPostProcessor as(Long userId) {
        return authentication(new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    protected static String errorCode(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.error.code");
    }

    protected static String toggleJson(Long moduleId, boolean enabled) {
        return "{\"moduleId\":" + moduleId + ",\"enabled\":" + enabled + "}";
    }
}
