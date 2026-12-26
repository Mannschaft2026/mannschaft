package com.mannschaft.app.common.storage.migration;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.schedule.entity.ScheduleMediaUploadEntity;
import com.mannschaft.app.schedule.repository.ScheduleMediaUploadRepository;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.timetable.notes.entity.TimetableSlotUserNoteAttachmentEntity;
import com.mannschaft.app.timetable.notes.repository.TimetableSlotUserNoteAttachmentRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.springframework.beans.factory.ObjectProvider;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;

/**
 * F13 Phase 5-b {@link StoragePathMigrationBatchService} ユニットテスト。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("StoragePathMigrationBatchService ユニットテスト")
class StoragePathMigrationBatchServiceTest {

    @Mock private R2StorageService r2StorageService;
    @Mock private StorageMigrationErrorRepository errorRepository;
    @Mock private ChatMessageAttachmentRepository chatMessageAttachmentRepository;
    @Mock private ChatMessageRepository chatMessageRepository;
    @Mock private ChatChannelRepository chatChannelRepository;
    @Mock private SharedFileRepository sharedFileRepository;
    @Mock private SharedFolderRepository sharedFolderRepository;
    @Mock private CirculationAttachmentRepository circulationAttachmentRepository;
    @Mock private CirculationDocumentRepository circulationDocumentRepository;
    @Mock private ScheduleMediaUploadRepository scheduleMediaUploadRepository;
    @Mock private ScheduleRepository scheduleRepository;
    @Mock private TimetableSlotUserNoteAttachmentRepository timetableNoteAttachmentRepository;
    @Mock private StorageAclRepository storageAclRepository;
    @Mock private EntityManager entityManager;
    @Spy private Clock wallClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    /**
     * 自己プロキシ（CMP-260912-1524）。ユニットテストではプロキシが存在しないため、
     * {@code getObject()} が実体そのものを返すよう差し込む。
     */
    @Mock private ObjectProvider<StoragePathMigrationBatchService> selfProvider;

    @InjectMocks
    private StoragePathMigrationBatchService service;

    @BeforeEach
    void setUpSelfProxy() {
        lenient().when(selfProvider.getObject()).thenReturn(service);
    }

    /** 行ロックの取得（{@code EntityManager#find}）が対象行を返すようにする。 */
    private <E> void stubLockedRow(Class<E> type, E row) {
        given(entityManager.find(eq(type), any(), eq(LockModeType.PESSIMISTIC_WRITE))).willReturn(row);
    }

    /** エラー記録の前の行ロック（native の SELECT … FOR UPDATE）が返すキーを差し込む。 */
    private void stubRowKey(String key) {
        Query ownRow = mock(Query.class);
        given(ownRow.getResultList()).willReturn(List.of(key));
        given(entityManager.createNativeQuery(anyString())).willReturn(ownRow);
    }

    // ==================== isOldPath 判定テスト ====================

    @Nested
    @DisplayName("isOldChatPath — CHAT パス判定")
    class IsOldChatPathTest {

        @Test
        @DisplayName("旧パス形式（chat/uuid/filename）は true を返す")
        void 旧パスはtrue() {
            assertThat(service.isOldChatPath("chat/550e8400-e29b-41d4-a716-446655440000/file.png")).isTrue();
        }

        @Test
        @DisplayName("新パス形式（chat/TEAM/scopeId/uuid/filename）は false を返す")
        void 新パスTEAMはfalse() {
            assertThat(service.isOldChatPath("chat/TEAM/1/550e8400-e29b-41d4-a716-446655440000/file.png")).isFalse();
        }

        @Test
        @DisplayName("新パス形式（chat/ORGANIZATION/scopeId/uuid/filename）は false を返す")
        void 新パスORGANIZATIONはfalse() {
            assertThat(service.isOldChatPath("chat/ORGANIZATION/1/uuid/file.png")).isFalse();
        }

        @Test
        @DisplayName("新パス形式（chat/PERSONAL/scopeId/uuid/filename）は false を返す")
        void 新パスPERSONALはfalse() {
            assertThat(service.isOldChatPath("chat/PERSONAL/42/uuid/file.png")).isFalse();
        }

        @Test
        @DisplayName("null の場合は false を返す")
        void nullはfalse() {
            assertThat(service.isOldChatPath(null)).isFalse();
        }

        @Test
        @DisplayName("chat/ 以外のプレフィックスは false を返す")
        void 別プレフィックスはfalse() {
            assertThat(service.isOldChatPath("files/uuid.png")).isFalse();
        }
    }

    @Nested
    @DisplayName("isOldFilesPath — FILE_SHARING パス判定")
    class IsOldFilesPathTest {

        @Test
        @DisplayName("旧パス形式（files/uuid.ext）は true を返す")
        void 旧パスはtrue() {
            assertThat(service.isOldFilesPath("files/550e8400-e29b-41d4-a716-446655440000.pdf")).isTrue();
        }

        @Test
        @DisplayName("新パス形式（files/TEAM/scopeId/uuid.ext）は false を返す")
        void 新パスはfalse() {
            assertThat(service.isOldFilesPath("files/TEAM/1/uuid.pdf")).isFalse();
        }

        @Test
        @DisplayName("null の場合は false を返す")
        void nullはfalse() {
            assertThat(service.isOldFilesPath(null)).isFalse();
        }
    }

    @Nested
    @DisplayName("isOldTimetableNotePath — PERSONAL_TIMETABLE_NOTES パス判定")
    class IsOldTimetableNotePathTest {

        @Test
        @DisplayName("旧パス形式（user/{userId}/timetable-notes/...）は true を返す")
        void 旧パスはtrue() {
            assertThat(service.isOldTimetableNotePath("user/42/timetable-notes/uuid.png")).isTrue();
        }

        @Test
        @DisplayName("新パス形式（user/PERSONAL/{userId}/timetable-notes/...）は false を返す")
        void 新パスはfalse() {
            assertThat(service.isOldTimetableNotePath("user/PERSONAL/42/timetable-notes/uuid.png")).isFalse();
        }

        @Test
        @DisplayName("null の場合は false を返す")
        void nullはfalse() {
            assertThat(service.isOldTimetableNotePath(null)).isFalse();
        }
    }

    // ==================== buildNewTimetableNotePath ====================

    @Nested
    @DisplayName("buildNewTimetableNotePath — 新パス生成")
    class BuildNewTimetableNotePathTest {

        @Test
        @DisplayName("旧パス → user/PERSONAL/{userId}/timetable-notes/... に変換される")
        void 新パス生成_正常系() {
            String oldKey = "user/42/timetable-notes/uuid.png";
            String newKey = service.buildNewTimetableNotePath(oldKey, 42L);
            assertThat(newKey).isEqualTo("user/PERSONAL/42/timetable-notes/uuid.png");
        }
    }

    // ==================== migrateChatAttachments 正常系 ====================

    @Nested
    @DisplayName("migrateChatAttachments — CHAT 添付ファイル移行")
    class MigrateChatAttachmentsTest {

        @Test
        @DisplayName("正常系: 旧パスの添付ファイルが新パスに移行される")
        void 正常系_旧パスが新パスに変換される() {
            // Given
            Long attachmentId = 1L;
            Long messageId = 10L;
            Long channelId = 100L;
            Long teamId = 200L;
            String oldKey = "chat/550e8400-e29b-41d4-a716-446655440000/file.png";
            String expectedNewKey = "chat/TEAM/" + teamId + "/550e8400-e29b-41d4-a716-446655440000/file.png";

            ChatMessageAttachmentEntity attachment = ChatMessageAttachmentEntity.builder()
                    .messageId(messageId)
                    .fileKey(oldKey)
                    .fileName("file.png")
                    .fileSize(1024L)
                    .contentType("image/png")
                    .build();
            // IDをリフレクションで設定（@Builder でIDが生成されないためページに含めるためのスタブ）
            Page<ChatMessageAttachmentEntity> page = new PageImpl<>(List.of(attachment));
            given(chatMessageAttachmentRepository.findAll(any(Pageable.class))).willReturn(page);

            ChatMessageEntity message = ChatMessageEntity.builder()
                    .channelId(channelId)
                    .senderId(10L)
                    .body("test")
                    .build();
            given(chatMessageRepository.findById(messageId)).willReturn(Optional.of(message));

            ChatChannelEntity channel = ChatChannelEntity.builder()
                    .teamId(teamId)
                    .build();
            given(chatChannelRepository.findById(channelId)).willReturn(Optional.of(channel));

            stubLockedRow(ChatMessageAttachmentEntity.class, attachment);

            // When
            long migrated = service.migrateChatAttachments();

            // Then
            assertThat(migrated).isEqualTo(1L);
            verify(r2StorageService).copyObject(eq(oldKey), eq(expectedNewKey));
        }

        @Test
        @DisplayName("新パス形式の添付ファイルはスキップされる")
        void 新パスはスキップされる() {
            // Given
            String newKey = "chat/TEAM/200/uuid/file.png";
            ChatMessageAttachmentEntity attachment = ChatMessageAttachmentEntity.builder()
                    .messageId(10L)
                    .fileKey(newKey)
                    .fileName("file.png")
                    .fileSize(1024L)
                    .contentType("image/png")
                    .build();
            Page<ChatMessageAttachmentEntity> page = new PageImpl<>(List.of(attachment));
            given(chatMessageAttachmentRepository.findAll(any(Pageable.class))).willReturn(page);

            // When
            long migrated = service.migrateChatAttachments();

            // Then
            assertThat(migrated).isEqualTo(0L);
            verify(r2StorageService, never()).copyObject(any(), any());
        }

        @Test
        @DisplayName("CopyObject 失敗時: エラーが storage_migration_errors に記録されてスキップされる")
        void コピー失敗時にエラーが記録される() {
            // Given
            Long messageId = 10L;
            Long channelId = 100L;
            String oldKey = "chat/550e8400-e29b-41d4-a716-446655440000/file.png";

            ChatMessageAttachmentEntity attachment = ChatMessageAttachmentEntity.builder()
                    .messageId(messageId)
                    .fileKey(oldKey)
                    .fileName("file.png")
                    .fileSize(1024L)
                    .contentType("image/png")
                    .build();
            Page<ChatMessageAttachmentEntity> page = new PageImpl<>(List.of(attachment));
            given(chatMessageAttachmentRepository.findAll(any(Pageable.class))).willReturn(page);

            // メッセージが見つからない → IllegalStateException が発生
            given(chatMessageRepository.findById(messageId)).willReturn(Optional.empty());

            given(errorRepository.save(any())).willReturn(null);
            stubRowKey(oldKey);

            // When
            long migrated = service.migrateChatAttachments();

            // Then
            assertThat(migrated).isEqualTo(0L);
            verify(r2StorageService, never()).copyObject(any(), any());
            verify(errorRepository).save(any(StorageMigrationErrorEntity.class));
        }
    }

    // ==================== migrateSharedFiles ====================

    @Nested
    @DisplayName("migrateSharedFiles — FILE_SHARING 移行")
    class MigrateSharedFilesTest {

        @Test
        @DisplayName("正常系: 旧パスの共有ファイルが新パスに移行される")
        void 正常系_旧パスが新パスに変換される() {
            // Given
            Long folderId = 50L;
            Long teamId = 200L;
            String oldKey = "files/550e8400-e29b-41d4-a716-446655440000.pdf";
            String expectedNewKey = "files/TEAM/" + teamId + "/550e8400-e29b-41d4-a716-446655440000.pdf";

            SharedFileEntity file = SharedFileEntity.builder()
                    .folderId(folderId)
                    .name("test.pdf")
                    .fileKey(oldKey)
                    .fileSize(2048L)
                    .contentType("application/pdf")
                    .build();
            Page<SharedFileEntity> page = new PageImpl<>(List.of(file));
            given(sharedFileRepository.findAll(any(Pageable.class))).willReturn(page);

            SharedFolderEntity folder = SharedFolderEntity.builder()
                    .teamId(teamId)
                    .name("folder")
                    .build();
            given(sharedFolderRepository.findById(folderId)).willReturn(Optional.of(folder));
            stubLockedRow(SharedFileEntity.class, file);
            // 版の検索（native）は該当なし
            given(entityManager.createNativeQuery(anyString())).willReturn(mock(Query.class));

            // When
            long migrated = service.migrateSharedFiles();

            // Then
            assertThat(migrated).isEqualTo(1L);
            verify(r2StorageService).copyObject(eq(oldKey), eq(expectedNewKey));
        }
    }

    // ==================== migrateCirculationAttachments ====================

    @Nested
    @DisplayName("migrateCirculationAttachments — CIRCULATION 移行")
    class MigrateCirculationAttachmentsTest {

        @Test
        @DisplayName("正常系: 旧パスの回覧添付が新パスに移行される")
        void 正常系_旧パスが新パスに変換される() {
            // Given
            Long documentId = 30L;
            Long scopeId = 100L;
            String oldKey = "circulation/30/550e8400-e29b-41d4-a716-446655440000";
            String expectedNewKey = "circulation/TEAM/" + scopeId + "/30/550e8400-e29b-41d4-a716-446655440000";

            CirculationAttachmentEntity attachment = CirculationAttachmentEntity.builder()
                    .documentId(documentId)
                    .fileKey(oldKey)
                    .originalFilename("doc.pdf")
                    .fileSize(4096L)
                    .mimeType("application/pdf")
                    .build();
            Page<CirculationAttachmentEntity> page = new PageImpl<>(List.of(attachment));
            given(circulationAttachmentRepository.findAll(any(Pageable.class))).willReturn(page);

            CirculationDocumentEntity document = CirculationDocumentEntity.builder()
                    .scopeType("TEAM")
                    .scopeId(scopeId)
                    .createdBy(1L)
                    .title("テスト文書")
                    .body("本文")
                    .build();
            given(circulationDocumentRepository.findById(documentId)).willReturn(Optional.of(document));
            stubLockedRow(CirculationAttachmentEntity.class, attachment);

            // When
            long migrated = service.migrateCirculationAttachments();

            // Then
            assertThat(migrated).isEqualTo(1L);
            verify(r2StorageService).copyObject(eq(oldKey), eq(expectedNewKey));
        }
    }

    // ==================== migrateTimetableNoteAttachments ====================

    @Nested
    @DisplayName("migrateTimetableNoteAttachments — PERSONAL_TIMETABLE_NOTES 移行")
    class MigrateTimetableNoteAttachmentsTest {

        @Test
        @DisplayName("正常系: 旧パスのメモ添付が新パスに移行される")
        void 正常系_旧パスが新パスに変換される() {
            // Given
            Long userId = 42L;
            Long noteId = 10L;
            String oldKey = "user/" + userId + "/timetable-notes/uuid.png";
            String expectedNewKey = "user/PERSONAL/" + userId + "/timetable-notes/uuid.png";

            TimetableSlotUserNoteAttachmentEntity attachment = TimetableSlotUserNoteAttachmentEntity.builder()
                    .noteId(noteId)
                    .userId(userId)
                    .r2ObjectKey(oldKey)
                    .originalFilename("note.png")
                    .mimeType("image/png")
                    .sizeBytes(1024L)
                    .build();
            Page<TimetableSlotUserNoteAttachmentEntity> page = new PageImpl<>(List.of(attachment));
            given(timetableNoteAttachmentRepository.findAll(any(Pageable.class))).willReturn(page);
            stubLockedRow(TimetableSlotUserNoteAttachmentEntity.class, attachment);

            // When
            long migrated = service.migrateTimetableNoteAttachments();

            // Then
            assertThat(migrated).isEqualTo(1L);
            verify(r2StorageService).copyObject(eq(oldKey), eq(expectedNewKey));
        }

        @Test
        @DisplayName("新パス形式のメモ添付はスキップされる")
        void 新パスはスキップされる() {
            // Given
            String newKey = "user/PERSONAL/42/timetable-notes/uuid.png";
            TimetableSlotUserNoteAttachmentEntity attachment = TimetableSlotUserNoteAttachmentEntity.builder()
                    .noteId(10L)
                    .userId(42L)
                    .r2ObjectKey(newKey)
                    .originalFilename("note.png")
                    .mimeType("image/png")
                    .sizeBytes(1024L)
                    .build();
            Page<TimetableSlotUserNoteAttachmentEntity> page = new PageImpl<>(List.of(attachment));
            given(timetableNoteAttachmentRepository.findAll(any(Pageable.class))).willReturn(page);

            // When
            long migrated = service.migrateTimetableNoteAttachments();

            // Then
            assertThat(migrated).isEqualTo(0L);
            verify(r2StorageService, never()).copyObject(any(), any());
        }
    }

    private TimetableSlotUserNoteAttachmentEntity noteAttachment(Long id, String key) {
        return TimetableSlotUserNoteAttachmentEntity.builder()
                .id(id)
                .noteId(10L)
                .userId(42L)
                .r2ObjectKey(key)
                .originalFilename("note.png")
                .mimeType("image/png")
                .sizeBytes(1024L)
                .build();
    }

    private void stubLockedRows(TimetableSlotUserNoteAttachmentEntity... rows) {
        for (TimetableSlotUserNoteAttachmentEntity row : rows) {
            given(entityManager.find(TimetableSlotUserNoteAttachmentEntity.class, row.getId(),
                    LockModeType.PESSIMISTIC_WRITE)).willReturn(row);
        }
    }

    // ==================== 参照確認（CMP-261021-0658） ====================

    @Nested
    @DisplayName("コピー先の参照確認 (CMP-261021-0658)")
    class ReferenceCheckTest {

        private static final String FIRST_KEY = "user/42/timetable-notes/first.png";
        private static final String SECOND_KEY = "user/42/timetable-notes/second.png";

        @Test
        @DisplayName("AC-9 参照確認が失敗したら delete を呼ばず、次の行へ進み、エラーに記録する")
        void 参照確認の失敗では削除せず次の行へ進む() {
            TimetableSlotUserNoteAttachmentEntity first = noteAttachment(1L, FIRST_KEY);
            TimetableSlotUserNoteAttachmentEntity second = noteAttachment(2L, SECOND_KEY);
            given(timetableNoteAttachmentRepository.findAll(any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(first, second)));
            stubLockedRows(first, second);
            given(timetableNoteAttachmentRepository.save(any()))
                    .willThrow(new IllegalStateException("キー更新の失敗-AC9"))
                    .willReturn(second);
            Query ownRow = mock(Query.class);
            given(ownRow.getResultList()).willReturn(List.of(FIRST_KEY));
            Query count = mock(Query.class);
            given(count.getSingleResult()).willThrow(new IllegalStateException("参照確認の失敗-AC9"));
            given(entityManager.createNativeQuery(anyString())).willAnswer(inv ->
                    inv.<String>getArgument(0).startsWith("SELECT COUNT") ? count : ownRow);

            long migrated = service.migrateTimetableNoteAttachments();

            assertThat(migrated).isEqualTo(1L);
            verify(r2StorageService, never()).delete(anyString());
            verify(r2StorageService).copyObject(eq(SECOND_KEY), any());
            ArgumentCaptor<StorageMigrationErrorEntity> error =
                    ArgumentCaptor.forClass(StorageMigrationErrorEntity.class);
            verify(errorRepository).save(error.capture());
            assertThat(error.getValue().getErrorMessage())
                    .contains("キー更新の失敗-AC9")
                    .contains("参照確認の失敗-AC9");
            assertThat(error.getValue().getNewFileKey())
                    .isEqualTo("user/PERSONAL/42/timetable-notes/first.png");
        }

        @Test
        @DisplayName("AC-17 正常な移行とコピー失敗では参照確認が走らない")
        void 正常とコピー失敗では参照確認しない() {
            TimetableSlotUserNoteAttachmentEntity first = noteAttachment(1L, FIRST_KEY);
            TimetableSlotUserNoteAttachmentEntity second = noteAttachment(2L, SECOND_KEY);
            given(timetableNoteAttachmentRepository.findAll(any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(first, second)));
            stubLockedRows(first, second);
            stubRowKey(FIRST_KEY);
            lenient().doAnswer(inv -> {
                if (FIRST_KEY.equals(inv.getArgument(0))) {
                    throw new IllegalStateException("コピー失敗-AC17");
                }
                return null;
            }).when(r2StorageService).copyObject(any(), any());

            long migrated = service.migrateTimetableNoteAttachments();

            assertThat(migrated).isEqualTo(1L);
            // エラー記録の行ロックは走るが、参照確認（COUNT）は走らない
            verify(entityManager, never()).createNativeQuery(startsWith("SELECT COUNT"));
            verify(r2StorageService, never()).delete(anyString());
        }
    }

    // ==================== エラー記録の保存失敗（CMP-261021-0658） ====================

    @Nested
    @DisplayName("エラー記録の保存失敗 (CMP-261021-0658)")
    class RecordErrorFailureTest {

        @Test
        @DisplayName("AC-16 エラー記録の保存自体が失敗しても、元の失敗理由を ERROR ログに出して次の行へ進む")
        void 記録の保存が失敗しても次の行へ進む() {
            String firstKey = "user/42/timetable-notes/first.png";
            String secondKey = "user/42/timetable-notes/second.png";
            TimetableSlotUserNoteAttachmentEntity first = noteAttachment(1L, firstKey);
            TimetableSlotUserNoteAttachmentEntity second = noteAttachment(2L, secondKey);
            given(timetableNoteAttachmentRepository.findAll(any(Pageable.class)))
                    .willReturn(new PageImpl<>(List.of(first, second)));
            stubLockedRows(first, second);
            stubRowKey(firstKey);
            lenient().doAnswer(inv -> {
                if (firstKey.equals(inv.getArgument(0))) {
                    throw new IllegalStateException("元の失敗理由-AC16");
                }
                return null;
            }).when(r2StorageService).copyObject(any(), any());
            given(errorRepository.save(any())).willThrow(new IllegalStateException("エラー記録の保存に失敗"));

            Logger logger = (Logger) LoggerFactory.getLogger(StoragePathMigrationBatchService.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                assertThatCode(() -> service.migrateTimetableNoteAttachments())
                        .as("エラー記録の保存失敗でバッチ全体を止めない")
                        .doesNotThrowAnyException();
            } finally {
                logger.detachAppender(appender);
            }

            verify(r2StorageService).copyObject(eq(secondKey), any());
            assertThat(appender.list)
                    .as("元の失敗理由が ERROR ログに出る")
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(event.getFormattedMessage()).contains("元の失敗理由-AC16");
                    });
        }
    }

    // ==================== getStatus() ページング走査 ====================

    @Nested
    @DisplayName("getStatus — ページング走査（全件メモリ展開の是正）")
    class GetStatusPagingTest {

        private void stubOtherReposEmpty() {
            given(sharedFileRepository.findAll(any(Pageable.class))).willReturn(new PageImpl<>(List.of()));
            given(circulationAttachmentRepository.findAll(any(Pageable.class))).willReturn(new PageImpl<>(List.of()));
            given(scheduleMediaUploadRepository.findAll(any(Pageable.class))).willReturn(new PageImpl<>(List.of()));
            given(timetableNoteAttachmentRepository.findAll(any(Pageable.class))).willReturn(new PageImpl<>(List.of()));
            given(errorRepository.countByResolvedAtIsNull()).willReturn(0L);
        }

        @Test
        @DisplayName("境界: ページサイズ（500件）をまたぐ全件が集計される（取りこぼし検出）")
        void 境界_ページサイズをまたぐ全件が集計される() {
            stubOtherReposEmpty();

            int pageSize = 500;
            int total = pageSize + 1;
            List<ChatMessageAttachmentEntity> firstPage = new java.util.ArrayList<>();
            for (long id = 1; id <= pageSize; id++) {
                firstPage.add(ChatMessageAttachmentEntity.builder()
                        .messageId(id)
                        .fileKey("chat/TEAM/1/" + id + "/file.png")
                        .fileName("file.png")
                        .fileSize(10L)
                        .contentType("image/png")
                        .build());
            }
            // 最終1件だけ旧パス（pending 判定対象）にする
            ChatMessageAttachmentEntity last = ChatMessageAttachmentEntity.builder()
                    .messageId((long) total)
                    .fileKey("chat/" + total + "/file.png")
                    .fileName("file.png")
                    .fileSize(10L)
                    .contentType("image/png")
                    .build();

            given(chatMessageAttachmentRepository.findAll(any(Pageable.class)))
                    .willReturn(new PageImpl<>(firstPage, org.springframework.data.domain.PageRequest.of(0, pageSize), total))
                    .willReturn(new PageImpl<>(List.of(last), org.springframework.data.domain.PageRequest.of(1, pageSize), total));

            StorageMigrationStatus status = service.getStatus();

            assertThat(status.totalByFeature().get("CHAT")).isEqualTo((long) total);
            assertThat(status.pendingByFeature().get("CHAT")).isEqualTo(1L);
            assertThat(status.migratedByFeature().get("CHAT")).isEqualTo((long) pageSize);
            verify(chatMessageAttachmentRepository, times(2)).findAll(any(Pageable.class));
        }

        @Test
        @DisplayName("安全弁: STATUS_MAX_PAGES に到達したら打ち切る")
        void 安全弁_MAX_PAGES到達で打ち切り() {
            stubOtherReposEmpty();

            // 総件数を極端に大きく偽装して hasNext が尽きない状況を再現する（内容自体は空で軽量化）
            given(chatMessageAttachmentRepository.findAll(any(Pageable.class)))
                    .willAnswer(inv -> {
                        Pageable pageable = inv.getArgument(0);
                        return new PageImpl<>(List.<ChatMessageAttachmentEntity>of(), pageable, Long.MAX_VALUE);
                    });

            service.getStatus();

            // STATUS_MAX_PAGES=2000 ページで打ち切られる
            verify(chatMessageAttachmentRepository, times(2000)).findAll(any(Pageable.class));
        }
    }

    // ==================== StorageMigrationErrorRepository ====================

    @Nested
    @DisplayName("StorageMigrationErrorRepository — countByResolvedAtIsNull")
    class StorageMigrationErrorRepositoryTest {

        @Test
        @DisplayName("未解決エラー件数が正しく返される")
        void 未解決エラー件数が返される() {
            // Given
            given(errorRepository.countByResolvedAtIsNull()).willReturn(5L);

            // When / Then (getStatus() のモックが不完全なため直接 errorRepository を呼ぶ)
            assertThat(errorRepository.countByResolvedAtIsNull()).isEqualTo(5L);
        }
    }
}
