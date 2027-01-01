package com.mannschaft.app.equipment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.FileTypeValidator;
import com.mannschaft.app.common.storage.S3ObjectDeleteEvent;
import com.mannschaft.app.equipment.EquipmentErrorCode;
import com.mannschaft.app.equipment.EquipmentMapper;
import com.mannschaft.app.equipment.EquipmentScopeType;
import com.mannschaft.app.equipment.EquipmentStatus;
import com.mannschaft.app.equipment.dto.CreateEquipmentItemRequest;
import com.mannschaft.app.equipment.dto.EquipmentItemResponse;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.equipment.dto.PresignedUrlRequest;
import com.mannschaft.app.equipment.dto.PresignedUrlResponse;
import com.mannschaft.app.equipment.dto.QrCodeResponse;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.equipment.dto.UpdateEquipmentItemRequest;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.repository.EquipmentAssignmentRepository;
import com.mannschaft.app.equipment.repository.EquipmentItemRepository;
import com.mannschaft.app.equipment.util.QrCodeGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 備品マスターサービス。備品のCRUD・画像管理・カテゴリ取得・QRコード一覧を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EquipmentItemService {

    private final EquipmentItemRepository itemRepository;
    private final EquipmentAssignmentRepository assignmentRepository;
    private final EquipmentMapper equipmentMapper;
    private final QrCodeGenerator qrCodeGenerator;
    private final StorageService storageService;
    private final DomainEventPublisher eventPublisher;
    private final AccessControlService accessControlService;
    /** 中身を返す読み取りの在籍確認は共通の門を通す（チーム公開範囲を閲覧上限にする。CMP-261124-0159 PR-W2）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final EquipmentWriteLifecycle lifecycle;

    @Value("${app.domain-base:https://app.mannschaft.example}")
    private String domainBase;

    /** {@link FileTypeValidator#ALLOWED_IMAGE_TYPES} を参照する（ローカル定義を廃止）。GIF/HEICはUIで不要なため除外済み。 */
    private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of("image/jpeg", "image/png", "image/webp");
    private static final long MAX_FILE_SIZE = 5 * 1024 * 1024; // 5MB

    // ===================== 一覧取得 =====================

    /**
     * チーム備品一覧をページング取得する。
     */
    @Transactional(readOnly = true)
    public Page<EquipmentItemResponse> listByTeam(Long teamId, Long actorUserId, String category, String status,
                                                   String nameLike, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, "TEAM");
        Page<EquipmentItemEntity> page = resolveTeamPage(teamId, category, status, nameLike, pageable);
        return page.map(this::toViewerResponse);
    }

    /**
     * 組織備品一覧をページング取得する。
     */
    @Transactional(readOnly = true)
    public Page<EquipmentItemResponse> listByOrganization(Long orgId, Long actorUserId, String category, String status,
                                                           String nameLike, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, orgId, "ORGANIZATION");
        Page<EquipmentItemEntity> page = resolveOrgPage(orgId, category, status, nameLike, pageable);
        return page.map(this::toViewerResponse);
    }

    // ===================== 詳細取得 =====================

    /**
     * チーム備品の詳細を取得する。
     */
    @Transactional(readOnly = true)
    public EquipmentItemResponse getByTeam(Long teamId, Long id, Long actorUserId) {
        // 非所属者には備品の有無を知らせず、既存の不在応答へ統一する。
        if (!scopeContentAccessGate.canAccessScopeContent(actorUserId, teamId, "TEAM")) {
            throw new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND);
        }
        EquipmentItemEntity entity = findTeamItemOrThrow(teamId, id);
        return toViewerResponse(entity);
    }

    /**
     * 組織備品の詳細を取得する。
     */
    @Transactional(readOnly = true)
    public EquipmentItemResponse getByOrganization(Long orgId, Long id, Long actorUserId) {
        EquipmentItemEntity entity = findOrgItemOrThrow(orgId, id);
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, entity.getOrganizationId(), "ORGANIZATION");
        return toViewerResponse(entity);
    }

    /**
     * 閲覧用の応答。F10.9 サポート閲覧（代理）中は QR コード識別子（読み取ると貸出・返却の画面に入れる値で、
     * 備品に貼る QR の中身）だけを外し、他は返す（第2回検分: 資格情報の番人が qrCode を検出）。
     */
    private EquipmentItemResponse toViewerResponse(EquipmentItemEntity entity) {
        return SupportAccessContextHolder.isActive()
                ? equipmentMapper.toItemResponseWithoutQrCode(entity)
                : equipmentMapper.toItemResponse(entity);
    }

    // ===================== 作成 =====================

    public EquipmentItemResponse createForTeam(Long teamId, Long actorUserId, CreateEquipmentItemRequest request) {
        return create(EquipmentScopeType.TEAM, teamId, actorUserId, request);
    }

    public EquipmentItemResponse createForOrganization(Long orgId, Long actorUserId, CreateEquipmentItemRequest request) {
        return create(EquipmentScopeType.ORGANIZATION, orgId, actorUserId, request);
    }

    private EquipmentItemResponse create(
            EquipmentScopeType type, Long scopeId, Long actorUserId, CreateEquipmentItemRequest request) {
        var snapshot = lifecycle.capture(type, scopeId);
        accessControlService.checkAdminOrAbove(actorUserId, scopeId, type.name());
        lifecycle.requireLiveParent(snapshot);
        return lifecycle.execute(snapshot, () -> {
            String qrCode = qrCodeGenerator.generate(type, scopeId);
            EquipmentItemEntity entity = buildEntity(request,
                    type == EquipmentScopeType.TEAM ? scopeId : null,
                    type == EquipmentScopeType.ORGANIZATION ? scopeId : null, qrCode);
            EquipmentItemEntity saved = itemRepository.save(entity);
            log.info("備品作成: scopeType={}, scopeId={}, itemId={}", type, scopeId, saved.getId());
            return equipmentMapper.toItemResponse(saved);
        });
    }

    // ===================== 更新 =====================

    public EquipmentItemResponse updateForTeam(Long teamId, Long id, Long actorUserId, UpdateEquipmentItemRequest request) {
        return update(EquipmentScopeType.TEAM, teamId, id, actorUserId, request);
    }

    public EquipmentItemResponse updateForOrganization(Long orgId, Long id, Long actorUserId, UpdateEquipmentItemRequest request) {
        return update(EquipmentScopeType.ORGANIZATION, orgId, id, actorUserId, request);
    }

    private EquipmentItemResponse update(
            EquipmentScopeType type, Long scopeId, Long id, Long actorUserId, UpdateEquipmentItemRequest request) {
        var snapshot = authorizeExistingItemWrite(type, scopeId, id, actorUserId);
        return lifecycle.execute(snapshot, () -> {
            EquipmentItemEntity entity = lockItem(type, scopeId, id);
            applyUpdate(entity, request);
            EquipmentItemEntity saved = itemRepository.save(entity);
            log.info("備品更新: scopeType={}, scopeId={}, itemId={}", type, scopeId, id);
            return equipmentMapper.toItemResponse(saved);
        });
    }

    // ===================== 削除 =====================

    public void deleteForTeam(Long teamId, Long id, Long actorUserId) {
        delete(EquipmentScopeType.TEAM, teamId, id, actorUserId);
    }

    public void deleteForOrganization(Long orgId, Long id, Long actorUserId) {
        delete(EquipmentScopeType.ORGANIZATION, orgId, id, actorUserId);
    }

    private void delete(EquipmentScopeType type, Long scopeId, Long id, Long actorUserId) {
        var snapshot = authorizeExistingItemWrite(type, scopeId, id, actorUserId);
        lifecycle.execute(snapshot, () -> {
            EquipmentItemEntity entity = lockItem(type, scopeId, id);
            validateNoActiveAssignments(entity);
            entity.softDelete();
            itemRepository.save(entity);
            log.info("備品削除: scopeType={}, scopeId={}, itemId={}", type, scopeId, id);
            return null;
        });
    }

    // ===================== カテゴリ一覧 =====================

    /**
     * チーム内のカテゴリ一覧をDISTINCTで取得する。
     */
    @Transactional(readOnly = true)
    public List<String> getCategoriesByTeam(Long teamId, Long actorUserId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, "TEAM");
        return itemRepository.findDistinctCategoriesByTeamId(teamId);
    }

    /**
     * 組織内のカテゴリ一覧をDISTINCTで取得する。
     */
    @Transactional(readOnly = true)
    public List<String> getCategoriesByOrganization(Long orgId, Long actorUserId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, orgId, "ORGANIZATION");
        return itemRepository.findDistinctCategoriesByOrganizationId(orgId);
    }

    // ===================== 画像管理 =====================

    public PresignedUrlResponse getPresignedUrlForTeam(Long teamId, Long id, Long actorUserId, PresignedUrlRequest request) {
        return getPresignedUrl(EquipmentScopeType.TEAM, teamId, id, actorUserId, request);
    }

    public PresignedUrlResponse getPresignedUrlForOrganization(Long orgId, Long id, Long actorUserId, PresignedUrlRequest request) {
        return getPresignedUrl(EquipmentScopeType.ORGANIZATION, orgId, id, actorUserId, request);
    }

    private PresignedUrlResponse getPresignedUrl(
            EquipmentScopeType type, Long scopeId, Long id, Long actorUserId, PresignedUrlRequest request) {
        var snapshot = authorizeExistingItemWrite(type, scopeId, id, actorUserId);
        String storageScope = type == EquipmentScopeType.TEAM ? "teams" : "organizations";
        return lifecycle.execute(snapshot,
                () -> generatePresignedUrl(lockItem(type, scopeId, id), storageScope, scopeId, request));
    }

    public void deleteImageForTeam(Long teamId, Long id, Long actorUserId) {
        deleteImage(EquipmentScopeType.TEAM, teamId, id, actorUserId);
    }

    public void deleteImageForOrganization(Long orgId, Long id, Long actorUserId) {
        deleteImage(EquipmentScopeType.ORGANIZATION, orgId, id, actorUserId);
    }

    private void deleteImage(EquipmentScopeType type, Long scopeId, Long id, Long actorUserId) {
        var snapshot = authorizeExistingItemWrite(type, scopeId, id, actorUserId);
        lifecycle.execute(snapshot, () -> {
            EquipmentItemEntity entity = lockItem(type, scopeId, id);
            String oldS3Key = entity.getS3Key();
            entity.updateS3Key(null);
            itemRepository.save(entity);
            log.info("備品画像削除: scopeType={}, scopeId={}, itemId={}", type, scopeId, id);
            if (oldS3Key != null) {
                eventPublisher.publish(new S3ObjectDeleteEvent(oldS3Key));
            }
            return null;
        });
    }

    private EquipmentWriteLifecycle.Snapshot authorizeExistingItemWrite(
            EquipmentScopeType type, Long scopeId, Long id, Long actorUserId) {
        var snapshot = lifecycle.capture(type, scopeId);
        // 指定スコープ内に存在しない備品は従来どおり認可の前に404とする。
        switch (type) {
            case TEAM -> findTeamItemOrThrow(scopeId, id);
            case ORGANIZATION -> findOrgItemOrThrow(scopeId, id);
        }
        accessControlService.checkAdminOrAbove(actorUserId, scopeId, type.name());
        lifecycle.requireLiveParent(snapshot);
        return snapshot;
    }

    private EquipmentItemEntity lockItem(EquipmentScopeType type, Long scopeId, Long id) {
        return switch (type) {
            case TEAM -> lockTeamItemOrThrow(scopeId, id);
            case ORGANIZATION -> lockOrgItemOrThrow(scopeId, id);
        };
    }

    // ===================== QRコード一覧 =====================

    /**
     * チーム備品のQRコード一覧を取得する。
     */
    @Transactional(readOnly = true)
    public List<QrCodeResponse> getQrCodesByTeam(Long teamId, Long actorUserId, String ids, String category,
                                                  String status, String nameLike) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, "TEAM");
        List<EquipmentItemEntity> items;
        if (ids != null && !ids.isBlank()) {
            List<Long> idList = parseIds(ids);
            items = itemRepository.findAllById(idList).stream()
                    .filter(e -> teamId.equals(e.getTeamId()))
                    .toList();
        } else if (category != null && !category.isBlank()) {
            items = itemRepository.findByTeamIdAndCategoryAndStatusNot(teamId, category, EquipmentStatus.RETIRED);
        } else if (nameLike != null && !nameLike.isBlank()) {
            items = itemRepository.findByTeamIdAndNameContainingAndStatusNot(teamId, nameLike, EquipmentStatus.RETIRED);
        } else {
            EquipmentStatus filterStatus = status != null ? EquipmentStatus.valueOf(status) : null;
            if (filterStatus != null) {
                items = itemRepository.findByTeamIdAndCategoryAndStatusNot(teamId, null, EquipmentStatus.RETIRED).stream()
                        .filter(e -> e.getStatus() == filterStatus)
                        .toList();
            } else {
                items = itemRepository.findByTeamIdAndStatusNot(teamId, EquipmentStatus.RETIRED);
            }
        }
        return items.stream()
                .map(this::toQrCodeResponse)
                .toList();
    }

    /**
     * 組織備品のQRコード一覧を取得する。
     */
    @Transactional(readOnly = true)
    public List<QrCodeResponse> getQrCodesByOrganization(Long orgId, Long actorUserId, String ids, String category,
                                                          String status, String nameLike) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, orgId, "ORGANIZATION");
        List<EquipmentItemEntity> items;
        if (ids != null && !ids.isBlank()) {
            List<Long> idList = parseIds(ids);
            items = itemRepository.findAllById(idList).stream()
                    .filter(e -> orgId.equals(e.getOrganizationId()))
                    .toList();
        } else if (category != null && !category.isBlank()) {
            items = itemRepository.findByOrganizationIdAndCategoryAndStatusNot(orgId, category, EquipmentStatus.RETIRED);
        } else if (nameLike != null && !nameLike.isBlank()) {
            items = itemRepository.findByOrganizationIdAndNameContainingAndStatusNot(orgId, nameLike, EquipmentStatus.RETIRED);
        } else {
            EquipmentStatus filterStatus = status != null ? EquipmentStatus.valueOf(status) : null;
            if (filterStatus != null) {
                items = itemRepository.findByOrganizationIdAndStatusNot(orgId, EquipmentStatus.RETIRED).stream()
                        .filter(e -> e.getStatus() == filterStatus)
                        .toList();
            } else {
                items = itemRepository.findByOrganizationIdAndStatusNot(orgId, EquipmentStatus.RETIRED);
            }
        }
        return items.stream()
                .map(this::toQrCodeResponse)
                .toList();
    }

    // ===================== 内部ヘルパー =====================

    /**
     * チームスコープの備品を取得する。見つからない場合は例外をスローする。
     */
    EquipmentItemEntity findTeamItemOrThrow(Long teamId, Long id) {
        return itemRepository.findByIdAndTeamId(id, teamId)
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND));
    }

    /**
     * 組織スコープの備品を取得する。見つからない場合は例外をスローする。
     */
    EquipmentItemEntity findOrgItemOrThrow(Long orgId, Long id) {
        return itemRepository.findByIdAndOrganizationId(id, orgId)
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND));
    }

    /** 備品を更新する取引では、在庫・貸出履歴を読む前に備品行をロックする。 */
    EquipmentItemEntity lockTeamItemOrThrow(Long teamId, Long id) {
        return itemRepository.findForUpdateByIdAndTeamId(id, teamId)
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND));
    }

    /** 組織備品を更新する取引では、在庫・貸出履歴を読む前に備品行をロックする。 */
    EquipmentItemEntity lockOrgItemOrThrow(Long orgId, Long id) {
        return itemRepository.findForUpdateByIdAndOrganizationId(id, orgId)
                .orElseThrow(() -> new BusinessException(EquipmentErrorCode.ITEM_NOT_FOUND));
    }

    private EquipmentItemEntity buildEntity(CreateEquipmentItemRequest request,
                                            Long teamId, Long orgId, String qrCode) {
        return EquipmentItemEntity.builder()
                .teamId(teamId)
                .organizationId(orgId)
                .name(request.getName())
                .description(request.getDescription())
                .category(request.getCategory())
                .quantity(request.getQuantity() != null ? request.getQuantity() : 1)
                .isConsumable(request.getIsConsumable() != null ? request.getIsConsumable() : false)
                .storageLocation(request.getStorageLocation())
                .purchaseDate(request.getPurchaseDate())
                .purchasePrice(request.getPurchasePrice())
                .qrCode(qrCode)
                .build();
    }

    private void applyUpdate(EquipmentItemEntity entity, UpdateEquipmentItemRequest request) {
        entity.update(
                request.getName(),
                request.getDescription(),
                request.getCategory(),
                request.getQuantity() != null ? request.getQuantity() : entity.getQuantity(),
                request.getStorageLocation(),
                request.getPurchaseDate(),
                request.getPurchasePrice(),
                request.getIsConsumable() != null ? request.getIsConsumable() : entity.getIsConsumable()
        );
        if (request.getStatus() != null) {
            entity.changeStatus(EnumInputParser.parse(EquipmentStatus.class, request.getStatus(), "status"));
        }
    }

    private void validateNoActiveAssignments(EquipmentItemEntity entity) {
        if (assignmentRepository.existsByEquipmentItemIdAndReturnedAtIsNull(entity.getId())) {
            throw new BusinessException(EquipmentErrorCode.HAS_ACTIVE_ASSIGNMENTS);
        }
    }

    private PresignedUrlResponse generatePresignedUrl(EquipmentItemEntity entity, String scopeTypePath,
                                                       Long scopeId, PresignedUrlRequest request) {
        // ブロックリスト優先（危険な MIME タイプを明示排除）
        if (FileTypeValidator.isBlocked(request.getContentType())) {
            throw new BusinessException(EquipmentErrorCode.INVALID_CONTENT_TYPE);
        }
        if (!FileTypeValidator.isAllowed(request.getContentType(), ALLOWED_CONTENT_TYPES)) {
            throw new BusinessException(EquipmentErrorCode.INVALID_CONTENT_TYPE);
        }
        if (request.getFileSize() > MAX_FILE_SIZE) {
            throw new BusinessException(EquipmentErrorCode.FILE_SIZE_EXCEEDED);
        }
        String extension = switch (request.getContentType()) {
            case "image/jpeg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            default -> ".bin";
        };
        String s3Key = String.format("equipment/%s/%d/%d/%s%s",
                scopeTypePath, scopeId, entity.getId(), UUID.randomUUID(), extension);
        entity.updateS3Key(s3Key);
        itemRepository.save(entity);

        PresignedUploadResult result = storageService.generateUploadUrl(
                s3Key, request.getContentType(), Duration.ofSeconds(600));
        return new PresignedUrlResponse(result.uploadUrl(), result.s3Key(), (int) result.expiresInSeconds());
    }

    private QrCodeResponse toQrCodeResponse(EquipmentItemEntity entity) {
        String qrUrl = qrCodeGenerator.toDeepLinkUrl(entity.getQrCode(), domainBase);
        return new QrCodeResponse(
                entity.getId(),
                entity.getName(),
                entity.getCategory(),
                entity.getStorageLocation(),
                entity.getQrCode(),
                qrUrl
        );
    }

    private List<Long> parseIds(String ids) {
        return java.util.Arrays.stream(ids.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(Long::valueOf)
                .toList();
    }

    private Page<EquipmentItemEntity> resolveTeamPage(Long teamId, String category, String status,
                                                       String nameLike, Pageable pageable) {
        if (nameLike != null && !nameLike.isBlank()) {
            return itemRepository.findByTeamIdAndNameContaining(teamId, nameLike, pageable);
        }
        if (category != null && !category.isBlank()) {
            return itemRepository.findByTeamIdAndCategory(teamId, category, pageable);
        }
        if (status != null && !status.isBlank()) {
            return itemRepository.findByTeamIdAndStatus(teamId, EquipmentStatus.valueOf(status), pageable);
        }
        return itemRepository.findByTeamId(teamId, pageable);
    }

    private Page<EquipmentItemEntity> resolveOrgPage(Long orgId, String category, String status,
                                                      String nameLike, Pageable pageable) {
        if (nameLike != null && !nameLike.isBlank()) {
            return itemRepository.findByOrganizationIdAndNameContaining(orgId, nameLike, pageable);
        }
        if (category != null && !category.isBlank()) {
            return itemRepository.findByOrganizationIdAndCategory(orgId, category, pageable);
        }
        if (status != null && !status.isBlank()) {
            return itemRepository.findByOrganizationIdAndStatus(orgId, EquipmentStatus.valueOf(status), pageable);
        }
        return itemRepository.findByOrganizationId(orgId, pageable);
    }
}
