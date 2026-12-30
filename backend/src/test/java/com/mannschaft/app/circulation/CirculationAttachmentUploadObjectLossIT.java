package com.mannschaft.app.circulation;

import com.mannschaft.app.common.storage.StorageErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261227-0758: 登録した添付の実体が、同じ fileKey の別の要求や後始末・保存先の障害で変わらず、失われないこと。
 *
 * <p>同じ fileKey の要求2件の並びを、保存先の偽物への割り込みで決定的に作る。どの要求も自分だけのキーへコピーするので、
 * 上書きも後始末も、登録済みの実体には届かない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 登録した添付の実体が変わらず、失われない")
class CirculationAttachmentUploadObjectLossIT extends AbstractCirculationAttachmentFlowIT {

    private static final String REPLACED = "同じ大きさの別の中身";

    @ParameterizedTest(name = "{displayName} [配布開始の後={0}]")
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-19/AC-20 事前検査を通った2件目が、1件目の登録の後に同じ大きさの別の中身のコピーを終えても、渡る中身は変わらない")
    void 後から終わるコピーは登録済みの中身を変えない(boolean activated) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Response> first = new AtomicReference<>();
        // 2件目が事前検査と一時側の確認を終え、コピーを始める直前に、1件目を最後まで走らせて一時側を差し替える
        storage.beforeCopy(() -> {
            if (interrupted.compareAndSet(false, true)) {
                first.set(inAnotherThread(() -> register(scope.creator(), documentId, file)));
                if (activated) {
                    assertStatus(inAnotherThread(() ->
                            documentAction(scope, scope.admin(), documentId, "activate")), 200);
                }
                storage.put(file.fileKey(), REPLACED, file.size());
            }
        });

        Response second = register(scope.creator(), documentId, file);

