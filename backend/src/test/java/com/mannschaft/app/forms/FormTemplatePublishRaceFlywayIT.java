package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 検分の決着 E3: テンプレートの公開と項目の更新がすれ違っても、
 * 公開できない選択肢を持ったまま公開中にならない。
 *
 * <p>別のトランザクションがテンプレート行を排他ロックしている間に、1件目がロック待ちに入ったことを
 * DB で確かめてから2件目を送り、2件目が共通親行を待ってから放す。項目表の外部キーは Flyway の実スキーマにしか無い。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("フォームの公開と項目更新の直列化（E3・実スキーマ）")
class FormTemplatePublishRaceFlywayIT extends AbstractFlywaySchemaIntegrationTest {

    private static final int WAIT_SECONDS = 60;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private PlatformTransactionManager txManager;
    @PersistenceContext private EntityManager em;

    private FormSubmissionTestData data;

    @BeforeEach
    void createData() {
        data = new FormSubmissionTestData(em, txManager, mvc, mapper);
        data.create();
    }

    @AfterEach
    void deleteData() {
        if (data.scopeId != null) {
            data.inTx(() -> {
                for (Scope scope : Scope.values()) {
                    ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(em, scope.name(), data.scopeId);
                }
                return null;
            });
        }
        data.delete();
    }

    private Long draft(Scope scope) {
        return data.template(scope, t -> t.status(FormStatus.DRAFT),
                field("choice", FormFieldType.SELECT, false).optionsJson("[\"A\"]"));
    }

    private Supplier<Res> publish(Scope scope, Long templateId) {
        return () -> data.call(HttpMethod.POST, data.admin, path(scope, templateId) + "/publish", null);
    }

    /** 公開できない（選択肢が0件の）項目へ差し替える更新。下書きなら保存でき、公開中なら拒否される。 */
    private Supplier<Res> breakOptions(Scope scope, Long templateId) {
        return () -> data.call(HttpMethod.PUT, data.admin, path(scope, templateId),
                Map.of("fields", List.of(Map.of("fieldKey", "replaced", "fieldLabel", "項目",
                        "fieldType", "SELECT", "optionsJson", "[]"))));
    }

    private String path(Scope scope, Long templateId) {
        return "/" + scope.path + "/" + data.scopeId + "/form-templates/" + templateId;
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E3: 公開が先に待っている場合、後の更新は公開中として検査され 400 FORM_023")
    void E3_公開が先(Scope scope) throws Exception {
        Long templateId = draft(scope);

        List<Res> results = inOrder(templateId, publish(scope, templateId), breakOptions(scope, templateId));

        assertThat(results.get(0).status()).as(results.get(0).body()).isEqualTo(200);
        assertThat(results.get(1).error()).as(results.get(1).body()).isEqualTo("400 FORM_023");
        assertThat(state(templateId)).isEqualTo("PUBLISHED [\"A\"]");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("E3: 更新が先に待っている場合、後の公開は更新後の項目を検査して 400 FORM_023")
    void E3_更新が先(Scope scope) throws Exception {
        Long templateId = draft(scope);

        List<Res> results = inOrder(templateId, breakOptions(scope, templateId), publish(scope, templateId));

        assertThat(results.get(0).status()).as(results.get(0).body()).isEqualTo(200);
        assertThat(results.get(1).error()).as(results.get(1).body()).isEqualTo("400 FORM_023");
        assertThat(state(templateId)).isEqualTo("DRAFT []");
    }

    private String state(Long templateId) {
        return data.inTx(() -> String.valueOf(em.createNativeQuery("SELECT CONCAT(t.status, ' ', f.options_json) "
                        + "FROM form_templates t JOIN form_template_fields f ON f.template_id = t.id WHERE t.id = :id")
                .setParameter("id", templateId).getSingleResult()));
    }

    private List<Res> inOrder(Long templateId, Supplier<Res> first, Supplier<Res> second) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(3)) {
            Future<?> holder = executor.submit(() -> data.inTx(() -> {
                em.createNativeQuery("SELECT id FROM form_templates WHERE id = :id FOR UPDATE")
                        .setParameter("id", templateId).getSingleResult();
                locked.countDown();
                awaitQuietly(release);
                return null;
            }));
            try {
                assertThat(locked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                Future<Res> one = executor.submit(first::get);
                awaitWaiter("form_templates", one);
                Future<Res> two = executor.submit(second::get);
                awaitWaiter("scope_lifecycle_locks", two);
                release.countDown();
                return List.of(one.get(WAIT_SECONDS, TimeUnit.SECONDS), two.get(WAIT_SECONDS, TimeUnit.SECONDS));
            } finally {
                release.countDown();
                holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    private void awaitWaiter(String table, Future<Res> latest) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var statement = root.createStatement()) {
            while (true) {
                try (var rows = statement.executeQuery("SELECT COUNT(DISTINCT ENGINE_TRANSACTION_ID) "
                        + "FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = '" + MYSQL.getDatabaseName()
                        + "' AND OBJECT_NAME = '" + table + "' AND LOCK_STATUS = 'WAITING'")) {
                    rows.next();
                    if (rows.getInt(1) > 0) {
                        return;
                    }
                }
                assertThat(latest.isDone()).as("%s のロックを待たずに応答した", table).isFalse();
                assertThat(System.nanoTime()).as("%s のロック待ちに入らない", table).isLessThan(deadline);
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
            }
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
