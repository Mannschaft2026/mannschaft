package com.mannschaft.app.circulation;

import com.mannschaft.app.circulation.service.CirculationAttachmentCommitResponseLoss;
import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.service.CirculationAttachmentRegistrationService;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261227-0758: 先行の登録のトランザクションがまだ決着していない間の、後始末と再登録。
 *
 * <p>別のトランザクションが文書の行のロックを持ち、添付の行を未コミットで挿入した状態を作る。
 * 決着させるのは、後始末の確認や再登録がその行のロック待ちに入ったのを {@code performance_schema.data_lock_waits} で
 * 観測するか、待たずに要求が終わってしまった後（固定時間の待機で順序を仮定しない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 決着していない登録の実体を消さない")
class CirculationAttachmentUploadUnsettledCommitIT extends AbstractCirculationAttachmentFlowIT {

    private static final long WAIT_SECONDS = 60;

    @Autowired private CirculationAttachmentRegistrationService registrationService;

    @Autowired private StorageAclService storageAclService;

    private Runnable uninstall = () -> { };
    private Runnable restoreClock = () -> { };

    @AfterEach
    void removeInterposer() {
        uninstall.run();
        restoreClock.run();
    }

    @ParameterizedTest(name = "{displayName} [先行がコミット={0}]")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-8 応答が失われた登録が未決着なら決着を待ち、コミットされたら実体を残し、ロールバックされたら消す")
    void 未決着の登録は決着を待って後始末する(boolean commits) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch settle = new CountDownLatch(1);
        AtomicBoolean answered = new AtomicBoolean();
        AtomicBoolean waitedForLock = new AtomicBoolean();
        AtomicReference<Set<String>> keysBeforeSettlement = new AtomicReference<>();
        AtomicReference<CompletableFuture<Void>> preceding = new AtomicReference<>();
        AtomicReference<CompletableFuture<Void>> observer = new AtomicReference<>();
        uninstall = CirculationAttachmentCommitResponseLoss.install(registrationService, register -> {
            preceding.set(CompletableFuture.runAsync(() ->
                    new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                        register.run();
                        inserted.countDown();
                        awaitLatch(settle);
                        if (!commits) {
                            status.setRollbackOnly();
                        }
                    })));
            awaitLatch(inserted);
            observer.set(CompletableFuture.runAsync(() -> {
                await().atMost(Duration.ofSeconds(WAIT_SECONDS)).pollInterval(Duration.ofMillis(20))
                        .until(() -> {
                            waitedForLock.set(documentLockWaits() > 0);
                            return waitedForLock.get() || answered.get();
                        });
                keysBeforeSettlement.set(storage.confirmedKeys());
                settle.countDown();
            }));
            throw new TransactionSystemException("COMMIT の応答が失われた");
        });

        Response response;
        try {
            response = register(scope.creator(), documentId, file);
        } finally {
            answered.set(true);
            if (observer.get() != null) {
                observer.get().get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        }
        preceding.get().get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(waitedForLock).as("後始末の確認は先行の決着を待つ").isTrue();
        assertThat(keysBeforeSettlement.get()).as("決着の前に実体を消さない").hasSize(1);
        DbState after = state(scope, documentId);
        if (commits) {
            assertStatus(response, 201);
            String confirmedKey = data(response).path("fileKey").asText();
            assertThat(after.attachmentIds()).hasSize(1);
            assertConfirmedObjects(Set.of(confirmedKey));
            assertThat(keysBeforeSettlement.get()).containsExactly(confirmedKey);
            assertThat(storage.exists(file.fileKey())).as("一時側は片付いている").isFalse();
        } else {
            assertStatus(response, 500);
            assertThat(after.attachmentIds()).isEmpty();
            assertConfirmedObjects(Set.of());
            assertThat(storage.exists(file.fileKey())).as("再送できるよう一時側は残る").isTrue();
        }
    }

    @ParameterizedTest(name = "{displayName} [先行がコミット={0}]")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-8 先行が束縛済み・未コミットのまま期限を越えたら、再登録は決着を待って結果を決める")
    void 期限を越えた再登録は先行の決着を待つ(boolean commits) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        CountDownLatch claimed = new CountDownLatch(1);
        CountDownLatch settle = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        uninstall = CirculationAttachmentCommitResponseLoss.around(registrationService, register -> () -> {
            if (!first.getAndSet(false)) {
                return register.get();
            }
            return new TransactionTemplate(transactionManager).execute(status -> {
                AttachmentResponse response = register.get();
                claimed.countDown();
                awaitLatch(settle);
                if (!commits) {
                    throw new IllegalStateException("先行はコミットできなかった");
                }
                return response;
            });
        });
        CompletableFuture<Response> preceding = CompletableFuture.supplyAsync(() -> registerUnchecked(
                scope, documentId, file));
        AtomicBoolean waitedForLock = new AtomicBoolean();
        Response retried;
        try {
            awaitLatch(claimed);
            // 台帳の束縛（期限内）は済んだが未コミット。ここでアプリの時計だけを期限の先へ進める
            expireByApplicationClock();
            CompletableFuture<Response> retry = CompletableFuture.supplyAsync(() -> registerUnchecked(
                    scope, documentId, file));
            await().atMost(Duration.ofSeconds(WAIT_SECONDS)).pollInterval(Duration.ofMillis(20))
                    .until(() -> {
                        waitedForLock.set(documentLockWaits() > 0);
                        return waitedForLock.get() || retry.isDone();
                    });
            settle.countDown();
            retried = retry.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            settle.countDown();
        }
        Response precedingResponse = preceding.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertThat(waitedForLock).as("再登録は先行の決着を待つ: " + retried.body()).isTrue();
        DbState after = state(scope, documentId);
        if (commits) {
            assertStatus(precedingResponse, 201);
            assertStatus(retried, 201);
            assertThat(data(retried).path("id").asLong()).isEqualTo(data(precedingResponse).path("id").asLong());
            assertThat(data(retried).path("fileKey")).isEqualTo(data(precedingResponse).path("fileKey"));
            assertThat(after.attachmentIds()).hasSize(1);
            assertConfirmedObjects(Set.of(data(retried).path("fileKey").asText()));
        } else {
            assertStatus(precedingResponse, 500);
            assertError(retried, 409, "STORAGE_007");
            assertThat(after.attachmentIds()).isEmpty();
            assertConfirmedObjects(Set.of());
        }
    }

    private Response registerUnchecked(Scope scope, Long documentId, Pending file) {
        try {
            return register(scope.creator(), documentId, file);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 台帳の期限判定に使う時計を、署名の有効期限より先へ進める（{@link #removeInterposer} で戻す）。 */
    private void expireByApplicationClock() {
        StorageAclService target = AopTestUtils.getUltimateTargetObject(storageAclService);
        Clock original = (Clock) ReflectionTestUtils.getField(target, "clock");
        ReflectionTestUtils.setField(target, "clock", Clock.offset(original, Duration.ofHours(1)));
        restoreClock = () -> ReflectionTestUtils.setField(target, "clock", original);
    }

    private int documentLockWaits() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = 'circulation_documents'
                """, Integer.class);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("相手の手順が進まない");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
