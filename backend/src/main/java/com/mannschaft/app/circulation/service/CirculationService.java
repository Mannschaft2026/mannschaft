package com.mannschaft.app.circulation.service;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.circulation.CirculationErrorCode;
import com.mannschaft.app.circulation.CirculationMapper;
import com.mannschaft.app.circulation.CirculationMode;
import com.mannschaft.app.circulation.CirculationPriority;
import com.mannschaft.app.circulation.CirculationStatus;
import com.mannschaft.app.circulation.StampDisplayStyle;
import com.mannschaft.app.circulation.dto.AddRecipientsRequest;
import com.mannschaft.app.circulation.dto.AttachmentResponse;
import com.mannschaft.app.circulation.dto.CirculationAttachmentDownloadUrlResponse;
import com.mannschaft.app.circulation.dto.CirculationAttachmentPresignRequest;
import com.mannschaft.app.circulation.dto.CirculationAttachmentPresignResponse;
import com.mannschaft.app.circulation.RecipientStatus;
import com.mannschaft.app.circulation.dto.CreateAttachmentRequest;
import com.mannschaft.app.circulation.dto.CreateDocumentRequest;
import com.mannschaft.app.circulation.dto.DocumentResponse;
import com.mannschaft.app.circulation.dto.DocumentStatsResponse;
import com.mannschaft.app.circulation.dto.DocumentStatusResponse;
import com.mannschaft.app.circulation.dto.ForceCompleteBatchResponse;
import com.mannschaft.app.circulation.dto.RecipientEntry;
import com.mannschaft.app.circulation.dto.RecipientResponse;
import com.mannschaft.app.circulation.dto.RecipientStatusEntry;
import com.mannschaft.app.circulation.dto.RemindResponse;
import com.mannschaft.app.circulation.dto.UpdateDocumentRequest;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.repository.UserRepository.MemberSummary;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.entity.CirculationRecipientEntity;
import com.mannschaft.app.circulation.event.CirculationDocumentDeletedEvent;
import com.mannschaft.app.circulation.event.CirculationReminderNotificationEvent;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.repository.CirculationRecipientRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.common.storage.StorageErrorCode;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 回覧板サービス。文書CRUD・受信者管理・添付ファイル管理を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CirculationService {
    private final StorageAclService storageAclService;
    private final StorageAccessService storageAccessService;

    /** F13 Phase 5-a: presigned URL の有効期限。 */
    private static final Duration PRESIGN_TTL = Duration.ofMinutes(15);

    /** CMP-261225-1536: 添付ダウンロード URL の有効期限（押した直後に使う）。 */
    private static final Duration DOWNLOAD_TTL = Duration.ofMinutes(5);

    private final CirculationDocumentRepository documentRepository;
    private final CirculationRecipientRepository recipientRepository;
    private final CirculationAttachmentRepository attachmentRepository;
    private final CirculationMapper circulationMapper;

    /**
     * F00 Phase C 試験的置換 — 単発文書取得時の可視性ガード用。
     * Bean 不在のテスト構成では {@code null} 注入され、ガードはスキップされる。
     */
    private final ContentVisibilityChecker contentVisibilityChecker;

    /** F13 Phase 5-a: R2 presigned URL 発行 / オブジェクト削除に使用。 */
    private final R2StorageService r2StorageService;

    /**
     * F09.14 Phase 4-C: 回覧文書削除イベントを発行するためのパブリッシャー。
     * 購読側（{@code DisclosureCirculationCleanupHandler} 等）が
     * クロスドメイン参照のクリーンアップを行う。
     */
    private final ApplicationEventPublisher applicationEventPublisher;
    private final DomainEventPublisher domainEventPublisher;

    /**
     * Phase 11 第三陣 3-A: 受信者表示名解決・手動リマインド・複製で使用。
     * Bean 不在のテスト構成（Mockito @InjectMocks 等）では null 注入される。
     */
    private final UserRepository userRepository;

    /**
     * 管理操作の per-scope 認可に使用する（2026-05-29 fixup）。
     *
     * <p>Controller の {@code @PreAuthorize("hasRole('ADMIN')")} は {@code hasRole} である以上
     * per-scope 判定にならない。JWT には {@code MEMBER} しか乗らず、ADMIN/DEPUTY_ADMIN は
     * {@code user_roles} にスコープ別保持されるため {@code hasRole} では per-scope 判定にならない。
     * そこで強制完了・一括強制完了・手動リマインド・複製・押印状況閲覧の各管理操作で、処理本体の前に
     * {@link AccessControlService} による per-scope 認可（当該文書のスコープの ADMIN/DEPUTY_ADMIN、
     * または SYSTEM_ADMIN）を実施し、他団体の回覧文書への管理操作を遮断する。</p>
     */
    private final AccessControlService accessControlService;
    /** 下書きを見せる管理権限の照会（共通の門経由。番人 D-3T。CMP-261126-2258）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * Phase 11 第三陣 3-A/3-B: 監査ログサービス。
     * - 3-A: 強制完了・一括強制完了の監査ログ書き込み
     * - 3-B: 添付削除等の監査ログ書き込み（null 注入時はログ記録をスキップ）
     */
    @Autowired(required = false)
    private AuditLogService auditLogService;

    /**
     * 文書一覧をページング取得する。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param status    ステータスフィルタ（null の場合は全件）
     * @param pageable  ページング情報
     * @return 文書レスポンスのページ
     */
    public Page<DocumentResponse> listDocuments(String scopeType, Long scopeId, String status, Pageable pageable) {
        // ① F00: 一覧はスコープ所属者のみ。非所属は COMMON_002。
        // 詳細取得 getDocument と同様、一覧側にもスコープ所属検証を適用し、
        // 非会員が他チームの回覧タイトル/作成者/押印数を列挙できないようにする。
        // checkMembershipOrDescendant(..., true) = 会員/応援者/(ORGANIZATION 時)配下ツリー所属を許可し、
        // 非所属のみ弾く。Bean 不在のテスト構成では accessControlService が null 注入されガードはスキップされる。
        Long viewerId = SecurityUtils.getCurrentUserId();
        accessControlService.checkMembershipOrDescendant(viewerId, scopeId, scopeType, true);

        // CMP-261206-0222: 一覧に出すのは詳細を読める文書だけ（読めるかの唯一の定義 CirculationReadAccess を SQL に写した条件）。
        // 作成者本人・管理権限者（DEPUTY_ADMIN 以上。下書きを含む）・下書き以外のあて先。SYSTEM_ADMIN は特別扱いしない
        // （戦役 Z-A PR4: 詳細の可視性基盤の素通し撤去と揃える。docs/security/03 §3.6）。
        // 管理権限は閲覧者×スコープで 1 回だけ判定し、除外は WHERE 句側で行う
        // （ページング総数も読めるものだけで数え、行ごとの追加クエリは増えない）。
        boolean canManage = CirculationReadAccess.canManage(scopeContentAccessGate, viewerId, scopeType, scopeId);
        Page<CirculationDocumentEntity> page;
        if (status != null) {
            CirculationStatus circulationStatus = CirculationStatus.valueOf(status);
            page = documentRepository.findReadableByScopeAndStatus(
                    scopeType, scopeId, circulationStatus, viewerId, canManage, pageable);
        } else {
            page = documentRepository.findReadableByScope(
                    scopeType, scopeId, viewerId, canManage, pageable);
        }

        // 作成者の表示名を充填する（per-page ≤ 20 件）。
        // createdBy id の重複を避けるため distinct な id → displayName の Map を 1 パスで構築する。
        Page<DocumentResponse> dtoPage = page.map(circulationMapper::toDocumentResponse);
        if (userRepository != null) {
            Map<Long, String> displayNameMap = new HashMap<>();
            for (DocumentResponse dto : dtoPage.getContent()) {
                Long createdBy = dto.getCreatedBy();
                if (createdBy != null && !displayNameMap.containsKey(createdBy)) {
                    String name = userRepository.findMemberSummaryById(createdBy)
                            .map(MemberSummary::getDisplayName)
                            .orElse(null);
                    displayNameMap.put(createdBy, name);
                }
            }
            return dtoPage.map(dto -> dto.toBuilder()
                    .createdByName(displayNameMap.get(dto.getCreatedBy()))
                    .build());
        }
        return dtoPage;
    }

    /**
     * F22.1 第二波: 指定スコープで当該ユーザーが「未確認（未スタンプ・PENDING）」の回覧文書を取得する。
     *
     * <p>横スワイプ・ダッシュボードの統合「要対応」集計（{@code ScopeActionRequiredFacade}）から
     * 呼ばれる読み取り専用メソッド。<b>per-scope 認可をこのメソッド内で必ず通す</b>
     * （{@link ScopeContentAccessGate#checkScopeContentAccess}）。非所属ユーザーは
     * {@code COMMON_002} で弾かれる（集計バイパス禁止・02 §3.4）。</p>
     *
     * <p>未確認件数のカウントとアイテム取得を一度の SQL（JOIN）で行い N+1 を回避する。
     * アイテムは作成日時の降順で {@code limit} 件に絞る。</p>
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId   スコープ ID
     * @param userId    閲覧ユーザー ID
     * @param limit     直近アイテムの最大件数
     * @return 未確認文書（全件・カウント用）と limit 件のアイテム
     */
    public UnconfirmedCirculations getUnconfirmedForUserInScope(
            String scopeType, Long scopeId, Long userId, int limit) {
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, scopeType);
        List<CirculationDocumentEntity> all =
                recipientRepository.findUnconfirmedDocumentsForUserInScope(scopeType, scopeId, userId);
        List<CirculationDocumentEntity> items = all.size() > limit ? all.subList(0, limit) : all;
        return new UnconfirmedCirculations(all.size(), List.copyOf(items));
    }

    /** 個人横断集計の候補投影。所属集合内の候補であり、最終取得の認可を代替しない。 */
    public List<Long> findUnconfirmedScopeIds(String scopeType, List<Long> scopeIds, Long userId) {
        if (scopeIds.isEmpty()) {
            return List.of();
        }
        return recipientRepository.findUnconfirmedScopeIds(scopeType, scopeIds, userId);
    }

    /**
     * F22.1 第二波: 未確認回覧文書の集計結果（件数 + 直近アイテム）。
     *
     * @param unconfirmedCount 未確認の総件数
     * @param items            直近アイテム（limit 件）
     */
    public record UnconfirmedCirculations(
            long unconfirmedCount,
            List<CirculationDocumentEntity> items) {
    }

    /**
     * 文書詳細を取得する。
     *
     * <p>CMP-261206-0222: 閲覧判定は一覧と同じ定義 {@link CirculationReadAccess#canRead}（作成者・管理権限者・
     * 下書き以外のあて先と SYSTEM_ADMIN）。読めない相手には存在しない ID と同一の {@code DOCUMENT_NOT_FOUND}
     * （{@code CIRCULATION_001} / 404）を返し、一覧に出ない文書の存在を詳細の応答差から読み取らせない。</p>
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     * @return 文書レスポンス
     */
    public DocumentResponse getDocument(String scopeType, Long scopeId, Long documentId) {
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        // CMP-261126-2258: 非著者かつ管理権限なしの他人の下書きは不在と同一の DOCUMENT_NOT_FOUND（CIRCULATION_001 / 404）。
        CirculationDocumentEntity entity = findDocumentOrThrow(scopeType, scopeId, documentId, viewerId);
        if (!CirculationReadAccess.canRead(entity, viewerId, scopeContentAccessGate, contentVisibilityChecker)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        return enrichCreatedByName(circulationMapper.toDocumentResponse(entity));
    }

    /**
     * DocumentResponse に作成者の表示名（createdByName）を充填する。
     *
     * <p>{@code userRepository} が null のテスト構成ではそのまま返す（既存の防御パターン）。
     * 解決できない場合は createdByName は null のまま。</p>
     *
     * @param dto 充填対象の DTO
     * @return createdByName を充填した DTO（userRepository が null の場合は引数のまま）
     */
    private DocumentResponse enrichCreatedByName(DocumentResponse dto) {
        if (userRepository == null || dto.getCreatedBy() == null) {
            return dto;
        }
        String name = userRepository.findMemberSummaryById(dto.getCreatedBy())
                .map(MemberSummary::getDisplayName)
                .orElse(null);
        return dto.toBuilder().createdByName(name).build();
    }

    /**
     * 文書を作成する。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param userId    作成者ID
     * @param request   作成リクエスト
     * @return 作成された文書レスポンス
     */
    @Transactional
    public DocumentResponse createDocument(String scopeType, Long scopeId, Long userId,
                                           CreateDocumentRequest request) {
        // 回覧の起票は当該スコープのメンバー、または当該スコープの管理者
        // （ADMIN/DEPUTY_ADMIN・SYSTEM_ADMIN）のみ許可する（非関与者による勝手な起票を防ぐ）。
        // isMember 単体にしなかった理由: ADMIN(user_roles) は必ず memberships 行を伴うとは限らない
        // （自己アンフォロー等で MEMBER 行のみ脱落する既知のギャップが MembershipConsistencyChecker で
        // 監視・検出される）。isMember のみだと DisclosureCirculationService.startCirculation
        // （呼び出し前に checkAdminOrAbove 済）のような正規の管理者駆動フローを誤って COMMON_002 で
        // 締め出しかねないため、member or admin の broaden 判定とする。
        // Bean 不在のテスト構成では accessControlService が null 注入されガードはスキップされる。
        if (!scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType)
                && !accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                && !accessControlService.isSystemAdmin(userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        CirculationMode mode = request.getCirculationMode() != null
                ? EnumInputParser.parse(CirculationMode.class, request.getCirculationMode(), "circulationMode")
                : CirculationMode.SIMULTANEOUS;
        // UNKNOWN は CirculationModeConverter が DB の不正値を読み込み時に縮退させるための内部値であり、
        // 正規の入力選択肢ではない（CMP-260920-1041）。EnumInputParser は enum 定数名を機械的に受理するため、
        // ここで明示的に弾く。
        if (mode == CirculationMode.UNKNOWN) {
            throw new BusinessException(
                    CommonErrorCode.COMMON_001,
                    List.of(ErrorResponse.FieldError.ofKey("circulationMode",
                            EnumInputParser.INVALID_ENUM_KEY, EnumInputParser.INVALID_ENUM_MESSAGE)));
        }

        CirculationDocumentEntity.CirculationDocumentEntityBuilder<?, ?> builder =
                CirculationDocumentEntity.builder()
                        .scopeType(scopeType)
                        .scopeId(scopeId)
                        .createdBy(userId)
                        .title(request.getTitle())
                        .body(request.getBody())
                        .circulationMode(mode)
                        .priority(request.getPriority() != null
                                ? EnumInputParser.parse(CirculationPriority.class, request.getPriority(), "priority")
                                : CirculationPriority.NORMAL)
                        .dueDate(request.getDueDate())
                        .reminderEnabled(request.getReminderEnabled() != null ? request.getReminderEnabled() : false)
                        .reminderIntervalHours(request.getReminderIntervalHours() != null
                                ? request.getReminderIntervalHours() : (short) 24)
                        .stampDisplayStyle(request.getStampDisplayStyle() != null
                                ? EnumInputParser.parse(StampDisplayStyle.class, request.getStampDisplayStyle(), "stampDisplayStyle")
                                : StampDisplayStyle.STANDARD);

        // HYBRID は作成時に「先頭順番人数 N」を確定させる（DTO 相関バリデーション済み）。
        // SEQUENTIAL は activate 時に受信者数へ、SIMULTANEOUS は既定 0 のまま。
        if (mode == CirculationMode.HYBRID && request.getSequentialCount() != null) {
            builder.sequentialCount(request.getSequentialCount());
        }

        CirculationDocumentEntity entity = builder.build();

        CirculationDocumentEntity saved = documentRepository.save(entity);

        addRecipientsInternal(saved, request.getRecipients());
        saved.updateRecipientCount(request.getRecipients().size());
        saved = documentRepository.save(saved);

        log.info("回覧文書作成: scopeType={}, scopeId={}, documentId={}", scopeType, scopeId, saved.getId());
        return circulationMapper.toDocumentResponse(saved);
    }

    /**
     * 文書を更新する。
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     * @param request    更新リクエスト
     * @return 更新された文書レスポンス
     */
    @Transactional
    public DocumentResponse updateDocument(String scopeType, Long scopeId, Long documentId,
                                           UpdateDocumentRequest request) {
        CirculationDocumentEntity entity = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // 文書ライフサイクル管理（更新）は当該文書スコープの ADMIN/DEPUTY_ADMIN
        // （または SYSTEM_ADMIN）のみ許可する。scope は文書エンティティ由来で解決するため IDOR を防ぐ。
        checkScopeAdminAccess(entity, SecurityUtils.getCurrentUserId());

        if (!entity.isEditable()) {
            throw new BusinessException(CirculationErrorCode.INVALID_DOCUMENT_STATUS);
        }

        if (request.getTitle() != null || request.getBody() != null) {
            entity.updateContent(
                    request.getTitle() != null ? request.getTitle() : entity.getTitle(),
                    request.getBody() != null ? request.getBody() : entity.getBody());
        }

        entity.updateSettings(
                request.getPriority() != null
                        ? EnumInputParser.parse(CirculationPriority.class, request.getPriority(), "priority") : entity.getPriority(),
                request.getDueDate() != null ? request.getDueDate() : entity.getDueDate(),
                request.getReminderEnabled() != null ? request.getReminderEnabled() : entity.getReminderEnabled(),
                request.getReminderIntervalHours() != null
                        ? request.getReminderIntervalHours() : entity.getReminderIntervalHours(),
                request.getStampDisplayStyle() != null
                        ? EnumInputParser.parse(StampDisplayStyle.class, request.getStampDisplayStyle(), "stampDisplayStyle") : entity.getStampDisplayStyle());

        CirculationDocumentEntity saved = documentRepository.save(entity);
        log.info("回覧文書更新: documentId={}", documentId);
        return circulationMapper.toDocumentResponse(saved);
    }

    /**
     * 文書を公開する。
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     * @return 更新された文書レスポンス
     */
    @Transactional
    public DocumentResponse activateDocument(String scopeType, Long scopeId, Long documentId) {
        CirculationDocumentEntity entity = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // 文書ライフサイクル管理（公開）は当該文書スコープの ADMIN/DEPUTY_ADMIN
        // （または SYSTEM_ADMIN）のみ許可する。
        checkScopeAdminAccess(entity, SecurityUtils.getCurrentUserId());

        if (!entity.isEditable()) {
            throw new BusinessException(CirculationErrorCode.INVALID_DOCUMENT_STATUS);
        }

        long recipientCount = recipientRepository.countByDocumentId(documentId);
        if (recipientCount == 0) {
            throw new BusinessException(CirculationErrorCode.EMPTY_RECIPIENTS);
        }

        entity.activate();

        if (entity.getCirculationMode() == CirculationMode.SEQUENTIAL) {
            // managed エンティティを直接ミューテートして id を保持したまま UPDATE を発行する
            // （toBuilder().build()→save は継承フィールド id を引き継がず INSERT 化するため廃止）
            entity.updateSequentialCount((int) recipientCount);
        }

        CirculationDocumentEntity saved = documentRepository.save(entity);
        log.info("回覧文書公開: documentId={}", documentId);
        return circulationMapper.toDocumentResponse(saved);
    }

    /**
     * 文書をキャンセルする。
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     * @return 更新された文書レスポンス
     */
    @Transactional
    public DocumentResponse cancelDocument(String scopeType, Long scopeId, Long documentId) {
        CirculationDocumentEntity entity = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // 文書ライフサイクル管理（キャンセル）は当該文書スコープの ADMIN/DEPUTY_ADMIN
        // （または SYSTEM_ADMIN）のみ許可する。
        checkScopeAdminAccess(entity, SecurityUtils.getCurrentUserId());

        entity.cancel();
        CirculationDocumentEntity saved = documentRepository.save(entity);
        log.info("回覧文書キャンセル: documentId={}", documentId);
        return circulationMapper.toDocumentResponse(saved);
    }

    /**
     * 文書を論理削除する。
     *
     * <p>F09.14 Phase 4-C: 削除時に {@link CirculationDocumentDeletedEvent} を発行し、
     * F09.14 等の購読側で参照を自動クリーンアップする（クロスドメイン FK 撤去後の
     * アプリケーション層整合性保証）。イベントは {@code @TransactionalEventListener}
     * の {@code AFTER_COMMIT} フェーズで非同期処理されるため、本トランザクション失敗時は
     * 購読側処理も発火しない。</p>
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     */
    @Transactional
    public void deleteDocument(String scopeType, Long scopeId, Long documentId) {
        CirculationDocumentEntity entity = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // 文書ライフサイクル管理（削除）は当該文書スコープの ADMIN/DEPUTY_ADMIN
        // （または SYSTEM_ADMIN）のみ許可する。
        checkScopeAdminAccess(entity, SecurityUtils.getCurrentUserId());

        List<String> fileKeysToDelete = new ArrayList<>();
        for (CirculationAttachmentEntity attachment : attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId)) {
            storageAclService.releaseClaimed(attachment.getFileKey(),
                    new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachment.getId().toString()));
            if (attachment.getFileKey() != null && !attachment.getFileKey().isBlank()) {
                fileKeysToDelete.add(attachment.getFileKey());
            }
        }
        String exportFileKey = entity.getExportFileKey();
        if (exportFileKey != null && !exportFileKey.isBlank()) {
            storageAclService.releaseClaimed(exportFileKey,
                    new StorageAclAttachmentBinding("CIRCULATION_EXPORT", entity.getId().toString()));
            fileKeysToDelete.add(exportFileKey);
        }
        entity.softDelete();
        documentRepository.save(entity);
        if (!fileKeysToDelete.isEmpty()) {
            domainEventPublisher.publish(new S3ObjectDeleteEvent(fileKeysToDelete));
        }
        applicationEventPublisher.publishEvent(new CirculationDocumentDeletedEvent(documentId));
        log.info("回覧文書削除: documentId={}", documentId);
    }

    /**
     * 受信者一覧を取得する。
     *
     * <p>受信者一覧の閲覧は文書の詳細・一覧と同じ定義 {@link CirculationReadAccess#canRead} に従う
     * （CMP-261206-0222）。文書不在と、読めない相手には同一の {@code VISIBILITY_004}（404）を返す。</p>
     *
     * @param documentId 文書ID
     * @return 受信者レスポンスリスト
     */
    public List<RecipientResponse> listRecipients(Long documentId) {
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        // CMP-261126-2258: 非著者かつ管理権限なしの他人の下書きは、この EP の不在応答（VISIBILITY_004 / 404）と同一にする。
        // 管理権限者は他人の下書きを読取 ACL（作成者・受信者）の代わりに管理権限で読む。
        // CMP-261206-0222: 文書不在と、読めない相手（他人の下書き・非あて先の一般メンバー・他テナント）を同一応答にする。
        CirculationDocumentEntity document = documentRepository.findById(documentId).orElse(null);
        if (!CirculationReadAccess.canRead(document, viewerId, scopeContentAccessGate, contentVisibilityChecker)) {
            throw new BusinessException(
                    com.mannschaft.app.common.visibility.VisibilityErrorCode.VISIBILITY_004);
        }
        List<CirculationRecipientEntity> recipients =
                recipientRepository.findByDocumentIdOrderBySortOrderAsc(documentId);
        return circulationMapper.toRecipientResponseList(recipients);
    }

    /**
     * 受信者を追加する。
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     * @param request    追加リクエスト
     * @return 受信者レスポンスリスト
     */
    @Transactional
    public List<RecipientResponse> addRecipients(String scopeType, Long scopeId, Long documentId,
                                                 AddRecipientsRequest request) {
        CirculationDocumentEntity document = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // per-scope 認可: あて先の追加は当該文書スコープの ADMIN/DEPUTY_ADMIN（または SYSTEM_ADMIN）のみ。
        // scopeType/scopeId は Controller が文書エンティティ由来で解決して渡すため IDOR を防ぐ。
        // Bean 不在のテスト構成では accessControlService が null 注入されガードはスキップされる。
        checkScopeAdminAccess(document, SecurityUtils.getCurrentUserId());

        addRecipientsInternal(document, request.getRecipients());

        long count = recipientRepository.countByDocumentId(documentId);
        document.updateRecipientCount((int) count);
        documentRepository.save(document);

        List<CirculationRecipientEntity> all =
                recipientRepository.findByDocumentIdOrderBySortOrderAsc(documentId);
        log.info("受信者追加: documentId={}, 追加数={}", documentId, request.getRecipients().size());
        return circulationMapper.toRecipientResponseList(all);
    }

    /**
     * 受信者を削除する。
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param documentId  文書ID
     * @param recipientId 受信者ID
     */
    @Transactional
    public void removeRecipient(String scopeType, Long scopeId, Long documentId, Long recipientId) {
        CirculationDocumentEntity targetDocument = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // per-scope 認可: あて先の削除は当該文書スコープの ADMIN/DEPUTY_ADMIN（または SYSTEM_ADMIN）のみ。
        // Bean 不在のテスト構成では accessControlService が null 注入されガードはスキップされる。
        checkScopeAdminAccess(targetDocument, SecurityUtils.getCurrentUserId());

        CirculationRecipientEntity recipient = recipientRepository.findById(recipientId)
                .filter(r -> r.getDocumentId().equals(documentId))
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.RECIPIENT_NOT_FOUND));

        recipientRepository.delete(recipient);

        CirculationDocumentEntity document = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());
        long count = recipientRepository.countByDocumentId(documentId);
        document.updateRecipientCount((int) count);
        documentRepository.save(document);

        log.info("受信者削除: documentId={}, recipientId={}", documentId, recipientId);
    }

    /**
     * F13 Phase 5-a: 回覧板添付ファイルのアップロード用 Presigned URL を発行する。
     *
     * <p>新統一パス命名規則 {@code circulation/{scopeType}/{scopeId}/{documentId}/{uuid}}
     * に従った fileKey をサーバー側で生成する。クライアントは返却された {@code uploadUrl} を使って
     * R2 に直接 PUT し、完了後に {@code fileKey} を {@code addAttachment} API に渡す。</p>
     *
     * @param documentId 文書 ID
     * @param req        presign リクエスト
     * @return presign レスポンス（uploadUrl / fileKey / expiresInSeconds）
     */
    @Transactional
    public CirculationAttachmentPresignResponse presignAttachmentUpload(
            Long documentId, CirculationAttachmentPresignRequest req) {

        // 1. ドキュメント取得（documentId のみで解決、scopeType/scopeId をエンティティから取得）
        CirculationDocumentEntity document = findDocumentById(documentId, SecurityUtils.getCurrentUserId());

        // 添付アップロードURLの発行は文書作成者 or 当該文書スコープの管理者のみ許可する。
        checkAttachmentManageAccess(document, SecurityUtils.getCurrentUserId());

        // 2. スコープ情報の取得
        String scopeType = document.getScopeType(); // TEAM / ORGANIZATION / PERSONAL
        Long scopeId = document.getScopeId();

        // 3. fileKey 生成: circulation/{scopeType}/{scopeId}/{documentId}/{uuid}
        String fileKey = "circulation/" + scopeType + "/" + scopeId + "/" + documentId + "/" + UUID.randomUUID();

        // 4. presigned URL 発行
        PresignedUploadResult result = r2StorageService.generateUploadUrl(
                fileKey, req.contentType(), PRESIGN_TTL);
        Long actorId = SecurityUtils.getCurrentUserId();
        storageAclService.registerPending(fileKey, actorId, aclScope(scopeType, scopeId, document.getCreatedBy()),
                req.contentType(), PRESIGN_TTL,
                new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString()));

        log.info("回覧板添付 presign-upload 発行: documentId={}, scope={}/{}, fileKey={}",
                documentId, scopeType, scopeId, fileKey);

        return new CirculationAttachmentPresignResponse(result.uploadUrl(), fileKey, result.expiresInSeconds());
    }

    /**
     * 添付ファイル一覧を取得する。
     *
     * <p>受信者一覧と同じ読取 ACL（作成者 or 受信者 or SystemAdmin）で保護する
     * （{@link #listRecipients(Long)} と同一パターン）。</p>
     *
     * @param documentId 文書ID
     * @return 添付ファイルレスポンスリスト
     */
    public List<AttachmentResponse> listAttachments(Long documentId) {
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        CirculationDocumentEntity document = findDocumentById(documentId, viewerId);
        // CMP-261206-0222: 読めない相手には不在と同一の DOCUMENT_NOT_FOUND（詳細・一覧と同じ定義）。
        if (!CirculationReadAccess.canRead(document, viewerId, scopeContentAccessGate, contentVisibilityChecker)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        List<CirculationAttachmentEntity> attachments =
                attachmentRepository.findByDocumentIdOrderByCreatedAtAsc(documentId);
        List<StorageAclDownloadRequest> requests = attachments.stream()
                .map(attachment -> new StorageAclDownloadRequest(
                        attachment.getFileKey(), aclScope(document.getScopeType(), document.getScopeId(),
                        document.getCreatedBy()),
                        new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString()),
                        new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachment.getId().toString())))
                .toList();
        // CMP-261225-1536: 一覧は URL を返さないので署名せず、照合だけする
        Set<String> readableKeys = storageAccessService.filterClaimedContentBound(requests);
        return attachments.stream()
                .filter(attachment -> readableKeys.contains(attachment.getFileKey()))
                .map(circulationMapper::toAttachmentResponse)
                .toList();
    }

    /**
     * 添付ファイル1件のダウンロード URL を発行する（CMP-261225-1536）。保存名は添付の元の名前。
     *
     * <p>読取の定義は一覧と同じ。保存先への存在確認を DB トランザクションの中で待たせないため、ここではトランザクションを
     * 開かない（{@code SUPPORTS}。呼び出し元の Controller にもトランザクションは無い）。照会はまとめて1つにはならず、
     * それぞれリポジトリ側の指定で完結する（{@code findById} のような標準メソッドはその呼び出しだけの読取トランザクション、
     * 添付・ACL の派生クエリはトランザクションなし）。{@code readOnly = true} は付けない（レプリカへ振り分けられ、
     * 登録直後の添付が未反映で 404 になる。一覧と同じくプライマリを読む）。</p>
     *
     * @param documentId   文書 ID
     * @param attachmentId 添付ファイル ID
     * @return ダウンロード URL と有効期限
     * @throws BusinessException 文書が読めない（{@code DOCUMENT_NOT_FOUND}）／添付が無い・台帳と一致しない・
     *                           実体が無い（{@code ATTACHMENT_NOT_FOUND}）
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    public CirculationAttachmentDownloadUrlResponse generateAttachmentDownloadUrl(Long documentId,
                                                                                 Long attachmentId) {
        Long viewerId = SecurityUtils.getCurrentUserIdOrNull();
        CirculationDocumentEntity document = findDocumentById(documentId, viewerId);
        if (!CirculationReadAccess.canRead(document, viewerId, scopeContentAccessGate, contentVisibilityChecker)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        CirculationAttachmentEntity attachment = attachmentRepository
                .findByIdAndDocumentId(attachmentId, documentId)
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.ATTACHMENT_NOT_FOUND));
        try {
            String url = storageAccessService.generateDownloadUrl(
                    attachment.getFileKey(),
                    aclScope(document.getScopeType(), document.getScopeId(), document.getCreatedBy()),
                    new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString()),
                    new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachmentId.toString()),
                    DOWNLOAD_TTL, attachment.getOriginalFilename(), r2StorageService::objectExists);
            return new CirculationAttachmentDownloadUrlResponse(url, DOWNLOAD_TTL.toSeconds());
        } catch (BusinessException e) {
            // 台帳の不一致・実体なしだけを添付の不在に変換する。署名・存在確認の障害は 5xx のまま返す
            if (e.getErrorCode() != StorageErrorCode.ACL_NOT_FOUND) {
                throw e;
            }
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_NOT_FOUND, e);
        }
    }

    /**
     * 添付ファイルを追加する。
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param documentId 文書ID
     * @param request    添付リクエスト
     * @return 添付ファイルレスポンス
     */
    @Transactional
    public AttachmentResponse addAttachment(String scopeType, Long scopeId, Long documentId,
                                            CreateAttachmentRequest request) {
        CirculationDocumentEntity document = findDocumentOrThrow(scopeType, scopeId, documentId, SecurityUtils.getCurrentUserId());

        // 添付追加は文書作成者 or 当該文書スコープの管理者のみ許可する。
        checkAttachmentManageAccess(document, SecurityUtils.getCurrentUserId());

        CirculationAttachmentEntity attachment = CirculationAttachmentEntity.builder()
                .documentId(documentId)
                .fileKey(request.getFileKey())
                .originalFilename(request.getOriginalFilename())
                .fileSize(request.getFileSize())
                .mimeType(request.getMimeType())
                .build();

        CirculationAttachmentEntity saved = attachmentRepository.save(attachment);
        Long actorId = SecurityUtils.getCurrentUserId();
        storageAclService.claimPending(request.getFileKey(), actorId,
                aclScope(document.getScopeType(), document.getScopeId(), document.getCreatedBy()),
                new StorageAclContentReference("CIRCULATION_DOCUMENT", documentId.toString()),
                new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", saved.getId().toString()));
        document.incrementAttachmentCount();
        documentRepository.save(document);

        log.info("添付ファイル追加: documentId={}, attachmentId={}", documentId, saved.getId());
        return circulationMapper.toAttachmentResponse(saved);
    }

    /**
     * 添付ファイルを削除する。
     *
     * <p>F05.2 Phase 11 第三陣 3-B 拡張:
     * <ul>
     *   <li>文書が DRAFT 状態の場合のみ削除可能</li>
     *   <li>R2 オブジェクトをベストエフォートで削除（失敗時は WARN ログ）</li>
     *   <li>監査ログ {@code CIRCULATION_ATTACHMENT_DELETED} を発火</li>
     *   <li>作成者本人または当該文書スコープの管理者であることを本メソッド内で検証する</li>
     * </ul>
     * </p>
     *
     * @param scopeType    スコープ種別
     * @param scopeId      スコープID
     * @param documentId   文書ID
     * @param attachmentId 添付ファイルID
     * @param userId       操作実行ユーザーID（監査ログ用 兼 認可判定の actor）
     */
    @Transactional
    public void removeAttachment(String scopeType, Long scopeId, Long documentId, Long attachmentId, Long userId) {
        CirculationDocumentEntity document = findDocumentOrThrow(scopeType, scopeId, documentId, userId);

        // 添付削除は文書作成者 or 当該文書スコープの管理者のみ許可する。
        checkAttachmentManageAccess(document, userId);

        // DRAFT 段階のみ削除可能
        if (!document.isEditable()) {
            throw new BusinessException(CirculationErrorCode.ATTACHMENT_NOT_DELETABLE);
        }

        CirculationAttachmentEntity attachment = attachmentRepository.findByIdAndDocumentId(attachmentId, documentId)
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.ATTACHMENT_NOT_FOUND));

        String fileKey = attachment.getFileKey();

        attachmentRepository.delete(attachment);
        document.decrementAttachmentCount();
        documentRepository.save(document);
        storageAclService.releaseClaimed(fileKey,
                new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", attachmentId.toString()));

        // R2 削除はコミット後イベントで行い、ロールバック時の実体だけの削除を防ぐ。
        if (fileKey != null && !fileKey.isBlank()) {
            domainEventPublisher.publish(new S3ObjectDeleteEvent(fileKey));
        }

        // 監査ログ発火
        if (auditLogService != null) {
            auditLogService.record(AuditEventType.CIRCULATION_ATTACHMENT_DELETED.name(),
                    userId, null, null, null, null, null, null,
                    "{\"documentId\":" + documentId
                            + ",\"attachmentId\":" + attachmentId
                            + ",\"fileKey\":\"" + (fileKey == null ? "" : fileKey.replace("\"", "\\\"")) + "\"}");
        }

        log.info("添付ファイル削除: documentId={}, attachmentId={}, userId={}",
                documentId, attachmentId, userId);
    }

    private static StorageAclScope aclScope(String scopeType, Long scopeId, Long ownerId) {
        return switch (scopeType) {
            case "TEAM" -> StorageAclScope.team(scopeId);
            case "ORGANIZATION" -> StorageAclScope.organization(scopeId);
            case "PERSONAL" -> StorageAclScope.personal(ownerId);
            default -> throw new IllegalArgumentException("Unsupported circulation ACL scope: " + scopeType);
        };
    }

    /**
     * 旧シグネチャ互換用（テスト等で使用）。userId=null として呼び出す。
     *
     * @deprecated F05.2 Phase 11 第三陣 3-B 以降は {@link #removeAttachment(String, Long, Long, Long, Long)}
     *             を使用する。
     */
    @Deprecated
    @Transactional
    public void removeAttachment(String scopeType, Long scopeId, Long documentId, Long attachmentId) {
        removeAttachment(scopeType, scopeId, documentId, attachmentId, null);
    }

    /**
     * 自分が作成した文書をページング取得する。
     *
     * @param userId   ユーザーID
     * @param pageable ページング情報
     * @return 文書レスポンスのページ
     */
    public Page<DocumentResponse> listCreatedDocuments(Long userId, Pageable pageable) {
        Page<CirculationDocumentEntity> page =
                documentRepository.findByCreatedByOrderByCreatedAtDesc(userId, pageable);
        return page.map(circulationMapper::toDocumentResponse);
    }

    /**
     * 文書の統計情報を取得する。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 統計レスポンス
     */
    public DocumentStatsResponse getStats(String scopeType, Long scopeId) {
        // 統計集計は当該スコープの ADMIN/DEPUTY_ADMIN（または SYSTEM_ADMIN）のみ許可する。
        // getStats は文書エンティティを介さない集計 API のため、path 由来の scopeType/scopeId で直接判定する。
        checkScopeAdminAccess(scopeType, scopeId, SecurityUtils.getCurrentUserId());
        // CMP-261124-0159 PR-ALIC-BE（F00 §20.2 規則 9）: checkAdminOrAbove は user_roles だけを見るため、非公開チームでは
        // 在籍を失ってロールだけが残った元管理者も通っていた。統計（件数）もチームの中身なので親チーム上限を AND する
        // （区分 (b)。docs/security/03 §3.6 により新しく上限を付ける入口では SYSTEM_ADMIN も免除しない）。拒否は
        // checkAdminOrAbove と同じ 403 COMMON_002（部外者と同一応答）。公開側のチーム・組織では上限は効かない（挙動不変）。
        if (scopeContentAccessGate.isBeyondTeamContentCap(SecurityUtils.getCurrentUserId(), scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // CMP-261126-2258: 下書き件数は、管理権限者（DEPUTY_ADMIN 以上）には全件、それ以外（管理権限なしの SYSTEM_ADMIN）には
        // 本人の分だけ数える（件数から他人の下書きの存在を推測させない）。
        Long statsViewerId = SecurityUtils.getCurrentUserId();
        long draft = CirculationDraftVisibility.canManageDrafts(scopeContentAccessGate, statsViewerId, scopeType, scopeId)
                ? documentRepository.countByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, CirculationStatus.DRAFT)
                : documentRepository.countByScopeTypeAndScopeIdAndStatusAndCreatedBy(
                        scopeType, scopeId, CirculationStatus.DRAFT, statsViewerId);
        long active = documentRepository.countByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, CirculationStatus.ACTIVE);
        long completed = documentRepository.countByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, CirculationStatus.COMPLETED);
        long cancelled = documentRepository.countByScopeTypeAndScopeIdAndStatus(scopeType, scopeId, CirculationStatus.CANCELLED);
        long total = draft + active + completed + cancelled;

        return new DocumentStatsResponse(total, draft, active, completed, cancelled);
    }

    // ─────────────────────────────────────────────
    // Phase 11 第三陣 3-A: 管理者向け小機能群
    // ─────────────────────────────────────────────

    /**
     * 文書を強制完了する（Phase 11 第三陣 3-A）。
     *
     * <p>全受信者が未押印でも、管理者判断で {@code COMPLETED} 扱いとする。
     * 対象は {@code DRAFT} 以外（{@code IN_PROGRESS / ACTIVE} 想定）に限定し、
     * 既に {@code COMPLETED / CANCELLED} の場合は {@code INVALID_DOCUMENT_STATUS} を投げる。
     * 監査ログイベント {@code CIRCULATION_FORCE_COMPLETED} を非同期発火する。</p>
     *
     * @param documentId 文書 ID
     * @param actorId    操作者ユーザー ID
     * @return 強制完了後の文書レスポンス
     */
    @Transactional
    public DocumentResponse forceCompleteDocument(Long documentId, Long actorId) {
        CirculationDocumentEntity entity = findDocumentById(documentId, actorId);
        checkScopeAdminAccess(entity, actorId);

        if (entity.getStatus() == CirculationStatus.COMPLETED
                || entity.getStatus() == CirculationStatus.CANCELLED
                || entity.getStatus() == CirculationStatus.DRAFT) {
            throw new BusinessException(CirculationErrorCode.INVALID_DOCUMENT_STATUS);
        }

        entity.complete();
        CirculationDocumentEntity saved = documentRepository.save(entity);

        if (auditLogService != null) {
            auditLogService.record(
                    "CIRCULATION_FORCE_COMPLETED", actorId, null,
                    "TEAM".equals(entity.getScopeType()) ? entity.getScopeId() : null,
                    "ORGANIZATION".equals(entity.getScopeType()) ? entity.getScopeId() : null,
                    null, null, null,
                    "{\"documentId\":" + documentId + "}");
        }
        log.info("回覧文書強制完了: documentId={}, actorId={}", documentId, actorId);
        return circulationMapper.toDocumentResponse(saved);
    }

    /**
     * 文書を一括強制完了する（Phase 11 第三陣 3-A）。
     *
     * <p>個別の {@link #forceCompleteDocument} を順次呼び出し、各文書ごとに監査ログを発火する。
     * 失敗した文書はスキップしてレスポンスに記録する（部分成功を許容）。
     * 最大件数は呼び出し側（Controller）の Bean Validation で 20 件に制限される。</p>
     *
     * @param documentIds 文書 ID リスト
     * @param actorId     操作者ユーザー ID
     * @return 成否別レスポンス
     */
    @Transactional
    public ForceCompleteBatchResponse forceCompleteBatch(List<Long> documentIds, Long actorId) {
        if (documentIds == null || documentIds.isEmpty()) {
            throw new BusinessException(CirculationErrorCode.EMPTY_BATCH);
        }
        if (documentIds.size() > 20) {
            throw new BusinessException(CirculationErrorCode.BATCH_SIZE_EXCEEDED);
        }

        List<Long> succeeded = new ArrayList<>();
        List<ForceCompleteBatchResponse.FailureEntry> failed = new ArrayList<>();

        for (Long documentId : documentIds) {
            try {
                forceCompleteDocument(documentId, actorId);
                succeeded.add(documentId);
            } catch (BusinessException ex) {
                failed.add(new ForceCompleteBatchResponse.FailureEntry(
                        documentId, ex.getErrorCode().getCode(), ex.getErrorCode().getMessage()));
            }
        }
        log.info("回覧文書一括強制完了: 成功={}, 失敗={}, actorId={}", succeeded.size(), failed.size(), actorId);
        return new ForceCompleteBatchResponse(succeeded, failed);
    }

    /**
     * 文書の未押印受信者に手動リマインドを送信する（Phase 11 第三陣 3-A）。
     *
     * <p>{@code IN_PROGRESS / ACTIVE} ステータスの文書のみ対象。
     * {@code PENDING} ステータスの受信者全員に {@code CIRCULATION_REMINDER} 通知を作成する。</p>
     *
     * <p>Issue #2834 / CMP-056 第1群ロットB: {@code notificationService.createNotification} を直接
     * 呼ばず、{@link CirculationReminderNotificationEvent} を publish するだけに留める。実際の通知生成・
     * 配信は {@code CirculationReminderNotificationListener} が {@code AFTER_COMMIT} で受け取ってから、
     * 受信者ごとに独立トランザクション（{@code REQUIRES_NEW}）で行う。是正前は受信者ループの中で
     * {@code createNotification}（既定の {@code REQUIRED} 伝播）を呼んでおり、1 受信者の DB 例外が
     * rollback-only を立てて<b>他受信者の通知も督促の実行そのものもまとめて巻き戻していた</b>
     * （是正前のコメント自身が「本処理の巻き戻りは防がない」と自認していた）。</p>
     *
     * <p><b>戻り値の意味の変化</b>: 是正前の {@code remindedCount} は「同一トランザクション内で
     * {@code createNotification} が例外を投げなかった件数」だったが、上記のとおり 1 件の DB 例外で
     * 数えた通知ごと全て消えていたため、この数値は実際の到達件数を意味していなかった。是正後は
     * <b>配送要求を発行した対象者数</b>（= {@code PENDING} 受信者数）を返す。フィールド自体は
     * 外向き契約を壊さないため維持する（ロットA の {@code onboarding} の {@code RemindResponse} と同じ扱い）。
     * 実際の配送成否は配送リスナーの構造化ログで観測する。</p>
     *
     * @param documentId 文書 ID
     * @param actorId    操作者ユーザー ID
     * @return 送信結果（{@code remindedCount} は<b>対象者数</b>）
     */
    @Transactional
    public RemindResponse remindDocument(Long documentId, Long actorId) {
        CirculationDocumentEntity entity = findDocumentById(documentId, actorId);
        checkScopeAdminAccess(entity, actorId);

        if (entity.getStatus() != CirculationStatus.ACTIVE) {
            throw new BusinessException(CirculationErrorCode.INVALID_DOCUMENT_STATUS);
        }

        List<CirculationRecipientEntity> pendings =
                recipientRepository.findByDocumentIdAndStatusOrderBySortOrderAsc(documentId, RecipientStatus.PENDING);

        if (!pendings.isEmpty()) {
            applicationEventPublisher.publishEvent(new CirculationReminderNotificationEvent(
                    documentId, actorId,
                    pendings.stream().map(CirculationRecipientEntity::getUserId).toList()));
        }

        log.info("回覧手動リマインド送信要求: documentId={}, targets={}, actorId={}", documentId, pendings.size(), actorId);
        return new RemindResponse(documentId, pendings.size());
    }

    /**
     * 文書を複製する（Phase 11 第三陣 3-A）。
     *
     * <p>新規 {@code DRAFT} を作成し、受信者は元文書からコピーする（押印状態はリセット）。
     * 添付・コメントはコピーしない。
     * タイトル末尾に「(コピー)」を付与する。</p>
     *
     * @param sourceDocumentId 元文書 ID
     * @param actorId          作成者ユーザー ID
     * @return 複製後の新文書レスポンス
     */
    @Transactional
    public DocumentResponse duplicateDocument(Long sourceDocumentId, Long actorId) {
        CirculationDocumentEntity source = findDocumentById(sourceDocumentId, actorId);
        // 元文書のスコープの管理者のみ複製可能（新文書は同一スコープを継承する）
        checkScopeAdminAccess(source, actorId);

        CirculationDocumentEntity newEntity = CirculationDocumentEntity.builder()
                .scopeType(source.getScopeType())
                .scopeId(source.getScopeId())
                .createdBy(actorId)
                .title(source.getTitle() + " (コピー)")
                .body(source.getBody())
                .circulationMode(source.getCirculationMode())
                .priority(source.getPriority())
                .dueDate(source.getDueDate())
                .reminderEnabled(source.getReminderEnabled())
                .reminderIntervalHours(source.getReminderIntervalHours())
                .stampDisplayStyle(source.getStampDisplayStyle())
                .build();

        CirculationDocumentEntity saved = documentRepository.save(newEntity);

        List<CirculationRecipientEntity> sourceRecipients =
                recipientRepository.findByDocumentIdOrderBySortOrderAsc(sourceDocumentId);
        for (CirculationRecipientEntity sr : sourceRecipients) {
            CirculationRecipientEntity copy = CirculationRecipientEntity.builder()
                    .documentId(saved.getId())
                    .userId(sr.getUserId())
                    .sortOrder(sr.getSortOrder())
                    .build();
            recipientRepository.save(copy);
        }
        saved.updateRecipientCount(sourceRecipients.size());
        saved = documentRepository.save(saved);

        log.info("回覧文書複製: source={}, new={}, actorId={}", sourceDocumentId, saved.getId(), actorId);
        return circulationMapper.toDocumentResponse(saved);
    }

    /**
     * 文書の受信者ごとの押印状況一覧を取得する（Phase 11 第三陣 3-A）。
     *
     * <p>UI ブロッカー最優先案件。各受信者の {@code userId / displayName / stampStatus / stampedAt / sortOrder}
     * を返す。表示名は {@link UserRepository#findMemberSummaryById} で軽量取得する。</p>
     *
     * @param documentId 文書 ID
     * @param actorId    操作者ユーザー ID（per-scope 認可に使用）
     * @return 受信者ごとの押印状況一覧
     */
    public DocumentStatusResponse getDocumentStatus(Long documentId, Long actorId) {
        CirculationDocumentEntity entity = findDocumentById(documentId, actorId);
        checkScopeAdminAccess(entity, actorId);
        List<CirculationRecipientEntity> recipients =
                recipientRepository.findByDocumentIdOrderBySortOrderAsc(documentId);

        Map<Long, String> displayNameMap = new HashMap<>();
        if (userRepository != null) {
            for (CirculationRecipientEntity r : recipients) {
                userRepository.findMemberSummaryById(r.getUserId())
                        .ifPresent(ms -> displayNameMap.put(ms.getId(), ms.getDisplayName()));
            }
        }

        List<RecipientStatusEntry> entries = recipients.stream()
                .map(r -> new RecipientStatusEntry(
                        r.getUserId(),
                        displayNameMap.getOrDefault(r.getUserId(), null),
                        r.getStatus().name(),
                        r.getStampedAt(),
                        r.getSortOrder()))
                .toList();

        return new DocumentStatusResponse(documentId, entity.getStatus().name(), entries);
    }

    /**
     * 管理操作に対する per-scope 認可を実施する（2026-05-29 fixup）。
     *
     * <p>対象文書の {@code scopeType}/{@code scopeId} を基に、現在のユーザーが当該スコープの
     * ADMIN/DEPUTY_ADMIN であることを要求する。SYSTEM_ADMIN は全スコープ許可。
     * scopeId は <b>文書エンティティ由来</b>で解決するため、URL の {@code documentId} が指す文書の
     * 実スコープと認可スコープが必ず一致する（別スコープの ID を使った IDOR を防ぐ）。</p>
     *
     * <p>{@code PERSONAL} スコープの文書には team/org の管理者という概念が無いため、
     * SYSTEM_ADMIN 以外は一律 {@code COMMON_002}（403）で遮断する。</p>
     *
     * @param document   対象文書エンティティ
     * @param actorUserId 操作者ユーザー ID（Controller では {@code SecurityUtils.getCurrentUserId()}）
     * @throws BusinessException 当該スコープの管理者でない場合（COMMON_002、403）
     */
    private void checkScopeAdminAccess(CirculationDocumentEntity document, Long actorUserId) {
        if (accessControlService.isSystemAdmin(actorUserId)) {
            return;
        }
        String scopeType = document.getScopeType();
        requireScopeWithAdminConcept(scopeType);
        accessControlService.checkAdminOrAbove(actorUserId, document.getScopeId(), scopeType);
    }

    /**
     * 管理操作に対する per-scope 認可を実施する（scopeType/scopeId 直接指定版。認可根治 Wave3-B8）。
     *
     * <p>{@link #checkScopeAdminAccess(CirculationDocumentEntity, Long)} の共通実装。
     * {@link #getStats(String, Long)} のように文書エンティティを介さず path 由来の scopeType/scopeId で
     * 直接判定したい呼び出し元のために切り出した。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープ ID
     * @param actorUserId 操作者ユーザー ID
     * @throws BusinessException 当該スコープの管理者でない場合（COMMON_002、403）
     */
    private void checkScopeAdminAccess(String scopeType, Long scopeId, Long actorUserId) {
        if (accessControlService.isSystemAdmin(actorUserId)) {
            return;
        }
        requireScopeWithAdminConcept(scopeType);
        accessControlService.checkAdminOrAbove(actorUserId, scopeId, scopeType);
    }

    /**
     * team / org 管理者の概念を持つスコープであることを要求する。
     *
     * <p>{@code PERSONAL} 等、当該概念を持たないスコープは SYSTEM_ADMIN 以外を
     * {@code COMMON_002}（403）で遮断する（SYSTEM_ADMIN は呼び出し元で先に許可される）。</p>
     */
    private static void requireScopeWithAdminConcept(String scopeType) {
        if (!"TEAM".equals(scopeType) && !"ORGANIZATION".equals(scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 添付ファイル管理操作（追加・presign 発行・削除）の認可を実施する（認可根治 Wave3-B8）。
     *
     * <p>文書作成者本人、または当該文書スコープの ADMIN/DEPUTY_ADMIN（SYSTEM_ADMIN 含む）のみ許可する。
     * {@code AccessControlService} は必須依存であり、呼び出し元で認可を省略してはならない。</p>
     *
     * @param document    対象文書エンティティ
     * @param actorUserId 操作者ユーザー ID
     * @throws BusinessException 作成者でも当該スコープの管理者でもない場合（COMMON_002、403）
     */
    private void checkAttachmentManageAccess(CirculationDocumentEntity document, Long actorUserId) {
        if (document.getCreatedBy() != null && document.getCreatedBy().equals(actorUserId)) {
            return;
        }
        if (accessControlService.isSystemAdmin(actorUserId)) {
            return;
        }
        String scopeType = document.getScopeType();
        requireScopeWithAdminConcept(scopeType);
        accessControlService.checkAdminOrAbove(actorUserId, document.getScopeId(), scopeType);
    }

    /** 文書が属するスコープ（Controller が scopeType/scopeId を動的に解決するための値。Entity は公開しない）。 */
    public record DocumentScope(String scopeType, Long scopeId) {
    }

    /**
     * 文書の属するスコープを返す（文書 ID だけで受ける閲覧 EP の入口で、スコープの中身を読めるかを
     * {@link CirculationScopeAccessGuard} が検査するため。CMP-261206-0222）。
     *
     * <p>下書きかどうか・閲覧者が読めるかは見ない（Controller はこの値を応答に出さず、ガードの判定にだけ使う。
     * 文書単位の判定と不在応答はサービス本体が行う）。</p>
     *
     * @param documentId 文書 ID
     * @return 文書のスコープ（不在なら空）
     */
    public Optional<DocumentScope> findDocumentScope(Long documentId) {
        return documentRepository.findById(documentId)
                .map(d -> new DocumentScope(d.getScopeType(), d.getScopeId()));
    }

    /**
     * 文書の属するスコープを解決する（添付・あて先 EP がパスに scope を持たないため）。
     *
     * <p>CMP-261126-2258: 他人の下書きは存在しない ID と同一の {@code DOCUMENT_NOT_FOUND} とする。</p>
     *
     * @param documentId   文書 ID
     * @param viewerUserId 閲覧者（他人の下書きは不在扱い）
     * @return 文書のスコープ
     */
    public DocumentScope resolveDocumentScope(Long documentId, Long viewerUserId) {
        CirculationDocumentEntity document = findDocumentById(documentId, viewerUserId);
        return new DocumentScope(document.getScopeType(), document.getScopeId());
    }

    /**
     * 文書を ID のみで取得する。存在しない場合は例外をスローする。
     *
     * <p><b>F13 Phase 5-a</b>: コントローラーから動的にscopeType/scopeIdを解決するために使用する。</p>
     *
     * @param documentId   文書 ID
     * @param viewerUserId 閲覧者（他人の下書きは不在扱い）
     * @return 文書エンティティ
     */
    private CirculationDocumentEntity findDocumentById(Long documentId, Long viewerUserId) {
        CirculationDocumentEntity document = documentRepository.findById(documentId)
                .orElseThrow(() -> new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND));
        // CMP-261126-2258: 非著者かつ管理権限なしの他人の下書きは不在と同一応答
        if (CirculationDraftVisibility.isHidden(document, viewerUserId, scopeContentAccessGate)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        return document;
    }


    /**
     * 文書を取得する。存在しない場合は例外をスローする。
     */
    private CirculationDocumentEntity findDocumentOrThrow(String scopeType, Long scopeId, Long documentId,
                                                          Long viewerUserId) {
        CirculationDocumentEntity document =
                documentRepository.findByIdAndScopeTypeAndScopeId(documentId, scopeType, scopeId)
                        .orElseThrow(() -> new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND));
        // CMP-261126-2258: 非著者かつ管理権限なしの他人の下書きは不在と同一応答
        if (CirculationDraftVisibility.isHidden(document, viewerUserId, scopeContentAccessGate)) {
            throw new BusinessException(CirculationErrorCode.DOCUMENT_NOT_FOUND);
        }
        return document;
    }

    /**
     * 受信者を内部的に追加する。
     */
    private void addRecipientsInternal(CirculationDocumentEntity document, List<RecipientEntry> entries) {
        for (int i = 0; i < entries.size(); i++) {
            RecipientEntry entry = entries.get(i);

            if (recipientRepository.existsByDocumentIdAndUserId(document.getId(), entry.getUserId())) {
                throw new BusinessException(CirculationErrorCode.DUPLICATE_RECIPIENT);
            }

            CirculationRecipientEntity recipient = CirculationRecipientEntity.builder()
                    .documentId(document.getId())
                    .userId(entry.getUserId())
                    .sortOrder(entry.getSortOrder() != null ? entry.getSortOrder() : i)
                    .build();

            recipientRepository.save(recipient);
        }
    }
}
