package com.mannschaft.app.template.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.template.TemplateErrorCode;
import com.mannschaft.app.template.dto.CreateTemplateRequest;
import com.mannschaft.app.template.dto.ModuleSummaryResponse;
import com.mannschaft.app.template.dto.TemplateResponse;
import com.mannschaft.app.template.dto.UpdateLevelAvailabilityRequest;
import com.mannschaft.app.template.dto.UpdateModuleActiveRequest;
import com.mannschaft.app.template.dto.UpdateModulePaidPlanRequest;
import com.mannschaft.app.template.dto.UpdateTemplateRequest;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.ModuleLevelAvailabilityEntity;
import com.mannschaft.app.template.entity.TeamTemplateEntity;
import com.mannschaft.app.template.entity.TemplateModuleEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.ModuleLevelAvailabilityRepository;
import com.mannschaft.app.template.repository.TeamTemplateRepository;
import com.mannschaft.app.template.repository.TemplateModuleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * SYSTEM_ADMIN向けテンプレート・モジュール管理サービス。
 * テンプレートCRUD・モジュールCRUD・レベル別利用可否更新を提供する。
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class SystemAdminTemplateService {

    /** slug の一意制約名（V2.017）。 */
    private static final String SLUG_CONSTRAINT = "uq_team_templates_slug";

    private final TeamTemplateRepository teamTemplateRepository;
    private final TemplateModuleRepository templateModuleRepository;
    private final ModuleDefinitionRepository moduleDefinitionRepository;
    private final ModuleLevelAvailabilityRepository moduleLevelAvailabilityRepository;

    /**
     * テンプレート一覧を取得する。無効なものも含み、論理削除済みは含まない。
     * テンプレート数によらず SQL は3回（テンプレート・紐付け・モジュール定義）。
     *
     * @return テンプレート一覧（ID 順）
     */
    public ApiResponse<List<TemplateResponse>> listTemplates() {
        List<TeamTemplateEntity> templates = teamTemplateRepository.findAll(Sort.by("id"));
        if (templates.isEmpty()) {
            return ApiResponse.of(List.of());
        }
        List<TemplateModuleEntity> links = templateModuleRepository.findByTemplateIdIn(
                templates.stream().map(TeamTemplateEntity::getId).toList());
        Map<Long, ModuleDefinitionEntity> modules = findModules(links);
        Map<Long, List<TemplateModuleEntity>> linksByTemplate = links.stream()
                .collect(Collectors.groupingBy(TemplateModuleEntity::getTemplateId));
        return ApiResponse.of(templates.stream()
                .map(t -> toResponse(t, toSummaries(linksByTemplate.getOrDefault(t.getId(), List.of()), modules)))
                .toList());
    }

    /**
     * テンプレートを作成する。
     *
     * @param request 作成リクエスト
     * @param userId  操作ユーザーID
     * @return テンプレート詳細レスポンス
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = TemplateService.TEMPLATE_CATALOG_CACHE, allEntries = true),
            @CacheEvict(value = "templateDetail", allEntries = true),
            @CacheEvict(value = "templateModules", allEntries = true)
    })
    public ApiResponse<TemplateResponse> createTemplate(CreateTemplateRequest request, Long userId) {
        if (teamTemplateRepository.countBySlugIncludingDeleted(request.getSlug()) > 0) {
            throw new BusinessException(TemplateErrorCode.TMPL_007);
        }
        LinkedHashSet<Long> moduleIds = verifiedModuleIds(request.getModuleIds());

        TeamTemplateEntity template = TeamTemplateEntity.builder()
                .name(request.getName())
                .slug(request.getSlug())
                .description(request.getDescription())
                .category(request.getCategory())
                .isActive(true)
                .createdBy(userId)
                .build();
        saveNewTemplate(template);
        saveModuleLinks(template.getId(), moduleIds);

        log.info("テンプレート作成完了: templateId={}, userId={}", template.getId(), userId);
        List<ModuleSummaryResponse> modules = getModuleSummaries(template.getId());
        return ApiResponse.of(toResponse(template, modules));
    }

    /**
     * テンプレートを更新する。
     *
     * @param id      テンプレートID
     * @param request 更新リクエスト
     * @return テンプレート詳細レスポンス
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = TemplateService.TEMPLATE_CATALOG_CACHE, allEntries = true),
            @CacheEvict(value = "templateDetail", key = "#id"),
            @CacheEvict(value = "templateModules", key = "#id")
    })
    public ApiResponse<TemplateResponse> updateTemplate(Long id, UpdateTemplateRequest request) {
        TeamTemplateEntity template = findTemplateOrThrow(id);
        LinkedHashSet<Long> moduleIds = request.getModuleIds() == null
                ? null
                : verifiedModuleIds(request.getModuleIds());

        template.applyUpdate(
                request.getName(),
                request.getDescription(),
                request.getIconUrl(),
                request.getCategory(),
                request.getIsActive());
        teamTemplateRepository.save(template);

        if (moduleIds != null) {
            // 既存紐付けを削除して再作成
            templateModuleRepository.deleteAll(templateModuleRepository.findByTemplateId(id));
            // Hibernate は INSERT を DELETE より先に流すため、同じモジュールを残すと一意制約に当たる
            templateModuleRepository.flush();
            saveModuleLinks(id, moduleIds);
        }

        log.info("テンプレート更新完了: templateId={}", id);
        List<ModuleSummaryResponse> modules = getModuleSummaries(id);
        return ApiResponse.of(toResponse(template, modules));
    }

    /**
     * テンプレートを論理削除する。
     *
     * @param id テンプレートID
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = TemplateService.TEMPLATE_CATALOG_CACHE, allEntries = true),
            @CacheEvict(value = "templateDetail", key = "#id"),
            @CacheEvict(value = "templateModules", key = "#id")
    })
    public void deleteTemplate(Long id) {
        TeamTemplateEntity template = findTemplateOrThrow(id);
        template.softDelete();
        log.info("テンプレート削除完了: templateId={}", id);
    }

    /**
     * モジュールのレベル別利用可否を更新する。
     *
     * @param moduleId モジュールID
     * @param request  更新リクエスト
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "moduleCatalog", allEntries = true),
            @CacheEvict(value = "moduleDetail", key = "#moduleId")
    })
    public void updateLevelAvailability(Long moduleId, UpdateLevelAvailabilityRequest request) {
        moduleDefinitionRepository.findById(moduleId)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_002));

        ModuleLevelAvailabilityEntity.Level level = EnumInputParser.parse(ModuleLevelAvailabilityEntity.Level.class, request.getLevel(), "level");
        ModuleLevelAvailabilityEntity availability = moduleLevelAvailabilityRepository
                .findByModuleIdAndLevel(moduleId, level)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_002));

        availability.applyUpdate(request.isAvailable());
        moduleLevelAvailabilityRepository.save(availability);

        log.info("レベル別利用可否更新完了: moduleId={}, level={}, isAvailable={}", moduleId, request.getLevel(), request.isAvailable());
    }

    /**
     * モジュールの有料プラン要否を更新する（SYSTEM_ADMIN操作）。
     * {@code updateLevelAvailability} と同じ作法（{@code findById}→{@code TMPL_002}・
     * {@code moduleCatalog}/{@code moduleDetail} キャッシュ evict）を踏襲する。
     *
     * @param moduleId モジュールID
     * @param request  更新リクエスト
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "moduleCatalog", allEntries = true),
            @CacheEvict(value = "moduleDetail", key = "#moduleId")
    })
    public void updateModulePaidPlan(Long moduleId, UpdateModulePaidPlanRequest request) {
        ModuleDefinitionEntity module = moduleDefinitionRepository.findById(moduleId)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_002));

        module.applyRequiresPaidPlan(request.getRequiresPaidPlan());
        moduleDefinitionRepository.save(module);

        log.info("モジュール有料プラン要否更新完了: moduleId={}, requiresPaidPlan={}",
                moduleId, request.getRequiresPaidPlan());
    }

    /**
     * モジュールの有効/無効を更新する（SYSTEM_ADMIN操作）。
     * {@code updateLevelAvailability} と同じ作法を踏襲する。
     *
     * @param moduleId モジュールID
     * @param request  更新リクエスト
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "moduleCatalog", allEntries = true),
            @CacheEvict(value = "moduleDetail", key = "#moduleId")
    })
    public void updateModuleActive(Long moduleId, UpdateModuleActiveRequest request) {
        ModuleDefinitionEntity module = moduleDefinitionRepository.findById(moduleId)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_002));

        module.applyActive(request.getIsActive());
        moduleDefinitionRepository.save(module);

        log.info("モジュール有効/無効更新完了: moduleId={}, isActive={}",
                moduleId, request.getIsActive());
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private TeamTemplateEntity findTemplateOrThrow(Long id) {
        return teamTemplateRepository.findById(id)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_001));
    }

    /** 指定されたモジュール ID を重複排除し、すべて存在することを確かめる（保存の前に呼ぶこと）。 */
    private LinkedHashSet<Long> verifiedModuleIds(List<Long> requested) {
        if (requested == null) {
            return new LinkedHashSet<>();
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>(requested);
        if (moduleDefinitionRepository.findAllById(ids).size() != ids.size()) {
            throw new BusinessException(TemplateErrorCode.TMPL_002);
        }
        return ids;
    }

    /** 保存し、slug の一意制約違反（事前確認をすり抜けた同時作成）だけを 409 TMPL_007 に畳む。 */
    private void saveNewTemplate(TeamTemplateEntity template) {
        try {
            teamTemplateRepository.saveAndFlush(template);
        } catch (DataIntegrityViolationException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t.getMessage() != null && t.getMessage().contains(SLUG_CONSTRAINT)) {
                    throw new BusinessException(TemplateErrorCode.TMPL_007, e);
                }
            }
            throw e;
        }
    }

    private void saveModuleLinks(Long templateId, LinkedHashSet<Long> moduleIds) {
        for (Long moduleId : moduleIds) {
            templateModuleRepository.save(TemplateModuleEntity.builder()
                    .templateId(templateId)
                    .moduleId(moduleId)
                    .build());
        }
    }

    private List<ModuleSummaryResponse> getModuleSummaries(Long templateId) {
        List<TemplateModuleEntity> links = templateModuleRepository.findByTemplateId(templateId);
        return toSummaries(links, findModules(links));
    }

    private Map<Long, ModuleDefinitionEntity> findModules(List<TemplateModuleEntity> links) {
        List<Long> ids = links.stream().map(TemplateModuleEntity::getModuleId).distinct().toList();
        return moduleDefinitionRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(ModuleDefinitionEntity::getId, Function.identity()));
    }

    /** 紐付けの登録順に並べる。論理削除されたモジュールは除く。 */
    private List<ModuleSummaryResponse> toSummaries(
            List<TemplateModuleEntity> links, Map<Long, ModuleDefinitionEntity> modules) {
        return links.stream()
                .sorted(Comparator.comparing(TemplateModuleEntity::getId,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(link -> modules.get(link.getModuleId()))
                .filter(Objects::nonNull)
                .map(m -> new ModuleSummaryResponse(
                        m.getId(), m.getName(), m.getSlug(), m.getModuleType().name()))
                .toList();
    }

    private TemplateResponse toResponse(TeamTemplateEntity template, List<ModuleSummaryResponse> modules) {
        return new TemplateResponse(
                template.getId(),
                template.getName(),
                template.getSlug(),
                template.getDescription(),
                template.getIconUrl(),
                template.getCategory(),
                template.getIsActive(),
                modules,
                template.getCreatedAt());
    }
}
