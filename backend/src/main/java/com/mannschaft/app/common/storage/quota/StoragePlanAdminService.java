package com.mannschaft.app.common.storage.quota;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.storage.quota.dto.StoragePlanAdminResponse;
import com.mannschaft.app.common.storage.quota.dto.SystemStorageUsageResponse;
import com.mannschaft.app.common.storage.quota.dto.UpdateStoragePlanRequest;
import com.mannschaft.app.common.storage.quota.entity.StoragePlanEntity;
import com.mannschaft.app.common.storage.quota.repository.StoragePlanRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository;
import com.mannschaft.app.common.storage.quota.repository.StorageSubscriptionRepository.UsageRow;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 運営（SYSTEM_ADMIN）向けのストレージプラン管理と全体の使用状況（CMP-261224-1648）。
 *
 * <p>プランの作成・削除・料金の変更は持たない。スコープへ割り当てる手段が無く、使用中のプランを論理削除すると
 * 契約者のアップロードが失敗し、超過単価を入れると課金されないまま無料枠を超えられるため、購入機能ができるまで見送る。</p>
 */
@Service
@RequiredArgsConstructor
public class StoragePlanAdminService {

    /** 使用状況の 1 ページの上限。 */
    public static final int MAX_USAGE_PAGE_SIZE = 100;

    private final StoragePlanRepository planRepository;
    private final StorageSubscriptionRepository subscriptionRepository;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    /** 論理削除を除くプラン一覧（対象種別・表示順の順）。 */
    public List<StoragePlanAdminResponse> getPlans() {
        return planRepository.findAllByOrderByScopeLevelAscSortOrderAscIdAsc().stream()
                .map(StoragePlanAdminResponse::from)
                .toList();
    }

    /**
     * プランの名前と容量を変更する。行をロックして読み直し、編集を始めたときの値と違えば
     * 断るので、古い画面からの保存で他の人の変更を戻さない。
     *
     * <p>上限（{@code max_bytes}）は、超過課金の無いプランでは無料枠と同じにする（実際の上限が無料枠のため）。
     * 超過課金のあるプランでは、無料枠を下回らないときだけ今の値を保つ。</p>
     */
    @Transactional
    public StoragePlanAdminResponse updatePlan(Long planId, UpdateStoragePlanRequest request, Long actorUserId) {
        StoragePlanEntity plan = planRepository.findForUpdate(planId)
                .orElseThrow(() -> new BusinessException(StorageQuotaErrorCode.PLAN_NOT_FOUND));
        String previousName = plan.getName();
        Long previousBytes = plan.getIncludedBytes();
        if (!previousName.equals(request.expectedName()) || !previousBytes.equals(request.expectedIncludedBytes())) {
            throw new BusinessException(StorageQuotaErrorCode.PLAN_CONFLICT);
        }

        long includedBytes = request.includedBytes();
        Long maxBytes = plan.getMaxBytes();
        if (plan.getPricePerExtraGb() == null) {
            maxBytes = includedBytes;
        } else if (maxBytes != null && maxBytes < includedBytes) {
            maxBytes = includedBytes;
        }
        plan.changeNameAndCapacity(request.name().strip(), includedBytes, maxBytes);
        planRepository.save(plan);

        recordAudit(actorUserId, plan, previousName, previousBytes);
        return StoragePlanAdminResponse.from(plan);
    }

    /**
     * 全スコープの使用状況。契約（{@code storage_subscriptions}）のあるスコープが対象。
     * 名前が引けないスコープも行を落とさない（件数とページをずらさない）。
     */
    public Page<SystemStorageUsageResponse> getUsage(StorageScopeType scopeType, boolean overOnly,
                                                     StorageUsageSort sort, int page, int size) {
        Page<UsageRow> rows = subscriptionRepository.findUsagePage(
                scopeType != null ? scopeType.name() : null, overOnly, sort.name(),
                PageRequests.of(page, size, MAX_USAGE_PAGE_SIZE));

        Set<Long> teamIds = scopeIds(rows, StorageScopeType.TEAM);
        Set<Long> organizationIds = scopeIds(rows, StorageScopeType.ORGANIZATION);
        Map<Long, String> teamNames = teamIds.isEmpty() ? Map.of() : teamService.getNamesByIds(teamIds);
        Map<Long, String> organizationNames = organizationIds.isEmpty()
                ? Map.of() : organizationService.getNamesByIds(organizationIds);

        List<SystemStorageUsageResponse> content = rows.getContent().stream()
                .map(row -> {
                    String name = null;
                    if (StorageScopeType.TEAM.name().equals(row.getScopeType())) {
                        name = teamNames.get(row.getScopeId());
                    } else if (StorageScopeType.ORGANIZATION.name().equals(row.getScopeType())) {
                        name = organizationNames.get(row.getScopeId());
                    }
                    double percent = row.getIncludedBytes() > 0
                            ? row.getUsedBytes() * 100.0 / row.getIncludedBytes() : 0.0;
                    return new SystemStorageUsageResponse(row.getScopeType(), row.getScopeId(), name,
                            row.getPlanId(), row.getPlanName(), row.getUsedBytes(), row.getFileCount(),
                            row.getIncludedBytes(), percent);
                })
                .toList();
        return new PageImpl<>(content, rows.getPageable(), rows.getTotalElements());
    }

    private static Set<Long> scopeIds(Page<UsageRow> rows, StorageScopeType type) {
        return rows.getContent().stream()
                .filter(row -> type.name().equals(row.getScopeType()))
                .map(UsageRow::getScopeId)
                .collect(Collectors.toSet());
    }

    private void recordAudit(Long actorUserId, StoragePlanEntity plan, String previousName, Long previousBytes) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("planId", plan.getId());
        metadata.put("previousName", previousName);
        metadata.put("name", plan.getName());
        metadata.put("previousIncludedBytes", previousBytes);
        metadata.put("includedBytes", plan.getIncludedBytes());
        try {
            auditLogService.record(AuditEventType.STORAGE_PLAN_UPDATED.name(), actorUserId,
                    null, null, null, null, null, null, objectMapper.writeValueAsString(metadata));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("監査ログの metadata を組み立てられません", e);
        }
    }
}
