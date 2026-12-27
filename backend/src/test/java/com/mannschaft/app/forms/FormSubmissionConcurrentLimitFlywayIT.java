package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest;
import com.mannschaft.app.support.test.SwitchableSqlObservation;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.Arrays;
import java.util.function.Function;
import org.springframework.http.HttpMethod;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static com.mannschaft.app.forms.FormSubmissionTestData.text;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261226-0551 追補 S6: 上限1のフォームへ、同じ人が「作成+即時提出」を同時に2件送る。
 *
 * <p>Flyway の実スキーマで動かす。{@code form_submissions.template_id} の外部キー（V5.038）は Entity から作る
 * スキーマには無く、提出の INSERT がテンプレート行の共有ロックを取ることで起きるデッドロックを再現できないため。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractFlywaySchemaIntegrationTest#isDockerAvailable")
@DisplayName("フォームの同時提出と上限の契約（S6・実スキーマ）")
class FormSubmissionConcurrentLimitFlywayIT extends AbstractFlywaySchemaIntegrationTest {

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
        data.delete();
    }

    private Long limitedToOne(Scope scope) {
        return data.template(scope, t -> t.maxSubmissionsPerUser(1), field("name", FormFieldType.TEXT, true));
    }

    private Res createAndSubmit(Scope scope, Long templateId) {
        return data.createSubmission(scope, templateId, true, List.of(text("name", "値")));
    }

    private void assertOneSucceeded(Long templateId, Res first, Res second) {
        assertThat(List.of(first.status(), second.status()))
                .as("成功は1件・もう片方は409（500にしない）: %s / %s", first.body(), second.body())
                .containsExactlyInAnyOrder(201, 409);
        assertThat(data.statuses(templateId)).as("提出済みはちょうど1件").containsExactly("SUBMITTED");
        assertThat(data.submissionCount(templateId)).isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("S6: 同時に始めた2件の作成+即時提出は、成功1件・409が1件・提出済み1件になる")
    void S6_同時開始(Scope scope) throws Exception {
        Long templateId = limitedToOne(scope);
        CyclicBarrier start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Res> first = executor.submit(() -> {
                start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                return createAndSubmit(scope, templateId);
            });
            Future<Res> second = executor.submit(() -> {
                start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                return createAndSubmit(scope, templateId);
            });

            assertOneSucceeded(templateId, first.get(WAIT_SECONDS, TimeUnit.SECONDS),
                    second.get(WAIT_SECONDS, TimeUnit.SECONDS));
        }
    }

    /**
     * 重なりを確実に作る版。別のトランザクションがテンプレート行を排他ロックしている間に2件を送り、
     * 2件ともその行のロック待ちに入ったことを DB で確かめてから同時に放す。
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("S6: 2件ともテンプレート行のロック待ちに入ってから同時に進めても、成功1件・409が1件・提出済み1件になる")
    void S6_両方がロック待ちに入ってから進める(Scope scope) throws Exception {
        Long templateId = limitedToOne(scope);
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
                Future<Res> first = executor.submit(() -> createAndSubmit(scope, templateId));
                Future<Res> second = executor.submit(() -> createAndSubmit(scope, templateId));
                awaitTwoWaiters(first, second);
                release.countDown();

                assertOneSucceeded(templateId, first.get(WAIT_SECONDS, TimeUnit.SECONDS),
                        second.get(WAIT_SECONDS, TimeUnit.SECONDS));
            } finally {
                release.countDown();
                holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    // ── M: 承認と本人の更新・削除の同時実行 ─────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("M2: 承認が先に並んだ本人の更新は409になり、承認した値は変わらない")
    void M2_承認と同時の更新(Scope scope) throws Exception {
        assertApprovalWins(scope, id -> data.put(scope, id, false, List.of(text("name", "直した"))));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("M1: 承認が先に並んだ本人の削除は409になり、承認した提出は消えない")
    void M1_承認と同時の削除(Scope scope) throws Exception {
        assertApprovalWins(scope, id -> data.call(HttpMethod.DELETE, data.owner,
                data.submissionsPath(scope.path, data.scopeId) + "/" + id, null));
    }

    /**
     * 提出行を別のトランザクションでロックしている間に、承認 → 本人の書き込みの順で行ロック待ちに並べてから放す。
     */
    private void assertApprovalWins(Scope scope, Function<Long, Res> ownerWrite) throws Exception {
        Long templateId = data.template(scope, t -> t.requiresApproval(true).allowEditAfterSubmit(true),
                field("name", FormFieldType.TEXT, true));
        Long id = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "元"));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(3)) {
            Future<?> holder = executor.submit(() -> hold("form_submissions", id, locked, release));
            try {
                assertThat(locked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                Future<Res> approval = executor.submit(() -> data.call(HttpMethod.POST, data.admin,
                        "/" + scope.path + "/" + data.scopeId + "/form-templates/" + templateId
                                + "/submissions/" + id + "/approve", null));
                awaitWaiters("form_submissions", 1, approval);
                Future<Res> writing = executor.submit(() -> ownerWrite.apply(id));
                awaitWaiters("form_submissions", 2, approval, writing);
                release.countDown();
                Res approved = approval.get(WAIT_SECONDS, TimeUnit.SECONDS);
                Res written = writing.get(WAIT_SECONDS, TimeUnit.SECONDS);

                assertThat(approved.status()).as(approved.body()).isEqualTo(200);
                assertThat(written.error()).as(written.body()).isEqualTo("409 FORM_005");
                assertThat(data.status(id)).isEqualTo("APPROVED");
                assertThat(data.deleted(id)).isFalse();
                assertThat(data.texts(id)).containsExactly("name=元");
            } finally {
                release.countDown();
                holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    // ── G2: 上限の件数の数え方が、別の提出の行を巻き込まない ─────────────────

    /** 応答が返るまで待つ上限。行ロック待ち（innodb_lock_wait_timeout 既定50秒）より短くする。 */
    private static final int UNBLOCKED_SECONDS = 20;

    /** 索引の選ばれ方を「フォームには提出が多く、利用者には少ない」形にするための、他人の提出の件数。 */
    private static final int OTHERS = 300;

    private Long busyTemplate(Scope scope) {
        Long templateId = data.template(scope, t -> t.maxSubmissionsPerUser(5),
                field("name", FormFieldType.TEXT, true));
        data.inTx(() -> {
            for (int i = 0; i < OTHERS; i++) {
                em.createNativeQuery("INSERT INTO form_submissions (template_id, scope_type, scope_id, status, "
                                + "submitted_by, submission_count_for_user, version, created_at, updated_at) "
                                + "VALUES (:t, :type, :scope, 'SUBMITTED', :user, 1, 0, NOW(), NOW())")
                        .setParameter("t", templateId).setParameter("type", scope.path)
                        .setParameter("scope", data.scopeId).setParameter("user", 7_000_000_000L + i)
                        .executeUpdate();
            }
            return null;
        });
        return templateId;
    }

    private Long draftOf(Scope scope, Long templateId) {
        return data.submission(scope, templateId, SubmissionStatus.DRAFT, storedText("name", "値"));
    }

    /** 件数の問い合わせ（template_id と submitted_by の条件）で MySQL が選ぶ索引を記録する。 */
    private void explainCount(Long templateId) {
        data.inTx(() -> {
            em.createNativeQuery("ANALYZE TABLE form_submissions").getResultList();
            Object[] plan = (Object[]) em.createNativeQuery("EXPLAIN SELECT * FROM form_submissions "
                            + "WHERE template_id = :t AND submitted_by = :u AND status <> 'DRAFT' "
                            + "AND tournament_submission_requirement_id IS NULL AND deleted_at IS NULL FOR UPDATE")
                    .setParameter("t", templateId).setParameter("u", data.owner).getSingleResult();
            System.out.println("G2 EXPLAIN type=" + plan[4] + " possible_keys=" + plan[5] + " key=" + plan[6]);
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G2: 別のフォーム2つの下書きを同じ人が同時に提出すると、両方成功する（デッドロックしない）")
    void G2_別フォームの同時提出は両方成功する(Scope scope) throws Exception {
        Long first = busyTemplate(scope);
        Long second = busyTemplate(scope);
        Long firstDraft = draftOf(scope, first);
        Long secondDraft = draftOf(scope, second);
        explainCount(first);

        OwnRowBarrier barrier = new OwnRowBarrier();
        SwitchableSqlObservation.install(barrier);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Res> one = executor.submit(() -> data.submit(scope, firstDraft));
            Future<Res> two = executor.submit(() -> data.submit(scope, secondDraft));
            Res a = one.get(WAIT_SECONDS * 2L, TimeUnit.SECONDS);
            Res b = two.get(WAIT_SECONDS * 2L, TimeUnit.SECONDS);

            assertThat(barrier.arrived.get()).as("2件とも自分の提出行をロックしてから先へ進んだ").isEqualTo(2);
            assertThat(List.of(a.status(), b.status())).as("%s / %s", a.body(), b.body()).containsExactly(200, 200);
            assertThat(data.status(firstDraft)).isEqualTo("SUBMITTED");
            assertThat(data.status(secondDraft)).isEqualTo("SUBMITTED");
        } finally {
            SwitchableSqlObservation.uninstall(barrier);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G2: 上限1・下書き2件の同時 submit は、成功1件・409が1件になる")
    void G2_下書き2件の同時submit(Scope scope) throws Exception {
        Long templateId = limitedToOne(scope);
        Long first = draftOf(scope, templateId);
        Long second = draftOf(scope, templateId);

        assertOneOfDraftsSubmitted(templateId, () -> data.submit(scope, first), () -> data.submit(scope, second));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G2: 上限1・下書き2件の同時 PUT 即時提出は、成功1件・409が1件になる")
    void G2_下書き2件の同時PUT即時提出(Scope scope) throws Exception {
        Long templateId = limitedToOne(scope);
        Long first = draftOf(scope, templateId);
        Long second = draftOf(scope, templateId);

        assertOneOfDraftsSubmitted(templateId,
                () -> data.put(scope, first, true, List.of(text("name", "一"))),
                () -> data.put(scope, second, true, List.of(text("name", "二"))));
    }

    private void assertOneOfDraftsSubmitted(Long templateId, Supplier<Res> first, Supplier<Res> second)
            throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(3)) {
            Future<?> holder = executor.submit(() -> hold("form_templates", templateId, locked, release));
            try {
                assertThat(locked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                Future<Res> one = executor.submit(first::get);
                Future<Res> two = executor.submit(second::get);
                awaitTwoWaiters(one, two);
                release.countDown();
                Res a = one.get(WAIT_SECONDS, TimeUnit.SECONDS);
                Res b = two.get(WAIT_SECONDS, TimeUnit.SECONDS);

                assertThat(List.of(a.status(), b.status())).as("%s / %s", a.body(), b.body())
                        .containsExactlyInAnyOrder(200, 409);
                assertThat(data.statuses(templateId)).containsExactlyInAnyOrder("SUBMITTED", "DRAFT");
                assertThat(data.submissionCount(templateId)).isEqualTo(1);
            } finally {
                release.countDown();
                holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G2: 同じフォームの別の提出行を PDF 生成がロックしていても、提出は待たされない")
    void G2_同じフォームの提出行がロック中でも待たない(Scope scope) throws Exception {
        Long templateId = busyTemplate(scope);
        Long printing = data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "出力中"));
        Long draft = draftOf(scope, templateId);

        assertNotBlockedBy(printing, () -> data.submit(scope, draft));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("G2: 別のフォームの提出行を PDF 生成がロックしていても、提出は待たされない")
    void G2_別フォームの提出行がロック中でも待たない(Scope scope) throws Exception {
        Long other = busyTemplate(scope);
        Long printing = data.submission(scope, other, SubmissionStatus.SUBMITTED, storedText("name", "出力中"));
        Long templateId = busyTemplate(scope);
        Long draft = draftOf(scope, templateId);
        explainCount(templateId);

        assertNotBlockedBy(printing, () -> data.submit(scope, draft));
    }

    /** {@code submissionId} の行を PDF 生成と同じく排他ロックしたまま、{@code action} が完了することを確かめる。 */
    private void assertNotBlockedBy(Long submissionId, Supplier<Res> action) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?> holder = executor.submit(() -> hold("form_submissions", submissionId, locked, release));
            try {
                assertThat(locked.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
                Future<Res> running = executor.submit(action::get);
                Res res;
                try {
                    res = running.get(UNBLOCKED_SECONDS, TimeUnit.SECONDS);
                } catch (TimeoutException e) {
                    throw new AssertionError("別の提出行のロックを待たされた", e);
                }
                assertThat(res.status()).as(res.body()).isEqualTo(200);
            } finally {
                release.countDown();
                holder.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        }
    }

    private Object hold(String table, Long id, CountDownLatch locked, CountDownLatch release) {
        return data.inTx(() -> {
            em.createNativeQuery("SELECT id FROM " + table + " WHERE id = :id FOR UPDATE")
                    .setParameter("id", id).getSingleResult();
            locked.countDown();
            awaitQuietly(release);
            return null;
        });
    }

    /**
     * 本人の提出行の排他取得（id と submitted_by の for update）が済んだところで、2件を待ち合わせる。
     * 2件とも相手の提出行がロックされた状態で件数を数えることになる。
     */
    private static final class OwnRowBarrier implements SwitchableSqlObservation.Observer {

        private static final Pattern OWN_ROW = Pattern.compile(
                "from form_submissions .*\\.id=\\?.*\\.submitted_by=\\?.* for update");

        private final CyclicBarrier barrier = new CyclicBarrier(2);
        private final AtomicInteger arrived = new AtomicInteger();

        @Override
        public Connection observe(Connection connection) {
            return proxy(Connection.class, connection, (method, args, result) ->
                    method.getName().equals("prepareStatement")
                            && OWN_ROW.matcher(((String) args[0]).toLowerCase()).find()
                            ? proxy(PreparedStatement.class, (PreparedStatement) result, (m, a, r) -> {
                                if (m.getName().equals("executeQuery")) {
                                    arrived.incrementAndGet();
                                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS);
                                }
                                return r;
                            })
                            : result);
        }

        private interface After {
            Object apply(Method method, Object[] args, Object result) throws Exception;
        }

        private static <T> T proxy(Class<T> type, T target, After after) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                    (self, method, args) -> {
                        Object result;
                        try {
                            result = method.invoke(target, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                        return after.apply(method, args, result);
                    }));
        }
    }

    /** テンプレート表の行ロックを待つトランザクションが2つになるまで観測する。 */
    private void awaitTwoWaiters(Future<Res> first, Future<Res> second) throws Exception {
        awaitWaiters("form_templates", 2, first, second);
    }

    /** {@code table} の行ロックを待つトランザクションが {@code count} 個になるまで観測する（固定時間の待機で順序を仮定しない）。 */
    private void awaitWaiters(String table, int count, Future<?>... requests) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             var statement = root.createStatement()) {
            while (true) {
                try (var rows = statement.executeQuery("SELECT COUNT(DISTINCT ENGINE_TRANSACTION_ID) "
                        + "FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = '" + MYSQL.getDatabaseName()
                        + "' AND OBJECT_NAME = '" + table + "' AND LOCK_STATUS = 'WAITING'")) {
                    rows.next();
                    if (rows.getInt(1) >= count) {
                        return;
                    }
                }
                assertThat(Arrays.stream(requests).noneMatch(Future::isDone))
                        .as(table + " の行ロックを待たずに応答した。直列化できていない").isTrue();
                assertThat(System.nanoTime()).as(table + " の行ロック待ちに入らない").isLessThan(deadline);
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
