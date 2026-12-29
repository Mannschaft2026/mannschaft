package com.mannschaft.app.circulation;

import com.mannschaft.app.common.storage.StorageErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261227-0758: 登録した添付の実体が失われないこと（同じ fileKey の同時登録の後始末と、確定後の復元）。
 *
 * <p>同じ fileKey の登録は同じ確定キーへコピーする。片方が DB への登録に失敗して後始末でコピー先を消し、その後に
 * もう片方が登録を確定する並びを、保存先の偽物への割り込みで決定的に作る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261227-0758 登録した添付の実体が失われない")
class CirculationAttachmentUploadObjectLossIT extends AbstractCirculationAttachmentFlowIT {

    @Test
    @DisplayName("同じ fileKey の片方が登録に失敗してコピー先を消しても、もう片方が登録した添付の実体は残る")
    void 失敗した側の後始末が成功した側の実体を消さない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        String confirmedKey = confirmedKey(file.fileKey());
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Response> loser = new AtomicReference<>();
        // 成功する側がコピー先を確かめた直後・DB へ登録する前に、同じ要求を最後まで走らせて容量不足で失敗させる
        storage.afterConfirmedSizeCheck(() -> {
            if (interrupted.compareAndSet(false, true)) {
                storage.afterCopy(() -> setPlanBytes(scope, 0));
                loser.set(inAnotherThread(scope, documentId, file));
                assertThat(storage.exists(confirmedKey)).as("失敗した側がコピー先を消した").isFalse();
                storage.afterCopy(() -> { });
                setPlanBytes(scope, 1024 * MB);
            }
        });

        Response winner = register(scope.creator(), documentId, file);

        assertError(loser.get(), 409, "STORAGE_QUOTA_001");
        assertStatus(winner, 201);
        assertThat(state(scope, documentId).attachmentIds()).hasSize(1);
        assertDownloadable(scope, documentId, winner, file);
        assertThat(storage.exists(file.fileKey())).as("一時側は片付いている").isFalse();
    }

    @Test
    @DisplayName("登録を確定した後に保存先の確認が失敗したら 5xx。一時側は残り、同じ fileKey の再送で同じ添付が返って実体もそろう")
    void 確定後の確認に失敗しても再送で復元する() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        // コピー先の確認は通り、DB への登録の後の確認から保存先が落ちる。その間にコピー先も失われた状態にする
        storage.afterConfirmedSizeCheck(() -> {
            storage.failOn(InMemoryObjectStorage.Op.HEAD, StorageErrorCode.DOWNLOAD_FAILED);
            storage.remove(confirmedKey(file.fileKey()));
        });

        Response interrupted = register(scope.creator(), documentId, file);

        assertThat(interrupted.status()).as(interrupted.body()).isGreaterThanOrEqualTo(500);
        assertThat(storage.exists(file.fileKey())).as("復元に使う一時側は残っている").isTrue();
        DbState registered = state(scope, documentId);
        assertThat(registered.attachmentIds()).hasSize(1);

        storage.afterConfirmedSizeCheck(() -> { });
        storage.recover();
        Response resent = register(scope.creator(), documentId, file);

        assertStatus(resent, 201);
        assertThat(data(resent).path("id").asLong()).isEqualTo(registered.attachmentIds().get(0));
        assertThat(state(scope, documentId)).as("二重に登録・計上しない").isEqualTo(registered);
        assertDownloadable(scope, documentId, resent, file);
    }

    @Test
    @DisplayName("登録の直後に回覧が削除されて実体が消えていたら、戻した実体も残さない")
    void 削除された回覧の実体を復活させない() throws Exception {
        Scope scope = newScope("TEAM");
        Long documentId = newDraft(scope);
        Pending file = uploaded(scope, documentId, scope.creator(), PDF, 100L);
        AtomicBoolean interrupted = new AtomicBoolean();
        storage.beforeConfirmedExistenceCheck(() -> {
            if (interrupted.compareAndSet(false, true)) {
                assertStatus(inAnotherThread(() -> deleteDocument(scope, scope.admin(), documentId)), 204);
                assertConfirmedObjects(Set.of());
            }
        });

        register(scope.creator(), documentId, file);

        assertThat(interrupted).as("登録の確定後の確認に割り込んだ").isTrue();
        assertConfirmedObjects(Set.of());
        assertThat(storage.exists(file.fileKey())).as("一時側も残らない").isFalse();
    }

    private void assertDownloadable(Scope scope, Long documentId, Response registration, Pending file)
            throws Exception {
        assertThat(storage.exists(confirmedKey(file.fileKey()))).as("確定側の実体").isTrue();
        Response download = downloadUrl(scope.creator(), documentId, data(registration).path("id").asLong());
        assertStatus(download, 200);
        assertThat(storage.getByUrl(data(download).path("downloadUrl").asText())).isEqualTo(file.content());
    }

    private Response inAnotherThread(Scope scope, Long documentId, Pending file) {
        return inAnotherThread(() -> register(scope.creator(), documentId, file));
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