        assertStatus(first.get(), 201);
        assertThat(storage.calls(InMemoryObjectStorage.Op.COPY)).as("2件ともコピーまで進んだ").hasSize(2);
        assertDownloadedBytes(scope.creator(), documentId, first.get(), file.content());
        if (activated) {
            assertError(second, 409, "CIRCULATION_005");
            assertDownloadedBytes(scope.recipient(), documentId, first.get(), file.content());
        } else {
            assertSameAttachment(second, first.get());
        }
        assertThat(state(scope, documentId).attachmentIds()).hasSize(1);
        assertConfirmedObjects(Set.of(data(first.get()).path("fileKey").asText()));
    }

    @Test
    @DisplayName("AC-20 1件目の登録で一時側が消え、2件目のコピーが失敗しても、2件目には登録済みの添付を返す")
    void コピー元が先に消えた側にも登録済みの添付を返す() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Response> first = new AtomicReference<>();
        storage.beforeCopy(() -> {
            if (interrupted.compareAndSet(false, true)) {
                first.set(inAnotherThread(() -> register(scope.creator(), documentId, file)));
            }
        });

        Response second = register(scope.creator(), documentId, file);

        assertStatus(first.get(), 201);
        assertSameAttachment(second, first.get());
        assertDownloadedBytes(scope.creator(), documentId, second, file.content());
        assertConfirmedObjects(Set.of(data(second).path("fileKey").asText()));
    }

    @ParameterizedTest(name = "{displayName} [後始末の削除も失敗={0}]")
    @ValueSource(booleans = {false, true})
    @DisplayName("AC-8 同じ fileKey の片方が登録に失敗して後始末しても、もう片方のコピー先には触れない。コピーし直しにも頼らない")
    void 失敗した側の後始末が成功した側の実体を消さない(boolean cleanupFails) throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Response> loser = new AtomicReference<>();
        // 成功する側がコピー先を確かめた直後・DB へ登録する前に、同じ要求を最後まで走らせて容量不足で失敗させる
        storage.afterConfirmedSizeCheck(() -> {
            if (interrupted.compareAndSet(false, true)) {
                Set<String> winnersCopy = storage.confirmedKeys();
                assertThat(winnersCopy).hasSize(1);
                storage.afterCopy(() -> {
                    setPlanBytes(scope, 0);
                    if (cleanupFails) {
                        storage.failOn(InMemoryObjectStorage.Op.DELETE, StorageErrorCode.DELETE_FAILED);
                    }
                });
                loser.set(inAnotherThread(() -> register(scope.creator(), documentId, file)));
                assertThat(storage.confirmedKeys()).as("成功する側のコピー先が残っている").containsAll(winnersCopy);
                storage.afterCopy(() -> { });
                storage.recover();
                setPlanBytes(scope, 1024 * MB);
            }
        });

        Response winner = register(scope.creator(), documentId, file);

        assertError(loser.get(), 409, "STORAGE_QUOTA_001");
        assertStatus(winner, 201);
        assertThat(storage.calls(InMemoryObjectStorage.Op.COPY)).as("コピーは1件につき1回だけ").hasSize(2);
        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).hasSize(1);
        assertThat(after.attachmentCount()).isEqualTo(1);
        assertDownloadedBytes(scope.creator(), documentId, winner, file.content());
        assertThat(storage.exists(file.fileKey())).as("一時側は片付いている").isFalse();
        if (!cleanupFails) {
            assertConfirmedObjects(Set.of(data(winner).path("fileKey").asText()));
        }
    }

    @Test
    @DisplayName("AC-8 登録が確定した後は、保存先がすべて落ちても 201（5xx なのに登録だけ残ることが無い）。再送も同じ添付を返す")
    void 確定後の保存先の障害は登録の結果を変えない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        // DB への登録の前の最後のやり取り（コピー先の確認）が済んだ時から、保存先のすべての操作を失敗させる
        storage.afterConfirmedSizeCheck(() -> {
            storage.failOn(InMemoryObjectStorage.Op.HEAD, StorageErrorCode.DOWNLOAD_FAILED);
            storage.failOn(InMemoryObjectStorage.Op.COPY, StorageErrorCode.UPLOAD_FAILED);
            storage.failOn(InMemoryObjectStorage.Op.DELETE, StorageErrorCode.DELETE_FAILED);
        });

        Response registered = register(scope.creator(), documentId, file);

        assertStatus(registered, 201);
        DbState after = state(scope, documentId);
        assertThat(after.attachmentIds()).hasSize(1);

        Response resentWhileDown = register(scope.creator(), documentId, file);
        storage.afterConfirmedSizeCheck(() -> { });
        storage.recover();
        Response resent = register(scope.creator(), documentId, file);

        assertSameAttachment(resentWhileDown, registered);
        assertSameAttachment(resent, registered);
        assertThat(state(scope, documentId)).as("二重に登録・計上しない").isEqualTo(after);
        assertDownloadedBytes(scope.creator(), documentId, resent, file.content());
        assertThat(storage.exists(file.fileKey())).as("残っていた一時側は再送で片付く").isFalse();
    }

    /** どちらも成功し、同じ添付（ID も確定キーも）を返していること。 */
    private void assertSameAttachment(Response actual, Response expected) throws Exception {
        assertStatus(expected, 201);
        assertStatus(actual, 201);
        assertThat(data(actual).path("id").asLong()).isEqualTo(data(expected).path("id").asLong());
        assertThat(data(actual).path("fileKey").asText()).isEqualTo(data(expected).path("fileKey").asText());
    }

    private void assertDownloadedBytes(Long reader, Long documentId, Response registration, String expected)
            throws Exception {
        Response download = downloadUrl(reader, documentId, data(registration).path("id").asLong());
        assertStatus(download, 200);
        String content = storage.getByUrl(data(download).path("downloadUrl").asText());
        assertThat(content).as("実体がある").isNotNull();
        assertThat(content.getBytes(StandardCharsets.UTF_8)).isEqualTo(expected.getBytes(StandardCharsets.UTF_8));
    }

    private static Response inAnotherThread(java.util.concurrent.Callable<Response> action) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return action.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).orTimeout(60, TimeUnit.SECONDS).join();
    }
}
