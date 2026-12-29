package com.mannschaft.app.circulation;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageErrorCode;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;

/**
 * 外部の保存先（R2）の代わりになる、メモリ上の偽物（CMP-261227-0758 の試練用）。
 *
 * <p>キーごとの中身とサイズを持ち、署名 URL は発行したキーを指す。{@link #putByUrl} は利用者がブラウザから
 * アップロードするのと同じで、何度でも上書きできる。各操作が呼ばれた時点の実トランザクションの有無も記録する。
 * {@link R2StorageService} に新しい問い合わせメソッドを足したときは、ここにも同じ振る舞いを足すこと
 * （足さないと Mockito の既定値が返る）。</p>
 */
final class InMemoryObjectStorage {

    private static final String PUT_URL = "https://storage.test.invalid/put/";
    private static final String GET_URL = "https://storage.test.invalid/get/";

    /** 操作の種別。 */
    enum Op { SIGN_UPLOAD, HEAD, COPY, DELETE }

    /** 実体。大きなファイルを実際に作らずに済むよう、中身は印の文字列、サイズは別に持つ。 */
    record StoredObject(String content, long size) {
    }

    /** 呼び出しの記録（COPY の key はコピー先）。 */
    record Call(Op op, String key, boolean inTransaction) {
    }

    private final Map<String, StoredObject> objects = new ConcurrentHashMap<>();
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final Map<Op, StorageErrorCode> failures = new ConcurrentHashMap<>();
    private volatile Runnable beforeCopy = () -> { };
    private volatile Runnable afterCopy = () -> { };
    private volatile Runnable afterConfirmedSizeCheck = () -> { };
    private volatile Runnable beforeConfirmedExistenceCheck = () -> { };

    void install(R2StorageService mock) {
        given(mock.generateUploadUrl(anyString(), anyString(), any(Duration.class))).willAnswer(inv -> {
            String key = inv.getArgument(0);
            record(Op.SIGN_UPLOAD, key);
            Duration ttl = inv.getArgument(2);
            return new PresignedUploadResult(PUT_URL + key, key, ttl.toSeconds());
        });
        given(mock.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(inv -> GET_URL + inv.getArgument(0));
        given(mock.generateDownloadUrl(anyString(), any(Duration.class), nullable(String.class)))
                .willAnswer(inv -> GET_URL + inv.getArgument(0));
        given(mock.objectExists(anyString())).willAnswer(inv -> {
            String key = inv.getArgument(0);
            if (!key.startsWith("tmp/")) {
                beforeConfirmedExistenceCheck.run();
            }
            record(Op.HEAD, key);
            return objects.containsKey(key);
        });
        given(mock.getObjectSize(anyString())).willAnswer(inv -> {
            String key = inv.getArgument(0);
            record(Op.HEAD, key);
            StoredObject object = objects.get(key);
            if (object == null) {
                throw new BusinessException(StorageErrorCode.DOWNLOAD_FAILED);
            }
            if (!key.startsWith("tmp/")) {
                afterConfirmedSizeCheck.run();
            }
            return object.size();
        });
        willAnswer(inv -> {
            String source = inv.getArgument(0);
            String destination = inv.getArgument(1);
            beforeCopy.run();
            record(Op.COPY, destination);
            StoredObject object = objects.get(source);
            if (object == null) {
                throw new BusinessException(StorageErrorCode.UPLOAD_FAILED);
            }
            objects.put(destination, object);
            afterCopy.run();
            return null;
        }).given(mock).copyObject(anyString(), anyString());
        willAnswer(inv -> {
            String key = inv.getArgument(0);
            record(Op.DELETE, key);
            objects.remove(key);
            return null;
        }).given(mock).delete(anyString());
        willAnswer(inv -> {
            List<String> keys = inv.getArgument(0);
            keys.forEach(key -> {
                record(Op.DELETE, key);
                objects.remove(key);
            });
            return null;
        }).given(mock).deleteAll(anyList());
    }

    private void record(Op op, String key) {
        calls.add(new Call(op, key, TransactionSynchronizationManager.isActualTransactionActive()));
        StorageErrorCode failure = failures.get(op);
        if (failure != null) {
            throw new BusinessException(failure);
        }
    }

    /** 保存先の障害（実装が投げるのと同じ例外）を起こす。 */
    void failOn(Op op, StorageErrorCode code) {
        failures.put(op, code);
    }

    /** コピーの直前・直後（保存先とのやり取りの最中）に割り込む。 */
    void beforeCopy(Runnable action) {
        beforeCopy = action;
    }

    void afterCopy(Runnable action) {
        afterCopy = action;
    }

    /** 確定キーの大きさを確かめた直後（コピーの確認と DB への登録の間）に割り込む。 */
    void afterConfirmedSizeCheck(Runnable action) {
        afterConfirmedSizeCheck = action;
    }

    /** 確定キーの有無を確かめる直前（DB への登録が確定した後）に割り込む。 */
    void beforeConfirmedExistenceCheck(Runnable action) {
        beforeConfirmedExistenceCheck = action;
    }

    /** 実体が失われた状態を作る（操作の記録には残さない）。 */
    void remove(String key) {
        objects.remove(key);
    }

    /** {@link #failOn} の障害を直す。 */
    void recover() {
        failures.clear();
    }

    void put(String key, String content, long size) {
        objects.put(key, new StoredObject(content, size));
    }

    /** 署名付き PUT URL へ送る（同じ URL で何度でも上書きできる）。 */
    void putByUrl(String uploadUrl, String content, long size) {
        if (!uploadUrl.startsWith(PUT_URL)) {
            throw new IllegalArgumentException("アップロード用の署名 URL ではない: " + uploadUrl);
        }
        put(uploadUrl.substring(PUT_URL.length()), content, size);
    }

    /** ダウンロード URL を開いて中身を読む。 */
    String getByUrl(String downloadUrl) {
        if (!downloadUrl.startsWith(GET_URL)) {
            throw new IllegalArgumentException("ダウンロード用の署名 URL ではない: " + downloadUrl);
        }
        StoredObject object = objects.get(downloadUrl.substring(GET_URL.length()));
        return object == null ? null : object.content();
    }

    boolean exists(String key) {
        return objects.containsKey(key);
    }

    /** 一時側（{@code tmp/}）でない実体のキー。 */
    Set<String> confirmedKeys() {
        return objects.keySet().stream().filter(key -> !key.startsWith("tmp/"))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    List<Call> calls(Op op) {
        return calls.stream().filter(call -> call.op() == op).toList();
    }
}
