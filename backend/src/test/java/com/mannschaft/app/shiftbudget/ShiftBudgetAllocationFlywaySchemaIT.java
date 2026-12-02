package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.budget.BudgetCategoryType;
import com.mannschaft.app.budget.BudgetFiscalYearStatus;
import com.mannschaft.app.budget.entity.BudgetCategoryEntity;
import com.mannschaft.app.budget.entity.BudgetFiscalYearEntity;
import com.mannschaft.app.budget.repository.BudgetCategoryRepository;
import com.mannschaft.app.budget.repository.BudgetFiscalYearRepository;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-260909-0541: シフト予算割当 API を <b>Flyway 適用済みスキーマ</b>に対して通す再発防止 IT。
 *
 * <p>共通基底 {@code AbstractMySqlIntegrationTest} は {@code ddl-auto=create}・Flyway 無効のため、
 * Entity が V11.030 に無い列（{@code *_uq}）を宣言していても Entity 由来 DDL で自己整合してしまい、
 * 割当の一覧・作成・消化サマリが 500 になる欠陥を CI で検出できなかった。本クラスは
 * {@code spring.flyway.enabled=true} / {@code ddl-auto=none} を上書きし、実 Flyway スキーマ上で
 * 作成（POST）・一覧（GET）・取得（GET/{id}）・消化サマリ（consumption-summary）を HTTP 経由で通す。</p>
 *
 * <p>範囲: 割当の作成・一覧・取得と消化サマリ。シフト公開による消化記録・閾値アラートは含まない。
 * Docker 未起動環境では {@code @EnabledIf} によりスキップされる。
 * ApplicationContext が分裂するため、本クラスを不必要に増やさないこと
 * （手本: {@code SharedFileLinkFlywayColumnIT}）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=none",
        "feature.shift-budget.enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
@Transactional
@EnabledIf("com.mannschaft.app.shiftbudget.ShiftBudgetAllocationFlywaySchemaIT#isDockerAvailable")
@DisplayName("シフト予算割当 API の Flyway 実スキーマ契約（CMP-260909-0541）")
class ShiftBudgetAllocationFlywaySchemaIT {

    @SuppressWarnings("resource")
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0")
            .withDatabaseName("mannschaft_shiftbudget_flyway")
            .withUsername("test")
            .withPassword("test")
            .withTmpFs(Map.of("/var/lib/mysql", "rw"))
            .withCommand("--log_bin_trust_function_creators=1");

    static {
        if (isDockerAvailable()) {
            MYSQL.start();
        }
    }

    @MockitoBean
    org.springframework.data.redis.core.StringRedisTemplate redisTemplate;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    public static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }

    private static final String BASE = "/api/v1/shift-budget/allocations";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private UserRepository users;
    @Autowired private BudgetFiscalYearRepository years;
    @Autowired private BudgetCategoryRepository categories;
    @Autowired private FeatureFlagRepository flags;
    @Autowired private CacheManager caches;
    @PersistenceContext private EntityManager em;

    private Long org;
    private Long actor;
    private Long year;
    private Long category;

    @BeforeEach
    void 準備() {
        for (String name : caches.getCacheNames()) {
            var cache = caches.getCache(name);
            if (cache != null) {
                cache.clear();
            }
        }
        FeatureFlagTestSupport.enable(flags, caches, "FEATURE_SHIFT_ENABLED");
        org = TeamOrgFixtureHelper.insertOrganization(em, "Flyway検証組織", slug());
        actor = users.save(UserEntity.builder().email(slug() + "@example.com").lastName("検証")
                .firstName("管理者").displayName("管理者").status(UserEntity.UserStatus.ACTIVE)
                .locale("ja").timezone("Asia/Tokyo").isSearchable(false).build()).getId();
        MembershipTestHelper.insertUserRole(em, actor, "SYSTEM_ADMIN", null, null);
        year = years.save(BudgetFiscalYearEntity.builder().scopeType("ORGANIZATION").scopeId(org)
                .name("今年度").startDate(LocalDate.of(2026, 4, 1)).endDate(LocalDate.of(2027, 3, 31))
                .status(BudgetFiscalYearStatus.OPEN).createdBy(actor).build()).getId();
        category = categories.saveAndFlush(BudgetCategoryEntity.builder().fiscalYearId(year)
                .name("人件費").categoryType(BudgetCategoryType.EXPENSE).build()).getId();
        em.flush();
    }

    @Test
    @DisplayName("作成・一覧・取得・消化サマリが Flyway 実スキーマ上で 2xx を返す")
    void allocationCrudAndConsumptionSummaryWorkOnFlywaySchema() throws Exception {
        String body = """
                {"fiscal_year_id": %d, "budget_category_id": %d,
                 "period_start": "2026-04-01", "period_end": "2026-04-30",
                 "allocated_amount": 100000, "currency": "JPY", "note": "flyway"}
                """.formatted(year, category);

        // 作成
        String created = http(post(BASE).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").isNumber())
                .andReturn().getResponse().getContentAsString();
        long id = mapper.readTree(created).path("data").path("id").asLong();

        // 一覧（Entity の _uq 列宣言が実スキーマに無いと SELECT で Unknown column になる）
        String list = http(get(BASE)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(list).contains("\"id\":" + id);

        // 取得
        http(get(BASE + "/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(id));

        // 消化サマリ（消化 0 件でも allocation を SELECT するため実スキーマ不一致を踏む）
        String summary = http(get(BASE + "/" + id + "/consumption-summary")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode data = mapper.readTree(summary).path("data");
        assertThat(data.isMissingNode()).isFalse();
    }

    private ResultActions http(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("X-Organization-Id", org)
                .header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER"))));
    }

    private static String slug() {
        return "fw-" + UUID.randomUUID().toString().substring(0, 20);
    }
}
