package com.mannschaft.app.resident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.resident.ResidentErrorCode;
import com.mannschaft.app.resident.dto.ResidentDocumentResponse;
import com.mannschaft.app.resident.dto.UploadDocumentRequest;
import com.mannschaft.app.resident.entity.DwellingUnitEntity;
import com.mannschaft.app.resident.entity.ResidentDocumentEntity;
import com.mannschaft.app.resident.entity.ResidentRegistryEntity;
import com.mannschaft.app.resident.mapper.ResidentMapper;
import com.mannschaft.app.resident.repository.DwellingUnitRepository;
import com.mannschaft.app.resident.repository.ResidentDocumentRepository;
import com.mannschaft.app.resident.repository.ResidentRegistryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * 居住者書類サービス（本人確認書類。最機密PII）。
 *
 * <p>追加・削除（upload/delete）は、居住者→居室を辿った entity 由来のスコープ
 * （{@link DwellingUnitEntity#resolveScopeId()}）の {@code checkAdminOrAbove} で認可する（BOLA 防止）。
 * 閲覧は、URL のスコープへの在籍 → 居住者がそのスコープに属すること → 管理者・副管理者であることの順に確かめる
 * （部外者に居住者の有無を見せない。F09.1 §2「閲覧できる範囲」）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ResidentDocumentService {

    private final ResidentDocumentRepository documentRepository;
    private final ResidentRegistryRepository residentRepository;
    private final DwellingUnitRepository dwellingUnitRepository;
    private final ResidentMapper residentMapper;
    private final AccessControlService accessControlService;

    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * チームの居住者の書類一覧を取得する。
     * 認可: 指定チームの ADMIN/DEPUTY_ADMIN のみ閲覧可能（居住者本人にも非公開）。
     */
    public List<ResidentDocumentResponse> listByTeamResident(Long actorUserId, Long teamId, Long residentId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, "TEAM");
        requireResidentInScope(residentId, unitId -> dwellingUnitRepository.findByIdAndTeamId(unitId, teamId));
        scopeContentAccessGate.checkScopeAdminOrAboveContentAccess(actorUserId, teamId, "TEAM");
        return listDocuments(residentId);
    }

    /**
     * 組織の居住者の書類一覧を取得する。
     * 認可: 指定組織の ADMIN/DEPUTY_ADMIN のみ閲覧可能（居住者本人にも非公開）。
     */
    public List<ResidentDocumentResponse> listByOrganizationResident(Long actorUserId, Long orgId, Long residentId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, orgId, "ORGANIZATION");
        requireResidentInScope(residentId, unitId -> dwellingUnitRepository.findByIdAndOrganizationId(unitId, orgId));
        scopeContentAccessGate.checkScopeAdminOrAboveContentAccess(actorUserId, orgId, "ORGANIZATION");
        return listDocuments(residentId);
    }

    /** 居住者が URL のスコープの居室に属することを要求する。不在も別スコープも同じ 404 にする。 */
    private void requireResidentInScope(Long residentId, Function<Long, Optional<DwellingUnitEntity>> findUnitInScope) {
        residentRepository.findById(residentId)
                .flatMap(resident -> findUnitInScope.apply(resident.getDwellingUnitId()))
                .orElseThrow(() -> new BusinessException(ResidentErrorCode.RESIDENT_NOT_FOUND));
    }

    private List<ResidentDocumentResponse> listDocuments(Long residentId) {
        List<ResidentDocumentEntity> entities = documentRepository.findByResidentIdOrderByCreatedAtDesc(residentId);
        return residentMapper.toDocumentResponseList(entities);
    }

    /**
     * 書類をアップロードする。
     * 認可: 居住者が実在するスコープ（entity由来）の ADMIN/DEPUTY_ADMIN のみ追加可能。
     * uploaderId は操作者本人であり、そのまま認可チェックのactorとして使う。
     */
    @Transactional
    public ResidentDocumentResponse upload(Long residentId, Long uploaderId, UploadDocumentRequest request) {
        DwellingUnitEntity unit = findUnitForResident(residentId);
        accessControlService.checkAdminOrAbove(uploaderId, unit.resolveScopeId(), unit.getScopeType());

        ResidentDocumentEntity entity = ResidentDocumentEntity.builder()
                .residentId(residentId)
                .documentType(request.getDocumentType())
                .fileName(request.getFileName())
                .s3Key(request.getS3Key())
                .fileSize(request.getFileSize())
                .contentType(request.getContentType())
                .uploadedBy(uploaderId)
                .build();
        ResidentDocumentEntity saved = documentRepository.save(entity);
        log.info("書類アップロード: residentId={}, docId={}", residentId, saved.getId());
        return residentMapper.toDocumentResponse(saved);
    }

    /**
     * 書類を削除する（物理削除）。
     * 認可: 居住者が実在するスコープ（entity由来）の ADMIN/DEPUTY_ADMIN のみ削除可能。
     */
    @Transactional
    public void delete(Long actorUserId, Long residentId, Long docId) {
        DwellingUnitEntity unit = findUnitForResident(residentId);
        accessControlService.checkAdminOrAbove(actorUserId, unit.resolveScopeId(), unit.getScopeType());

        ResidentDocumentEntity entity = documentRepository.findById(docId)
                .orElseThrow(() -> new BusinessException(ResidentErrorCode.DOCUMENT_NOT_FOUND));
        if (!entity.getResidentId().equals(residentId)) {
            throw new BusinessException(ResidentErrorCode.DOCUMENT_NOT_FOUND);
        }
        documentRepository.delete(entity);
        log.info("書類削除: residentId={}, docId={}", residentId, docId);
    }

    /**
     * 居住者ID から所属居室を fetch する（存在検証も兼ねる）。
     */
    private DwellingUnitEntity findUnitForResident(Long residentId) {
        ResidentRegistryEntity resident = residentRepository.findById(residentId)
                .orElseThrow(() -> new BusinessException(ResidentErrorCode.RESIDENT_NOT_FOUND));
        return dwellingUnitRepository.findById(resident.getDwellingUnitId())
                .orElseThrow(() -> new BusinessException(ResidentErrorCode.DWELLING_UNIT_NOT_FOUND));
    }
}
