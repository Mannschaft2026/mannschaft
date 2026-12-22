package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.bulletin.BulletinMapper;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.TargetType;
import com.mannschaft.app.bulletin.dto.AttachmentDownloadUrlResponse;
import com.mannschaft.app.bulletin.dto.AttachmentPresignRequest;
import com.mannschaft.app.bulletin.dto.AttachmentPresignResponse;
import com.mannschaft.app.bulletin.dto.AttachmentResponse;
import com.mannschaft.app.bulletin.dto.CreateAttachmentRequest;
import com.mannschaft.app.bulletin.entity.BulletinAttachmentEntity;
import com.mannschaft.app.bulletin.entity.BulletinReplyEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinAttachmentRepository;
import com.mannschaft.app.bulletin.repository.BulletinReplyRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.FileTypeValidator;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.tournament.ContactSpaceScopeType;
import com.mannschaft.app.tournament.service.TournamentContactAccessService;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 掲示板（F05.1）添付ファイルの永続化サービス（方式 A：presigned URL）。
 *
 * <p>F05.2 回覧板の {@code CirculationService} の presign / 確定 / 削除フローを範として、
 * 既存の {@code bulletin_attachments}（BIGINT PK）テーブルを流用して実装する。新規 DDL・
 * Flyway 採番は不要（CLAUDE.md 原則 6「既存 BIGINT は変更しない」に従う）。</p>
 *
 * <h2>スコープと認可</h2>
 * <p>添付対象（スレッド/返信）から所属スレッドを逆引きし、その {@link ScopeType}
 * （ORGANIZATION / TEAM / PERSONAL / VILLAGE）に応じて認可を行う。
 * 他村・他組織のリソースを操作できないこと（IDOR 防止）を全エンドポイントで保証する。</p>
 * <ul>
 *   <li>ORG / TEAM: {@link BulletinAccessGuard} 経由で所属・ロールを実効認可する。</li>
 *   <li>VILLAGE: {@link VillageBulletinAccessService} 経由（閲覧/モデレーター）で村ロールを正準解決する。</li>
 *   <li>PERSONAL: 本人スコープ（{@code scope_id = userId}）として扱う。</li>
 * </ul>
 *
 * <h2>クォータ（F13 統合ストレージ）</h2>
 * <p>{@link StorageQuotaService} のスコープは ORG / TEAM / PERSONAL のみ。VILLAGE スコープには
 * 対応 enum が無いため、{@code ChatAttachmentService} の村ロビー添付と同様にアップロード操作者の
 * PERSONAL スコープへフォールバックして計上する。</p>
 *
 * @see com.mannschaft.app.circulation.service.CirculationService
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BulletinAttachmentService {

    /** 1 ターゲット（スレッド/返信）あたりの添付ファイル数上限。 */
    public static final int MAX_ATTACHMENTS_PER_TARGET = 5;

    /** 1 添付ファイルあたりのサイズ上限（10MB）。 */
    public static final long MAX_FILE_SIZE_BYTES = 10L * 1024 * 1024;

    /** presigned PUT URL の有効期限。 */
    private static final Duration PRESIGN_TTL = Duration.ofMinutes(15);

    /** ダウンロード用 presigned GET URL の有効期限（短命）。 */
    private static final Duration DOWNLOAD_TTL = Duration.ofMinutes(5);

    /** {@code storage_usage_logs.reference_type} に記録するテーブル名。 */
    private static final String REFERENCE_TYPE = "bulletin_attachments";

    /**
     * 許可する MIME タイプ（掲示板は文書・画像中心）。
     * SVG は {@link FileTypeValidator#BLOCKED_CONTENT_TYPES} により禁止。
     * {@link FileTypeValidator} の定数を合成して使用する。
     */
    public static final Set<String> ALLOWED_CONTENT_TYPES;

    static {
        var merged = new java.util.HashSet<String>();
        merged.addAll(FileTypeValidator.ALLOWED_IMAGE_TYPES);
        merged.addAll(FileTypeValidator.ALLOWED_DOCUMENT_TYPES);
        merged.add("application/zip");
        ALLOWED_CONTENT_TYPES = java.util.Collections.unmodifiableSet(merged);
    }

    /** {@link #buildFileKey} が作る fileKey のスコープ部分。 */
    private static final Pattern FILE_KEY_SCOPE =
            Pattern.compile("bulletin/(ORGANIZATION|TEAM|PERSONAL|VILLAGE|TOURNAMENT_DIVISION|TOURNAMENT)/([^/]+)/");

    private final BulletinAttachmentRepository attachmentRepository;
    private final BulletinThreadRepository threadRepository;
    /** 親アンケートが下書きの間、専用スレッドを非著者から隠すゲート（CMP-261126-2258）。 */
    private final BulletinSurveyDraftGate surveyDraftGate;
    private final BulletinReplyRepository replyRepository;
    private final BulletinMapper bulletinMapper;
    private final BulletinAccessGuard accessGuard;
    private final VillageBulletinAccessService villageBulletinAccessService;
    /** F08.7.1 連絡機能: 大会/ディビジョンスコープの閲覧・投稿認可を委譲する（クロスドメイン・原則1）。 */
    private final TournamentContactAccessService tournamentContactAccessService;
    private final StorageQuotaService storageQuotaService;
    private final StorageService storageService;
    private final StorageAclService storageAclService;
    private final StorageAccessService storageAccessService;
    private final AuditLogService auditLogService;
    private final DomainEventPublisher domainEventPublisher;

    // ─────────────────────────────────────────────
    // 1. presign（アップロード URL 発行）
    // ─────────────────────────────────────────────

    /**
     * 添付ファイルアップロード用の Presigned PUT URL を発行する。
     *
     * <p>対象スレッド/返信を逆引きしてスコープを解決し、投稿者になり得る者のみ許可する
     * （= 閲覧認可 + 投稿系の所属チェック）。presign 前に MIME / サイズ / 件数を検証する。</p>
     *
     * @param req    presign リクエスト
     * @param userId 操作ユーザー ID
     * @return uploadUrl / fileKey / 有効期限
     */
    @Transactional
    public AttachmentPresignResponse generateUploadUrl(AttachmentPresignRequest req, Long userId) {
        BulletinThreadEntity thread = resolveThread(req.targetType(), req.targetId());

        // 投稿者になり得る者か（閲覧 + 所属）を検証
        checkUploadAuthorization(thread, userId);

        // MIME ホワイトリスト
        validateContentType(req.contentType());

        // サイズ上限
        validateFileSize(req.fileSize());

        // 件数上限
        validateAttachmentCount(req.targetType(), req.targetId());

        // F13 統合クォータ
        QuotaScope qs = resolveQuotaScope(thread, userId);
        storageQuotaService.checkQuota(qs.scopeType(), qs.scopeId(), req.fileSize());

        // fileKey: bulletin/{scopeType}/{scopeId}/{targetType}/{targetId}/{uuid}
        String fileKey = buildFileKey(thread, req.targetType(), req.targetId());

        PresignedUploadResult result =
                storageService.generateUploadUrl(fileKey, req.contentType(), PRESIGN_TTL);
        storageAclService.registerPending(fileKey, userId, aclScope(thread, userId), req.contentType(), PRESIGN_TTL,
                new StorageAclContentReference("BULLETIN_THREAD", thread.getId().toString()));

        log.info("掲示板添付 presign 発行: targetType={}, targetId={}, scope={}/{}, fileKey={}",
                req.targetType(), req.targetId(), thread.getScopeType(), thread.getScopeId(), fileKey);

        return new AttachmentPresignResponse(result.uploadUrl(), fileKey, result.expiresInSeconds());
    }

    // ─────────────────────────────────────────────
    // 2. 確定（メタデータ登録）
    // ─────────────────────────────────────────────

    /**
     * presign 後のアップロード完了を受けて添付メタデータを登録する。
     *
     * @param req    確定リクエスト（presign で得た fileKey を含む）
     * @param userId 操作ユーザー ID（添付の作成者として記録）
     * @return 登録された添付レスポンス
     */
    @Transactional
    public AttachmentResponse confirmAttachment(CreateAttachmentRequest req, Long userId) {
        BulletinThreadEntity thread = resolveThread(req.targetType(), req.targetId());

        // 投稿者になり得る者か
        checkUploadAuthorization(thread, userId);

        // 再検証（確定時も MIME / サイズ / 件数を確認）
        validateContentType(req.contentType());
        validateFileSize(req.fileSize());
        validateAttachmentCount(req.targetType(), req.targetId());

        BulletinAttachmentEntity attachment = BulletinAttachmentEntity.builder()
                .targetType(req.targetType())
                .targetId(req.targetId())
                .fileKey(req.fileKey())
                .originalFilename(req.originalFilename())
                .fileSize(req.fileSize())
                .contentType(req.contentType())
                .createdBy(userId)
                .build();

        BulletinAttachmentEntity saved = attachmentRepository.save(attachment);
        storageAclService.claimPending(req.fileKey(), userId, aclScope(thread, userId),
                new StorageAclContentReference("BULLETIN_THREAD", thread.getId().toString()),
                new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", saved.getId().toString()));

        // F13 使用量加算
        QuotaScope qs = resolveQuotaScope(thread, userId);
        storageQuotaService.recordUpload(
                qs.scopeType(), qs.scopeId(), req.fileSize(),
                StorageFeatureType.BULLETIN, REFERENCE_TYPE, saved.getId(), userId);

        log.info("掲示板添付 確定: attachmentId={}, targetType={}, targetId={}",
                saved.getId(), req.targetType(), req.targetId());

        return bulletinMapper.toAttachmentResponse(saved);
    }

    // ─────────────────────────────────────────────
    // 3. 一覧取得
    // ─────────────────────────────────────────────

    /**
     * スレッドの添付ファイル一覧を取得する。閲覧認可を行う。
     *
     * @param threadId スレッド ID
     * @param userId   操作ユーザー ID
     * @return 添付レスポンスリスト
     */
    /** 添付/返信から最新所属 scope を逆引きする own Repository projection。認可は read Facade が行う。 */
    public BulletinThreadService.PreviewMetadata getReplyReadMetadata(Long replyId) {
        BulletinThreadEntity thread = resolveThread(TargetType.REPLY, replyId);
        return new BulletinThreadService.PreviewMetadata(thread.getId(), thread.getScopeType().name(), thread.getScopeId());
    }

    public BulletinThreadService.PreviewMetadata getAttachmentReadMetadata(Long attachmentId) {
        BulletinAttachmentEntity attachment = attachmentRepository.findById(attachmentId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.ATTACHMENT_NOT_FOUND));
        // 添付 ID 指定の EP なので、対象・親（スレッド）の欠落も添付の不在コードにそろえる（基準書 §子リソースID）
        BulletinThreadEntity thread = resolveThread(attachment.getTargetType(), attachment.getTargetId(),
                BulletinErrorCode.ATTACHMENT_NOT_FOUND);
        return new BulletinThreadService.PreviewMetadata(thread.getId(), thread.getScopeType().name(), thread.getScopeId());
    }

    public List<AttachmentResponse> listThreadAttachments(Long threadId, Long userId) {
        BulletinThreadEntity thread = findThreadOrThrow(threadId);
        checkViewAuthorization(thread, userId);
        return filterDownloadableAttachments(
                attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.THREAD, threadId),
                thread, userId);
    }

    /**
     * 返信の添付ファイル一覧を取得する。閲覧認可を行う。
     *
     * @param replyId 返信 ID
     * @param userId  操作ユーザー ID
     * @return 添付レスポンスリスト
     */
    public List<AttachmentResponse> listReplyAttachments(Long replyId, Long userId) {
        BulletinThreadEntity thread = resolveThread(TargetType.REPLY, replyId);
        checkViewAuthorization(thread, userId);
        return filterDownloadableAttachments(
                attachmentRepository.findByTargetTypeAndTargetIdOrderByCreatedAtAsc(TargetType.REPLY, replyId),
                thread, userId);
    }

    // ─────────────────────────────────────────────
    // 4. ダウンロード URL 発行
    // ─────────────────────────────────────────────

    /**
     * 添付ファイルの短命 presigned GET URL を発行する。生の fileKey は返さない。閲覧認可を行う。
     *
     * @param attachmentId 添付ファイル ID
     * @param userId       操作ユーザー ID
     * @return 短命ダウンロード URL
     */
    public AttachmentDownloadUrlResponse generateDownloadUrl(Long attachmentId, Long userId) {
        BulletinAttachmentEntity attachment = attachmentRepository.findById(attachmentId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.ATTACHMENT_NOT_FOUND));

        BulletinThreadEntity thread = resolveThread(attachment.getTargetType(), attachment.getTargetId(),
                BulletinErrorCode.ATTACHMENT_NOT_FOUND);
        checkViewAuthorization(thread, userId);

        String downloadUrl = storageAccessService.generateDownloadUrl(
                attachment.getFileKey(), aclScope(thread, attachment.getCreatedBy()),
                new StorageAclContentReference("BULLETIN_THREAD", thread.getId().toString()),
                new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", attachment.getId().toString()),
                DOWNLOAD_TTL);

        // 最新 ACL の照合後も危険な保存 MIME は返さない。
        validateContentType(attachment.getContentType());
        log.info("掲示板添付 download-url 発行: attachmentId={}, userId={}", attachmentId, userId);
        return new AttachmentDownloadUrlResponse(downloadUrl, DOWNLOAD_TTL.toSeconds());
    }

    private List<AttachmentResponse> filterDownloadableAttachments(
            List<BulletinAttachmentEntity> attachments, BulletinThreadEntity thread, Long userId) {
        List<StorageAclDownloadRequest> requests = attachments.stream()
                .filter(attachment -> isReadableContentType(attachment.getContentType()))
                .map(attachment -> new StorageAclDownloadRequest(
                        attachment.getFileKey(), aclScope(thread, attachment.getCreatedBy()),
                        new StorageAclContentReference("BULLETIN_THREAD", thread.getId().toString()),
                        new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", attachment.getId().toString())))
                .toList();
        Map<String, String> readableKeys = storageAccessService.generateDownloadUrlsForList(requests, DOWNLOAD_TTL);
        return attachments.stream()
                .filter(attachment -> isReadableContentType(attachment.getContentType()))
                .filter(attachment -> readableKeys.containsKey(attachment.getFileKey()))
                .map(bulletinMapper::toAttachmentResponse)
                .toList();
    }

    // ─────────────────────────────────────────────
    // 5. 削除
    // ─────────────────────────────────────────────

    void releaseAttachments(TargetType targetType, Long targetId) {
        List<BulletinAttachmentEntity> attachments = attachmentRepository
                .findByTargetTypeAndTargetIdOrderByCreatedAtAsc(targetType, targetId);
        for (BulletinAttachmentEntity attachment : attachments) {
            storageAclService.releaseClaimed(attachment.getFileKey(),
                    new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", attachment.getId().toString()));
        }
        List<String> fileKeys = attachments.stream()
                .map(BulletinAttachmentEntity::getFileKey)
                .filter(fileKey -> fileKey != null && !fileKey.isBlank())
                .toList();
        if (!fileKeys.isEmpty()) {
            domainEventPublisher.publish(new S3ObjectDeleteEvent(fileKeys));
        }
    }

    /**
     * 添付ファイルを削除する。R2 はコミット後にベストエフォート削除し、使用量を減算して監査ログを発火する。
     *
     * <p>資格（CMP-261216-0925）: 作成者本人は、添付が存在する限り、親が削除済み・不在・閲覧不可でも、
     * 所属を外れていても削除できる（全スコープ共通）。本人以外は、親が削除済み・不在・閲覧不可なら添付の不在と
     * 同じ 404（{@code BULLETIN_007}）、親が見えて資格が無ければ 403。</p>
     *
     * @param attachmentId 添付ファイル ID
     * @param userId       操作ユーザー ID
     */
    @Transactional
    public void deleteAttachment(Long attachmentId, Long userId) {
        BulletinAttachmentEntity attachment = attachmentRepository.findById(attachmentId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.ATTACHMENT_NOT_FOUND));

        ParentScope parent;
        if (userId != null && userId.equals(attachment.getCreatedBy())) {
            parent = resolveOwnerParentScope(attachment);
        } else {
            BulletinThreadEntity thread = resolveThread(attachment.getTargetType(), attachment.getTargetId(),
                    BulletinErrorCode.ATTACHMENT_NOT_FOUND);
            checkDeleteAuthorization(thread, attachment, userId);
            parent = ParentScope.of(thread);
        }

        String fileKey = attachment.getFileKey();
        long size = attachment.getFileSize() != null ? attachment.getFileSize() : 0L;

        attachmentRepository.delete(attachment);

        // R2 削除はコミット後イベントで行い、ロールバック時の実体だけの削除を防ぐ。
        storageAclService.releaseClaimed(fileKey,
                new StorageAclAttachmentBinding("BULLETIN_ATTACHMENT", attachment.getId().toString()));
        if (fileKey != null && !fileKey.isBlank()) {
            domainEventPublisher.publish(new S3ObjectDeleteEvent(fileKey));
        }

        // F13 使用量減算（作成者の所属スコープで計上：upload 時と対称）
        if (parent == null) {
            // 親が物理削除され fileKey からもスコープが分からない。別スコープから引かないよう使用量は触らない。
            log.warn("掲示板添付 削除: 親スコープ不明のため使用量を減算しません attachmentId={}", attachmentId);
        } else if (size > 0) {
            QuotaScope qs = resolveQuotaScope(parent.type(), parent.scopeId(), attachment.getCreatedBy());
            storageQuotaService.recordDeletion(
                    qs.scopeType(), qs.scopeId(), size,
                    StorageFeatureType.BULLETIN, REFERENCE_TYPE, attachmentId, userId);
        }

        // 監査ログ
        Long teamId = parent != null && parent.type() == ScopeType.TEAM ? parent.scopeId() : null;
        Long orgId = parent != null && parent.type() == ScopeType.ORGANIZATION ? parent.scopeId() : null;
        auditLogService.record(
                AuditEventType.BULLETIN_ATTACHMENT_DELETED.name(), userId, null,
                teamId, orgId, null, null, null,
                "{\"attachmentId\":" + attachmentId
                        + ",\"targetType\":\"" + attachment.getTargetType()
                        + "\",\"targetId\":" + attachment.getTargetId()
                        + ",\"fileKey\":\"" + (fileKey == null ? "" : fileKey.replace("\"", "\\\"")) + "\"}");

        log.info("掲示板添付 削除: attachmentId={}, userId={}", attachmentId, userId);
    }

    // ─────────────────────────────────────────────
    // 内部: スコープ逆引き
    // ─────────────────────────────────────────────

    /**
     * 添付対象（スレッド/返信）から所属スレッドを逆引きする。
     */
    private BulletinThreadEntity resolveThread(TargetType targetType, Long targetId) {
        return resolveThread(targetType, targetId, BulletinErrorCode.ATTACHMENT_TARGET_NOT_FOUND);
    }

    /** 対象・親の欠落時に投げる不在コードを EP の入口（対象ID指定か添付ID指定か）に合わせて指定する。 */
    private BulletinThreadEntity resolveThread(TargetType targetType, Long targetId, ErrorCode notFound) {
        return switch (targetType) {
            case THREAD -> findThreadOrThrow(targetId, notFound);
            case REPLY -> {
                BulletinReplyEntity reply = replyRepository.findById(targetId)
                        .filter(r -> r.getDeletedAt() == null)
                        .orElseThrow(() -> new BusinessException(notFound));
                yield findThreadOrThrow(reply.getThreadId(), notFound);
            }
        };
    }

    private BulletinThreadEntity findThreadOrThrow(Long threadId) {
        return findThreadOrThrow(threadId, BulletinErrorCode.ATTACHMENT_TARGET_NOT_FOUND);
    }

    private BulletinThreadEntity findThreadOrThrow(Long threadId, ErrorCode notFound) {
        BulletinThreadEntity thread = threadRepository.findById(threadId)
                .filter(t -> t.getDeletedAt() == null)
                .orElseThrow(() -> new BusinessException(notFound));
        // CMP-261126-2258: 親アンケートが下書きの間は非著者に不在と同一応答
        surveyDraftGate.requireVisible(thread, notFound);
        return thread;
    }

    // ─────────────────────────────────────────────
    // 内部: 認可
    // ─────────────────────────────────────────────

    /**
     * 閲覧認可。VILLAGE は村閲覧認可、ORG/TEAM はメンバーシップ、PERSONAL は本人のみ。
     */
    private void checkViewAuthorization(BulletinThreadEntity thread, Long userId) {
        if (thread.getScopeType() == ScopeType.VILLAGE) {
            villageBulletinAccessService.checkVillageBulletinViewAccess(thread.getScopeVillageId(), userId);
        } else if (isTournamentScope(thread.getScopeType())) {
            // F08.7.1: 大会/ディビジョン連絡の添付閲覧（一覧/DL URL 発行）は BulletinReadFacade が tx 外で
            // 認可済み（存在秘匿つき・D-3T。CMP-261116-0726）。tx 内では他ドメインの閲覧判定を撃たない。
            // checkMembership は membership.domain.ScopeType に TOURNAMENT が無く 500 になるため通さない。
            return;
        } else if (thread.getScopeType() == ScopeType.PERSONAL) {
            checkPersonalOwner(thread, userId);
        } else {
            accessGuard.checkScopeContentAccess(userId, thread.getScopeType(), thread.getScopeId());
        }
    }

    /**
     * 投稿者になり得る者か（= 閲覧 + 所属）を検証する。
     *
     * <p>VILLAGE は村メンバー閲覧認可（MEMBERS_ONLY なら非メンバーを弾く）に委ね、ORG/TEAM は
     * メンバーシップを要求する。投稿系の細かいロール（SUPPORTER 不可等）はスレッド/返信作成 API 側で
     * 既に検証済みであり、添付はそれに付随するため所属レベルで足りる。</p>
     */
    private void checkUploadAuthorization(BulletinThreadEntity thread, Long userId) {
        // F08.7.1: 大会/ディビジョン連絡への添付は投稿行為のため canPost（代表/副代表 or 主催者）を要求する。
        // 一般メンバー（canView のみ）が添付投稿で権限昇格しないよう、閲覧より厳しくする。
        if (isTournamentScope(thread.getScopeType())) {
            tournamentContactAccessService.checkPost(
                    toContactScope(thread.getScopeType()), thread.getScopeId(), userId);
            return;
        }
        checkViewAuthorization(thread, userId);
    }

    /**
     * 削除認可。作成者本人は常に許可（親を引けない場合は呼び出し側が先に分岐する）。本人以外は、親が見えない者には
     * 添付の不在と同じ 404、見えて資格が無ければ 403。引数の並びは番人 D-3T の凍結キーに含まれる。
     *
     * <ul>
     *   <li>TEAM / ORGANIZATION: スレッド・返信の削除と同じ（ADMIN か {@code MANAGE_CONTENT} を持つ DEPUTY_ADMIN）</li>
     *   <li>VILLAGE: 村モデレーター</li>
     *   <li>大会 / ディビジョン: {@code checkPost}（存在秘匿は Controller の認可門が先に行う）</li>
     *   <li>PERSONAL: 掲示板の所有者（所有者でなければ見えないため 404）</li>
     * </ul>
     */
    private void checkDeleteAuthorization(BulletinThreadEntity thread,
                                          BulletinAttachmentEntity attachment, Long userId) {
        if (userId != null && userId.equals(attachment.getCreatedBy())) {
            return;
        }
        switch (thread.getScopeType()) {
            case VILLAGE -> {
                try {
                    villageBulletinAccessService.checkVillageBulletinModerator(thread.getScopeVillageId(), userId);
                } catch (BusinessException denied) {
                    concealUnlessVisible(() -> villageBulletinAccessService
                            .checkVillageBulletinViewAccess(thread.getScopeVillageId(), userId));
                    throw denied;
                }
            }
            case TOURNAMENT, TOURNAMENT_DIVISION -> tournamentContactAccessService.checkPost(
                    toContactScope(thread.getScopeType()), thread.getScopeId(), userId);
            case PERSONAL -> concealUnlessVisible(() -> checkPersonalOwner(thread, userId));
            case TEAM, ORGANIZATION -> {
                concealUnlessVisible(() -> accessGuard.checkScopeContentAccess(
                        userId, thread.getScopeType(), thread.getScopeId()));
                accessGuard.requireAdminOrContentDeputy(userId, thread.getScopeType(), thread.getScopeId());
            }
        }
    }

    /** 閲覧判定に通らなければ、拒否理由を出さず添付の不在（{@code BULLETIN_007}）にする。 */
    private static void concealUnlessVisible(Runnable viewCheck) {
        try {
            viewCheck.run();
        } catch (BusinessException e) {
            throw new BusinessException(BulletinErrorCode.ATTACHMENT_NOT_FOUND, e);
        }
    }

    /** 添付対象スレッドが大会/ディビジョン連絡スペースか。 */
    private static boolean isTournamentScope(ScopeType scopeType) {
        return scopeType == ScopeType.TOURNAMENT || scopeType == ScopeType.TOURNAMENT_DIVISION;
    }

    /** bulletin {@link ScopeType} を連絡スペースの {@link ContactSpaceScopeType} に変換する。 */
    private static ContactSpaceScopeType toContactScope(ScopeType scopeType) {
        return scopeType == ScopeType.TOURNAMENT
                ? ContactSpaceScopeType.TOURNAMENT
                : ContactSpaceScopeType.TOURNAMENT_DIVISION;
    }

    /**
     * PERSONAL スコープの本人チェック（scope_id == userId）。本人以外は 403。
     */
    private void checkPersonalOwner(BulletinThreadEntity thread, Long userId) {
        if (userId == null || !userId.equals(thread.getScopeId())) {
            throw new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        }
    }

    // ─────────────────────────────────────────────
    // 内部: 検証
    // ─────────────────────────────────────────────

    private void validateContentType(String contentType) {
        // ブロックリスト優先（危険な MIME タイプを明示排除）
        if (FileTypeValidator.isBlocked(contentType)) {
            throw new BusinessException(BulletinErrorCode.ATTACHMENT_INVALID_CONTENT_TYPE);
        }
        // ホワイトリスト検証
        if (!FileTypeValidator.isAllowed(contentType, ALLOWED_CONTENT_TYPES)) {
            throw new BusinessException(BulletinErrorCode.ATTACHMENT_INVALID_CONTENT_TYPE);
        }
    }

    private void validateFileSize(Long fileSize) {
        if (fileSize == null || fileSize <= 0 || fileSize > MAX_FILE_SIZE_BYTES) {
            throw new BusinessException(BulletinErrorCode.ATTACHMENT_SIZE_EXCEEDED);
        }
    }

    private boolean isReadableContentType(String contentType) {
        return !FileTypeValidator.isBlocked(contentType)
                && FileTypeValidator.isAllowed(contentType, ALLOWED_CONTENT_TYPES);
    }

    private void validateAttachmentCount(TargetType targetType, Long targetId) {
        long count = attachmentRepository
                .findByTargetTypeAndTargetIdOrderByCreatedAtAsc(targetType, targetId).size();
        if (count >= MAX_ATTACHMENTS_PER_TARGET) {
            throw new BusinessException(BulletinErrorCode.ATTACHMENT_LIMIT_EXCEEDED);
        }
    }

    // ─────────────────────────────────────────────
    // 内部: fileKey / quota スコープ
    // ─────────────────────────────────────────────

    private String buildFileKey(BulletinThreadEntity thread, TargetType targetType, Long targetId) {
        String scopeType = thread.getScopeType().name();
        // VILLAGE はスコープ ID として村 UUID を採用（scope_id は 0 のため一意性が弱い）
        String scopeId = thread.getScopeType() == ScopeType.VILLAGE
                ? String.valueOf(thread.getScopeVillageId())
                : String.valueOf(thread.getScopeId());
        return "bulletin/" + scopeType + "/" + scopeId
                + "/" + targetType.name() + "/" + targetId + "/" + UUID.randomUUID();
    }

    /**
     * F13 クォータスコープを解決する。VILLAGE は対応 enum が無いため操作者の PERSONAL に計上する
     * （{@code ChatAttachmentService} の村ロビー添付と同方針）。
     */
    private QuotaScope resolveQuotaScope(BulletinThreadEntity thread, Long userId) {
        return resolveQuotaScope(thread.getScopeType(), thread.getScopeId(), userId);
    }

    private QuotaScope resolveQuotaScope(ScopeType scopeType, Long scopeId, Long userId) {
        return switch (scopeType) {
            case ORGANIZATION -> new QuotaScope(StorageScopeType.ORGANIZATION, scopeId);
            case TEAM -> new QuotaScope(StorageScopeType.TEAM, scopeId);
            case PERSONAL -> new QuotaScope(StorageScopeType.PERSONAL, scopeId);
            // VILLAGE / 大会連絡スペース（TOURNAMENT / TOURNAMENT_DIVISION）は対応する
            // StorageScopeType が無いため、操作者の PERSONAL クォータに計上する
            // （ChatAttachmentService の村ロビー添付と同方針）。
            case VILLAGE, TOURNAMENT, TOURNAMENT_DIVISION -> new QuotaScope(StorageScopeType.PERSONAL, userId);
        };
    }

    private StorageAclScope aclScope(BulletinThreadEntity thread, Long ownerId) {
        return switch (thread.getScopeType()) {
            case TEAM -> StorageAclScope.team(thread.getScopeId());
            case ORGANIZATION -> StorageAclScope.organization(thread.getScopeId());
            case PERSONAL -> StorageAclScope.personal(ownerId);
            case VILLAGE -> StorageAclScope.village(thread.getScopeVillageId());
            case TOURNAMENT -> StorageAclScope.tournament(thread.getScopeId());
            case TOURNAMENT_DIVISION -> StorageAclScope.tournamentDivision(thread.getScopeId());
        };
    }

    /**
     * 作成者本人の削除で使う親スコープ。親が論理削除済みでも引き、物理的に無ければサーバー発行の fileKey
     * （{@code bulletin/{scopeType}/{scopeId}/...}）から解決する。どちらも無理なら {@code null}。
     */
    private ParentScope resolveOwnerParentScope(BulletinAttachmentEntity attachment) {
        Optional<Long> threadId = attachment.getTargetType() == TargetType.REPLY
                ? replyRepository.findThreadIdByIdIncludingDeleted(attachment.getTargetId())
                : Optional.of(attachment.getTargetId());
        return threadId.flatMap(threadRepository::findByIdIncludingDeleted)
                .map(ParentScope::of)
                .orElseGet(() -> ParentScope.fromFileKey(attachment.getFileKey()));
    }

    /** 添付の親スレッドのスコープ。{@code scopeId} は村・大会では使用量の戻し先に使わない。 */
    private record ParentScope(ScopeType type, Long scopeId) {

        static ParentScope of(BulletinThreadEntity thread) {
            return new ParentScope(thread.getScopeType(), thread.getScopeId());
        }

        static ParentScope fromFileKey(String fileKey) {
            Matcher matcher = FILE_KEY_SCOPE.matcher(fileKey == null ? "" : fileKey);
            if (!matcher.lookingAt()) {
                return null;
            }
            ScopeType type = ScopeType.valueOf(matcher.group(1));
            boolean quotaByScope = type == ScopeType.TEAM || type == ScopeType.ORGANIZATION
                    || type == ScopeType.PERSONAL;
            if (quotaByScope && !matcher.group(2).matches("\\d{1,18}")) {
                return null;
            }
            return new ParentScope(type, quotaByScope ? Long.valueOf(matcher.group(2)) : null);
        }
    }

    /** 解決された F13 クォータスコープ。 */
    private record QuotaScope(StorageScopeType scopeType, Long scopeId) {}
}
