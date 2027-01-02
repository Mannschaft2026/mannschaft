package com.mannschaft.app.facility;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.facility.entity.FacilityEquipmentEntity;
import com.mannschaft.app.facility.entity.FacilityUsageRuleEntity;
import com.mannschaft.app.facility.entity.SharedFacilityEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class FacilityScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc mockMvc;
    @Autowired private TeamService teamService;
    @Autowired private OrganizationService organizationService;

    private static final String FACILITY_BODY =
            "{\"name\":\"変更後\",\"facilityType\":\"MEETING_ROOM\",\"capacity\":8}";

    private enum Mutation {
        CREATE("insert into shared_facilities", 201),
        BULK_CREATE("insert into shared_facilities", 201),
        UPDATE("update shared_facilities", 200),
        DELETE("update shared_facilities", 204),
        RULE("update facility_usage_rules", 200),
        RATES("insert into facility_time_rates", 200),
        EQUIPMENT_CREATE("insert into facility_equipment", 201),
        EQUIPMENT_UPDATE("update facility_equipment", 200),
        EQUIPMENT_DELETE("update facility_equipment", 204),
        SETTINGS("insert into facility_settings", 200);

        private final String dml;
        private final int status;

        Mutation(String dml, int status) {
            this.dml = dml;
            this.status = status;
        }
    }

    private static Stream<Arguments> scopesAndMutations() {
        return Stream.of(ScopeType.TEAM, ScopeType.ORGANIZATION)
                .flatMap(scope -> Arrays.stream(Mutation.values()).map(mutation -> Arguments.of(scope, mutation)));
    }

    @ParameterizedTest
    @MethodSource("scopesAndMutations")
    @DisplayName("CMP-261004-1821 施設管理の認可後に親削除がcommitすると書き込まない")
    void deletionFirst(ScopeType scope, Mutation mutation) throws Exception {
        Fixture fixture = createFixture(scope);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
            List<String> before = snapshot(fixture);
            MvcResult result;
            try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
                String normalized = sql.toLowerCase(Locale.ROOT).stripLeading();
                if ((normalized.startsWith(mutation.dml)
                        || normalized.startsWith("insert into scope_lifecycle_locks"))
                        && deleted.compareAndSet(false, true)) {
                    TransactionTemplate deletion = new TransactionTemplate(manager);
                    deletion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                    deletion.executeWithoutResult(status -> deleteParent(fixture));
                }
            })) {
                result = mutate(fixture, mutation);
            }
            assertThat(deleted).as("管理認可後の実書込で親削除をcommitした").isTrue();
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(403);
            assertThat(body(result)).contains("COMMON_002");
            assertThat(snapshot(fixture)).isEqualTo(before);
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @MethodSource("scopesAndMutations")
    @DisplayName("CMP-261004-1821 施設管理の保存先行では親削除がInnoDBの共通行を待つ")
    void saveFirst(ScopeType scope, Mutation mutation) throws Exception {
        Fixture fixture = createFixture(scope);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<String> before = snapshot(fixture);
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, manager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml), () -> mutate(fixture, mutation),
                    () -> deleteParent(fixture));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(mutation.status);
            assertThat(snapshot(fixture)).isNotEqualTo(before);
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    private MvcResult mutate(Fixture f, Mutation mutation) {
        String base = "/api/v1/" + (f.scope == ScopeType.TEAM ? "teams" : "organizations") + "/" + f.id + "/facilities";
        String facility = base + "/" + f.facility;
        String equipment = facility + "/equipment";
        MockHttpServletRequestBuilder request = switch (mutation) {
            case CREATE -> json(post(base), FACILITY_BODY);
            case BULK_CREATE -> json(post(base + "/bulk-create"), "{\"facilities\":[" + FACILITY_BODY + ","
                    + FACILITY_BODY.replace("変更後", "一括追加") + "]}");
            case UPDATE -> json(put(facility), FACILITY_BODY);
            case DELETE -> delete(facility);
            case RULE -> json(put(facility + "/rules"), """
                    {"maxHoursPerBooking":4,"minHoursPerBooking":0.5,"maxBookingsPerMonthPerUser":4,
                     "maxConsecutiveSlots":8,"minAdvanceHours":1,"maxAdvanceDays":30,"maxStayNights":0,
                     "availableTimeFrom":"09:00","availableTimeTo":"22:00","availableDaysOfWeek":[0,1,2,3,4,5,6],
                     "notes":"変更後"}
                    """);
            case RATES -> json(put(facility + "/rates"), """
                    {"rates":[{"dayType":"WEEKDAY","timeFrom":"09:00","timeTo":"12:00","ratePerSlot":100}]}
                    """);
            case EQUIPMENT_CREATE -> json(post(equipment), "{\"name\":\"追加備品\",\"totalQuantity\":2}");
            case EQUIPMENT_UPDATE -> json(put(equipment + "/" + f.equipment), "{\"name\":\"変更備品\"}");
            case EQUIPMENT_DELETE -> delete(equipment + "/" + f.equipment);
            case SETTINGS -> json(put(base + "/settings"), "{\"maxBookingsPerDayPerUser\":4}");
        };
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(f.actor.toString(), null, List.of()));
        try {
            return mockMvc.perform(request).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException("施設管理の実HTTP呼出に失敗", e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, String body) {
        return request.contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private Fixture createFixture(ScopeType scope) {
        return new TransactionTemplate(manager).execute(status -> {
            String slug = "facility-race-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            assertThat(slug.length()).isLessThanOrEqualTo(30);
            Long id = scope == ScopeType.TEAM
                    ? TeamOrgFixtureHelper.insertTeam(em, slug, slug)
                    : TeamOrgFixtureHelper.insertOrganization(em, slug, slug);
            Long actor = insertUser(slug + "@example.org");
            MembershipTestHelper.insertMembership(em, actor, scope, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor, "ADMIN", scope == ScopeType.TEAM ? id : null,
                    scope == ScopeType.ORGANIZATION ? id : null);
            SharedFacilityEntity facility = SharedFacilityEntity.builder()
                    .scopeType(scope.name()).scopeId(id).name("変更前").facilityType(FacilityType.MEETING_ROOM)
                    .capacity(10).createdBy(actor).build();
            em.persist(facility);
            em.persist(FacilityUsageRuleEntity.builder().facilityId(facility.getId()).build());
            FacilityEquipmentEntity equipment = FacilityEquipmentEntity.builder()
                    .facilityId(facility.getId()).name("既存備品").totalQuantity(2).build();
            em.persist(equipment);
            return new Fixture(scope, id, slug, actor, facility.getId(), equipment.getId());
        });
    }

    private void deleteParent(Fixture fixture) {
        if (fixture.scope == ScopeType.TEAM) {
            teamService.deleteTeam(fixture.id, fixture.actor);
        } else {
            organizationService.deleteOrganization(fixture.id, fixture.actor);
        }
    }

    private List<String> snapshot(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> Stream.of(
                scopedRows("SELECT * FROM shared_facilities WHERE scope_type=:scope AND scope_id=:id ORDER BY id", f),
                childRows("facility_usage_rules", f), childRows("facility_time_rates", f),
                childRows("facility_equipment", f),
                scopedRows("SELECT * FROM facility_settings WHERE scope_type=:scope AND scope_id=:id ORDER BY id", f))
                .map(rows -> Arrays.deepToString(rows.toArray())).toList());
    }

    private List<?> childRows(String table, Fixture f) {
        return scopedRows("SELECT child.* FROM " + table + " child JOIN shared_facilities parent "
                + "ON child.facility_id=parent.id WHERE parent.scope_type=:scope AND parent.scope_id=:id ORDER BY child.id", f);
    }

    private List<?> scopedRows(String sql, Fixture f) {
        return em.createNativeQuery(sql).setParameter("scope", f.scope.name()).setParameter("id", f.id).getResultList();
    }

    private void assertParentDeleted(Fixture f) {
        Integer deleted = new TransactionTemplate(manager).execute(status ->
                parentRows(f, " AND deleted_at IS NOT NULL").size());
        assertThat(deleted).isEqualTo(1);
    }

    private List<?> parentRows(Fixture f, String condition) {
        return em.createNativeQuery("SELECT id FROM " + parentTable(f) + " WHERE id=:id AND slug=:slug" + condition)
                .setParameter("id", f.id).setParameter("slug", f.slug).getResultList();
    }

    private String parentTable(Fixture f) {
        return f.scope == ScopeType.TEAM ? "teams" : "organizations";
    }

    private void cleanup(Fixture f) {
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(parentRows(f, "")).hasSize(1);
            for (String table : List.of("facility_usage_rules", "facility_time_rates", "facility_equipment")) {
                deleteScoped("DELETE child FROM " + table + " child JOIN shared_facilities parent "
                        + "ON child.facility_id=parent.id WHERE parent.scope_type=:scope AND parent.scope_id=:id", f);
            }
            deleteScoped("DELETE FROM shared_facilities WHERE scope_type=:scope AND scope_id=:id", f);
            deleteScoped("DELETE FROM facility_settings WHERE scope_type=:scope AND scope_id=:id", f);
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type=:scope AND scope_id=:id AND user_id=:actor")
                    .setParameter("scope", f.scope.name()).setParameter("id", f.id).setParameter("actor", f.actor)
                    .executeUpdate();
            String roleColumn = f.scope == ScopeType.TEAM ? "team_id" : "organization_id";
            em.createNativeQuery("DELETE FROM user_roles WHERE " + roleColumn + "=:id AND user_id=:actor")
                    .setParameter("id", f.id).setParameter("actor", f.actor).executeUpdate();
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, f.scope.name(), f.id);
            em.createNativeQuery("DELETE FROM " + parentTable(f) + " WHERE id=:id AND slug=:slug")
                    .setParameter("id", f.id).setParameter("slug", f.slug).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", f.actor).executeUpdate();
        });
    }

    private void deleteScoped(String sql, Fixture f) {
        em.createNativeQuery(sql).setParameter("scope", f.scope.name()).setParameter("id", f.id).executeUpdate();
    }

    private record Fixture(ScopeType scope, Long id, String slug, Long actor, Long facility, Long equipment) {
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'FACAUTHZ', 'テスト', 'FACAUTHZ テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

}
