package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.dto.CreateFileRequest;
import com.mannschaft.app.filesharing.dto.CreateVersionRequest;
import com.mannschaft.app.filesharing.service.SharedFileService;
import com.mannschaft.app.filesharing.service.SharedFileVersionService;
import com.mannschaft.app.filesharing.service.SharedFolderQueryService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261217-0206 試練（呼び出し元・並行）: 共有ファイルのロック順序（設計 S-6）。フォルダ削除とファイル作成（AC-37a）、
 * 版の追加とファイル削除（AC-37b）を並行に走らせ、デッドロックにならず、容量が生きているファイルと一致することを確かめる。
 *
 * <p><b>順序を決定的に作る方法</b>: サッカー部の契約行を「門番」の取引が FOR UPDATE で握る。先に走らせる側は親の行（フォルダ・
 * ファイル）のロックを取ってから契約行で待つ（{@code performance_schema.data_lock_waits} で観測）。次に後の側を走らせ、
 * 親の行で待つのを観測してから門番を解放する。</p>
 *
 * <p><b>外部キー（設計 §1.3 の申し送り）</b>: 結合試験のスキーマは Entity から作るため、本番の {@code fk_shared_files_folder}・
 * {@code fk_file_versions_file} が無い。循環待ちの本体は「子の INSERT が親の行に掛ける外部キー検査の共有ロック」なので、
 * 本試験の間だけ本番と同じ外部キーを張り（既にあれば何もしない）、終わったら自分が張ったものだけ外す。既存の行の検査は
 * しない（{@code FOREIGN_KEY_CHECKS=0} で張る）。</p>
 *
 * <p>{@code @MockitoBean} を足さない。{@code @Transactional} は付けず、準備した行は {@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 共有ファイルのロック順序（フォルダ削除×作成、ファイル削除×版の追加）")
class SharedFileLockOrderConcurrentIT extends AbstractMySqlIntegrationTest {

    private static final long EXISTING_BYTES = 10L;
    private static final long UPLOAD_BYTES = 50L;

    @Autowired private SharedFileService fileService;
    @Autowired private SharedFileVersionService versionService;
    @Autowired private SharedFolderQueryService folderQueryService;
    @Autowired private StorageAclService storageAclService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<String> createdForeignKeys = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private Long teamId;
    private Long adminId;
    private Long folderId;
    private Long existingFileId;
    private Long planId;
    private Long subscriptionId;

    @BeforeEach
    void prepare() throws SQLException {
        addForeignKeyIfAbsent("shared_files", "fk_shared_files_folder", "folder_id", "shared_folders");
        addForeignKeyIfAbsent("shared_file_versions", "fk_file_versions_file", "file_id", "shared_files");
        adminId = 9_261_217_400_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            teamId = insert("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                    + "created_at, updated_at) VALUES ('0206 サッカー部', 'PUBLIC', 1, 0, 0, 'q0206l-" + Long.toString(System.nanoTime(), 36)
                    + "', NOW(), NOW())");
            MembershipTestHelper.insertActiveUser(em, adminId);
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        });
        folderId = insert("INSERT INTO shared_folders (scope_type, team_id, name, created_by, download_disabled, version, "
                + "created_at, updated_at) VALUES ('TEAM', " + teamId + ", '0206 部のフォルダ " + UUID.randomUUID() + "', "
                + adminId + ", 0, 0, NOW(), NOW())");
        String existingKey = "files/TEAM/0206/" + UUID.randomUUID() + ".txt";
        existingFileId = insert("INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, "
                + "current_version, download_disabled, version, created_at, updated_at) VALUES (" + folderId
                + ", '0206 既存.txt', '" + existingKey + "', " + EXISTING_BYTES + ", 'text/plain', " + adminId
                + ", 1, 0, 0, NOW(), NOW())");
        long versionId = insert("INSERT INTO shared_file_versions (file_id, version_number, file_key, file_size, "
                + "content_type, uploaded_by, created_at) VALUES (" + existingFileId + ", 1, '" + existingKey + "', "
                + EXISTING_BYTES + ", 'text/plain', " + adminId + ", NOW())");
        // 既存の版の ACL は本番と同じく CLAIMED にする（削除時の releaseClaimed が通るように）
        keys.add(existingKey);
        StorageAclContentReference parent = new StorageAclContentReference("SHARED_FOLDER", folderId.toString());
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            storageAclService.registerPending(existingKey, adminId, StorageAclScope.team(teamId), "text/plain",
                    Duration.ofMinutes(15), parent);
            storageAclService.claimPending(existingKey, adminId, StorageAclScope.team(teamId), parent,
                    new StorageAclAttachmentBinding("SHARED_FILE_VERSION", Long.toString(versionId)));
        });
        planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 部の容量', 'TEAM', "
                + "1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        subscriptionId = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, "
                + "file_count, created_at, updated_at) VALUES ('TEAM', " + teamId + ", " + planId + ", "
                + EXISTING_BYTES + ", 1, NOW(), NOW())");
    }

    @AfterEach
    void cleanUp() throws SQLException {
        try {
            if (folderId != null) {
                jdbc.update("DELETE v FROM shared_file_versions v JOIN shared_files f ON f.id = v.file_id "
                        + "WHERE f.folder_id = ?", folderId);
                jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folderId);
                jdbc.update("DELETE FROM shared_folders WHERE id = ?", folderId);
            }
            for (String key : keys) {
                jdbc.update("DELETE FROM storage_acls WHERE file_key = ?", key);
            }
            if (subscriptionId != null) {
                jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId);
                jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", subscriptionId);
            }
            if (planId != null) {
                jdbc.update("DELETE FROM storage_plans WHERE id = ?", planId);
            }
            if (adminId != null) {
                jdbc.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
                jdbc.update("DELETE FROM memberships WHERE user_id = ?", adminId);
                jdbc.update("DELETE FROM users WHERE id = ?", adminId);
            }
            if (teamId != null) {
                jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
            }
        } finally {
            dropCreatedForeignKeys();
        }
    }

    // ── AC-37a: フォルダ削除 × ファイル作成 ────────────────────────────────

    @Test
    @DisplayName("AC-37a 作成が先にフォルダを取る: デッドロックにならず、削除は新しいファイルも消して減算し、used は生きているファイルの合計（0）")
    void AC37a_作成が先なら削除が新しいファイルも消して減算する() throws Exception {
        String key = pending();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (Gate gate = new Gate(pool)) {
            Future<?> create = pool.submit(() -> fileService.createFile(adminId, createRequest(key)));
            awaitLockWait("storage_subscriptions", 1, create);
            Future<?> delete = pool.submit(() -> folderQueryService.deleteFolder(folderId, adminId));
            awaitLockWait("shared_folders", 1, delete);
            gate.release();

            create.get(60, TimeUnit.SECONDS);
            delete.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", folderId)).as("新しいファイルもできた")
                .isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ? AND deleted_at IS NULL", folderId))
                .as("削除済みフォルダに生きたファイルを残さない").isZero();
        assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE id = ? AND deleted_at IS NOT NULL", folderId))
                .isEqualTo(1);
        assertThat(usedBytes()).as("二重計上も減算漏れも無い").isEqualTo(liveBytes());
        assertThat(usedBytes()).isZero();
    }

    @Test
    @DisplayName("AC-37a 削除が先にフォルダを取る: デッドロックにならず、作成は FOLDER_NOT_FOUND で計上されず、used は 0")
    void AC37a_削除が先なら作成はFOLDER_NOT_FOUNDで計上しない() throws Exception {
        String key = pending();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        Future<?> create;
        try (Gate gate = new Gate(pool)) {
            Future<?> delete = pool.submit(() -> folderQueryService.deleteFolder(folderId, adminId));
            awaitLockWait("storage_subscriptions", 1, delete);
            create = pool.submit(() -> fileService.createFile(adminId, createRequest(key)));
            awaitLockWait("shared_folders", 1, create);
            gate.release();

            delete.get(60, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(60)).until(create::isDone);
        } finally {
            pool.shutdownNow();
        }
        assertBusinessError(create, FileSharingErrorCode.FOLDER_NOT_FOUND);
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", folderId)).as("新しい行は残らない")
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ? AND action = 'UPLOAD'",
                subscriptionId)).as("作成の計上は無い").isZero();
        assertThat(usedBytes()).isEqualTo(liveBytes());
        assertThat(usedBytes()).isZero();
    }

    // ── AC-37b: 版の追加 × ファイル削除 ───────────────────────────────────

    @Test
    @DisplayName("AC-37b ファイル削除が先: デッドロックにならず、版の追加は FILE_NOT_FOUND で拒否され計上されない")
    void AC37b_削除が先なら版の追加は拒否され計上されない() throws Exception {
        String key = pending();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        Future<?> version;
        try (Gate gate = new Gate(pool)) {
            Future<?> delete = pool.submit(() -> fileService.deleteFile(existingFileId, adminId));
            awaitLockWait("storage_subscriptions", 1, delete);
            version = pool.submit(() -> versionService.createVersion(existingFileId, adminId, versionRequest(key)));
            awaitLockWait("shared_files", 1, version);
            gate.release();

            delete.get(60, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(60)).until(version::isDone);
        } finally {
            pool.shutdownNow();
        }
        assertBusinessError(version, FileSharingErrorCode.FILE_NOT_FOUND);
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", existingFileId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ? AND action = 'UPLOAD'",
                subscriptionId)).as("版の計上は無い").isZero();
        assertThat(usedBytes()).isZero();
    }

    @Test
    @DisplayName("AC-37b 版の追加が先: デッドロックにならず、版が追加された後でファイル削除が最新の状態で進む")
    void AC37b_版の追加が先でもデッドロックにならない() throws Exception {
        String key = pending();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try (Gate gate = new Gate(pool)) {
            Future<?> version = pool.submit(() -> versionService.createVersion(existingFileId, adminId,
                    versionRequest(key)));
            awaitLockWait("storage_subscriptions", 1, version);
            Future<?> delete = pool.submit(() -> fileService.deleteFile(existingFileId, adminId));
            awaitLockWait("shared_files", 1, delete);
            gate.release();

            version.get(60, TimeUnit.SECONDS);
            delete.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", existingFileId)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NOT NULL", existingFileId))
                .isEqualTo(1);
        // 削除はロック後に読み直した最新のファイルサイズ（版 2 の 50）を減算する。版 1 の 10 が残るのは、版ごとの減算が
        // 無い既存の仕様（CMP-261218-1634 で扱う）。古い状態（10）で減算すると 50 になる。
        assertThat(usedBytes()).isEqualTo(EXISTING_BYTES);
    }

    // ── 準備と観測 ────────────────────────────────────────────────────────

    /** 契約行を FOR UPDATE で握る門番の取引。{@link #release()} か close で解放してコミットする。 */
    private final class Gate implements AutoCloseable {
        private final CountDownLatch released = new CountDownLatch(1);
        private final Future<?> holder;

        Gate(ExecutorService pool) throws Exception {
            CountDownLatch locked = new CountDownLatch(1);
            holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ? FOR UPDATE", Long.class,
                        subscriptionId);
                locked.countDown();
                try {
                    if (!released.await(90, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("門番の解放待ちが時間切れ");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("門番が契約行を握れた").isTrue();
        }

        void release() throws Exception {
            released.countDown();
            holder.get(60, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            released.countDown();
        }
    }

    private CreateFileRequest createRequest(String key) {
        return new CreateFileRequest(folderId, "0206 新規 " + UUID.randomUUID() + ".txt", key, UPLOAD_BYTES,
                "text/plain", null, null, null);
    }

    private CreateVersionRequest versionRequest(String key) {
        return new CreateVersionRequest(key, UPLOAD_BYTES, "text/plain", "0206 版 2");
    }

    private String pending() {
        String key = "files/TEAM/0206/" + UUID.randomUUID() + ".txt";
        keys.add(key);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> storageAclService.registerPending(key,
                adminId, StorageAclScope.team(teamId), "text/plain", Duration.ofMinutes(15),
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString())));
        return key;
    }

    private static void assertBusinessError(Future<?> future, FileSharingErrorCode expected) {
        assertThatThrownBy(() -> future.get(1, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", expected);
    }

    private long usedBytes() {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                subscriptionId);
    }

    /** 生きているファイルの現在の版のサイズの合計。 */
    private long liveBytes() {
        return jdbc.queryForObject("SELECT COALESCE(SUM(file_size), 0) FROM shared_files WHERE folder_id = ? "
                + "AND deleted_at IS NULL", Long.class, folderId);
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private Long insert(String sql) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    /** 指定の表の行ロックを待つ取引が n 本以上になるまで待つ。待つ側が先に終われば失敗にする。 */
    private void awaitLockWait(String table, int waiters, Future<?> contender) throws SQLException {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = ?";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, table);
            await(table + " の行ロック待ちが " + waiters + " 本になる")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(50))
                    .until(() -> {
                        if (contender.isDone()) {
                            throw new AssertionError("ロック待ちに入る前に終わった: " + describe(contender));
                        }
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= waiters;
                        }
                    });
        }
    }

    private static String describe(Future<?> future) {
        if (!future.isDone()) {
            return "実行中";
        }
        try {
            future.get();
            return "成功";
        } catch (Exception e) {
            return String.valueOf(e.getCause() != null ? e.getCause() : e);
        }
    }

    private void addForeignKeyIfAbsent(String table, String name, String column, String parent) throws SQLException {
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS "
                    + "WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = '" + table + "' AND CONSTRAINT_NAME = '"
                    + name + "'")) {
                rs.next();
                if (rs.getInt(1) > 0) {
                    return;
                }
            }
            statement.execute("SET FOREIGN_KEY_CHECKS = 0");
            try {
                statement.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + name + " FOREIGN KEY (" + column
                        + ") REFERENCES " + parent + " (id)");
                createdForeignKeys.add(table + ":" + name);
            } finally {
                statement.execute("SET FOREIGN_KEY_CHECKS = 1");
            }
        }
    }

    private void dropCreatedForeignKeys() throws SQLException {
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            for (String entry : createdForeignKeys) {
                String[] parts = entry.split(":");
                statement.execute("ALTER TABLE " + parts[0] + " DROP FOREIGN KEY " + parts[1]);
            }
        }
        createdForeignKeys.clear();
    }
}
