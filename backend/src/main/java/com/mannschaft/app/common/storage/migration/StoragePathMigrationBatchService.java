package com.mannschaft.app.common.storage.migration;

import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatMessageAttachmentEntity;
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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * F13 Phase 5-b ストレージパス移行バッチサービス。
 *
 * <p>Phase 5-a で導入したスコープ別パス命名規則（{@code {feature}/{scopeType}/{scopeId}/...}）に合わせて、
 * 旧パスで保存されている既存ファイルを新パスへ一括移行する。</p>
 *
 * <h2>移行対象</h2>
 * <ul>
 *   <li>CHAT: {@code chat/{uuid}/{filename}} → {@code chat/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/{uuid}/{filename}}</li>
 *   <li>FILE_SHARING: {@code files/{uuid}.{ext}} → {@code files/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/{uuid}.{ext}}</li>
 *   <li>CIRCULATION: {@code circulation/{documentId}/{uuid}} → {@code circulation/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/{documentId}/{uuid}}</li>
 *   <li>SCHEDULE_MEDIA: {@code schedules/{scheduleId}/{uuid}.{ext}} → {@code schedules/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/{scheduleId}/{uuid}.{ext}}</li>
 *   <li>PERSONAL_TIMETABLE_NOTES: {@code user/{userId}/timetable-notes/} → {@code user/PERSONAL/{userId}/timetable-notes/}</li>
 * </ul>
 *
 * <h2>設計方針</h2>
 * <ul>
 *   <li>CopyObject のみ実行。旧パスの削除は R2 ライフサイクルルールで 30 日後に自動削除される。</li>
 *   <li>1件ずつ {@code REQUIRES_NEW} トランザクションで処理し、1件失敗しても他が巻き戻らない。</li>
 *   <li>エラーは {@code storage_migration_errors} に記録してスキップ（バッチ続行）。再実行で移行できた行の
 *       未解決エラーは、キー更新と同じトランザクションで解消する。記録は対象行を行ロックしてから行い、
 *       行が消えた・論理削除された・キーが旧キーでない場合は記録しない。</li>
 *   <li>コピー成功後に DB 更新・コミットが失敗した場合は、どこからも参照されないコピー先だけを削除する。
 *       旧キーは削除しない。</li>
 *   <li>閲覧の照合が本体のキーと突き合わせる版（共有ファイル）と {@code storage_acls} も、本体と同じ
 *       トランザクションで新キーへ移す。片方だけ動くと開けなくなる。ロック順は削除・版追加の処理に合わせて
 *       本体の行 → 版 → ACL。</li>
 *   <li>ページング処理: 一度に最大 500 件ずつ処理してメモリ枯渇を防ぐ。</li>
 * </ul>
 *
 * <p>本バッチは手動トリガー専用。{@code @Scheduled} は付けない。
 * 管理者が {@code POST /api/v1/system-admin/storage-migration/run} で起動する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StoragePathMigrationBatchService {

    private static final int PAGE_SIZE = 500;

    /** ステータス集計（{@link #getStatus}）走査の暴走を防ぐ最大ページ数。 */
    private static final int STATUS_MAX_PAGES = 2000;

    /**
     * エラー記録に残す失敗理由・後始末の説明それぞれの上限文字数。
     * {@code error_message} は TEXT（65,535 バイト）なので、合計しても超えない値にする。
     */
    private static final int ERROR_PART_MAX_CHARS = 10_000;

    /** 移行対象の表。表名・列名は native SQL に埋め込むため、ここの定数だけを使う。 */
    enum MigrationTarget {
        CHAT("CHAT 添付", "chat_message_attachments", "file_key", false, "CHAT_MESSAGE_ATTACHMENT"),
        FILE_SHARING("FILE_SHARING", "shared_files", "file_key", true, "SHARED_FILE_VERSION"),
        CIRCULATION("CIRCULATION", "circulation_attachments", "file_key", false, "CIRCULATION_ATTACHMENT"),
        SCHEDULE_MEDIA("SCHEDULE_MEDIA", "schedule_media_uploads", "r2_key", false, "SCHEDULE_MEDIA_UPLOAD"),
        TIMETABLE_NOTES("PERSONAL_TIMETABLE_NOTES", "timetable_slot_user_note_attachments", "r2_object_key", true,
                null);

        private final String label;
        private final String table;
        private final String keyColumn;
        /** 論理削除がある表（Entity の {@code @SQLRestriction} で削除済み行は走査に出ない）。 */
        private final boolean softDeletable;
        /** {@code storage_acls} の束縛先の種別。ACL を使わない機能は null。 */
        private final String bindingType;

        MigrationTarget(String label, String table, String keyColumn, boolean softDeletable, String bindingType) {
            this.label = label;
            this.table = table;
            this.keyColumn = keyColumn;
            this.softDeletable = softDeletable;
            this.bindingType = bindingType;
        }
    }

    /** {@code migrateOneXxx} の呼び出し口。 */
    @FunctionalInterface
    private interface RowMigrator<I> {
        boolean migrate(I id, String oldKey, String newKey, AtomicBoolean copied);
    }

    /**
     * コピー先の後始末の結果。
     *
     * @param committed キー更新が実はコミット済みだった
     * @param note      コピー先を残した理由（削除した場合・コミット済みの場合は null）
     */
    record CleanupResult(boolean committed, String note) {
    }

    /**
     * 自分自身の Spring プロキシを取り出すための遅延解決プロバイダ（CMP-260912-1524）。
     *
     * <p>{@code migrateXxx} の走査ループから {@code migrateOneXxx} を素の {@code this} 呼び出しに
     * すると AOP プロキシを経由せず、{@code @Transactional(propagation = REQUIRES_NEW)} が
     * <b>まったく効かない</b>。呼び出し元にもトランザクションが無いため、
     * 「R2 のコピー → DB のキー更新」という 1 ファイルぶんの移行単位が
     * トランザクションの保護をまったく受けない状態で走っていた。</p>
     *
     * <p>別 Bean への切り出しではなく自己プロキシを採るのは、本クラスが
     * chat / filesharing / circulation / schedule / timetable の Repository を横断して
     * 持っており（ArchUnit 凍結ストア登録済みの既存負債）、新クラス名で再登録すると
     * 番人を新たに赤くするため（前例: CMP-260910-1556）。</p>
     */
    private final ObjectProvider<StoragePathMigrationBatchService> selfProvider;

    private final R2StorageService r2StorageService;
    private final StorageMigrationErrorRepository errorRepository;
    private final ChatMessageAttachmentRepository chatMessageAttachmentRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final ChatChannelRepository chatChannelRepository;
    private final SharedFileRepository sharedFileRepository;
    private final SharedFolderRepository sharedFolderRepository;
    private final CirculationAttachmentRepository circulationAttachmentRepository;
    private final CirculationDocumentRepository circulationDocumentRepository;
    private final ScheduleMediaUploadRepository scheduleMediaUploadRepository;
    private final ScheduleRepository scheduleRepository;
    private final TimetableSlotUserNoteAttachmentRepository timetableNoteAttachmentRepository;
    private final StorageAclRepository storageAclRepository;
    private final EntityManager entityManager;
    @Qualifier("wallClock")
    private final Clock wallClock;

    // ==================== 公開API ====================

    /**
     * 全機能の旧パスファイルを新パスへ一括移行する。
     *
     * @return 機能ごとの移行件数マップ
     */
    public Map<String, Long> migrateAll() {
        log.info("ストレージパス移行バッチ開始");
        Map<String, Long> results = new HashMap<>();
        results.put("CHAT", migrateChatAttachments());
        results.put("FILE_SHARING", migrateSharedFiles());
        results.put("CIRCULATION", migrateCirculationAttachments());
        results.put("SCHEDULE_MEDIA", migrateScheduleMedia());
        results.put("PERSONAL_TIMETABLE_NOTES", migrateTimetableNoteAttachments());
        log.info("ストレージパス移行バッチ完了: results={}", results);
        return results;
    }

    /**
     * CHAT 機能の添付ファイルを移行する。
     *
     * @return 移行件数
     */
    public long migrateChatAttachments() {
        log.info("CHAT 添付ファイル移行開始");
        long migrated = 0L;
        int pageNum = 0;
        Page<ChatMessageAttachmentEntity> page;
        do {
            // id 昇順を明示: 本ループは走査対象テーブル自身の行（fileKey 等）を更新するため、
            // ORDER BY 省略の暗黙順序に頼るとページ境界での取りこぼし・重複のリスクがある。
            Pageable pageable = PageRequest.of(pageNum, PAGE_SIZE, Sort.by(Sort.Direction.ASC, "id"));
            page = chatMessageAttachmentRepository.findAll(pageable);
            for (ChatMessageAttachmentEntity attachment : page.getContent()) {
                if (!isOldChatPath(attachment.getFileKey())) {
                    continue;
                }
                if (migrateRow(MigrationTarget.CHAT, attachment.getId(), attachment.getFileKey(),
                        () -> buildNewChatPath(attachment.getFileKey(), attachment.getMessageId()),
                        self()::migrateOneChatAttachment)) {
                    migrated++;
                }
            }
            pageNum++;
        } while (page.hasNext());
        log.info("CHAT 添付ファイル移行完了: migrated={}", migrated);
        return migrated;
    }

    /**
     * FILE_SHARING 機能の共有ファイルを移行する。
     *
     * @return 移行件数
     */
    public long migrateSharedFiles() {
        log.info("FILE_SHARING 共有ファイル移行開始");
        long migrated = 0L;
        int pageNum = 0;
        Page<SharedFileEntity> page;
        do {
            // id 昇順を明示: 本ループは走査対象テーブル自身の行（fileKey 等）を更新するため、
            // ORDER BY 省略の暗黙順序に頼るとページ境界での取りこぼし・重複のリスクがある。
            Pageable pageable = PageRequest.of(pageNum, PAGE_SIZE, Sort.by(Sort.Direction.ASC, "id"));
            page = sharedFileRepository.findAll(pageable);
            for (SharedFileEntity file : page.getContent()) {
                if (!isOldFilesPath(file.getFileKey())) {
                    continue;
                }
                if (migrateRow(MigrationTarget.FILE_SHARING, file.getId(), file.getFileKey(),
                        () -> buildNewSharedFilePath(file.getFileKey(), file.getFolderId()),
                        self()::migrateOneSharedFile)) {
                    migrated++;
                }
            }
            pageNum++;
        } while (page.hasNext());
        log.info("FILE_SHARING 共有ファイル移行完了: migrated={}", migrated);
        return migrated;
    }

    /**
     * CIRCULATION 機能の添付ファイルを移行する。
     *
     * @return 移行件数
     */
    public long migrateCirculationAttachments() {
        log.info("CIRCULATION 添付ファイル移行開始");
        long migrated = 0L;
        int pageNum = 0;
        Page<CirculationAttachmentEntity> page;
        do {
            // id 昇順を明示: 本ループは走査対象テーブル自身の行（fileKey 等）を更新するため、
            // ORDER BY 省略の暗黙順序に頼るとページ境界での取りこぼし・重複のリスクがある。
            Pageable pageable = PageRequest.of(pageNum, PAGE_SIZE, Sort.by(Sort.Direction.ASC, "id"));
            page = circulationAttachmentRepository.findAll(pageable);
            for (CirculationAttachmentEntity attachment : page.getContent()) {
                if (!isOldCirculationPath(attachment.getFileKey())) {
                    continue;
                }
                if (migrateRow(MigrationTarget.CIRCULATION, attachment.getId(), attachment.getFileKey(),
                        () -> buildNewCirculationPath(attachment.getFileKey(), attachment.getDocumentId()),
                        self()::migrateOneCirculationAttachment)) {
                    migrated++;
                }
            }
            pageNum++;
        } while (page.hasNext());
        log.info("CIRCULATION 添付ファイル移行完了: migrated={}", migrated);
        return migrated;
    }

    /**
     * SCHEDULE_MEDIA 機能のメディアファイルを移行する。
     *
     * @return 移行件数
     */
    public long migrateScheduleMedia() {
        log.info("SCHEDULE_MEDIA 移行開始");
        long migrated = 0L;
        int pageNum = 0;
        Page<ScheduleMediaUploadEntity> page;
        do {
            // id 昇順を明示: 本ループは走査対象テーブル自身の行（fileKey 等）を更新するため、
            // ORDER BY 省略の暗黙順序に頼るとページ境界での取りこぼし・重複のリスクがある。
            Pageable pageable = PageRequest.of(pageNum, PAGE_SIZE, Sort.by(Sort.Direction.ASC, "id"));
            page = scheduleMediaUploadRepository.findAll(pageable);
            for (ScheduleMediaUploadEntity media : page.getContent()) {
                if (!isOldSchedulesPath(media.getR2Key())) {
                    continue;
                }
                if (migrateRow(MigrationTarget.SCHEDULE_MEDIA, media.getId(), media.getR2Key(),
                        () -> buildNewScheduleMediaPath(media.getR2Key(), media.getScheduleId()),
                        self()::migrateOneScheduleMedia)) {
                    migrated++;
                }
            }
            pageNum++;
        } while (page.hasNext());
        log.info("SCHEDULE_MEDIA 移行完了: migrated={}", migrated);
        return migrated;
    }

    /**
     * PERSONAL_TIMETABLE_NOTES 機能の添付ファイルを移行する。
     *
     * @return 移行件数
     */
    public long migrateTimetableNoteAttachments() {
        log.info("PERSONAL_TIMETABLE_NOTES 移行開始");
        long migrated = 0L;
        int pageNum = 0;
        Page<TimetableSlotUserNoteAttachmentEntity> page;
        do {
            // id 昇順を明示: 本ループは走査対象テーブル自身の行（fileKey 等）を更新するため、
            // ORDER BY 省略の暗黙順序に頼るとページ境界での取りこぼし・重複のリスクがある。
            Pageable pageable = PageRequest.of(pageNum, PAGE_SIZE, Sort.by(Sort.Direction.ASC, "id"));
            page = timetableNoteAttachmentRepository.findAll(pageable);
            for (TimetableSlotUserNoteAttachmentEntity attachment : page.getContent()) {
                if (!isOldTimetableNotePath(attachment.getR2ObjectKey())) {
                    continue;
                }
                if (migrateRow(MigrationTarget.TIMETABLE_NOTES, attachment.getId(), attachment.getR2ObjectKey(),
                        () -> buildNewTimetableNotePath(attachment.getR2ObjectKey(), attachment.getUserId()),
                        self()::migrateOneTimetableNoteAttachment)) {
                    migrated++;
                }
            }
            pageNum++;
        } while (page.hasNext());
        log.info("PERSONAL_TIMETABLE_NOTES 移行完了: migrated={}", migrated);
        return migrated;
    }

    /**
     * 移行進捗状況を集計して返す。
     *
     * @return 機能別の移行ステータス
     */
    public StorageMigrationStatus getStatus() {
        Map<String, Long> total = new HashMap<>();
        Map<String, Long> migrated = new HashMap<>();
        Map<String, Long> pending = new HashMap<>();

        countChatStatus(total, migrated, pending);
        countSharedFilesStatus(total, migrated, pending);
        countCirculationStatus(total, migrated, pending);
        countScheduleMediaStatus(total, migrated, pending);
        countTimetableNotesStatus(total, migrated, pending);

        long errorCount = errorRepository.countByResolvedAtIsNull();
        long totalPending = pending.values().stream().mapToLong(Long::longValue).sum();
        String status = totalPending == 0L ? "COMPLETED" : "PENDING";

        return new StorageMigrationStatus(total, migrated, pending, errorCount, status);
    }

    // ==================== 個別移行処理（REQUIRES_NEW） ====================

    /**
     * 自分自身の Spring プロキシを返す。
     *
     * <p>以下の {@code migrateOneXxx} は<b>必ず本メソッド経由で呼ぶこと</b>。
     * 同一 Bean 内の自己呼び出しではプロキシを通らず {@code REQUIRES_NEW} が無効化され、
     * 1 ファイルぶんの移行がトランザクション外で実行される（CMP-260912-1524）。</p>
     */
    private StoragePathMigrationBatchService self() {
        return selfProvider.getObject();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean migrateOneChatAttachment(Long attachmentId, String oldKey, String newKey, AtomicBoolean copied) {
        return migrateLockedRow(MigrationTarget.CHAT, ChatMessageAttachmentEntity.class, attachmentId,
                ChatMessageAttachmentEntity::getFileKey, oldKey, newKey, copied,
                row -> chatMessageAttachmentRepository.save(row.toBuilder().fileKey(newKey).build()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean migrateOneSharedFile(Long fileId, String oldKey, String newKey, AtomicBoolean copied) {
        return migrateLockedRow(MigrationTarget.FILE_SHARING, SharedFileEntity.class, fileId,
                SharedFileEntity::getFileKey, oldKey, newKey, copied,
                row -> sharedFileRepository.save(row.toBuilder().fileKey(newKey).build()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean migrateOneCirculationAttachment(Long attachmentId, String oldKey, String newKey, AtomicBoolean copied) {
        return migrateLockedRow(MigrationTarget.CIRCULATION, CirculationAttachmentEntity.class, attachmentId,
                CirculationAttachmentEntity::getFileKey, oldKey, newKey, copied,
                row -> circulationAttachmentRepository.save(row.toBuilder().fileKey(newKey).build()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean migrateOneScheduleMedia(UUID mediaId, String oldKey, String newKey, AtomicBoolean copied) {
        return migrateLockedRow(MigrationTarget.SCHEDULE_MEDIA, ScheduleMediaUploadEntity.class, mediaId,
                ScheduleMediaUploadEntity::getR2Key, oldKey, newKey, copied,
                row -> scheduleMediaUploadRepository.save(row.toBuilder().r2Key(newKey).build()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean migrateOneTimetableNoteAttachment(Long attachmentId, String oldKey, String newKey, AtomicBoolean copied) {
        return migrateLockedRow(MigrationTarget.TIMETABLE_NOTES, TimetableSlotUserNoteAttachmentEntity.class, attachmentId,
                TimetableSlotUserNoteAttachmentEntity::getR2ObjectKey, oldKey, newKey, copied,
                row -> timetableNoteAttachmentRepository.save(row.toBuilder().r2ObjectKey(newKey).build()));
    }

    /**
     * 対象行を行ロックしてから、R2 のコピー・キー更新（版と ACL を含む）・未解決エラーの解消を行う。
     *
     * @param copied コピーが成功したら true にする。呼び出し元が後始末の要否を判断する
     *               （コミット時の失敗はこのメソッドの外で例外になるため戻り値では伝えられない）
     * @return 移行した場合 true。走査後に行が消えた・キーが変わった場合は false
     */
    private <E> boolean migrateLockedRow(MigrationTarget target, Class<E> entityType, Object id,
                                         Function<E, String> keyExtractor, String oldKey, String newKey,
                                         AtomicBoolean copied, Consumer<E> saveWithNewKey) {
        E row = entityManager.find(entityType, id, LockModeType.PESSIMISTIC_WRITE);
        if (row == null || !oldKey.equals(keyExtractor.apply(row))) {
            return false;
        }
        r2StorageService.copyObject(oldKey, newKey);
        copied.set(true);
        saveWithNewKey.accept(row);
        // 版・ACL の native SQL より先に本体の UPDATE を発行し、ロック順（本体 → 版 → ACL）を保つ
        entityManager.flush();
        moveBoundKeys(target, id, oldKey, newKey);
        resolveErrors(target, id);
        return true;
    }

    /**
     * 本体の行に紐づく版と ACL を新キーへ移す。該当が無いのは移行前から開けなかった行なので、失敗にしない。
     */
    private void moveBoundKeys(MigrationTarget target, Object id, String oldKey, String newKey) {
        if (target.bindingType == null) {
            return;
        }
        // 共有ファイルの ACL は本体ではなく版に束縛されている
        List<String> bindingKeys = target == MigrationTarget.FILE_SHARING
                ? moveFileVersionKeys(id, oldKey, newKey)
                : List.of(String.valueOf(id));
        if (!bindingKeys.isEmpty()) {
            storageAclRepository.moveFileKey(oldKey, newKey, target.bindingType, bindingKeys);
        }
    }

    /**
     * 旧キーと厳密一致する版だけを新キーへ移す。別のキーを持つ過去の版は触らない。
     * native SQL なのは、MySQL の BINARY で厳密照合し、他ドメインの Repository への依存を増やさないため。
     *
     * @return 移した版の ID
     */
    private List<String> moveFileVersionKeys(Object fileId, String oldKey, String newKey) {
        Query select = entityManager.createNativeQuery("SELECT id FROM shared_file_versions"
                + " WHERE file_id = :fileId AND file_key = :oldKey AND BINARY file_key = BINARY :oldKey FOR UPDATE");
        select.setParameter("fileId", fileId);
        select.setParameter("oldKey", oldKey);
        List<?> rows = select.getResultList();
        List<Long> versionIds = rows.stream().map(versionId -> ((Number) versionId).longValue()).toList();
        if (!versionIds.isEmpty()) {
            Query update = entityManager.createNativeQuery(
                    "UPDATE shared_file_versions SET file_key = :newKey WHERE id IN (:versionIds)");
            update.setParameter("newKey", newKey);
            update.setParameter("versionIds", versionIds);
            update.executeUpdate();
        }
        return versionIds.stream().map(String::valueOf).toList();
    }

    private void resolveErrors(MigrationTarget target, Object id) {
        LocalDateTime now = LocalDateTime.now(wallClock);
        if (id instanceof UUID uuid) {
            errorRepository.resolveByReferenceUuid(target.table, uuid, now);
        } else {
            errorRepository.resolveByReferenceId(target.table, (Long) id, now);
        }
    }

    // ==================== 失敗時の後始末 ====================

    /**
     * 1 件を移行し、失敗した場合は後始末とエラー記録を行う。
     *
     * @return 移行件数に数える場合 true
     */
    private <I> boolean migrateRow(MigrationTarget target, I id, String oldKey,
                                   Supplier<String> newKeyBuilder, RowMigrator<I> migrator) {
        String newKey = "";
        AtomicBoolean copied = new AtomicBoolean();
        try {
            newKey = newKeyBuilder.get();
            if (!migrator.migrate(id, oldKey, newKey, copied)) {
                return false;
            }
        } catch (Exception e) {
            String reason = truncate(describe(e));
            if (copied.get()) {
                try {
                    CleanupResult cleanup = self().discardCopyUnlessCommitted(target, id, oldKey, newKey);
                    if (cleanup.committed()) {
                        log.warn("{} のキー更新はコミット済みですが、その後に例外が発生しました: id={}",
                                target.label, id, e);
                        logMigrated(target, id, oldKey, newKey);
                        return true;
                    }
                    if (cleanup.note() != null) {
                        reason = reason + " / " + truncate(cleanup.note());
                    }
                } catch (Exception cleanupFailure) {
                    log.warn("{} コピー先の後始末に失敗: id={}, newKey={}", target.label, id, newKey, cleanupFailure);
                    reason = reason + " / " + truncate("コピー先の後始末に失敗: " + describe(cleanupFailure));
                }
            }
            log.warn("{} 移行スキップ: id={}, error={}", target.label, id, reason);
            recordFailure(target, id, oldKey, newKey, reason);
            return false;
        }
        // ここはコミット後（migrateOneXxx は REQUIRES_NEW のプロキシ越しに呼ぶ）
        logMigrated(target, id, oldKey, newKey);
        return true;
    }

    private void logMigrated(MigrationTarget target, Object id, String oldKey, String newKey) {
        log.debug("{} 移行完了: id={}, {} → {}", target.label, id, oldKey, newKey);
    }

    /**
     * コピー成功後に失敗した行を確認し直し、どこからも使われていないコピー先だけを削除する。
     *
     * <p>対象行の行ロックを持ったまま削除し、並行する実行が同じ newKey を使い始めるのを防ぐ。
     * 自分の行のキーは native で読む。論理削除された行は JPA からは見えず、
     * 使用中の newKey を消してしまうため。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CleanupResult discardCopyUnlessCommitted(MigrationTarget target, Object id,
                                                    String oldKey, String newKey) {
        // 参照確認のスナップショットがロック取得後に作られるよう、ロック文を最初に発行する
        if (lockRowKey(target, id, false).contains(newKey)) {
            return new CleanupResult(true, null);
        }
        // oldKey を共有する行も見る: その行が未コミットのまま同じ newKey へ移行中かもしれないため
        Query otherRows = entityManager.createNativeQuery(
                "SELECT COUNT(*) FROM " + target.table + " WHERE id <> :id AND ("
                        + target.keyColumn + " = :oldKey OR " + target.keyColumn + " = :newKey)");
        otherRows.setParameter("id", id);
        otherRows.setParameter("oldKey", oldKey);
        otherRows.setParameter("newKey", newKey);
        if (exists(otherRows)) {
            return new CleanupResult(false, "コピー先を残した: 別の行が oldKey または newKey を参照している");
        }
        if (target == MigrationTarget.FILE_SHARING
                && isKeyReferenced("SELECT COUNT(*) FROM shared_file_versions WHERE file_key = :newKey", newKey)) {
            return new CleanupResult(false, "コピー先を残した: shared_file_versions が newKey を参照している");
        }
        if (isKeyReferenced("SELECT COUNT(*) FROM storage_acls WHERE file_key = :newKey", newKey)) {
            return new CleanupResult(false, "コピー先を残した: storage_acls が newKey を参照している");
        }
        r2StorageService.delete(newKey);
        return new CleanupResult(false, null);
    }

    /**
     * 対象行を行ロックして、コミット済みのキーを読む。
     *
     * <p>native で読むのは、論理削除された行も対象にできるようにするため。</p>
     *
     * @param activeOnly true なら論理削除された行を除く
     * @return キー1件のリスト。対象の行が無ければ空
     */
    private List<?> lockRowKey(MigrationTarget target, Object id, boolean activeOnly) {
        String activeCondition = activeOnly && target.softDeletable ? " AND deleted_at IS NULL" : "";
        Query query = entityManager.createNativeQuery("SELECT " + target.keyColumn + " FROM " + target.table
                + " WHERE id = :id" + activeCondition + " FOR UPDATE");
        query.setParameter("id", id);
        return query.getResultList();
    }

    private boolean isKeyReferenced(String countSql, String newKey) {
        Query query = entityManager.createNativeQuery(countSql);
        query.setParameter("newKey", newKey);
        return exists(query);
    }

    private static boolean exists(Query countQuery) {
        return ((Number) countQuery.getSingleResult()).longValue() > 0;
    }

    /** エラー記録を保存する。保存できなくてもバッチは止めず、元の失敗理由をログに残す。 */
    private void recordFailure(MigrationTarget target, Object id, String oldKey, String newKey, String reason) {
        try {
            self().recordError(target, id, oldKey, newKey, reason);
        } catch (Exception saveFailure) {
            log.error("ストレージ移行エラーの記録に失敗: referenceType={}, id={}, oldKey={}, newKey={}, 元の失敗理由={}",
                    target.table, id, oldKey, newKey, reason, saveFailure);
        }
    }

    /** 例外の説明。メッセージが無い例外はクラス名を使い、原因があれば併記する。 */
    private static String describe(Throwable e) {
        String message = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null && !message.contains(cause.getMessage())) {
            return message + " (cause: " + cause.getMessage() + ")";
        }
        return message;
    }

    private static String truncate(String text) {
        return text.length() <= ERROR_PART_MAX_CHARS ? text : text.substring(0, ERROR_PART_MAX_CHARS);
    }

    // ==================== 旧パス判定ロジック ====================

    /**
     * CHAT の旧パスかどうかを判定する。
     *
     * <p>旧: {@code chat/{uuid}/{filename}} — 2番目セグメントがUUID形式<br>
     * 新: {@code chat/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/...} — 2番目セグメントがenum値</p>
     *
     * @param fileKey R2オブジェクトキー
     * @return 旧パスの場合 true
     */
    public boolean isOldChatPath(String fileKey) {
        if (fileKey == null || !fileKey.startsWith("chat/")) return false;
        String[] parts = fileKey.split("/");
        if (parts.length < 3) return false;
        String second = parts[1];
        return !second.equals("TEAM") && !second.equals("ORGANIZATION") && !second.equals("PERSONAL");
    }

    /**
     * FILE_SHARING の旧パスかどうかを判定する。
     *
     * <p>旧: {@code files/{uuid}.{ext}} — 2番目セグメントがUUID+拡張子<br>
     * 新: {@code files/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/...}</p>
     *
     * @param fileKey R2オブジェクトキー
     * @return 旧パスの場合 true
     */
    public boolean isOldFilesPath(String fileKey) {
        if (fileKey == null || !fileKey.startsWith("files/")) return false;
        String[] parts = fileKey.split("/");
        if (parts.length < 2) return false;
        String second = parts[1];
        return !second.equals("TEAM") && !second.equals("ORGANIZATION") && !second.equals("PERSONAL");
    }

    /**
     * CIRCULATION の旧パスかどうかを判定する。
     *
     * <p>旧: {@code circulation/{documentId}/{uuid}} — 2番目セグメントが数値<br>
     * 新: {@code circulation/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/...}</p>
     *
     * @param fileKey R2オブジェクトキー
     * @return 旧パスの場合 true
     */
    public boolean isOldCirculationPath(String fileKey) {
        if (fileKey == null || !fileKey.startsWith("circulation/")) return false;
        String[] parts = fileKey.split("/");
        if (parts.length < 3) return false;
        String second = parts[1];
        return !second.equals("TEAM") && !second.equals("ORGANIZATION") && !second.equals("PERSONAL");
    }

    /**
     * SCHEDULE_MEDIA の旧パスかどうかを判定する。
     *
     * <p>旧: {@code schedules/{scheduleId}/{uuid}.{ext}} — 2番目セグメントが数値<br>
     * 新: {@code schedules/{TEAM|ORGANIZATION|PERSONAL}/{scopeId}/...}</p>
     *
     * @param fileKey R2オブジェクトキー
     * @return 旧パスの場合 true
     */
    public boolean isOldSchedulesPath(String fileKey) {
        if (fileKey == null || !fileKey.startsWith("schedules/")) return false;
        String[] parts = fileKey.split("/");
        if (parts.length < 3) return false;
        String second = parts[1];
        return !second.equals("TEAM") && !second.equals("ORGANIZATION") && !second.equals("PERSONAL");
    }

    /**
     * PERSONAL_TIMETABLE_NOTES の旧パスかどうかを判定する。
     *
     * <p>旧: {@code user/{userId}/timetable-notes/...} — 2番目セグメントが数値<br>
     * 新: {@code user/PERSONAL/{userId}/timetable-notes/...}</p>
     *
     * @param fileKey R2オブジェクトキー
     * @return 旧パスの場合 true
     */
    public boolean isOldTimetableNotePath(String fileKey) {
        if (fileKey == null || !fileKey.startsWith("user/")) return false;
        String[] parts = fileKey.split("/");
        if (parts.length < 3) return false;
        String second = parts[1];
        return !second.equals("PERSONAL");
    }

    // ==================== 新パス生成ロジック ====================

    /**
     * CHAT の新パスを生成する。
     *
     * @param oldKey    旧パス ({@code chat/{uuid}/{filename}})
     * @param messageId チャットメッセージID（チャンネル解決用）
     * @return 新パス ({@code chat/{scopeType}/{scopeId}/{uuid}/{filename}})
     */
    String buildNewChatPath(String oldKey, Long messageId) {
        // "chat/" プレフィックスを除いた残り: "{uuid}/{filename}"
        String remainder = oldKey.substring("chat/".length());
        String[] scopeParts = resolveChatScope(messageId);
        return "chat/" + scopeParts[0] + "/" + scopeParts[1] + "/" + remainder;
    }

    /**
     * FILE_SHARING の新パスを生成する。
     *
     * @param oldKey   旧パス ({@code files/{uuid}.{ext}})
     * @param folderId フォルダID（スコープ解決用）
     * @return 新パス ({@code files/{scopeType}/{scopeId}/{uuid}.{ext}})
     */
    String buildNewSharedFilePath(String oldKey, Long folderId) {
        // "files/" プレフィックスを除いた残り: "{uuid}.{ext}"
        String remainder = oldKey.substring("files/".length());
        String[] scopeParts = resolveFileSharingScope(folderId);
        return "files/" + scopeParts[0] + "/" + scopeParts[1] + "/" + remainder;
    }

    /**
     * CIRCULATION の新パスを生成する。
     *
     * @param oldKey     旧パス ({@code circulation/{documentId}/{uuid}})
     * @param documentId 文書ID（スコープ解決用）
     * @return 新パス ({@code circulation/{scopeType}/{scopeId}/{documentId}/{uuid}})
     */
    String buildNewCirculationPath(String oldKey, Long documentId) {
        // "circulation/" プレフィックスを除いた残り: "{documentId}/{uuid}"
        String remainder = oldKey.substring("circulation/".length());
        String[] scopeParts = resolveCirculationScope(documentId);
        return "circulation/" + scopeParts[0] + "/" + scopeParts[1] + "/" + remainder;
    }

    /**
     * SCHEDULE_MEDIA の新パスを生成する。
     *
     * @param oldKey     旧パス ({@code schedules/{scheduleId}/{uuid}.{ext}})
     * @param scheduleId スケジュールID（スコープ解決用）
     * @return 新パス ({@code schedules/{scopeType}/{scopeId}/{scheduleId}/{uuid}.{ext}})
     */
    String buildNewScheduleMediaPath(String oldKey, Long scheduleId) {
        // "schedules/" プレフィックスを除いた残り: "{scheduleId}/{uuid}.{ext}"
        String remainder = oldKey.substring("schedules/".length());
        String[] scopeParts = resolveScheduleScope(scheduleId);
        return "schedules/" + scopeParts[0] + "/" + scopeParts[1] + "/" + remainder;
    }

    /**
     * PERSONAL_TIMETABLE_NOTES の新パスを生成する。
     *
     * @param oldKey 旧パス ({@code user/{userId}/timetable-notes/...})
     * @param userId ユーザーID
     * @return 新パス ({@code user/PERSONAL/{userId}/timetable-notes/...})
     */
    String buildNewTimetableNotePath(String oldKey, Long userId) {
        // 旧: "user/{userId}/timetable-notes/..."
        // 新: "user/PERSONAL/{userId}/timetable-notes/..."
        String remainder = oldKey.substring("user/".length()); // "{userId}/timetable-notes/..."
        return "user/PERSONAL/" + remainder;
    }

    // ==================== スコープ解決ヘルパー ====================

    /**
     * チャットメッセージIDからチャンネルを辿ってスコープを解決する。
     *
     * @param messageId チャットメッセージID
     * @return [scopeType, scopeId] の配列
     */
    private String[] resolveChatScope(Long messageId) {
        return chatMessageRepository.findById(messageId)
                .flatMap(message -> chatChannelRepository.findById(message.getChannelId()))
                .map(channel -> {
                    if (channel.getTeamId() != null) {
                        return new String[]{"TEAM", String.valueOf(channel.getTeamId())};
                    } else if (channel.getOrganizationId() != null) {
                        return new String[]{"ORGANIZATION", String.valueOf(channel.getOrganizationId())};
                    } else {
                        // DM チャンネルの場合はチャンネル作成者をスコープIDとする
                        Long createdBy = channel.getCreatedBy();
                        Long dmScopeId = createdBy != null ? createdBy : messageId;
                        return new String[]{"PERSONAL", String.valueOf(dmScopeId)};
                    }
                })
                .orElseThrow(() -> new IllegalStateException(
                        "チャットメッセージが見つからないため CHAT スコープを解決できません: messageId=" + messageId));
    }

    /**
     * フォルダIDからスコープを解決する。
     *
     * @param folderId フォルダID
     * @return [scopeType, scopeId] の配列
     */
    private String[] resolveFileSharingScope(Long folderId) {
        return sharedFolderRepository.findById(folderId)
                .map(folder -> {
                    if (folder.getTeamId() != null) {
                        return new String[]{"TEAM", String.valueOf(folder.getTeamId())};
                    } else if (folder.getOrganizationId() != null) {
                        return new String[]{"ORGANIZATION", String.valueOf(folder.getOrganizationId())};
                    } else if (folder.getUserId() != null) {
                        return new String[]{"PERSONAL", String.valueOf(folder.getUserId())};
                    } else {
                        throw new IllegalStateException(
                                "フォルダのスコープを解決できません: folderId=" + folderId);
                    }
                })
                .orElseThrow(() -> new IllegalStateException(
                        "フォルダが見つからないため FILE_SHARING スコープを解決できません: folderId=" + folderId));
    }

    /**
     * 回覧文書IDからスコープを解決する。
     *
     * @param documentId 文書ID
     * @return [scopeType, scopeId] の配列
     */
    private String[] resolveCirculationScope(Long documentId) {
        return circulationDocumentRepository.findById(documentId)
                .map(document -> new String[]{document.getScopeType(), String.valueOf(document.getScopeId())})
                .orElseThrow(() -> new IllegalStateException(
                        "回覧文書が見つからないため CIRCULATION スコープを解決できません: documentId=" + documentId));
    }

    /**
     * スケジュールIDからスコープを解決する。
     *
     * @param scheduleId スケジュールID
     * @return [scopeType, scopeId] の配列
     */
    private String[] resolveScheduleScope(Long scheduleId) {
        if (scheduleId == null) {
            throw new IllegalStateException("scheduleId が NULL のためスコープを解決できません");
        }
        return scheduleRepository.findById(scheduleId)
                .map(schedule -> {
                    if (schedule.getTeamId() != null) {
                        return new String[]{"TEAM", String.valueOf(schedule.getTeamId())};
                    } else if (schedule.getOrganizationId() != null) {
                        return new String[]{"ORGANIZATION", String.valueOf(schedule.getOrganizationId())};
                    } else if (schedule.getUserId() != null) {
                        return new String[]{"PERSONAL", String.valueOf(schedule.getUserId())};
                    } else {
                        throw new IllegalStateException(
                                "スケジュールのスコープを解決できません: scheduleId=" + scheduleId);
                    }
                })
                .orElseThrow(() -> new IllegalStateException(
                        "スケジュールが見つからないため SCHEDULE_MEDIA スコープを解決できません: scheduleId=" + scheduleId));
    }

    // ==================== エラー記録 ====================

    /**
     * 移行エラーを {@code storage_migration_errors} に記録する。
     *
     * <p>対象行を行ロックしてから記録し、移行成功側の「キー更新＋エラー解消」と直列化する。
     * 行が消えた・論理削除された・キーが oldKey でない（別の実行が移行した等）場合は、再実行の
     * 対象にならず解消できないため記録しない。</p>
     *
     * @param target       移行対象
     * @param id           対象レコードID（Long か UUID）
     * @param oldKey       移行前R2キー
     * @param newKey       移行先R2キー（構築失敗時は空文字）
     * @param errorMessage エラーメッセージ
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordError(MigrationTarget target, Object id,
                            String oldKey, String newKey, String errorMessage) {
        if (!lockRowKey(target, id, true).contains(oldKey)) {
            log.warn("ストレージ移行エラーは記録しない（行が無い・論理削除済みか、キーが旧キーではない）: "
                            + "referenceType={}, id={}, oldKey={}, newKey={}, 元の失敗理由={}",
                    target.table, id, oldKey, newKey, errorMessage);
            return;
        }
        StorageMigrationErrorEntity.StorageMigrationErrorEntityBuilder builder = StorageMigrationErrorEntity.builder()
                .referenceType(target.table)
                .oldFileKey(oldKey)
                .newFileKey(newKey)
                .errorMessage(errorMessage);
        if (id instanceof UUID uuid) {
            builder.referenceUuid(uuid);
        } else {
            builder.referenceId((Long) id);
        }
        errorRepository.save(builder.build());
        log.warn("ストレージ移行エラー記録: referenceType={}, id={}, error={}", target.table, id, errorMessage);
    }

    // ==================== ステータス集計ヘルパー ====================

    private void countChatStatus(Map<String, Long> total, Map<String, Long> migrated, Map<String, Long> pending) {
        long[] counts = countByOldPathPaged(chatMessageAttachmentRepository::findAll,
                ChatMessageAttachmentEntity::getFileKey, this::isOldChatPath);
        total.put("CHAT", counts[0]);
        pending.put("CHAT", counts[1]);
        migrated.put("CHAT", counts[0] - counts[1]);
    }

    private void countSharedFilesStatus(Map<String, Long> total, Map<String, Long> migrated, Map<String, Long> pending) {
        long[] counts = countByOldPathPaged(sharedFileRepository::findAll,
                SharedFileEntity::getFileKey, this::isOldFilesPath);
        total.put("FILE_SHARING", counts[0]);
        pending.put("FILE_SHARING", counts[1]);
        migrated.put("FILE_SHARING", counts[0] - counts[1]);
    }

    private void countCirculationStatus(Map<String, Long> total, Map<String, Long> migrated, Map<String, Long> pending) {
        long[] counts = countByOldPathPaged(circulationAttachmentRepository::findAll,
                CirculationAttachmentEntity::getFileKey, this::isOldCirculationPath);
        total.put("CIRCULATION", counts[0]);
        pending.put("CIRCULATION", counts[1]);
        migrated.put("CIRCULATION", counts[0] - counts[1]);
    }

    private void countScheduleMediaStatus(Map<String, Long> total, Map<String, Long> migrated, Map<String, Long> pending) {
        long[] counts = countByOldPathPaged(scheduleMediaUploadRepository::findAll,
                ScheduleMediaUploadEntity::getR2Key, this::isOldSchedulesPath);
        total.put("SCHEDULE_MEDIA", counts[0]);
        pending.put("SCHEDULE_MEDIA", counts[1]);
        migrated.put("SCHEDULE_MEDIA", counts[0] - counts[1]);
    }

    private void countTimetableNotesStatus(Map<String, Long> total, Map<String, Long> migrated, Map<String, Long> pending) {
        long[] counts = countByOldPathPaged(timetableNoteAttachmentRepository::findAll,
                TimetableSlotUserNoteAttachmentEntity::getR2ObjectKey, this::isOldTimetableNotePath);
        total.put("PERSONAL_TIMETABLE_NOTES", counts[0]);
        pending.put("PERSONAL_TIMETABLE_NOTES", counts[1]);
        migrated.put("PERSONAL_TIMETABLE_NOTES", counts[0] - counts[1]);
    }

    /**
     * 旧パスと新パスの件数を、テーブル全体を一括メモリ展開せずページング走査して集計する汎用ヘルパー。
     *
     * <p>本メソッドは読み取り専用の集計であり、走査中に対象行を更新・削除しないため
     * 母集合は縮まない。{@code id} 昇順で安定ソートした通常の（オフセット）ページングで
     * カーソルを前進させても取りこぼしは起きない。</p>
     *
     * @param pageFetcher  {@code Pageable} を受けて {@code Page<T>} を返す取得関数（各リポジトリの {@code findAll}）
     * @param keyExtractor エンティティから R2 キーを取り出す関数
     * @param isOldPath    R2 キーが旧パスかどうかの判定関数
     * @return [総件数, 旧パス件数] の配列
     */
    private <T> long[] countByOldPathPaged(Function<Pageable, Page<T>> pageFetcher,
                                            Function<T, String> keyExtractor,
                                            Predicate<String> isOldPath) {
        long totalCount = 0L;
        long oldCount = 0L;
        Sort sort = Sort.by(Sort.Direction.ASC, "id");

        for (int pageNum = 0; pageNum < STATUS_MAX_PAGES; pageNum++) {
            Page<T> page = pageFetcher.apply(PageRequest.of(pageNum, PAGE_SIZE, sort));
            for (T entity : page.getContent()) {
                totalCount++;
                if (isOldPath.test(keyExtractor.apply(entity))) {
                    oldCount++;
                }
            }
            if (!page.hasNext()) {
                break;
            }
            if (pageNum == STATUS_MAX_PAGES - 1) {
                log.warn("ストレージ移行ステータス集計: STATUS_MAX_PAGES={} に到達したため打ち切り", STATUS_MAX_PAGES);
            }
        }
        return new long[]{totalCount, oldCount};
    }

}
