package com.mannschaft.app.chart.service;

import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import com.mannschaft.app.chart.ChartMapper;
import com.mannschaft.app.chart.ChartPhotoUrlProvider;
import com.mannschaft.app.chart.dto.ChartBodyMarkResponse;
import com.mannschaft.app.chart.dto.ChartFormulaResponse;
import com.mannschaft.app.chart.dto.ChartPhotoResponse;
import com.mannschaft.app.chart.dto.ChartRecordResponse;
import com.mannschaft.app.chart.dto.CustomFieldValueResponse;
import com.mannschaft.app.chart.entity.ChartBodyMarkEntity;
import com.mannschaft.app.chart.entity.ChartCustomFieldEntity;
import com.mannschaft.app.chart.entity.ChartCustomValueEntity;
import com.mannschaft.app.chart.entity.ChartFormulaEntity;
import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.entity.ChartSectionSettingEntity;
import com.mannschaft.app.chart.repository.ChartBodyMarkRepository;
import com.mannschaft.app.chart.repository.ChartCustomFieldRepository;
import com.mannschaft.app.chart.repository.ChartCustomValueRepository;
import com.mannschaft.app.chart.repository.ChartFormulaRepository;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartSectionSettingRepository;
import com.mannschaft.app.common.NameResolverService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 認可済みカルテから閲覧可能な写真だけを含む応答を組み立てる。 */
@Component
@RequiredArgsConstructor
public class ChartResponseBuilder {
    private final ChartSectionSettingRepository sectionSettingRepository;
    private final ChartCustomValueRepository customValueRepository;
    private final ChartCustomFieldRepository customFieldRepository;
    private final ChartPhotoRepository photoRepository;
    private final ChartFormulaRepository formulaRepository;
    private final ChartBodyMarkRepository bodyMarkRepository;
    private final ChartMapper chartMapper;
    private final ChartPhotoUrlProvider photoUrlProvider;
    private final NameResolverService nameResolverService;

    ChartRecordResponse buildChartResponse(ChartRecordEntity entity, boolean staff, Long actorUserId) {
        // セクション設定
        List<ChartSectionSettingEntity> sectionSettings = sectionSettingRepository.findByTeamId(entity.getTeamId());
        Map<String, Boolean> sectionsEnabled = new HashMap<>();
        sectionSettings.forEach(s -> sectionsEnabled.put(s.getSectionType(), s.getIsEnabled()));

        // カスタムフィールド値
        List<ChartCustomValueEntity> values = customValueRepository.findByChartRecordId(entity.getId());
        List<CustomFieldValueResponse> customFieldValues = values.stream()
                .map(v -> {
                    ChartCustomFieldEntity field = customFieldRepository.findById(v.getFieldId()).orElse(null);
                    if (field == null) return null;
                    return chartMapper.toCustomFieldValueResponse(v, field);
                })
                .filter(v -> v != null)
                .collect(Collectors.toList());

        // 写真
        List<ChartPhotoEntity> photos = photoRepository.findByChartRecordIdOrderBySortOrder(entity.getId());
        boolean maskPhotoUrl = SupportAccessContextHolder.isActive();
        List<ChartPhotoResponse> photoResponses = photos.stream()
                .filter(p -> staff || (actorUserId.equals(entity.getCustomerUserId())
                        && Boolean.TRUE.equals(entity.getIsSharedToCustomer())
                        && Boolean.TRUE.equals(p.getIsSharedToCustomer())))
                .map(p -> {
                    // F10.9 サポート閲覧（代理）中は署名 URL（写真の取得に使える資格情報）だけをマスクし、本文は返す。
                    if (maskPhotoUrl) {
                        return chartMapper.toPhotoResponse(p, null, null);
                    }
                    var expiresAt = photoUrlProvider.getExpiresAt();
                    return chartMapper.toPhotoResponse(p, photoUrlProvider.generateSignedUrl(p.getS3Key()), expiresAt);
                })
                .collect(Collectors.toList());

        // 薬剤レシピ
        List<ChartFormulaEntity> formulas = formulaRepository.findByChartRecordIdOrderBySortOrder(entity.getId());
        List<ChartFormulaResponse> formulaResponses = chartMapper.toFormulaResponseList(formulas);

        // 身体チャート
        List<ChartBodyMarkEntity> bodyMarks = bodyMarkRepository.findByChartRecordId(entity.getId());
        List<ChartBodyMarkResponse> bodyMarkResponses = chartMapper.toBodyMarkResponseList(bodyMarks);

        return chartMapper.toChartRecordResponse(
                entity,
                nameResolverService.resolveUserDisplayName(entity.getCustomerUserId()),
                nameResolverService.resolveUserDisplayName(entity.getStaffUserId()),
                sectionsEnabled,
                customFieldValues,
                photoResponses,
                formulaResponses,
                bodyMarkResponses
        );
    }
}
