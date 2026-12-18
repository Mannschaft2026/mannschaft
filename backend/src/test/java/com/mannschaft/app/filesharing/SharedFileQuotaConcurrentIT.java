package com.mannschaft.app.filesharing;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.dto.CreateFileRequest;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.filesharing.service.SharedFileService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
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
 * CMP-261217-0206 試練（呼び出し元・★）: サッカー部の部長が共有ファイルを作成する経路（A7
 * {@link SharedFileService#createFile}）でも、待機中にコミットされた加算を失わず、上限はロック後の値で判定する（実 MySQL）。
 * AC-25・AC-26。
 *
 * <p>型は {@code StorageQuotaConcurrentUploadIT}（CMP-261207-0834）と同じ。サッカー部（TEAM）の契約行を別の取引が +100 で
 * 握り（未コミット）、部長の {@code createFile}（50 バイト）が契約行のロック待ちに入ったのを
 * {@code performance_schema.data_lock_waits} で観測してから解放する。古い実装は {@code createFile} の冒頭の
 * {@code checkFileQuota}（目安の判定）で契約の Entity を読み、確定時の {@code recordFileUpload} がロック後も同じ古い
 * インスタンスで加算するので、+100 を上書きで失い、上限の判定も古い値で行う。</p>
 *
 * <p>{@code @MockitoBean} を足さない（共通の構成キーのまま）。{@code createFile} は R2 を呼ばない。本クラスに
 * {@code @Transactional} は付けず、準備した行は {@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 部長の共有ファイル作成は並行する加算を失わず、上限はロック後の値で判定する")
class SharedFileQuotaConcurrentIT extends AbstractMySqlIntegrationTest {

    private static final long HOLDER_BYTES = 100L;
    private static final long UPLOAD_BYTES = 50L;

    @Autowired private SharedFileService sharedFileService;
    @Autowired private SharedFolderRepository folderRepository;
    @Autowired private StorageAclService storageAclService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    private Long teamId;
    private Long adminId;
    private Long folderId;
    private Long planId;
    private Long subscriptionId;
    private String fileKey;

    @AfterEach
    void cleanUp() {
        if (folderId != null) {
            jdbc.update("DELETE v FROM shared_file_versions v JOIN shared_files f ON f.id = v.file_id "
                    + "WHERE f.folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_folders WHERE id = ?", folderId);
        }
        if (fileKey != null) {
            jdbc.update("DELETE FROM storage_acls WHERE file_key = ?", fileKey);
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
    }

    /** サッカー部・部長（ADMIN）・チームのフォルダ・契約（超過課金なし・基本容量 includedBytes・使用量 0）・pending キーを置く。 */
    private void prepare(long includedBytes) {
        String uniq = Long.toString(System.nanoTime(), 36);
        adminId = 9_261_217_200_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
        fileKey = "files/TEAM/0206/" + UUID.randomUUID() + ".txt";
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            teamId = insert("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                    + "created_at, updated_at) VALUES ('0206 サッカー部', 'PUBLIC', 1, 0, 0, 'q0206-" + uniq
                    + "', NOW(), NOW())");
            MembershipTestHelper.insertActiveUser(em, adminId);
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            folderId = folderRepository.save(SharedFolderEntity.builder()
                    .scopeType(FileScopeType.TEAM)
                    .teamId(teamId)
                    .name("0206 部のフォルダ " + uniq)
                    .createdBy(adminId)
                    .build()).getId();
            planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                    + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 部の容量', 'TEAM', "
                    + includedBytes + ", NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
            subscriptionId = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, "
                    + "file_count, created_at, updated_at) VALUES ('TEAM', " + teamId + ", " + planId
                    + ", 0, 0, NOW(), NOW())");
            storageAclService.registerPending(fileKey, adminId, StorageAclScope.team(teamId), "text/plain",
                    Duration.ofMinutes(15), new StorageAclContentReference("SHARED_FOLDER", folderId.toString()));
        });
    }

    private Long insert(String sql) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), keys);
        return keys.getKey().longValue();
    }

    /** 契約行を別の取引が +100 で握る間に部長の createFile(50) を走らせ、ロック待ちを観測してから解放する。 */
    private Future<?> createFileWhileHeld(ExecutorService pool) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.update("UPDATE storage_subscriptions SET used_bytes = used_bytes + ?, file_count = file_count + 1 "
                        + "WHERE id = ?", HOLDER_BYTES, subscriptionId);
                locked.countDown();
                try {
                    if (!release.await(60, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("解放待ちが時間切れ");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(locked.await(30, TimeUnit.SECONDS)).as("契約行を先に握れた").isTrue();
            Future<?> create = pool.submit(() -> sharedFileService.createFile(adminId, new CreateFileRequest(
                    folderId, "0206 議事録.txt", fileKey, UPLOAD_BYTES, "text/plain", null, null, null)));
            awaitSubscriptionLockWait(create);
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            try {
                create.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException ignored) {
                // 呼び出し側で Future から取り直して判定する
            }
            return create;
        } finally {
            release.countDown();
        }
    }

    private long usedBytes() {
        return jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                subscriptionId);
    }

    private int filesInFolder() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", Integer.class, folderId);
    }

    @Test
    @DisplayName("AC-25 ★ サッカー部の契約行を別の取引が +100 で握る間に部長の createFile(+50) が待ち、解放後は used=150")
    void AC25_部長のファイル作成は待機中にコミットされた加算を失わない() throws Exception {
        prepare(1_000_000L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> create = createFileWhileHeld(pool);
            create.get(1, TimeUnit.SECONDS);
            assertThat(usedBytes()).as("先にコミットされた +100 を失わない").isEqualTo(HOLDER_BYTES + UPLOAD_BYTES);
            assertThat(jdbc.queryForObject("SELECT file_count FROM storage_subscriptions WHERE id = ?", Integer.class,
                    subscriptionId)).isEqualTo(2);
            assertThat(filesInFolder()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("AC-26 ★ 上限 120 で AC-25 と同じ手順なら、解放後に FILE_SHARING_016 で拒否し shared_files は 0 行・used=100")
    void AC26_部長のファイル作成は最新の使用量で超過を拒否する() throws Exception {
        prepare(120L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> create = createFileWhileHeld(pool);
            assertThatThrownBy(() -> create.get(1, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .cause()
                    .isInstanceOf(BusinessException.class)
                    .hasFieldOrPropertyWithValue("errorCode", FileSharingErrorCode.STORAGE_QUOTA_EXCEEDED);
            assertThat(filesInFolder()).as("ファイルの行は残らない").isZero();
            assertThat(usedBytes()).isEqualTo(HOLDER_BYTES);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ?",
                    Long.class, subscriptionId)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    /** createFile が契約行のロック待ちに入るまで待つ（StorageQuotaConcurrentUploadIT と同じ観測方法）。 */
    private void awaitSubscriptionLockWait(Future<?> contender) throws SQLException {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' "
                + "AND l.OBJECT_NAME = 'storage_subscriptions'";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            await("契約行のロック待ちが 1 本になる")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(50))
                    .failFast("ロック待ちに入る前に createFile が終わった（競合を再現できていない）", contender::isDone)
                    .until(() -> {
                        LockDataPageResidency.touch(root, "storage_subscriptions", subscriptionId);
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }
}
