package com.mannschaft.app.service;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.service.entity.ServiceRecordEntity;
import com.mannschaft.app.service.entity.ServiceRecordFieldEntity;
import com.mannschaft.app.service.entity.ServiceRecordValueEntity;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ServiceRecordScopeLifecycleRaceIT extends AbstractMySqlIntegrationTest {

    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager manager;
    @Autowired private MockMvc mockMvc;
    @Autowired private TeamService teamService;


    private static final String BEFORE = "既存記録:DRAFT:0:既存値";
    private static final String NEW = "新規記録:DRAFT:0:新規値";

    private enum Mutation {
        CREATE("insert into service_records", 201, List.of(NEW), false),
        UPDATE("update service_records", 200, List.of(NEW), true),
        CONFIRM("update service_records", 200, List.of("既存記録:CONFIRMED:0:既存値"), true),
        DELETE("update service_records", 204, List.of("既存記録:DRAFT:1:既存値"), true),
        DUPLICATE("insert into service_records", 201, List.of(BEFORE, BEFORE), true),
        BULK_ALL_OR_NOTHING("insert into service_records", 201, List.of(NEW, "一括追加:DRAFT:0:新規値"), false),
        BULK_BEST_EFFORT("insert into service_records", 207, List.of(NEW), false);

        private final String dml;
        private final int status;
        private final List<String> stored;
        private final boolean existingRecord;

        Mutation(String dml, int status, List<String> stored, boolean existingRecord) {
            this.dml = dml;
            this.status = status;
            this.stored = stored;
            this.existingRecord = existingRecord;
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    @DisplayName("CMP-261004-1821 サービス記録認可後に親削除がcommitすると記録とカスタム項目が不変")
    void deletionFirst(Mutation mutation) {
        Fixture fixture = createFixture(mutation);
        AtomicBoolean deleted = new AtomicBoolean();
        try {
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
            assertThat(snapshot(fixture)).isEqualTo(mutation.existingRecord ? List.of(BEFORE) : List.of());
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    @ParameterizedTest
    @EnumSource(Mutation.class)
    @DisplayName("CMP-261004-1821 サービス記録保存先行では親削除接続がInnoDBの共通行を待つ")
    void saveFirst(Mutation mutation) throws Exception {
        Fixture fixture = createFixture(mutation);
        try (var executor = Executors.newFixedThreadPool(2)) {
            MvcResult result = ScopeLifecycleRaceTestSupport.businessBeforeDeletion(executor, manager, em,
                    sql -> sql.stripLeading().startsWith(mutation.dml), () -> mutate(fixture, mutation),
                    () -> deleteParent(fixture));
            assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(mutation.status);
            assertThat(snapshot(fixture)).containsExactlyElementsOf(mutation.stored);
            if (mutation == Mutation.BULK_BEST_EFFORT) {
                assertThat(body(result)).contains("\"createdCount\":1", "\"failedCount\":1");
            }
            assertParentDeleted(fixture);
        } finally {
            cleanup(fixture);
        }
    }

    private MvcResult mutate(Fixture f, Mutation mutation) {
        String path = "/api/v1/teams/" + f.id + "/service-records";
        String saved = path + "/" + f.record;
        String record = """
                {"memberUserId":%d,"serviceDate":"2030-06-05","title":"新規記録",
                 "customFields":[{"fieldId":%d,"value":"新規値"}]}
                """.formatted(f.actor, f.newField);
        MockHttpServletRequestBuilder request = switch (mutation) {
            case CREATE -> post(path).contentType(MediaType.APPLICATION_JSON).content(record);
            case UPDATE -> put(saved).contentType(MediaType.APPLICATION_JSON).content(record);
            case CONFIRM -> patch(saved + "/confirm");
            case DELETE -> delete(saved);
            case DUPLICATE -> post(saved + "/duplicate");
            case BULK_ALL_OR_NOTHING -> post(path + "/bulk").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"mode\":\"ALL_OR_NOTHING\",\"records\":[" + record + ","
                            + record.replace("新規記録", "一括追加") + "]}");
            case BULK_BEST_EFFORT -> post(path + "/bulk").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"mode\":\"BEST_EFFORT\",\"records\":[" + record + ","
                            + record.replace("\"memberUserId\":" + f.actor, "\"memberUserId\":9223372036854775800") + "]}");
        };
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(f.actor.toString(), null, List.of()));
        try {
            return mockMvc.perform(request).andReturn();
        } catch (Exception e) {
            throw new IllegalStateException("サービス記録の実HTTP呼出に失敗", e);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private List<String> snapshot(Fixture f) {
        return new TransactionTemplate(manager).execute(status -> {
            List<?> rows = em.createNativeQuery("""
                    SELECT CONCAT(r.title, ':', r.status, ':', IF(r.deleted_at IS NULL, 0, 1), ':',
                                  COALESCE((SELECT GROUP_CONCAT(v.value ORDER BY v.field_id)
                                            FROM service_record_values v WHERE v.service_record_id=r.id), ''))
                    FROM service_records r WHERE r.team_id=:id ORDER BY r.id
                    """).setParameter("id", f.id).getResultList();
            return rows.stream().map(String.class::cast).toList();
        });
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }


    private Fixture createFixture(Mutation mutation) {
        return new TransactionTemplate(manager).execute(status -> {
            String slug = "record-race-" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
            Long id = TeamOrgFixtureHelper.insertTeam(em, slug, slug);
            Long actor = insertUser(slug + "@example.org");
            MembershipTestHelper.insertMembership(em, actor, ScopeType.TEAM, id, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, actor, "ADMIN", id, null);
            ServiceRecordFieldEntity newField = ServiceRecordFieldEntity.builder().teamId(id)
                    .fieldName("新規項目").fieldType(FieldType.TEXT).build();
            em.persist(newField);
            Long recordId = null;
            if (mutation.existingRecord) {
                ServiceRecordEntity record = ServiceRecordEntity.builder().teamId(id).memberUserId(actor)
                        .serviceDate(LocalDate.of(2030, 6, 5)).title("既存記録")
                        .status(ServiceRecordStatus.DRAFT).build();
                em.persist(record);
                recordId = record.getId();
                ServiceRecordFieldEntity oldField = ServiceRecordFieldEntity.builder().teamId(id)
                        .fieldName("既存項目").fieldType(FieldType.TEXT).build();
                em.persist(oldField);
                em.persist(ServiceRecordValueEntity.builder()
                        .serviceRecordId(recordId).fieldId(oldField.getId()).value("既存値").build());
            }
            return new Fixture(id, slug, actor, recordId, newField.getId());
        });
    }

    private void deleteParent(Fixture fixture) {
        teamService.deleteTeam(fixture.id, fixture.actor);
    }

    private void assertParentDeleted(Fixture f) {
        Integer deleted = new TransactionTemplate(manager).execute(status ->
                parentRows(f, " AND deleted_at IS NOT NULL").size());
        assertThat(deleted).isEqualTo(1);
    }

    private List<?> parentRows(Fixture f, String condition) {
        return em.createNativeQuery("SELECT id FROM teams WHERE id=:id AND slug=:slug" + condition)
                .setParameter("id", f.id).setParameter("slug", f.slug).getResultList();
    }

    private void cleanup(Fixture f) {
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            assertThat(parentRows(f, "")).hasSize(1);
            em.createNativeQuery("""
                    DELETE v FROM service_record_values v JOIN service_records r ON v.service_record_id=r.id
                    WHERE r.team_id=:id
                    """).setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM service_records WHERE team_id=:id")
                    .setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM service_record_fields WHERE team_id=:id")
                    .setParameter("id", f.id).executeUpdate();
            em.createNativeQuery("DELETE FROM memberships WHERE scope_type='TEAM' AND scope_id=:id AND user_id=:actor")
                    .setParameter("id", f.id).setParameter("actor", f.actor).executeUpdate();
            em.createNativeQuery("DELETE FROM user_roles WHERE team_id=:id AND user_id=:actor")
                    .setParameter("id", f.id).setParameter("actor", f.actor).executeUpdate();
            ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, "TEAM", f.id);
            em.createNativeQuery("DELETE FROM teams WHERE id=:id AND slug=:slug")
                    .setParameter("id", f.id).setParameter("slug", f.slug).executeUpdate();
            em.createNativeQuery("DELETE FROM users WHERE id=:actor").setParameter("actor", f.actor).executeUpdate();
        });
    }

    private record Fixture(Long id, String slug, Long actor, Long record, Long newField) {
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
                                + "VALUES (:email, :emailLookup, 'RECORDRACE', 'テスト', 'RECORDRACE テスト', 'ACTIVE', "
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
