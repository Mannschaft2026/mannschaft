package com.mannschaft.app.performance.service;

import com.mannschaft.app.activity.FieldType;
import com.mannschaft.app.activity.entity.ActivityTemplateFieldEntity;
import com.mannschaft.app.activity.repository.ActivityTemplateFieldRepository;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.performance.AggregationType;
import com.mannschaft.app.performance.MetricDataType;
import com.mannschaft.app.performance.PerformanceErrorCode;
import com.mannschaft.app.performance.PerformanceMapper;
import com.mannschaft.app.performance.dto.CreateMetricRequest;
import com.mannschaft.app.performance.dto.FromTemplateRequest;
import com.mannschaft.app.performance.dto.FromTemplateResponse;
import com.mannschaft.app.performance.dto.LinkableFieldResponse;
import com.mannschaft.app.performance.dto.MetricResponse;
import com.mannschaft.app.performance.dto.SortOrderRequest;
import com.mannschaft.app.performance.dto.SortOrderResponse;
import com.mannschaft.app.performance.dto.TemplateListResponse;
import com.mannschaft.app.performance.dto.UpdateMetricRequest;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;
import com.mannschaft.app.performance.entity.PerformanceMetricTemplateEntity;
import com.mannschaft.app.performance.repository.PerformanceMetricRepository;
import com.mannschaft.app.performance.repository.PerformanceMetricTemplateRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * パフォーマンス指標サービス。指標定義のCRUD・テンプレート管理を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PerformanceMetricService {

    private static final int MAX_ACTIVE_METRICS = 30;

    /** F00.5 メンバーシップ・ロール判定のスコープ種別（チーム）。 */
    private static final String SCOPE_TEAM = "TEAM";

    private final PerformanceMetricRepository metricRepository;
    private final PerformanceMetricTemplateRepository templateRepository;
    private final ActivityTemplateFieldRepository activityTemplateFieldRepository;
    private final PerformanceMapper performanceMapper;
    private final AccessControlService accessControlService;

    /**
     * チームの指標定義一覧を取得する。
     *
     * @param teamId    チームID
     * @param viewScope 閲覧者に見える指標の範囲（呼び出し元のコントローラーが解決して渡す）
     * @return 指標レスポンスリスト
     */
    public List<MetricResponse> listMetrics(Long teamId, PerformanceMetricViewScope viewScope) {
        // 閲覧系の認可（読み取りの共通の門。親チーム上限を含む）は、コンストラクタ署名が凍結ストア（D-5）の照合キーに
        // 載っていて本クラスへ門を注入できないため、呼び出し元の PerformanceMetricController で行う（唯一の呼び出し元）。
        List<PerformanceMetricEntity> metrics = metricRepository.findByTeamIdOrderBySortOrderAsc(teamId).stream()
                .filter(viewScope::canViewDefinition).toList();
        return performanceMapper.toMetricResponseList(metrics);
    }

    /**
     * 指標定義を作成する。
     *
     * @param teamId      チームID
     * @param actorUserId 操作ユーザーID
     * @param request     作成リクエスト
     * @return 作成した指標レスポンス
     */
    @Transactional
    public MetricResponse createMetric(Long teamId, Long actorUserId, CreateMetricRequest request) {
        // 変更系（作成）: 作成先スコープ（path の teamId）で checkAdminOrAbove。
        accessControlService.checkAdminOrAbove(actorUserId, teamId, SCOPE_TEAM);

        long activeCount = metricRepository.countByTeamIdAndIsActiveTrue(teamId);
        if (activeCount >= MAX_ACTIVE_METRICS) {
            throw new BusinessException(PerformanceErrorCode.METRIC_LIMIT_EXCEEDED);
        }

        PerformanceMetricEntity entity = PerformanceMetricEntity.builder()
                .teamId(teamId)
                .name(request.getName())
                .unit(request.getUnit())
                .dataType(request.getDataType() != null ? EnumInputParser.parse(MetricDataType.class, request.getDataType(), "dataType") : MetricDataType.DECIMAL)
                .aggregationType(request.getAggregationType() != null ? EnumInputParser.parse(AggregationType.class, request.getAggregationType(), "aggregationType") : AggregationType.SUM)
                .description(request.getDescription())
                .groupName(request.getGroupName())
                .targetValue(request.getTargetValue())
                .minValue(request.getMinValue())
                .maxValue(request.getMaxValue())
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : 0)
                .isVisibleToMembers(request.getIsVisibleToMembers() != null ? request.getIsVisibleToMembers() : true)
                .isSelfRecordable(request.getIsSelfRecordable() != null ? request.getIsSelfRecordable() : false)
                .linkedActivityFieldId(request.getLinkedActivityFieldId())
                .build();

        entity = metricRepository.save(entity);
        return performanceMapper.toMetricResponse(entity);
    }

    /**
     * 指標定義を更新する。
     *
     * @param teamId      チームID
     * @param id          指標ID
     * @param actorUserId 操作ユーザーID
     * @param request     更新リクエスト
     * @return 更新した指標レスポンス
     */
    @Transactional
    public MetricResponse updateMetric(Long teamId, Long id, Long actorUserId, UpdateMetricRequest request) {
        // BOLA厳禁: findByIdAndTeamId で対象チーム配下の指標のみ取得（他チームの指標IDは404で秘匿）。
        PerformanceMetricEntity entity = metricRepository.findByIdAndTeamId(id, teamId)
                .orElseThrow(() -> new BusinessException(PerformanceErrorCode.METRIC_NOT_FOUND));
        // 変更系（更新）: entity 由来（fetch 済み）の teamId で checkAdminOrAbove。
        accessControlService.checkAdminOrAbove(actorUserId, entity.getTeamId(), SCOPE_TEAM);

        entity.update(
                request.getName(),
                request.getUnit(),
                request.getDataType() != null ? EnumInputParser.parse(MetricDataType.class, request.getDataType(), "dataType") : entity.getDataType(),
                request.getAggregationType() != null ? EnumInputParser.parse(AggregationType.class, request.getAggregationType(), "aggregationType") : entity.getAggregationType(),
                request.getDescription(),
                request.getGroupName(),
                request.getTargetValue(),
                request.getMinValue(),
                request.getMaxValue(),
                request.getSortOrder() != null ? request.getSortOrder() : entity.getSortOrder(),
                request.getIsVisibleToMembers() != null ? request.getIsVisibleToMembers() : entity.getIsVisibleToMembers(),
                request.getIsSelfRecordable() != null ? request.getIsSelfRecordable() : entity.getIsSelfRecordable(),
                request.getLinkedActivityFieldId()
        );

        entity = metricRepository.save(entity);
        return performanceMapper.toMetricResponse(entity);
    }

    /**
     * 指標定義を無効化する（論理削除）。
     *
     * @param teamId      チームID
     * @param id          指標ID
     * @param actorUserId 操作ユーザーID
     */
    @Transactional
    public void deactivateMetric(Long teamId, Long id, Long actorUserId) {
        // BOLA厳禁: findByIdAndTeamId で対象チーム配下の指標のみ取得（他チームの指標IDは404で秘匿）。
        PerformanceMetricEntity entity = metricRepository.findByIdAndTeamId(id, teamId)
                .orElseThrow(() -> new BusinessException(PerformanceErrorCode.METRIC_NOT_FOUND));
        // 変更系（無効化）: entity 由来の teamId で checkAdminOrAbove。
        accessControlService.checkAdminOrAbove(actorUserId, entity.getTeamId(), SCOPE_TEAM);
        entity.deactivate();
        metricRepository.save(entity);
    }

    /**
     * テンプレートから指標を一括作成する。
     *
     * @param teamId      チームID
     * @param actorUserId 操作ユーザーID
     * @param request     テンプレート適用リクエスト
     * @return 作成結果レスポンス
     */
    @Transactional
    public FromTemplateResponse createFromTemplate(Long teamId, Long actorUserId, FromTemplateRequest request) {
        // 変更系（テンプレ一括適用）: 作成先スコープ（path の teamId）で checkAdminOrAbove。
        accessControlService.checkAdminOrAbove(actorUserId, teamId, SCOPE_TEAM);

        List<PerformanceMetricTemplateEntity> templates =
                templateRepository.findBySportCategoryOrderBySortOrderAsc(request.getSportCategory());
        if (templates.isEmpty()) {
            throw new BusinessException(PerformanceErrorCode.TEMPLATE_NOT_FOUND);
        }

        Set<String> excludeNames = request.getExcludeNames() != null
                ? Set.copyOf(request.getExcludeNames())
                : Collections.emptySet();

        List<String> existingNames = metricRepository.findActiveNamesByTeamId(teamId);
        Set<String> existingNameSet = Set.copyOf(existingNames);

        List<PerformanceMetricTemplateEntity> toCreate = templates.stream()
                .filter(t -> !excludeNames.contains(t.getName()))
                .filter(t -> !existingNameSet.contains(t.getName()))
                .toList();

        long activeCount = metricRepository.countByTeamIdAndIsActiveTrue(teamId);
        if (activeCount + toCreate.size() > MAX_ACTIVE_METRICS) {
            throw new BusinessException(PerformanceErrorCode.METRIC_LIMIT_EXCEEDED);
        }

        List<PerformanceMetricEntity> created = new ArrayList<>();
        for (PerformanceMetricTemplateEntity template : toCreate) {
            PerformanceMetricEntity entity = PerformanceMetricEntity.builder()
                    .teamId(teamId)
                    .name(template.getName())
                    .unit(template.getUnit())
                    .dataType(template.getDataType())
                    .aggregationType(template.getAggregationType())
                    .description(template.getDescription())
                    .groupName(template.getGroupName())
                    .sortOrder(template.getSortOrder())
                    .minValue(template.getMinValue())
                    .maxValue(template.getMaxValue())
                    .isSelfRecordable(template.getIsSelfRecordable())
                    .build();
            created.add(metricRepository.save(entity));
        }

        return new FromTemplateResponse(
                created.size(),
                performanceMapper.toMetricResponseList(created)
        );
    }

    /**
     * 指標の並び順を一括更新する。
     *
     * @param teamId      チームID
     * @param actorUserId 操作ユーザーID
     * @param request     並び順更新リクエスト
     * @return 更新結果レスポンス
     */
    @Transactional
    public SortOrderResponse updateSortOrder(Long teamId, Long actorUserId, SortOrderRequest request) {
        // 変更系（並び順一括更新）: checkAdminOrAbove。個々のIDは下のループ内 findByIdAndTeamId で
        // 対象チーム配下のものだけに絞られる（他チームの指標IDは404）。
        accessControlService.checkAdminOrAbove(actorUserId, teamId, SCOPE_TEAM);

        Map<Long, Integer> orderMap = request.getOrders().stream()
                .collect(Collectors.toMap(SortOrderRequest.SortOrderEntry::getId, SortOrderRequest.SortOrderEntry::getSortOrder));

        int updated = 0;
        for (Map.Entry<Long, Integer> entry : orderMap.entrySet()) {
            PerformanceMetricEntity metric = metricRepository.findByIdAndTeamId(entry.getKey(), teamId)
                    .orElseThrow(() -> new BusinessException(PerformanceErrorCode.METRIC_NOT_FOUND));
            metric.updateSortOrder(entry.getValue());
            metricRepository.save(metric);
            updated++;
        }

        return new SortOrderResponse(updated);
    }

    /**
     * 指標テンプレート一覧を取得する。
     *
     * @param sportCategory スポーツカテゴリ（null の場合は全件）
     * @return テンプレート一覧レスポンス
     */
    public TemplateListResponse listTemplates(String sportCategory) {
        List<String> categories = templateRepository.findDistinctSportCategories();
        List<PerformanceMetricTemplateEntity> allTemplates;

        if (sportCategory != null && !sportCategory.isBlank()) {
            allTemplates = templateRepository.findBySportCategoryOrderBySortOrderAsc(sportCategory);
        } else {
            allTemplates = templateRepository.findAllByOrderBySportCategoryAscSortOrderAsc();
        }

        Map<String, List<PerformanceMetricTemplateEntity>> grouped = allTemplates.stream()
                .collect(Collectors.groupingBy(PerformanceMetricTemplateEntity::getSportCategory));

        List<TemplateListResponse.CategoryTemplates> templateList = grouped.entrySet().stream()
                .map(e -> new TemplateListResponse.CategoryTemplates(
                        e.getKey(),
                        e.getValue().stream().map(performanceMapper::toTemplateMetric).toList()
                ))
                .toList();

        return new TemplateListResponse(categories, templateList);
    }

    /**
     * 活動記録連携可能なカスタムフィールド一覧を取得する。
     * チームの活動テンプレートから NUMBER 型フィールドを取得し、既に連携済みのフィールドを除外する。
     *
     * @param teamId      チームID
     * @param actorUserId 操作ユーザーID
     * @return 連携可能フィールドリスト
     */
    public List<LinkableFieldResponse> listLinkableFields(Long teamId, Long actorUserId) {
        // 閲覧系の認可（読み取りの共通の門）は呼び出し元の PerformanceMetricController で行う（listMetrics と同じ理由）。

        // チームの活動テンプレートから NUMBER 型フィールドを取得
        List<ActivityTemplateFieldEntity> numberFields =
                activityTemplateFieldRepository.findByTeamIdAndFieldType(teamId, FieldType.NUMBER);

        // 既に連携済みのフィールドIDを収集
        Set<Long> linkedFieldIds = metricRepository.findByTeamIdAndIsActiveTrueOrderBySortOrderAsc(teamId)
                .stream()
                .map(PerformanceMetricEntity::getLinkedActivityFieldId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());

        // 未連携のフィールドのみ返却
        return numberFields.stream()
                .filter(f -> !linkedFieldIds.contains(f.getId()))
                .map(f -> new LinkableFieldResponse(f.getId(), f.getFieldLabel(), f.getUnit()))
                .toList();
    }

    /**
     * チームの指標エンティティを取得する（内部用）。
     */
    public PerformanceMetricEntity getMetricEntity(Long teamId, Long metricId) {
        return metricRepository.findByIdAndTeamId(metricId, teamId)
                .orElseThrow(() -> new BusinessException(PerformanceErrorCode.METRIC_NOT_FOUND));
    }

    /**
     * チームの有効な指標一覧を取得する（内部用）。
     */
    public List<PerformanceMetricEntity> getActiveMetrics(Long teamId) {
        return metricRepository.findByTeamIdAndIsActiveTrueOrderBySortOrderAsc(teamId);
    }

    /**
     * チームのメンバー公開指標一覧を取得する（内部用）。
     */
    public List<PerformanceMetricEntity> getVisibleMetrics(Long teamId) {
        return metricRepository.findByTeamIdAndIsVisibleToMembersTrueOrderBySortOrderAsc(teamId);
    }
}
