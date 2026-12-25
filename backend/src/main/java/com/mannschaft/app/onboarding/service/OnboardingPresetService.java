package com.mannschaft.app.onboarding.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.onboarding.OnboardingErrorCode;
import com.mannschaft.app.onboarding.OnboardingMapper;
import com.mannschaft.app.onboarding.OnboardingPresetCategory;
import com.mannschaft.app.onboarding.dto.*;
import com.mannschaft.app.onboarding.entity.SystemOnboardingPresetEntity;
import com.mannschaft.app.onboarding.repository.SystemOnboardingPresetRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * システムオンボーディングプリセット管理サービス。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class OnboardingPresetService {

    private final SystemOnboardingPresetRepository presetRepository;
    private final OnboardingMapper mapper;
    private final OnboardingPresetStepsReader stepsReader;

    /**
     * プリセットを作成する（SYSTEM_ADMIN用）。
     */
    @Transactional
    public PresetResponse create(CreatePresetRequest request, Long userId) {
        stepsReader.read(request.stepsJson());
        SystemOnboardingPresetEntity entity = SystemOnboardingPresetEntity.builder()
                .name(request.name())
                .description(request.description())
                .category(request.category())
                .welcomeMessage(request.welcomeMessage())
                .isOrderEnforced(request.isOrderEnforced() != null ? request.isOrderEnforced() : false)
                .deadlineDays(request.deadlineDays() != null ? request.deadlineDays().shortValue() : null)
                .stepsJson(request.stepsJson())
                .isActive(true)
                .sortOrder(0)
                .createdBy(userId)
                .build();

        SystemOnboardingPresetEntity saved = presetRepository.save(entity);
        log.info("オンボーディングプリセット作成: id={}, name={}", saved.getId(), saved.getName());
        return mapper.toPresetResponse(saved);
    }

    /**
     * プリセットを更新する。
     */
    @Transactional
    public PresetResponse update(Long presetId, UpdatePresetRequest request) {
        if (request.stepsJson() != null) {
            stepsReader.read(request.stepsJson());
        }
        SystemOnboardingPresetEntity entity = findPresetOrThrow(presetId);

        // managed entity を直接ミューテートして主キー・@Version を保持する（toBuilder().build() は id 欠落で INSERT 化＝行重複を招くため使用しない）
        entity.applyUpdate(
                request.name(),
                request.description(),
                request.category(),
                request.welcomeMessage(),
                request.isOrderEnforced(),
                request.deadlineDays() != null ? request.deadlineDays().shortValue() : null,
                request.stepsJson(),
                request.isActive(),
                request.sortOrder());

        SystemOnboardingPresetEntity saved = presetRepository.save(entity);
        log.info("オンボーディングプリセット更新: id={}", presetId);
        return mapper.toPresetResponse(saved);
    }

    /**
     * プリセットを論理削除する。
     */
    @Transactional
    public void delete(Long presetId) {
        SystemOnboardingPresetEntity entity = findPresetOrThrow(presetId);
        entity.softDelete();
        presetRepository.save(entity);
        log.info("オンボーディングプリセット削除: id={}", presetId);
    }

    /**
     * プリセット詳細を取得する。
     */
    public PresetResponse getById(Long presetId) {
        return mapper.toPresetResponse(findPresetOrThrow(presetId));
    }

    /**
     * SYSTEM_ADMIN用全件一覧を取得する。
     */
    public List<PresetResponse> listAll() {
        return mapper.toPresetResponseList(presetRepository.findAll());
    }

    /**
     * ADMIN用カタログ一覧を取得する（isActive=trueのみ）。
     */
    public List<PresetCatalogResponse> listCatalog() {
        return toCatalog(
                presetRepository.findByIsActiveTrueAndDeletedAtIsNullOrderBySortOrder());
    }

    /**
     * カテゴリ別カタログ一覧を取得する。
     */
    public List<PresetCatalogResponse> listCatalogByCategory(OnboardingPresetCategory category) {
        return toCatalog(
                presetRepository.findByCategoryAndIsActiveTrueAndDeletedAtIsNull(category));
    }

    private List<PresetCatalogResponse> toCatalog(List<SystemOnboardingPresetEntity> presets) {
        return presets.stream().map(this::toCatalogEntry).flatMap(Optional::stream).toList();
    }

    /**
     * 検査を入れる前に保存された壊れた定義が 1 件あっても、ほかのプリセットまで選べなくしない。
     * 選んでもテンプレートを作れないため一覧からは外し、直せるように ERROR で残す（管理用の一覧には出る）。
     */
    private Optional<PresetCatalogResponse> toCatalogEntry(SystemOnboardingPresetEntity preset) {
        try {
            return Optional.of(mapper.toPresetCatalogResponse(preset, stepsReader.read(preset.getStepsJson())));
        } catch (BusinessException e) {
            log.error("オンボーディングプリセットのステップ定義が壊れているためカタログから除外: id={}", preset.getId(), e);
            return Optional.empty();
        }
    }

    private SystemOnboardingPresetEntity findPresetOrThrow(Long presetId) {
        return presetRepository.findById(presetId)
                .orElseThrow(() -> new BusinessException(OnboardingErrorCode.ONBOARDING_012));
    }
}
