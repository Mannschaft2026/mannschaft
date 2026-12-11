package com.mannschaft.app.tournament.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.tournament.StatAggregationType;
import com.mannschaft.app.tournament.StatDataType;
import com.mannschaft.app.tournament.TiebreakerCriteria;
import com.mannschaft.app.tournament.TiebreakerDirection;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.TournamentMapper;
import com.mannschaft.app.tournament.dto.CreateTemplateRequest;
import com.mannschaft.app.tournament.dto.StatDefResponse;
import com.mannschaft.app.tournament.dto.TemplateResponse;
import com.mannschaft.app.tournament.dto.TiebreakerResponse;
import com.mannschaft.app.tournament.dto.UpdateTemplateRequest;
import com.mannschaft.app.tournament.entity.SystemTournamentPresetEntity;
import com.mannschaft.app.tournament.entity.SystemTournamentPresetStatDefEntity;
import com.mannschaft.app.tournament.entity.SystemTournamentPresetTiebreakerEntity;
import com.mannschaft.app.tournament.entity.TournamentTemplateEntity;
import com.mannschaft.app.tournament.entity.TournamentTemplateStatDefEntity;
import com.mannschaft.app.tournament.entity.TournamentTemplateTiebreakerEntity;
import com.mannschaft.app.tournament.repository.SystemTournamentPresetRepository;
import com.mannschaft.app.tournament.repository.SystemTournamentPresetStatDefRepository;
import com.mannschaft.app.tournament.repository.SystemTournamentPresetTiebreakerRepository;
import com.mannschaft.app.tournament.repository.TournamentTemplateRepository;
import com.mannschaft.app.tournament.repository.TournamentTemplateStatDefRepository;
import com.mannschaft.app.tournament.repository.TournamentTemplateTiebreakerRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * テンプレート管理サービス。
 *
 * <h2>認可（認可根治戦役 Wave2 トランシェ2C）</h2>
 * <p>従来は認可が完全に欠落しており、認証さえあれば他組織のテンプレートを閲覧/更新/削除できる
 * IDOR/BOLA の穴だった（findTemplateOrThrow が全テナント串刺しの findById）。閲覧は組織メンバー、
 * 変更（作成/更新/削除）は主催組織 ADMIN/DEPUTY_ADMIN を要求し、templateId は必ず path orgId
 * 配下であることを束縛検証する（他組織の templateId を自組織 URL に指定した越境を 404 で遮断）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TournamentTemplateService {

    private final TournamentTemplateRepository templateRepository;
    private final TournamentTemplateTiebreakerRepository tiebreakerRepository;
    private final TournamentTemplateStatDefRepository statDefRepository;
    private final SystemTournamentPresetRepository presetRepository;
    private final SystemTournamentPresetTiebreakerRepository presetTiebreakerRepository;
    private final SystemTournamentPresetStatDefRepository presetStatDefRepository;
    private final TournamentMapper mapper;
    private final AccessControlService accessControlService;
    /** 閲覧の在籍確認を共通の門へ（組織スコープでは checkMembership と同一。CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * テンプレート一覧を取得する（閲覧系）。組織メンバーであることを要求する。
     */
    public Page<TemplateResponse> listTemplates(Long orgId, Long userId, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(userId, orgId, "ORGANIZATION");
        return templateRepository.findByOrganizationIdOrderByCreatedAtDesc(orgId, pageable)
                .map(entity -> mapper.toTemplateResponse(entity,
                        List.of(), List.of()));
    }

    /**
     * テンプレート詳細を取得する（閲覧系）。組織メンバーであることを要求し、
     * templateId が path orgId 配下であることを束縛検証する（他組織 templateId の越境を 404 で遮断）。
     */
    public TemplateResponse getTemplate(Long orgId, Long templateId, Long userId) {
        scopeContentAccessGate.checkScopeContentAccess(userId, orgId, "ORGANIZATION");
        findTemplateInOrgOrThrow(orgId, templateId);
        return buildTemplateResponse(templateId);
    }

    /** 内部専用: 認可済みの文脈からのみ呼ぶこと（作成/更新直後のレスポンス構築等）。 */
    private TemplateResponse buildTemplateResponse(Long templateId) {
        TournamentTemplateEntity template = findTemplateOrThrow(templateId);
        List<TiebreakerResponse> tiebreakers = tiebreakerRepository
                .findByTemplateIdOrderByPriorityAsc(templateId)
                .stream().map(mapper::toTiebreakerResponse).toList();
        List<StatDefResponse> statDefs = statDefRepository
                .findByTemplateIdOrderBySortOrderAsc(templateId)
                .stream().map(mapper::toStatDefResponse).toList();
        return mapper.toTemplateResponse(template, tiebreakers, statDefs);
    }

    /**
     * テンプレートを作成する（変更系）。主催組織 ADMIN/DEPUTY_ADMIN を要求する。
     */
    @Transactional
    public TemplateResponse createTemplate(Long orgId, Long userId, CreateTemplateRequest request) {
        accessControlService.checkAdminOrAbove(userId, orgId, "ORGANIZATION");
        TournamentTemplateEntity template = TournamentTemplateEntity.builder()
                .organizationId(orgId)
                .name(request.getName())
                .description(request.getDescription())
                .icon(request.getIcon())
                .supportedFormats(request.getSupportedFormats())
                .winPoints(request.getWinPoints() != null ? request.getWinPoints() : 3)
                .drawPoints(request.getDrawPoints() != null ? request.getDrawPoints() : 1)
                .lossPoints(request.getLossPoints() != null ? request.getLossPoints() : 0)
                .hasDraw(request.getHasDraw() != null ? request.getHasDraw() : true)
                .hasSets(request.getHasSets() != null ? request.getHasSets() : false)
                .setsToWin(request.getSetsToWin())
                .hasExtraTime(request.getHasExtraTime() != null ? request.getHasExtraTime() : false)
                .hasPenalties(request.getHasPenalties() != null ? request.getHasPenalties() : false)
                .scoreUnitLabel(request.getScoreUnitLabel() != null ? request.getScoreUnitLabel() : "点")
                .bonusPointRules(request.getBonusPointRules())
                .createdBy(userId)
                .build();
        template = templateRepository.save(template);

        saveTemplateTiebreakers(template.getId(), request.getTiebreakers());
        saveTemplateStatDefs(template.getId(), request.getStatDefs());

        return buildTemplateResponse(template.getId());
    }

    /**
     * プリセットから複製してテンプレートを作成する（変更系）。主催組織 ADMIN/DEPUTY_ADMIN を要求する。
     */
    @Transactional
    public TemplateResponse cloneFromPreset(Long orgId, Long userId, Long presetId) {
        accessControlService.checkAdminOrAbove(userId, orgId, "ORGANIZATION");
        SystemTournamentPresetEntity preset = presetRepository.findById(presetId)
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.PRESET_NOT_FOUND));

        TournamentTemplateEntity template = TournamentTemplateEntity.builder()
                .organizationId(orgId)
                .sourcePresetId(presetId)
                .name(preset.getName())
                .description(preset.getDescription())
                .icon(preset.getIcon())
                .supportedFormats(preset.getSupportedFormats())
                .winPoints(preset.getWinPoints())
                .drawPoints(preset.getDrawPoints())
                .lossPoints(preset.getLossPoints())
                .hasDraw(preset.getHasDraw())
                .hasSets(preset.getHasSets())
                .setsToWin(preset.getSetsToWin())
                .hasExtraTime(preset.getHasExtraTime())
                .hasPenalties(preset.getHasPenalties())
                .scoreUnitLabel(preset.getScoreUnitLabel())
                .bonusPointRules(preset.getBonusPointRules())
                .createdBy(userId)
                .build();
        template = templateRepository.save(template);

        // タイブレークをコピー
        Long templateId = template.getId();
        List<SystemTournamentPresetTiebreakerEntity> presetTiebreakers =
                presetTiebreakerRepository.findByPresetIdOrderByPriorityAsc(presetId);
        presetTiebreakers.forEach(ptb -> tiebreakerRepository.save(
                TournamentTemplateTiebreakerEntity.builder()
                        .templateId(templateId)
                        .priority(ptb.getPriority())
                        .criteria(ptb.getCriteria())
                        .direction(ptb.getDirection())
                        .build()));

        // 成績項目をコピー
        List<SystemTournamentPresetStatDefEntity> presetStatDefs =
                presetStatDefRepository.findByPresetIdOrderBySortOrderAsc(presetId);
        presetStatDefs.forEach(psd -> statDefRepository.save(
                TournamentTemplateStatDefEntity.builder()
                        .templateId(templateId)
                        .name(psd.getName())
                        .statKey(psd.getStatKey())
                        .unit(psd.getUnit())
                        .dataType(psd.getDataType())
                        .aggregationType(psd.getAggregationType())
                        .isRankingTarget(psd.getIsRankingTarget())
                        .rankingLabel(psd.getRankingLabel())
                        .sortOrder(psd.getSortOrder())
                        .build()));

        return buildTemplateResponse(templateId);
    }

    /**
     * テンプレートを更新する（変更系）。templateId が path orgId 配下であることを束縛検証した上で
     * 主催組織 ADMIN/DEPUTY_ADMIN を要求する（BOLA 是正）。
     */
    @Transactional
    public TemplateResponse updateTemplate(Long orgId, Long templateId, Long userId, UpdateTemplateRequest request) {
        TournamentTemplateEntity template = findTemplateInOrgOrThrow(orgId, templateId);
        accessControlService.checkAdminOrAbove(userId, orgId, "ORGANIZATION");
        template.update(
                request.getName() != null ? request.getName() : template.getName(),
                request.getDescription() != null ? request.getDescription() : template.getDescription(),
                request.getIcon() != null ? request.getIcon() : template.getIcon(),
                request.getSupportedFormats() != null ? request.getSupportedFormats() : template.getSupportedFormats(),
                request.getWinPoints() != null ? request.getWinPoints() : template.getWinPoints(),
                request.getDrawPoints() != null ? request.getDrawPoints() : template.getDrawPoints(),
                request.getLossPoints() != null ? request.getLossPoints() : template.getLossPoints(),
                request.getHasDraw() != null ? request.getHasDraw() : template.getHasDraw(),
                request.getHasSets() != null ? request.getHasSets() : template.getHasSets(),
                request.getSetsToWin(),
                request.getHasExtraTime() != null ? request.getHasExtraTime() : template.getHasExtraTime(),
                request.getHasPenalties() != null ? request.getHasPenalties() : template.getHasPenalties(),
                request.getScoreUnitLabel() != null ? request.getScoreUnitLabel() : template.getScoreUnitLabel(),
                request.getBonusPointRules());
        templateRepository.save(template);

        if (request.getTiebreakers() != null) {
            tiebreakerRepository.deleteByTemplateId(templateId);
            saveTemplateTiebreakers(templateId, request.getTiebreakers());
        }
        if (request.getStatDefs() != null) {
            statDefRepository.deleteByTemplateId(templateId);
            saveTemplateStatDefs(templateId, request.getStatDefs());
        }

        return buildTemplateResponse(templateId);
    }

    /**
     * テンプレートを論理削除する（変更系）。templateId が path orgId 配下であることを束縛検証した上で
     * 主催組織 ADMIN/DEPUTY_ADMIN を要求する（BOLA 是正）。
     */
    @Transactional
    public void deleteTemplate(Long orgId, Long templateId, Long userId) {
        TournamentTemplateEntity template = findTemplateInOrgOrThrow(orgId, templateId);
        accessControlService.checkAdminOrAbove(userId, orgId, "ORGANIZATION");
        template.softDelete();
        templateRepository.save(template);
    }

    TournamentTemplateEntity findTemplateOrThrow(Long templateId) {
        return templateRepository.findById(templateId)
                .orElseThrow(() -> new BusinessException(TournamentErrorCode.TEMPLATE_NOT_FOUND));
    }

    /**
     * テンプレートが path orgId 配下であることを検証する（BOLA 対策・IDOR 対策で 404 に統一）。
     */
    private TournamentTemplateEntity findTemplateInOrgOrThrow(Long orgId, Long templateId) {
        TournamentTemplateEntity template = findTemplateOrThrow(templateId);
        if (!template.getOrganizationId().equals(orgId)) {
            throw new BusinessException(TournamentErrorCode.TEMPLATE_NOT_FOUND);
        }
        return template;
    }

    private void saveTemplateTiebreakers(Long templateId,
                                         List<com.mannschaft.app.tournament.dto.TiebreakerRequest> requests) {
        if (requests == null) return;
        requests.forEach(req -> tiebreakerRepository.save(
                TournamentTemplateTiebreakerEntity.builder()
                        .templateId(templateId)
                        .priority(req.getPriority())
                        .criteria(EnumInputParser.parse(TiebreakerCriteria.class, req.getCriteria(), "criteria"))
                        .direction(req.getDirection() != null
                                ? EnumInputParser.parse(TiebreakerDirection.class, req.getDirection(), "direction")
                                : TiebreakerDirection.DESC)
                        .build()));
    }

    private void saveTemplateStatDefs(Long templateId,
                                      List<com.mannschaft.app.tournament.dto.StatDefRequest> requests) {
        if (requests == null) return;
        requests.forEach(req -> statDefRepository.save(
                TournamentTemplateStatDefEntity.builder()
                        .templateId(templateId)
                        .name(req.getName())
                        .statKey(req.getStatKey())
                        .unit(req.getUnit())
                        .dataType(req.getDataType() != null
                                ? EnumInputParser.parse(StatDataType.class, req.getDataType(), "dataType")
                                : StatDataType.INTEGER)
                        .aggregationType(req.getAggregationType() != null
                                ? EnumInputParser.parse(StatAggregationType.class, req.getAggregationType(), "aggregationType")
                                : StatAggregationType.SUM)
                        .isRankingTarget(req.getIsRankingTarget() != null ? req.getIsRankingTarget() : true)
                        .rankingLabel(req.getRankingLabel())
                        .sortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0)
                        .build()));
    }
}
