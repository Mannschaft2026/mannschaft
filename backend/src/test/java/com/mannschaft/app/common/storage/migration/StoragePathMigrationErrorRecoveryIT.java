package com.mannschaft.app.common.storage.migration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageAttachmentEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.chat.repository.ChatMessageAttachmentRepository;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.common.storage.acl.StorageAclScopeType;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.entity.ScheduleMediaUploadEntity;
import com.mannschaft.app.schedule.repository.ScheduleMediaUploadRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.timetable.notes.entity.TimetableSlotUserNoteAttachmentEntity;
import com.mannschaft.app.timetable.notes.repository.TimetableSlotUserNoteAttachmentRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CMP-261021-0658: ストレージパス移行バッチの失敗後始末の受け入れテスト。
 *
 * <p>DB と自分たちの Bean は実物で、mock は外部依存の {@link R2StorageService} だけ。
 * 失敗は R2 の copyObject スタブ内で {@link TransactionSynchronization} を登録して注入する
 * （手本: {@code SelfInvocationRequiresNewTransactionIT} の検体3）。
 * AC-9・AC-17 は実装の構造に依存するためここには置かない（出陣側で書く）。AC-14 は実機で確認する。</p>
 */
@DisplayName("ストレージパス移行バッチ 失敗後始末 IT (CMP-261021-0658)")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class StoragePathMigrationErrorRecoveryIT extends AbstractMySqlIntegrationTest {

    private static final String INJECTED = "CMP-261021-0658: 注入したコミット失敗";
    private static final String COPY_INJECTED = "CMP-261021-0658: 注入したコピー失敗";
    private static final String DELETE_INJECTED = "CMP-261021-0658: 注入した掃除(delete)失敗";

    @Autowired
    private StoragePathMigrationBatchService service;
    @Autowired
    private StorageMigrationErrorRepository errorRepository;
    @Autowired
    private ChatChannelRepository chatChannelRepository;
    @Autowired
    private ChatMessageRepository chatMessageRepository;
    @Autowired
    private ChatMessageAttachmentRepository chatMessageAttachmentRepository;
    @Autowired
    private SharedFolderRepository sharedFolderRepository;
    @Autowired
    private SharedFileRepository sharedFileRepository;
    @Autowired
    private SharedFileVersionRepository sharedFileVersionRepository;
    @Autowired
    private CirculationDocumentRepository circulationDocumentRepository;
    @Autowired
    private CirculationAttachmentRepository circulationAttachmentRepository;
    @Autowired
    private ScheduleRepository scheduleRepository;
    @Autowired
    private ScheduleMediaUploadRepository scheduleMediaUploadRepository;
    @Autowired
    private TimetableSlotUserNoteAttachmentRepository noteAttachmentRepository;
    @Autowired
    private StorageAclRepository storageAclRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private R2StorageService r2StorageService;

    /** 作った親行・参照行の後始末（移行対象5表とエラー表は丸ごと消す）。 */
    private final List<Runnable> cleanups = new ArrayList<>();

    /** 移行対象の5機能。 */
    private enum Feature {
        CHAT("chat_message_attachments", "file_key"),
        FILES("shared_files", "file_key"),
        CIRCULATION("circulation_attachments", "file_key"),
        SCHEDULE("schedule_media_uploads", "r2_key"),
        NOTES("timetable_slot_user_note_attachments", "r2_object_key");

        private final String table;
        private final String keyColumn;

        Feature(String table, String keyColumn) {
            this.table = table;
            this.keyColumn = keyColumn;
        }
    }

    /** 移行対象の1行。id は Long か UUID。 */
    private record Row(Feature feature, Object id, String oldKey, String newKey) {
    }

    /** 同じ親を共有する行を複数作るためのテンプレート。 */
    private record Scope(Feature feature, long parentId, long scopeId) {
    }

    @BeforeEach
    void clearTargetTables() {
        deleteTargetTables();
    }

    @AfterEach
    void cleanUp() {
        deleteTargetTables();
        cleanups.forEach(Runnable::run);
        cleanups.clear();
    }

    /** 共有 DB に残った他テストの行が件数に混ざらないよう、移行対象とエラーの表を空にする。 */
    private void deleteTargetTables() {
        for (Feature feature : Feature.values()) {
            jdbcTemplate.update("DELETE FROM " + feature.table);
        }
        jdbcTemplate.update("DELETE FROM storage_migration_errors");
    }

    // ═══════════════════════════════════════════════════════════════
    // エラーの解消 (AC-1〜3)
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1 コピー後のDB失敗で未解決エラーが2件ある行を再実行で移行できると、2件とも解消され errorCount が 0 になる")
    void 再実行の成功で未解決エラーが解消される() {
        Row row = seed(scope(Feature.NOTES));
        failAtCommitFor(row.oldKey());
        run(Feature.NOTES);
        run(Feature.NOTES);
        assertThat(unresolvedCount(row)).as("前提: 失敗2回で未解決エラーが2件").isEqualTo(2);

        stubCopy(src -> { });
        long migrated = run(Feature.NOTES);

        assertThat(migrated).as("前提: 3回目は移行に成功する").isEqualTo(1);
        assertSoftly(s -> {
            s.assertThat(unresolvedCount(row)).as("移行に成功した行の未解決エラーは残らない").isZero();
            s.assertThat(errorCount(row)).as("エラー記録そのものは消さず resolved_at を埋める").isEqualTo(2);
            s.assertThat(service.getStatus().errorCount()).as("getStatus の errorCount").isZero();
        });
    }

    @ParameterizedTest(name = "AC-2 {0}")
    @EnumSource(value = Feature.class, names = {"NOTES", "SCHEDULE"})
    @DisplayName("AC-2 解消するのは同じ reference_type かつ同じ id の未解決エラーだけで、解消済みの resolved_at は上書きしない")
    void 解消対象は同じ参照の未解決エラーだけ(Feature feature) {
        Row row = seed(scope(feature));
        Object otherId = row.id() instanceof Long id ? (Object) (id + 1_000_000L) : UUID.randomUUID();
        LocalDateTime past = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        Long target = saveError(feature.table, row.id(), null);
        Long otherRow = saveError(feature.table, otherId, null);
        Long otherTable = saveError(row.id() instanceof Long ? "shared_files" : "other_uuid_table", row.id(), null);
        Long resolved = saveError(feature.table, row.id(), past);
        stubCopy(src -> { });

        run(feature);

        assertThat(keyOf(row)).as("前提: 行は移行されている").isEqualTo(row.newKey());
        assertSoftly(s -> {
            s.assertThat(resolvedAt(target)).as("同じ参照の未解決エラーは解消される").isNotNull();
            s.assertThat(resolvedAt(otherRow)).as("別の行のエラーは未解決のまま").isNull();
            s.assertThat(resolvedAt(otherTable)).as("同じ id の別テーブルのエラーは未解決のまま").isNull();
            s.assertThat(resolvedAt(resolved)).as("解消済みの resolved_at は上書きしない").isEqualTo(past);
        });
    }

    @Test
    @DisplayName("AC-3 再実行がまた失敗したら、以前のエラーは未解決のまま残り、新しいエラーが1件増える")
    void 再失敗では以前のエラーを解消しない() {
        Row row = seed(scope(Feature.NOTES));
        failAtCommitFor(row.oldKey());
        run(Feature.NOTES);
        assertThat(unresolvedCount(row)).as("前提: 1回目の失敗で1件").isEqualTo(1);

        run(Feature.NOTES);

        assertThat(unresolvedCount(row)).isEqualTo(2);
        assertThat(errorCount(row)).isEqualTo(2);
    }

    // ═══════════════════════════════════════════════════════════════
    // 失敗時の掃除 (AC-4〜6)
    // ═══════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-4 {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-4 コピー成功後にコミットが失敗すると newKey だけが削除され、行は oldKey のまま、エラー記録に newKey が残る")
    void コミット失敗ではコピー先だけを掃除する(Feature feature) {
        Row row = seed(scope(feature));
        failAtCommitFor(row.oldKey());

        long migrated = run(feature);

        assertThat(migrated).isZero();
        verify(r2StorageService).copyObject(row.oldKey(), row.newKey());
        assertSoftly(s -> {
            s.check(() -> verify(r2StorageService, times(1)).delete(row.newKey()));
            s.check(() -> verify(r2StorageService, never()).delete(row.oldKey()));
            s.assertThat(keyOf(row)).as("行のキーは oldKey のまま").isEqualTo(row.oldKey());
            s.assertThat(errorColumn(row, "new_file_key")).as("エラー記録の new_file_key")
                    .containsExactly(row.newKey());
            s.assertThat(unresolvedCount(row)).isEqualTo(1);
        });
    }

    @ParameterizedTest(name = "AC-5 {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-5 コピー自体が失敗したときは delete を呼ばない")
    void コピー失敗では削除しない(Feature feature) {
        Row row = seed(scope(feature));
        stubCopy(src -> {
            throw new IllegalStateException(COPY_INJECTED);
        });

        long migrated = run(feature);

        assertThat(migrated).isZero();
        assertThat(keyOf(row)).isEqualTo(row.oldKey());
        assertThat(errorColumn(row, "error_message")).singleElement().asString().contains(COPY_INJECTED);
        verify(r2StorageService, never()).delete(anyString());
    }

    @Test
    @DisplayName("AC-6 スコープを解決できず newKey を作れないときは delete を呼ばず、new_file_key は空文字")
    void スコープ解決の失敗では削除しない() {
        String oldKey = "chat/" + UUID.randomUUID() + "/file.png";
        Long id = chatMessageAttachmentRepository.save(ChatMessageAttachmentEntity.builder()
                .messageId(nextId()).fileKey(oldKey).fileName("file.png")
                .fileSize(1L).contentType("image/png").build()).getId();
        Row row = new Row(Feature.CHAT, id, oldKey, null);

        long migrated = run(Feature.CHAT);

        assertThat(migrated).isZero();
        assertThat(errorColumn(row, "new_file_key")).containsExactly("");
        verify(r2StorageService, never()).copyObject(anyString(), anyString());
        verify(r2StorageService, never()).delete(anyString());
    }

    // ═══════════════════════════════════════════════════════════════
    // 参照がある newKey は消さない (AC-7)
    // ═══════════════════════════════════════════════════════════════

    @ParameterizedTest(name = "AC-7a {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-7a 別の行が newKey を持つときは削除しない")
    void 別の行がnewKeyを持つなら削除しない(Feature feature) {
        Scope scope = scope(feature);
        Row row = seed(scope);
        insert(scope, row.newKey());
        failAtCommitFor(row.oldKey());

        run(feature);

        assertKeptAndRecorded(row);
    }

    @ParameterizedTest(name = "AC-7a 論理削除済み {0}")
    @EnumSource(value = Feature.class, names = {"FILES", "NOTES"})
    @DisplayName("AC-7a 論理削除済みの別の行が newKey を持つときも削除しない")
    void 論理削除済みの行がnewKeyを持つなら削除しない(Feature feature) {
        Scope scope = scope(feature);
        Row row = seed(scope);
        softDelete(feature, insert(scope, row.newKey()));
        failAtCommitFor(row.oldKey());

        run(feature);

        assertKeptAndRecorded(row);
    }

    @ParameterizedTest(name = "AC-7b {0}")
    @EnumSource(value = Feature.class, names = {"CHAT", "FILES", "CIRCULATION", "NOTES"})
    @DisplayName("AC-7b 別の行が同じ oldKey を持つときは削除しない（並行実行の保護）")
    void 別の行が同じoldKeyを持つなら削除しない(Feature feature) {
        Scope scope = scope(feature);
        // 掃除の時点で後続行がまだ oldKey を持つよう、失敗させる行を先（小さい id）に作り、1回目のコピーだけ失敗させる。
        Row row = seed(scope);
        insert(scope, row.oldKey());
        AtomicInteger calls = new AtomicInteger();
        stubCopy(src -> {
            if (calls.incrementAndGet() == 1) {
                throwAtCommit();
            }
        });

        long migrated = run(feature);

        assertThat(migrated).as("前提: 後続の行は移行される").isEqualTo(1);
        assertKeptAndRecorded(row);
    }

    @ParameterizedTest(name = "AC-7b 論理削除済み {0}")
    @EnumSource(value = Feature.class, names = {"FILES", "NOTES"})
    @DisplayName("AC-7b 論理削除済みの別の行が同じ oldKey を持つときも削除しない")
    void 論理削除済みの行がoldKeyを持つなら削除しない(Feature feature) {
        Scope scope = scope(feature);
        Row row = seed(scope);
        softDelete(feature, insert(scope, row.oldKey()));
        failAtCommitFor(row.oldKey());

        run(feature);

        assertKeptAndRecorded(row);
    }

    @Test
    @DisplayName("AC-7c shared_file_versions だけが newKey を持つときは削除しない")
    void 版だけがnewKeyを持つなら削除しない() {
        Row row = seed(scope(Feature.FILES));
        Long versionId = sharedFileVersionRepository.save(SharedFileVersionEntity.builder()
                .fileId((Long) row.id()).versionNumber(1).fileKey(row.newKey())
                .fileSize(1L).contentType("application/pdf").build()).getId();
        cleanups.add(() -> sharedFileVersionRepository.deleteById(versionId));
        failAtCommitFor(row.oldKey());

        run(Feature.FILES);

        assertKeptAndRecorded(row);
    }

    @ParameterizedTest(name = "AC-7d {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-7d storage_acls だけが newKey を持つときは削除しない（アップロード途中の PENDING を含む）")
    void ACLだけがnewKeyを持つなら削除しない(Feature feature) {
        Row row = seed(scope(feature));
        UUID aclId = storageAclRepository.save(StorageAclEntity.builder()
                .fileKey(row.newKey()).ownerId(nextId())
                .scopeType(StorageAclScopeType.TEAM).scopeKey(String.valueOf(nextId()))
                .aclMode(StorageAclMode.CONTENT_BOUND).contentType("image/png")
                .status(StorageAclStatus.PENDING).expiresAt(Instant.now().plusSeconds(3600))
                .build()).getId();
        cleanups.add(() -> storageAclRepository.deleteById(aclId));
        failAtCommitFor(row.oldKey());

        run(feature);

        assertKeptAndRecorded(row);
    }

    // ═══════════════════════════════════════════════════════════════
    // 掃除の失敗・ログ・対象外・ロック・コミット後 (AC-8, 10〜13, 15)
    // ═══════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-8 掃除の delete が失敗しても次の行を処理し、エラー記録に元の失敗理由と掃除の失敗の両方が残る")
    void 掃除の失敗は記録して次へ進む() {
        Scope scope = scope(Feature.NOTES);
        Row ng = seed(scope);
        Row ok = seed(scope);
        failAtCommitFor(ng.oldKey());
        doAnswer(inv -> {
            throw new IllegalStateException(DELETE_INJECTED);
        }).when(r2StorageService).delete(ng.newKey());

        long migrated = run(Feature.NOTES);

        assertThat(migrated).as("次の行は移行される").isEqualTo(1);
        assertThat(keyOf(ok)).isEqualTo(ok.newKey());
        assertThat(errorColumn(ng, "error_message")).singleElement().asString()
                .as("元の失敗理由と掃除の失敗の両方")
                .contains(INJECTED)
                .contains(DELETE_INJECTED);
    }

    @ParameterizedTest(name = "AC-10 {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-10 失敗した行には「移行完了」ログが出ず、成功した行にはコミット後に出る")
    void 完了ログはコミット後にだけ出る(Feature feature) {
        Scope scope = scope(feature);
        Row ng = seed(scope);
        Row ok = seed(scope);
        failAtCommitFor(ng.oldKey());

        List<String> ngLogs = Collections.synchronizedList(new ArrayList<>());
        List<String> okKeysSeenByOtherConnection = Collections.synchronizedList(new ArrayList<>());
        ListAppender<ILoggingEvent> appender = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                String message = event.getFormattedMessage();
                if (isCompletionOf(message, ng.id())) {
                    ngLogs.add(message);
                }
                if (isCompletionOf(message, ok.id())) {
                    // ログを出した瞬間に別接続から読む。コミット前なら oldKey が見える。
                    okKeysSeenByOtherConnection.add(committedKey(ok));
                }
            }
        };
        Logger logger = (Logger) LoggerFactory.getLogger(StoragePathMigrationBatchService.class);
        Level previous = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.DEBUG);
        try {
            run(feature);
        } finally {
            logger.setLevel(previous);
            logger.detachAppender(appender);
        }

        assertThat(keyOf(ok)).as("前提: 成功行は移行されている").isEqualTo(ok.newKey());
        assertThat(keyOf(ng)).as("前提: 失敗行は巻き戻っている").isEqualTo(ng.oldKey());
        assertSoftly(s -> {
            s.assertThat(ngLogs).as("失敗した行の「移行完了」ログ").isEmpty();
            s.assertThat(okKeysSeenByOtherConnection)
                    .as("成功行の「移行完了」ログ時点で別接続から見えるキー（コミット後なら newKey が1回）")
                    .containsExactly(ok.newKey());
        });
    }

    @Test
    @DisplayName("AC-11 走査後に行が消えた場合はコピーも更新もせず、件数にもエラーにもならない")
    void 走査後に消えた行は対象外() {
        assertSkippedAfterScan(row -> jdbcTemplate.update(
                "DELETE FROM " + row.feature().table + " WHERE id = ?", row.id()), null);
    }

    @Test
    @DisplayName("AC-11 走査後にキーが変わった場合はコピーも更新もせず、件数にもエラーにもならない")
    void 走査後にキーが変わった行は対象外() {
        String changed = "user/PERSONAL/1/timetable-notes/changed-" + UUID.randomUUID() + ".png";
        assertSkippedAfterScan(row -> jdbcTemplate.update(
                "UPDATE " + row.feature().table + " SET " + row.feature().keyColumn + " = ? WHERE id = ?",
                changed, row.id()), changed);
    }

    private void assertSkippedAfterScan(Consumer<Row> change, String expectedKey) {
        Scope scope = scope(Feature.NOTES);
        Row first = seed(scope);
        Row second = seed(scope);
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        stubCopy(src -> {
            if (src.equals(first.oldKey())) {
                requiresNew.executeWithoutResult(tx -> change.accept(second));
            }
        });

        long migrated = run(Feature.NOTES);

        assertSoftly(s -> {
            s.assertThat(migrated).as("件数には先行行だけを数える").isEqualTo(1);
            s.check(() -> verify(r2StorageService, never()).copyObject(second.oldKey(), second.newKey()));
            s.assertThat(errorCount(second)).as("対象外の行はエラーにしない").isZero();
            List<String> keys = jdbcTemplate.queryForList(
                    "SELECT r2_object_key FROM " + Feature.NOTES.table + " WHERE id = ?",
                    String.class, second.id());
            if (expectedKey == null) {
                s.assertThat(keys).isEmpty();
            } else {
                s.assertThat(keys).as("変わったキーを上書きしない").containsExactly(expectedKey);
            }
        });
    }

    @Test
    @DisplayName("AC-11 走査後に添付行と親メッセージが消えた場合（newKey を作れない）もエラーに数えない")
    void 走査後に親ごと消えた行はエラーにしない() {
        Row first = seed(scope(Feature.CHAT));
        Scope secondScope = scope(Feature.CHAT);
        Row second = seed(secondScope);
        TransactionTemplate requiresNew = new TransactionTemplate(transactionManager);
        requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        stubCopy(src -> {
            if (src.equals(first.oldKey())) {
                requiresNew.executeWithoutResult(tx -> {
                    jdbcTemplate.update("DELETE FROM chat_message_attachments WHERE id = ?", second.id());
                    jdbcTemplate.update("DELETE FROM chat_messages WHERE id = ?", secondScope.parentId());
                });
            }
        });

        long migrated = run(Feature.CHAT);

        assertSoftly(s -> {
            s.assertThat(migrated).as("件数には先行行だけを数える").isEqualTo(1);
            s.check(() -> verify(r2StorageService, never()).copyObject(second.oldKey(), second.newKey()));
            s.assertThat(errorCount(second)).as("消えた行はエラーにしない").isZero();
        });
    }

    @ParameterizedTest(name = "並行実行 {0}")
    @EnumSource(value = Feature.class, names = {"NOTES", "SCHEDULE"})
    @DisplayName("失敗のロールバック後、エラー記録の前に別の実行が移行を済ませた行には未解決エラーを残さない")
    void 別の実行が移行済みの行にはエラーを記録しない(Feature feature) {
        Row row = seed(scope(feature));
        AtomicInteger calls = new AtomicInteger();
        AtomicLong otherMigrated = new AtomicLong(-1);
        AtomicReference<Throwable> otherFailure = new AtomicReference<>();
        stubCopy(src -> {
            if (calls.incrementAndGet() == 1) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        // ロールバックで行ロックが外れた後、エラー記録より前に、別の実行を最後まで走らせる。
                        runInOtherThread(() -> otherMigrated.set(run(feature)), otherFailure);
                    }
                });
                throw new IllegalStateException(COPY_INJECTED);
            }
        });

        long migrated = run(feature);

        assertThat(otherFailure.get()).as("別の実行の例外").isNull();
        assertThat(otherMigrated.get()).as("前提: 別の実行は移行に成功する").isEqualTo(1);
        assertThat(migrated).isZero();
        assertThat(keyOf(row)).isEqualTo(row.newKey());
        assertSoftly(s -> {
            s.assertThat(unresolvedCount(row)).as("移行済みの行の未解決エラー").isZero();
            s.assertThat(service.getStatus().errorCount()).as("getStatus の errorCount").isZero();
        });
    }

    /** 別スレッドで最後まで実行して待つ。例外とタイムアウトは failure に残す。 */
    private static void runInOtherThread(Runnable task, AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        thread.start();
        try {
            thread.join(60_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure.set(e);
        }
        if (thread.isAlive()) {
            thread.interrupt();
            failure.set(new AssertionError("別の実行が60秒以内に終わらない"));
        }
    }

    @ParameterizedTest(name = "失敗後の論理削除 {0}")
    @EnumSource(value = Feature.class, names = {"FILES", "NOTES"})
    @DisplayName("コピー失敗のロールバック後、エラー記録の前に論理削除された行には未解決エラーを残さない")
    void 記録の前に論理削除された行にはエラーを記録しない(Feature feature) {
        Row row = seed(scope(feature));
        AtomicBoolean deleted = new AtomicBoolean();
        stubCopy(src -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    softDeleteCommitted(row);
                    deleted.set(true);
                }
            });
            throw new IllegalStateException(COPY_INJECTED);
        });

        long migrated = run(feature);

        assertThat(deleted).as("前提: 論理削除が済んでいる").isTrue();
        assertThat(migrated).isZero();
        assertThat(errorCount(row)).as("論理削除された行は再実行の対象外なのでエラーにしない").isZero();
    }

    @ParameterizedTest(name = "AC-11 論理削除 {0}")
    @EnumSource(value = Feature.class, names = {"FILES", "NOTES"})
    @DisplayName("AC-11 走査後に行が論理削除された場合もコピーも更新もせず、件数にもエラーにもならない")
    void 走査後に論理削除された行は対象外(Feature feature) {
        Scope scope = scope(feature);
        Row first = seed(scope);
        Row second = seed(scope);
        stubCopy(src -> {
            if (src.equals(first.oldKey())) {
                softDeleteCommitted(second);
            }
        });

        long migrated = run(feature);

        assertSoftly(s -> {
            s.assertThat(migrated).as("件数には先行行だけを数える").isEqualTo(1);
            s.check(() -> verify(r2StorageService, never()).copyObject(second.oldKey(), second.newKey()));
            s.assertThat(keyOf(second)).as("キーは oldKey のまま").isEqualTo(second.oldKey());
            s.assertThat(errorCount(second)).as("対象外の行はエラーにしない").isZero();
        });
    }

    @ParameterizedTest(name = "AC-13 論理削除 {0}")
    @EnumSource(value = Feature.class, names = {"FILES", "NOTES"})
    @DisplayName("AC-13 コミット後に行が論理削除されてから例外が出ても、newKey を削除せず移行成功として数える")
    void コミット後に論理削除されてもコピー先を残す(Feature feature) {
        Row row = seed(scope(feature));
        AtomicBoolean afterCommitThrown = new AtomicBoolean();
        stubCopy(src -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                softDeleteCommitted(row);
                afterCommitThrown.set(true);
                throw new IllegalStateException("CMP-261021-0658: 注入したコミット後の失敗");
            }
        }));

        long migrated = run(feature);

        assertThat(afterCommitThrown).as("前提: 論理削除の後にコミット後の失敗が起きた").isTrue();
        assertThat(keyOf(row)).as("前提: 更新はコミット済み").isEqualTo(row.newKey());
        assertSoftly(s -> {
            s.assertThat(migrated).as("移行成功として数える").isEqualTo(1);
            s.assertThat(errorCount(row)).as("エラーを記録しない").isZero();
            s.check(() -> verify(r2StorageService, never()).delete(anyString()));
        });
    }

    @ParameterizedTest(name = "AC-12 {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-12 コピー中は対象行の行ロックを持っていて、別接続の NOWAIT ロックが失敗する")
    void コピー中は行ロックを持つ(Feature feature) {
        Row row = seed(scope(feature));
        AtomicReference<String> duringCopy = new AtomicReference<>("copyObject が呼ばれていない");
        stubCopy(src -> duringCopy.set(tryLockNowait(row)));

        run(feature);

        assertThat(duringCopy.get()).as("コピー中の別接続の FOR UPDATE NOWAIT の結果").isEqualTo("LOCKED_BY_OTHER");
        assertThat(tryLockNowait(row)).as("移行の完了後はロックが解放されている").isEqualTo("ACQUIRED");
    }

    @ParameterizedTest(name = "AC-13 {0}")
    @EnumSource(Feature.class)
    @DisplayName("AC-13 コミット後に例外が出た場合は newKey を削除せず、移行成功として数え、エラーを記録しない")
    void コミット後の例外は移行成功として扱う(Feature feature) {
        Row row = seed(scope(feature));
        AtomicBoolean afterCommitThrown = new AtomicBoolean();
        stubCopy(src -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                afterCommitThrown.set(true);
                throw new IllegalStateException("CMP-261021-0658: 注入したコミット後の失敗");
            }
        }));

        long migrated = run(feature);

        assertThat(afterCommitThrown).as("前提: コミット後の失敗が起きた").isTrue();
        assertThat(keyOf(row)).as("前提: 更新はコミット済み").isEqualTo(row.newKey());
        assertSoftly(s -> {
            s.assertThat(migrated).as("移行成功として数える").isEqualTo(1);
            s.assertThat(errorCount(row)).as("エラーを記録しない").isZero();
            s.check(() -> verify(r2StorageService, never()).delete(anyString()));
        });
    }

    @Test
    @DisplayName("AC-15 newKey が500文字を超えて DB 更新が失敗する行は oldKey のまま残り、newKey が掃除され、次の行は移行される")
    void 列長超過は掃除して次の行へ進む() {
        Integer columnLength = jdbcTemplate.queryForObject(
                "SELECT character_maximum_length FROM information_schema.columns WHERE table_schema = DATABASE() "
                        + "AND table_name = 'timetable_slot_user_note_attachments' AND column_name = 'r2_object_key'",
                Integer.class);
        assertThat(columnLength).as("前提: テストスキーマでも列長 500 が効く").isEqualTo(500);
        Scope scope = scope(Feature.NOTES);
        String prefix = "user/" + scope.parentId() + "/timetable-notes/";
        String longKey = prefix + "a".repeat(495 - prefix.length());
        String longNewKey = "user/PERSONAL/" + longKey.substring("user/".length());
        assertThat(longNewKey.length()).as("前提: newKey は 500 文字超").isGreaterThan(500);
        Row ng = new Row(Feature.NOTES, insert(scope, longKey), longKey, longNewKey);
        Row ok = seed(scope);

        long migrated = run(Feature.NOTES);

        assertThat(migrated).as("次の行は移行される").isEqualTo(1);
        assertThat(keyOf(ok)).isEqualTo(ok.newKey());
        assertThat(keyOf(ng)).as("失敗した行は oldKey のまま").isEqualTo(longKey);
        assertThat(unresolvedCount(ng)).as("エラーが記録される").isEqualTo(1);
        assertSoftly(s -> {
            s.check(() -> verify(r2StorageService, times(1)).delete(longNewKey));
            s.check(() -> verify(r2StorageService, never()).delete(longKey));
            s.assertThat(errorColumn(ng, "new_file_key")).containsExactly(longNewKey);
        });
    }

    // ═══════════════════════════════════════════════════════════════
    // 検体の作成
    // ═══════════════════════════════════════════════════════════════

    private static long nextId() {
        return Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000_000L) + 1;
    }

    /** 新パスのスコープを解決できる親行を作る。 */
    private Scope scope(Feature feature) {
        long scopeId = nextId();
        return switch (feature) {
            case CHAT -> {
                Long channelId = chatChannelRepository.save(ChatChannelEntity.builder()
                        .channelType(ChannelType.TEAM_PUBLIC).teamId(scopeId).build()).getId();
                Long messageId = chatMessageRepository.save(ChatMessageEntity.builder()
                        .channelId(channelId).senderId(nextId()).body("CMP-261021-0658").build()).getId();
                cleanups.add(() -> {
                    jdbcTemplate.update("DELETE FROM chat_messages WHERE id = ?", messageId);
                    jdbcTemplate.update("DELETE FROM chat_channels WHERE id = ?", channelId);
                });
                yield new Scope(feature, messageId, scopeId);
            }
            case FILES -> {
                Long folderId = sharedFolderRepository.save(SharedFolderEntity.builder()
                        .scopeType(FileScopeType.TEAM).teamId(scopeId).name("CMP-261021-0658").build()).getId();
                cleanups.add(() -> jdbcTemplate.update("DELETE FROM shared_folders WHERE id = ?", folderId));
                yield new Scope(feature, folderId, scopeId);
            }
            case CIRCULATION -> {
                Long documentId = circulationDocumentRepository.save(CirculationDocumentEntity.builder()
                        .scopeType("TEAM").scopeId(scopeId).createdBy(nextId())
                        .title("CMP-261021-0658").body("本文").build()).getId();
                cleanups.add(() -> jdbcTemplate.update("DELETE FROM circulation_documents WHERE id = ?", documentId));
                yield new Scope(feature, documentId, scopeId);
            }
            case SCHEDULE -> {
                Long scheduleId = scheduleRepository.save(ScheduleEntity.builder()
                        .teamId(scopeId).title("CMP-261021-0658")
                        .startAt(LocalDateTime.of(2026, 6, 1, 9, 0))
                        .eventType(EventType.PRACTICE).visibility(ScheduleVisibility.MEMBERS_ONLY)
                        .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED)
                        .build()).getId();
                cleanups.add(() -> jdbcTemplate.update("DELETE FROM schedules WHERE id = ?", scheduleId));
                yield new Scope(feature, scheduleId, scopeId);
            }
            // 時間割メモは userId がそのまま親でありスコープになる。
            case NOTES -> new Scope(feature, scopeId, scopeId);
        };
    }

    /** 旧パスの行を1件作り、期待する新パスと合わせて返す。 */
    private Row seed(Scope scope) {
        String name = UUID.randomUUID().toString();
        String team = "TEAM/" + scope.scopeId() + "/";
        String oldKey;
        String newKey;
        switch (scope.feature()) {
            case CHAT -> {
                oldKey = "chat/" + name + "/file.png";
                newKey = "chat/" + team + name + "/file.png";
            }
            case FILES -> {
                oldKey = "files/" + name + ".pdf";
                newKey = "files/" + team + name + ".pdf";
            }
            case CIRCULATION -> {
                oldKey = "circulation/" + scope.parentId() + "/" + name;
                newKey = "circulation/" + team + scope.parentId() + "/" + name;
            }
            case SCHEDULE -> {
                oldKey = "schedules/" + scope.parentId() + "/" + name + ".png";
                newKey = "schedules/" + team + scope.parentId() + "/" + name + ".png";
            }
            default -> {
                oldKey = "user/" + scope.parentId() + "/timetable-notes/" + name + ".png";
                newKey = "user/PERSONAL/" + scope.parentId() + "/timetable-notes/" + name + ".png";
            }
        }
        return new Row(scope.feature(), insert(scope, oldKey), oldKey, newKey);
    }

    private Object insert(Scope scope, String key) {
        return switch (scope.feature()) {
            case CHAT -> chatMessageAttachmentRepository.save(ChatMessageAttachmentEntity.builder()
                    .messageId(scope.parentId()).fileKey(key).fileName("file.png")
                    .fileSize(1L).contentType("image/png").build()).getId();
            case FILES -> sharedFileRepository.save(SharedFileEntity.builder()
                    .folderId(scope.parentId()).name("doc.pdf").fileKey(key)
                    .fileSize(1L).contentType("application/pdf").build()).getId();
            case CIRCULATION -> circulationAttachmentRepository.save(CirculationAttachmentEntity.builder()
                    .documentId(scope.parentId()).fileKey(key).originalFilename("doc.pdf")
                    .fileSize(1L).mimeType("application/pdf").build()).getId();
            case SCHEDULE -> scheduleMediaUploadRepository.save(ScheduleMediaUploadEntity.builder()
                    .scheduleId(scope.parentId()).uploaderId(nextId()).r2Key(key).fileName("a.png")
                    .fileSize(1L).contentType("image/png").build()).getId();
            case NOTES -> noteAttachmentRepository.save(TimetableSlotUserNoteAttachmentEntity.builder()
                    .noteId(nextId()).userId(scope.parentId()).r2ObjectKey(key).originalFilename("note.png")
                    .mimeType("image/png").sizeBytes(1L).build()).getId();
        };
    }

    private void softDelete(Feature feature, Object id) {
        jdbcTemplate.update("UPDATE " + feature.table + " SET deleted_at = NOW() WHERE id = ?", id);
    }

    /** 別接続（自動コミット）で論理削除する。トランザクション同期の中からでも確実にコミットされる。 */
    private static void softDeleteCommitted(Row row) {
        String sql = "UPDATE " + row.feature().table + " SET deleted_at = NOW() WHERE id = ?";
        try (Connection connection = newConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, dbId(row.id()));
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException("論理削除の対象が無い: id=" + row.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Long saveError(String referenceType, Object referenceId, LocalDateTime resolvedAt) {
        StorageMigrationErrorEntity.StorageMigrationErrorEntityBuilder builder = StorageMigrationErrorEntity.builder()
                .referenceType(referenceType).oldFileKey("old").newFileKey("").errorMessage("以前の失敗")
                .resolvedAt(resolvedAt);
        if (referenceId instanceof UUID uuid) {
            builder.referenceUuid(uuid);
        } else {
            builder.referenceId((Long) referenceId);
        }
        return errorRepository.save(builder.build()).getId();
    }

    // ═══════════════════════════════════════════════════════════════
    // 実行・失敗注入・観測
    // ═══════════════════════════════════════════════════════════════

    private long run(Feature feature) {
        return switch (feature) {
            case CHAT -> service.migrateChatAttachments();
            case FILES -> service.migrateSharedFiles();
            case CIRCULATION -> service.migrateCirculationAttachments();
            case SCHEDULE -> service.migrateScheduleMedia();
            case NOTES -> service.migrateTimetableNoteAttachments();
        };
    }

    /** copyObject の呼び出し時に、コピー元キーを渡して処理を差し込む。 */
    private void stubCopy(Consumer<String> onCopy) {
        doAnswer(inv -> {
            onCopy.accept(inv.getArgument(0));
            return null;
        }).when(r2StorageService).copyObject(any(), any());
    }

    private void failAtCommitFor(String oldKey) {
        stubCopy(src -> {
            if (src.equals(oldKey)) {
                throwAtCommit();
            }
        });
    }

    /** 現在のトランザクションのコミット直前に例外を投げる同期を登録する。 */
    private static void throwAtCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void beforeCommit(boolean readOnly) {
                throw new IllegalStateException(INJECTED);
            }
        });
    }

    /** 掃除を見送ったこと: delete せず、行は oldKey のまま、失敗は記録される。 */
    private void assertKeptAndRecorded(Row row) {
        // AC-7b は同じ oldKey の2行が同じ引数でコピーするため、回数は固定しない。
        verify(r2StorageService, atLeastOnce()).copyObject(row.oldKey(), row.newKey());
        verify(r2StorageService, never()).delete(anyString());
        assertThat(keyOf(row)).isEqualTo(row.oldKey());
        assertThat(unresolvedCount(row)).isEqualTo(1);
    }

    private static Object dbId(Object id) {
        if (id instanceof UUID uuid) {
            return ByteBuffer.allocate(16)
                    .putLong(uuid.getMostSignificantBits())
                    .putLong(uuid.getLeastSignificantBits())
                    .array();
        }
        return id;
    }

    private String keyOf(Row row) {
        return jdbcTemplate.queryForObject(
                "SELECT " + row.feature().keyColumn + " FROM " + row.feature().table + " WHERE id = ?",
                String.class, dbId(row.id()));
    }

    private static Connection newConnection() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    /** アプリの接続とは別の接続から、コミット済みのキーを読む。 */
    private static String committedKey(Row row) {
        String sql = "SELECT " + row.feature().keyColumn + " FROM " + row.feature().table + " WHERE id = ?";
        try (Connection connection = newConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, dbId(row.id()));
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : "(行なし)";
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String tryLockNowait(Row row) {
        String sql = "SELECT id FROM " + row.feature().table + " WHERE id = ? FOR UPDATE NOWAIT";
        try (Connection connection = newConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setObject(1, dbId(row.id()));
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? "ACQUIRED" : "NOT_FOUND";
                }
            } finally {
                connection.rollback();
            }
        } catch (SQLException e) {
            // 3572 = ER_LOCK_NOWAIT
            return e.getErrorCode() == 3572 ? "LOCKED_BY_OTHER" : "SQLException " + e.getErrorCode() + ": " + e.getMessage();
        }
    }

    private static boolean isCompletionOf(String message, Object id) {
        return message.contains("移行完了")
                && Pattern.compile("id=" + Pattern.quote(id.toString()) + "(?![0-9A-Za-z-])").matcher(message).find();
    }

    private List<Map<String, Object>> errorRows(Row row) {
        String column = row.id() instanceof UUID ? "reference_uuid" : "reference_id";
        return jdbcTemplate.queryForList(
                "SELECT new_file_key, error_message, resolved_at FROM storage_migration_errors "
                        + "WHERE reference_type = ? AND " + column + " = ? ORDER BY id",
                row.feature().table, dbId(row.id()));
    }

    private int errorCount(Row row) {
        return errorRows(row).size();
    }

    private long unresolvedCount(Row row) {
        return errorRows(row).stream().filter(error -> error.get("resolved_at") == null).count();
    }

    private List<String> errorColumn(Row row, String column) {
        return errorRows(row).stream().map(error -> (String) error.get(column)).toList();
    }

    private LocalDateTime resolvedAt(Long errorId) {
        return errorRepository.findById(errorId).orElseThrow().getResolvedAt();
    }
}
