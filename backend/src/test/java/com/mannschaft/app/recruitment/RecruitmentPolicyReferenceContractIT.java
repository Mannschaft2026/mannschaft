package com.mannschaft.app.recruitment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentCancellationPolicyEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentCancellationRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentCategoryEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentTemplateEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * 募集テンプレート、キャンセルポリシー、募集の参照契約を実フィルタと MySQL のコミットで確認する。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class RecruitmentPolicyReferenceContractIT extends AbstractMySqlIntegrationTest {

    private static final AtomicLong ACTORS = new AtomicLong(2_102_900_000L);
    private static final String INVALID_POLICY = "RECRUITMENT_302";
    private static final String POLICY_IN_USE = "RECRUITMENT_320";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private long admin;
    private long deputy;
    private long member;
    private long team;
    private long org;
    private long category;
    private LocalDateTime start;

    @BeforeEach
    void 所属とカテゴリを確定する() {
        admin = ACTORS.incrementAndGet();
        deputy = ACTORS.incrementAndGet();
        member = ACTORS.incrementAndGet();
        start = LocalDateTime.now().plusDays(14).withNano(0);
        tx().executeWithoutResult(status -> {
            for (long actor : List.of(admin, deputy, member)) {
                MembershipTestHelper.insertActiveUser(em, actor);
            }
            String label = "cmp-2102-" + admin;
            TeamEntity teamEntity = TeamEntity.builder().slug(label).name(label).template("sports")
                    .visibility(TeamEntity.Visibility.MEMBERS_AND_ABOVE).supporterEnabled(false).build();
            OrganizationEntity orgEntity = OrganizationEntity.builder().slug(label).name(label)
                    .orgType(OrganizationEntity.OrgType.COMMUNITY).visibility(OrganizationEntity.Visibility.PUBLIC)
                    .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(false).build();
            RecruitmentCategoryEntity categoryEntity = RecruitmentCategoryEntity.builder().code(label)
                    .nameI18nKey(label).defaultParticipationType(RecruitmentParticipationType.INDIVIDUAL)
                    .displayOrder(0).isActive(true).build();
            em.persist(teamEntity);
            em.persist(orgEntity);
            em.persist(categoryEntity);
            em.flush();
            team = teamEntity.getId();
            org = orgEntity.getId();
            category = categoryEntity.getId();
            for (long actor : List.of(admin, deputy, member)) {
                MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM, team, RoleKind.MEMBER);
            }
            for (long actor : List.of(admin, deputy)) {
                MembershipTestHelper.insertMembership(em, actor, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team, null);
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, org);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", team, null);
            MembershipTestHelper.insertUserRole(em, deputy, "DEPUTY_ADMIN", null, org);
            // 募集の作成（テンプレート経由を含む）は MANAGE_RECRUITMENTS 保有者のみ（CMP-261005-2105 ⑧。
            // 仕様どおり ADMIN 自動付与・DEPUTY_ADMIN は手動付与）。本テストの副管理者は権限グループで付与済みとして扱う。
            em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                    + "SELECT 'MANAGE_RECRUITMENTS', '募集（札）管理', 'TEAM', NOW(), NOW() FROM DUAL "
                    + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_RECRUITMENTS')")
                    .executeUpdate();
            MembershipTestHelper.grantTeamDeputyPermission(em, deputy, team, "MANAGE_RECRUITMENTS");
            MembershipTestHelper.grantOrganizationDeputyPermission(em, deputy, org, "MANAGE_RECRUITMENTS");
        });
    }

    @AfterEach
    void 自分の試験データを消す() {
        if (team == 0 || org == 0 || category == 0) {
            return;
        }
        tx().executeWithoutResult(status -> {
            jdbc.update("""
                    DELETE FROM recruitment_distribution_targets
                    WHERE listing_id IN (SELECT id FROM recruitment_listings WHERE category_id = ?)
                    """, category);
            jdbc.update("""
                    DELETE FROM recruitment_cancellation_records
                    WHERE listing_id IN (SELECT id FROM recruitment_listings WHERE category_id = ?)
                    """, category);
            jdbc.update("DELETE FROM recruitment_listings WHERE category_id = ?", category);
            jdbc.update("DELETE FROM recruitment_templates WHERE category_id = ?", category);
            jdbc.update("""
                    DELETE FROM recruitment_cancellation_policy_tiers
                    WHERE policy_id IN (SELECT id FROM recruitment_cancellation_policies WHERE created_by IN (?, ?))
                    """, admin, deputy);
            jdbc.update("DELETE FROM recruitment_cancellation_policies WHERE created_by IN (?, ?)", admin, deputy);
            jdbc.update("DELETE FROM recruitment_categories WHERE id = ?", category);
            jdbc.update("DELETE FROM user_permission_groups WHERE user_id = ?", deputy);
            jdbc.update("DELETE FROM permission_group_permissions WHERE group_id IN "
                    + "(SELECT id FROM permission_groups WHERE team_id = ? OR organization_id = ?)", team, org);
            jdbc.update("DELETE FROM permission_groups WHERE team_id = ? OR organization_id = ?", team, org);
            jdbc.update("DELETE FROM user_roles WHERE user_id IN (?, ?, ?)", admin, deputy, member);
            jdbc.update("DELETE FROM memberships WHERE user_id IN (?, ?, ?)", admin, deputy, member);
            jdbc.update("DELETE FROM teams WHERE id = ?", team);
            jdbc.update("DELETE FROM organizations WHERE id = ?", org);
            jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)", admin, deputy, member);
        });
    }

    @Test
    void 管理者と副管理者は管理でき会員はテンプレートを閲覧できる() throws Exception {
        long policy = createPolicy(deputy, true, List.of());
        long teamTemplate = createTemplate(deputy, teamPath(), policy, "SCOPE_ONLY");
        long orgPolicy = seedPolicy(RecruitmentScopeType.ORGANIZATION, org, true, false);
        long orgTemplate = createTemplate(admin, orgPath(), orgPolicy, "SCOPE_ONLY");

        assertThat(data(get(teamPath() + "/recruitment-templates"), member, 200)).hasSize(1);
        response(patchJson(templatePath(teamTemplate), Map.of("title", "変更")), member, 403);
        response(get(teamPath() + "/cancellation-policies"), member, 403);
        response(patchJson(templatePath(orgTemplate), Map.of("title", "組織更新")), deputy, 200);
        response(post(templatePath(orgTemplate) + "/archive"), admin, 204);
        assertThat(data(get(orgPath() + "/recruitment-templates"), deputy, 200)).isEmpty();
        error(applyTemplate(orgPath(), orgTemplate), deputy, 404, "RECRUITMENT_313");
    }

    @Test
    void 無効な参照は新規登録と明示変更で拒否し旧参照は利用者が修正できる() throws Exception {
        long wrongType = seedPolicy(RecruitmentScopeType.ORGANIZATION, team, true, false);
        long wrongId = seedPolicy(RecruitmentScopeType.TEAM, team + 10000, true, false);
        long archived = seedPolicy(RecruitmentScopeType.TEAM, team, true, true);
        long nonTemplate = createPolicy(admin, false, List.of());
        long existing = createTemplate(admin, teamPath(), null, "SCOPE_ONLY");

        for (long invalid : List.of(wrongType, wrongId, archived, nonTemplate)) {
            error(postJson(teamPath() + "/recruitment-templates", templateBody(invalid, "SCOPE_ONLY")),
                    admin, 400, INVALID_POLICY);
            error(patchJson(templatePath(existing), Map.of("defaultCancellationPolicyId", invalid)),
                    admin, 400, INVALID_POLICY);
            long legacy = seedTemplate(invalid, "SCOPE_ONLY");
            error(applyTemplate(teamPath(), legacy), admin, 400, INVALID_POLICY);
            JsonNode preserved = data(patchJson(templatePath(legacy), Map.of("title", "旧参照を保持")), admin, 200);
            assertThat(preserved.at("/defaultResource/defaultCancellationPolicyId").asLong()).isEqualTo(invalid);
            JsonNode cleared = data(patchJson(templatePath(legacy), Map.of("clearDefaultCancellationPolicy", true)),
                    admin, 200);
            assertThat(cleared.at("/defaultResource/defaultCancellationPolicyId").isNumber()).isFalse();
        }
    }

    @Test
    void 参照中は編集とアーカイブを拒否し明示解除後に管理できる() throws Exception {
        long policy = createPolicy(admin, true, List.of(tier(1, 47, 25)));
        long template = createTemplate(admin, teamPath(), policy, "SCOPE_ONLY");

        assertThat(data(get(policyPath(policy)), admin, 200).path("isInUse").asBoolean()).isTrue();
        error(patchJson(policyPath(policy), Map.of("policyName", "編集禁止")), admin, 409, POLICY_IN_USE);
        error(post(policyPath(policy) + "/archive"), admin, 409, POLICY_IN_USE);
        error(patchJson(templatePath(template), Map.of("clearDefaultCancellationPolicy", true,
                "defaultCancellationPolicyId", policy)), admin, 400, INVALID_POLICY);
        assertThat(data(patchJson(templatePath(template), Map.of("title", "変更のみ")), admin, 200)
                .at("/defaultResource/defaultCancellationPolicyId").asLong()).isEqualTo(policy);

        response(patchJson(templatePath(template), Map.of("clearDefaultCancellationPolicy", true)), admin, 200);
        JsonNode edited = data(patchJson(policyPath(policy), Map.of("policyName", "解除済み")), deputy, 200);
        assertThat(edited.path("tiers")).hasSize(1);
        assertThat(edited.path("isInUse").asBoolean(true)).isFalse();
        response(post(policyPath(policy) + "/archive"), deputy, 204);
        assertThat(data(get(teamPath() + "/cancellation-policies"), admin, 200)).isEmpty();
    }

    @Test
    void 別スコープの旧テンプレートだけではポリシーの保守を妨げない() throws Exception {
        long policy = createPolicy(admin, true, List.of());
        seedTemplate(policy, "SCOPE_ONLY", RecruitmentScopeType.ORGANIZATION, team);
        seedTemplate(policy, "SCOPE_ONLY", RecruitmentScopeType.TEAM, team + 10000);

        assertThat(data(get(policyPath(policy)), admin, 200).path("isInUse").asBoolean(true)).isFalse();
        response(patchJson(policyPath(policy), Map.of("policyName", "変更可")), admin, 200);
        response(post(policyPath(policy) + "/archive"), admin, 204);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 公開テンプレートから作成し既定配信先を保持して編集と公開ができる(boolean organization)
            throws Exception {
        String scope = organization ? orgPath() : teamPath();
        long template = createTemplate(admin, scope, null, "PUBLIC");
        long listing = data(applyTemplate(scope, template), admin, 201).path("id").asLong();
        String targetsPath = listingPath(listing) + "/distribution-targets";
        JsonNode defaults = data(get(targetsPath), admin, 200);
        assertThat(defaults).hasSize(1);
        assertThat(defaults.get(0).path("targetType").asText()).isEqualTo("PUBLIC_FEED");
        long feedId = defaults.get(0).path("id").asLong();

        var body = Map.of("targetTypes", List.of("PUBLIC_FEED", "FOLLOWERS"));
        JsonNode changed = data(put(targetsPath).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body)), admin, 200);
        assertThat(changed).hasSize(2);
        assertThat(changed.get(0).path("id").asLong()).isEqualTo(feedId);
        JsonNode saved = data(get(targetsPath), admin, 200);
        assertThat(saved).extracting(target -> target.path("targetType").asText())
                .containsExactlyInAnyOrder("PUBLIC_FEED", "FOLLOWERS");
        assertThat(saved).anySatisfy(target -> assertThat(target.path("id").asLong()).isEqualTo(feedId));
        assertThat(data(post(listingPath(listing) + "/publish"), admin, 200)
                .path("status").asText()).isEqualTo("OPEN");
    }

    @Test
    void テンプレートの料金段階を複製し元の編集後も同じ時刻の試算額を保つ() throws Exception {
        long policy = createPolicy(admin, true, List.of(tier(1, 47, 25)));
        long template = createTemplate(deputy, teamPath(), policy, "PUBLIC");

        JsonNode draft = data(applyTemplate(teamPath(), template), deputy, 201);
        long listing = draft.path("id").asLong();
        long copied = draft.path("cancellationPolicyId").asLong();
        assertThat(jdbc.queryForObject(
                "SELECT template_id FROM recruitment_listings WHERE id = ?", Long.class, listing)).isEqualTo(template);
        assertThat(draft.has("templateId")).isFalse();
        assertThat(draft.path("status").asText()).isEqualTo("DRAFT");
        assertThat(draft.path("paymentEnabled").asBoolean(true)).isFalse();
        assertThat(copied).isPositive().isNotEqualTo(policy);
        assertThat(data(get(listingPath(listing) + "/distribution-targets"), deputy, 200).get(0)
                .path("targetType").asText()).isEqualTo("PUBLIC_FEED");
        long originalTier = data(get(policyPath(policy)), admin, 200).get("tiers").get(0).path("id").asLong();

        response(patchJson(listingPath(listing), Map.of(
                "paymentEnabled", true, "price", 1000, "payeeKind", "TEAM")), deputy, 200);
        JsonNode before = estimate(listing, start.minusHours(47));
        assertThat(before.path("feeAmount").asInt()).isEqualTo(250);
        assertThat(before.path("appliedTierId").asLong()).isPositive().isNotEqualTo(originalTier);
        assertThat(estimate(listing, start.minusHours(48)).path("feeAmount").asInt()).isZero();

        response(post(templatePath(template) + "/archive"), admin, 204);
        response(patchJson(policyPath(policy), Map.of("tiers", List.of(tier(1, 47, 100)))), admin, 200);
        response(post(policyPath(policy) + "/archive"), admin, 204);
        error(post(policyPath(copied) + "/archive"), admin, 409, POLICY_IN_USE);
        assertThat(estimate(listing, start.minusHours(47))).isEqualTo(before);
    }

    @Test
    void 旧募集の直接参照と過去のキャンセル料が使った段階を保護する() throws Exception {
        long policy = createPolicy(admin, true, List.of(tier(1, 47, 25)));
        long listing = data(postJson(teamPath() + "/recruitment-listings", listingBody(null)), admin, 201)
                .path("id").asLong();
        response(patchJson(listingPath(listing), Map.of(
                "paymentEnabled", true, "price", 1000, "payeeKind", "TEAM")), admin, 200);

        // 旧版が作成した、編集可能だったテンプレート用ポリシーへの直接参照を再現する。
        jdbc.update("UPDATE recruitment_listings SET cancellation_policy_id = ? WHERE id = ?", policy, listing);
        JsonNode before = estimate(listing, start.minusHours(47));
        long appliedTierId = before.path("appliedTierId").asLong();
        assertThat(before.path("feeAmount").asInt()).isEqualTo(250);
        assertThat(appliedTierId).isPositive();
        error(patchJson(policyPath(policy), Map.of("tiers", List.of())), admin, 409, POLICY_IN_USE);
        error(post(policyPath(policy) + "/archive"), admin, 409, POLICY_IN_USE);
        assertThat(estimate(listing, start.minusHours(47))).isEqualTo(before);

        tx().executeWithoutResult(status -> em.persist(RecruitmentCancellationRecordEntity.builder()
                .listingId(listing).userId(member).cancelSource(CancellationSource.USER)
                .hoursBeforeStart(47).appliedTierId(appliedTierId).feeAmount(250).build()));
        long replacement = createPolicy(admin, false, List.of());
        response(patchJson(listingPath(listing), Map.of("cancellationPolicyId", replacement)), admin, 200);

        assertThat(data(get(policyPath(policy)), admin, 200).path("isInUse").asBoolean()).isTrue();
        error(patchJson(policyPath(policy), Map.of("tiers", List.of())), admin, 409, POLICY_IN_USE);
        error(post(policyPath(policy) + "/archive"), admin, 409, POLICY_IN_USE);
        assertThat(jdbc.queryForObject("""
                SELECT applied_tier_id FROM recruitment_cancellation_records WHERE listing_id = ?
                """, Long.class, listing)).isEqualTo(appliedTierId);
    }

    @Test
    void 通常募集は省略と同一募集への再送を維持し使用中スナップショットの流用を拒否する() throws Exception {
        JsonNode noPolicy = data(postJson(teamPath() + "/recruitment-listings", listingBody(null)), admin, 201);
        assertThat(noPolicy.path("cancellationPolicyId").isNumber()).isFalse();
        long direct = createPolicy(admin, false, List.of(tier(1, 47, 25)));
        JsonNode existing = data(postJson(teamPath() + "/recruitment-listings", listingBody(direct)), admin, 201);
        long listing = existing.path("id").asLong();
        assertThat(existing.path("cancellationPolicyId").asLong()).isEqualTo(direct);
        assertThat(data(patchJson(listingPath(listing), Map.of("cancellationPolicyId", direct)), admin, 200)
                .path("cancellationPolicyId").asLong()).isEqualTo(direct);

        jdbc.update("UPDATE recruitment_listings SET moderation_hidden_at = NOW() WHERE id = ?", listing);
        error(postJson(teamPath() + "/recruitment-listings", listingBody(direct)), admin, 400, INVALID_POLICY);
        error(post(policyPath(direct) + "/archive"), admin, 409, POLICY_IN_USE);

        long foreign = seedPolicy(RecruitmentScopeType.ORGANIZATION, team, true, false);
        error(postJson(teamPath() + "/recruitment-listings", listingBody(foreign)), admin, 400, INVALID_POLICY);
        long reusable = createPolicy(admin, true, List.of(tier(1, 47, 25)));
        long policyCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM recruitment_cancellation_policies WHERE created_by = ?", Long.class, admin);
        assertThat(data(postJson(teamPath() + "/recruitment-listings", listingBody(reusable)), admin, 201)
                .path("cancellationPolicyId").asLong()).isEqualTo(reusable);
        long retryListing = noPolicy.path("id").asLong();
        Map<String, Object> update = Map.of("cancellationPolicyId", reusable,
                "paymentEnabled", true, "price", 1000, "payeeKind", "TEAM");
        assertThat(data(patchJson(listingPath(retryListing), update), admin, 200)
                .path("cancellationPolicyId").asLong()).isEqualTo(reusable);
        JsonNode feeBeforeRetry = estimate(retryListing, start.minusHours(47));
        assertThat(feeBeforeRetry.path("feeAmount").asInt()).isEqualTo(250);
        error(patchJson(policyPath(reusable), Map.of("tiers", List.of(tier(1, 47, 100)))), admin, 409, POLICY_IN_USE);
        assertThat(data(patchJson(listingPath(retryListing), update), admin, 200)
                .path("cancellationPolicyId").asLong()).isEqualTo(reusable);
        assertThat(estimate(retryListing, start.minusHours(47))).isEqualTo(feeBeforeRetry);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM recruitment_cancellation_policies WHERE created_by = ?", Long.class, admin))
                .isEqualTo(policyCount);
    }

    @Test
    void 空と四段階を許可し値の境界を守り空配列だけで全削除する() throws Exception {
        assertThat(data(get(teamPath() + "/cancellation-policies"), admin, 200)).isEmpty();
        long policy = createPolicy(admin, true, List.of(tier(1, 47, 1), tier(2, 24, 25),
                tier(3, 12, 50), tier(4, 1, 100)));
        assertThat(data(patchJson(policyPath(policy), Map.of("policyName", "維持")), admin, 200).path("tiers"))
                .hasSize(4);
        error(postJson(teamPath() + "/cancellation-policies", policyBody(true,
                List.of(tier(1, 47, 1), tier(2, 24, 25), tier(3, 12, 50), tier(4, 1, 100), tier(4, 2, 100)))),
                admin, 400, "RECRUITMENT_303");
        error(patchJson(policyPath(policy), Map.of("tiers", List.of(tier(1, 47, 101)))), admin, 400, INVALID_POLICY);
        error(patchJson(policyPath(policy), Map.of("tiers", List.of(tier(1, 48, 50)))), admin, 400, INVALID_POLICY);
        assertThat(data(patchJson(policyPath(policy), Map.of("tiers", List.of())), admin, 200).path("tiers")).isEmpty();
    }

    @Test
    void 一覧のポリシー照会数は件数で増えない() throws Exception {
        createPolicy(admin, true, List.of(tier(1, 47, 10)));
        long oneRow = policyListSelects(1);
        for (int count = 0; count < 3; count++) {
            createPolicy(admin, true, List.of(tier(1, 47, 10)));
        }
        long fourRows = policyListSelects(4);
        assertThat(fourRows).isEqualTo(oneRow).isBetween(2L, 3L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 新しい参照が確定するまで編集とアーカイブの判定は直列化される(boolean archive) throws Exception {
        long policy = createPolicy(admin, true, List.of());
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch mutationReached = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var attach = executor.submit(() -> {
                try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                    if (normalized(sql).contains("insert into recruitment_templates")) {
                        attaching.countDown();
                        await(mutationReached);
                    }
                })) {
                    return createTemplate(admin, teamPath(), policy, "SCOPE_ONLY");
                }
            });
            await(attaching);
            var modify = executor.submit(() -> {
                try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                    String statement = normalized(sql);
                    if (statement.contains("recruitment_cancellation_policies") && statement.contains("for update")) {
                        mutationReached.countDown();
                    }
                })) {
                    var request = archive
                            ? post(policyPath(policy) + "/archive")
                            : patchJson(policyPath(policy), Map.of("policyName", "別トランザクションの更新"));
                    error(request, deputy, 409, POLICY_IN_USE);
                } finally {
                    mutationReached.countDown();
                }
                return null;
            });
            assertThat(attach.get(30, TimeUnit.SECONDS)).isPositive();
            modify.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void 公開配信対象の保存に失敗したとき募集と複製ポリシーと段階を残さない() throws Exception {
        long policy = createPolicy(admin, true, List.of(tier(1, 47, 25)));
        long template = createTemplate(admin, teamPath(), policy, "PUBLIC");

        jdbc.execute("""
                CREATE TRIGGER cmp2102_public_target_rollback BEFORE INSERT ON recruitment_distribution_targets
                FOR EACH ROW
                BEGIN
                    IF EXISTS (SELECT 1 FROM recruitment_listings
                               WHERE id = NEW.listing_id AND category_id = %d) THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'cmp2102 distribution target rollback test';
                    END IF;
                END
                """.formatted(category));
        try {
            response(applyTemplate(teamPath(), template), admin, 500);
        } finally {
            jdbc.execute("DROP TRIGGER cmp2102_public_target_rollback");
        }
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM recruitment_listings WHERE category_id = ?", Long.class, category)).isZero();
        assertThat(jdbc.queryForList(
                "SELECT id FROM recruitment_cancellation_policies WHERE created_by = ?", Long.class, admin))
                .containsExactly(policy);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM recruitment_cancellation_policy_tiers WHERE policy_id = ?
                """, Long.class, policy)).isEqualTo(1L);
    }

    private long policyListSelects(int expectedItems) throws Exception {
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(data(get(teamPath() + "/cancellation-policies"), admin, 200)).hasSize(expectedItems);
            return capture.capturedSqls().stream().map(RecruitmentPolicyReferenceContractIT::normalized)
                    .filter(sql -> sql.startsWith("select") && sql.contains("recruitment_cancellation_polic"))
                    .count();
        }
    }

    private static String normalized(String sql) {
        return sql.toLowerCase(Locale.ROOT).stripLeading();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(20, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private long seedTemplate(long policy, String visibility) {
        return seedTemplate(policy, visibility, RecruitmentScopeType.TEAM, team);
    }

    private long seedTemplate(long policy, String visibility, RecruitmentScopeType type, long scope) {
        return tx().execute(status -> {
            var template = RecruitmentTemplateEntity.builder().scopeType(type).scopeId(scope)
                    .categoryId(category).templateName("既存テンプレート").title("既存募集")
                    .defaultVisibility(RecruitmentVisibility.valueOf(visibility)).defaultLocation("会場")
                    .defaultCancellationPolicyId(policy).createdBy(admin).build();
            em.persist(template);
            return template.getId();
        });
    }

    private long seedPolicy(RecruitmentScopeType type, long scope, boolean template, boolean archive) {
        return tx().execute(status -> {
            var policy = RecruitmentCancellationPolicyEntity.builder().scopeType(type).scopeId(scope)
                    .freeUntilHoursBefore(48).isTemplatePolicy(template).createdBy(admin).build();
            em.persist(policy);
            if (archive) {
                policy.softDelete();
            }
            return policy.getId();
        });
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    private long createPolicy(long actor, boolean template, List<?> tiers) throws Exception {
        return data(postJson(teamPath() + "/cancellation-policies", policyBody(template, tiers)), actor, 201)
                .path("id").asLong();
    }

    private Map<String, Object> policyBody(boolean template, List<?> tiers) {
        return Map.of("policyName", "試験ポリシー", "freeUntilHoursBefore", 48,
                "isTemplatePolicy", template, "tiers", tiers);
    }

    private Map<String, Object> tier(int order, int hours, int percentage) {
        return Map.of("tierOrder", order, "appliesAtOrBeforeHours", hours,
                "feeType", "PERCENTAGE", "feeValue", percentage);
    }

    private long createTemplate(long actor, String scopePath, Long policy, String visibility) throws Exception {
        return data(postJson(scopePath + "/recruitment-templates", templateBody(policy, visibility)), actor, 201)
                .path("id").asLong();
    }

    private Map<String, Object> templateBody(Long policy, String visibility) {
        Map<String, Object> request = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("categoryId", category), Map.entry("templateName", "募集テンプレート"),
                Map.entry("title", "募集"), Map.entry("participationType", "INDIVIDUAL"),
                Map.entry("defaultCapacity", 1), Map.entry("defaultMinCapacity", 1),
                Map.entry("defaultDurationMinutes", 60), Map.entry("defaultApplicationDeadlineHours", 24),
                Map.entry("defaultAutoCancelHours", 24), Map.entry("defaultPaymentEnabled", false),
                Map.entry("defaultVisibility", visibility), Map.entry("defaultLocation", "会場")));
        if (policy != null) {
            request.put("defaultCancellationPolicyId", policy);
        }
        return request;
    }

    private Map<String, Object> listingBody(Long policy) {
        Map<String, Object> request = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("categoryId", category), Map.entry("title", "通常募集"),
                Map.entry("participationType", "INDIVIDUAL"), Map.entry("startAt", start.toString()),
                Map.entry("endAt", start.plusHours(1).toString()),
                Map.entry("applicationDeadline", start.minusDays(1).toString()),
                Map.entry("autoCancelAt", start.minusDays(2).toString()),
                Map.entry("capacity", 1), Map.entry("minCapacity", 1),
                Map.entry("paymentEnabled", false), Map.entry("visibility", "SCOPE_ONLY"),
                Map.entry("location", "会場")));
        if (policy != null) {
            request.put("cancellationPolicyId", policy);
        }
        return request;
    }

    private JsonNode estimate(long listing, LocalDateTime at) throws Exception {
        return data(get(listingPath(listing) + "/cancellation-fee-estimate").param("at", at.toString()), deputy, 200);
    }

    private MockHttpServletRequestBuilder applyTemplate(String scopePath, long template) throws Exception {
        return postJson(scopePath + "/recruitment-listings/from-template",
                Map.of("templateId", template, "startAt", start.toString()));
    }

    private String teamPath() {
        return "/api/v1/teams/" + team;
    }

    private String orgPath() {
        return "/api/v1/organizations/" + org;
    }

    private static String templatePath(long id) {
        return "/api/v1/recruitment-templates/" + id;
    }

    private static String policyPath(long id) {
        return "/api/v1/cancellation-policies/" + id;
    }

    private static String listingPath(long id) {
        return "/api/v1/recruitment-listings/" + id;
    }

    private MockHttpServletRequestBuilder postJson(String path, Object value) throws Exception {
        return post(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(value));
    }

    private MockHttpServletRequestBuilder patchJson(String path, Object value) throws Exception {
        return patch(path).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(value));
    }

    private JsonNode data(MockHttpServletRequestBuilder request, long actor, int status) throws Exception {
        return response(request, actor, status).path("data");
    }

    private void error(MockHttpServletRequestBuilder request, long actor, int status, String code) throws Exception {
        assertThat(response(request, actor, status).at("/error/code").asText()).isEqualTo(code);
    }

    private JsonNode response(MockHttpServletRequestBuilder request, long actor, int status) throws Exception {
        var response = mvc.perform(request.with(user(Long.toString(actor)))).andReturn().getResponse();
        String body = response.getContentAsString();
        assertThat(response.getStatus()).as(body).isEqualTo(status);
        return body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
    }
}
