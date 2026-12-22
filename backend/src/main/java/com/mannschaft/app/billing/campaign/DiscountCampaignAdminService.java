package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.FeatureCatalogRepository;
import com.mannschaft.app.billing.FeatureKeys;
import com.mannschaft.app.billing.PlanRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRevisionEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRevisionRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignScopeEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignScopeRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 運営の下書き保存と履歴付き更新を行う。公開と支払いの状態は変更しない。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class DiscountCampaignAdminService {
    private static final String DRAFT = "DRAFT";
    private static final int MAX_PAGE_SIZE = 100;
    private static final Instant MIN_DB_DATE = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_DB_DATE = Instant.parse("9999-12-31T23:59:59.999999Z");

    private final DiscountCampaignRepository campaigns;
    private final DiscountCampaignRevisionRepository revisions;
    private final DiscountCampaignProductRepository products;
    private final DiscountCampaignScopeRepository scopes;
    private final DiscountCampaignMapper mapper;
    private final PlanRepository plans;
    private final FeatureCatalogRepository features;
    private final Clock clock;

    public CursorPagedResponse<DiscountCampaignResponse> list(String cursor, int limit) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }

        var page = PageRequests.of(0, limit + 1, MAX_PAGE_SIZE + 1);
        var records = cursor == null ? campaigns.findAllByOrderByIdAsc(page)
                : campaigns.findAllByIdGreaterThanOrderByIdAsc(readCursor(cursor), page);
        boolean hasNext = records.size() > limit;
        var visible = records.stream().limit(limit).toList();
        String nextCursor = hasNext ? visible.getLast().getId().toString() : null;
        return CursorPagedResponse.of(toResponses(visible), new CursorPagedResponse.CursorMeta(nextCursor, hasNext, limit));
    }

    public DiscountCampaignResponse find(UUID id) {
        var campaign = campaigns.findById(id).orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_005));
        return toResponses(List.of(campaign)).getFirst();
    }

    @Transactional
    public DiscountCampaignResponse create(long actorId, UUID requestKey, String requestHash,
                                           DiscountCampaignDraftRequest request) {
        var known = findCreated(actorId, requestKey, requestHash);
        if (known.isPresent()) {
            return known.get();
        }
        validate(request);
        if (request.expectedVersion() != null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        Instant now = clock.instant();
        var campaign = campaigns.saveAndFlush(DiscountCampaignEntity.builder()
                .name(request.name().strip()).status(DRAFT)
                .creationRequestId(requestKey).creationRequestHash(requestHash)
                .createdBy(actorId).updatedBy(actorId)
                .createdAt(now).updatedAt(now).build());
        return writeDraft(campaign, 1, actorId, request, now);
    }

    public Optional<DiscountCampaignResponse> findCreated(long actorId, UUID requestKey, String requestHash) {
        return campaigns.findByCreatedByAndCreationRequestId(actorId, requestKey).map(campaign -> {
            if (!campaign.getCreationRequestHash().equals(requestHash)) {
                throw new BusinessException(CommonErrorCode.COMMON_003);
            }
            return toResponses(List.of(campaign)).getFirst();
        });
    }

    @Transactional
    public DiscountCampaignResponse update(UUID id, long actorId, DiscountCampaignDraftRequest request) {
        validate(request);
        if (request.expectedVersion() == null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        var campaign = campaigns.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_005));
        if (!DRAFT.equals(campaign.getStatus()) || campaign.getVersion() != request.expectedVersion()) {
            throw new BusinessException(CommonErrorCode.COMMON_003);
        }
        int nextRevision = revisions.findById(campaign.getCurrentRevisionId()).orElseThrow().getRevisionNumber() + 1;
        return writeDraft(campaign, nextRevision, actorId, request, clock.instant());
    }

    /** 最新版の参照は同じキャンペーンの条件・対象を保存してから更新する。 */
    private DiscountCampaignResponse writeDraft(DiscountCampaignEntity campaign, int number, long actorId,
                                                 DiscountCampaignDraftRequest request, Instant now) {
        var revision = revisions.saveAndFlush(DiscountCampaignRevisionEntity.builder()
                .campaignId(campaign.getId()).revisionNumber(number)
                .startsAt(request.startsAt().truncatedTo(ChronoUnit.MICROS))
                .endsAt(request.endsAt().truncatedTo(ChronoUnit.MICROS))
                .discountBps(request.discountBps()).duration(request.duration().name())
                .months(request.months()).usageLimit(request.usageLimit())
                .createdBy(actorId).createdAt(now).build());
        products.saveAll(request.products().stream()
                .map(product -> DiscountCampaignProductEntity.builder()
                        .revisionId(revision.getId()).productKind(product.productKind().name())
                        .productKey(product.productKey()).build()).toList());
        scopes.saveAll(request.scopeKinds().stream()
                .map(scope -> DiscountCampaignScopeEntity.builder()
                        .revisionId(revision.getId()).scopeKind(scope.name()).build()).toList());
        campaign.replaceDraft(request.name().strip(), revision.getId(), actorId, now);
        campaigns.flush();
        return toResponses(List.of(campaign)).getFirst();
    }

    private List<DiscountCampaignResponse> toResponses(List<DiscountCampaignEntity> records) {
        if (records.isEmpty()) {
            return List.of();
        }

        List<UUID> ids = records.stream().map(DiscountCampaignEntity::getCurrentRevisionId).toList();
        var revisionById = revisions.findAllById(ids).stream()
                .collect(Collectors.toMap(DiscountCampaignRevisionEntity::getId, Function.identity()));
        var productById = products.findByRevisionIdIn(ids).stream()
                .sorted(Comparator.comparing(DiscountCampaignProductEntity::getProductKind)
                        .thenComparing(DiscountCampaignProductEntity::getProductKey))
                .collect(Collectors.groupingBy(DiscountCampaignProductEntity::getRevisionId,
                        Collectors.mapping(mapper::toProduct, Collectors.toList())));
        var scopeById = scopes.findByRevisionIdIn(ids).stream()
                .sorted(Comparator.comparing(DiscountCampaignScopeEntity::getScopeKind))
                .collect(Collectors.groupingBy(DiscountCampaignScopeEntity::getRevisionId,
                        Collectors.mapping(scope -> EntitlementScopeKind.valueOf(scope.getScopeKind()), Collectors.toList())));
        return records.stream().map(campaign -> {
            UUID id = campaign.getCurrentRevisionId();
            return mapper.toResponse(campaign, revisionById.get(id),
                    productById.getOrDefault(id, List.of()), scopeById.getOrDefault(id, List.of()));
        }).toList();
    }

    private void validate(DiscountCampaignDraftRequest request) {
        var targets = request.products().stream()
                .map(product -> new DiscountCampaignRules.Product(product.productKind(), product.productKey()))
                .toList();
        if (request.startsAt().isBefore(MIN_DB_DATE) || request.endsAt().isAfter(MAX_DB_DATE)
                || !DiscountCampaignRules.valid(request.startsAt().truncatedTo(ChronoUnit.MICROS),
                request.endsAt().truncatedTo(ChronoUnit.MICROS), request.discountBps(), request.duration(), request.months())
                || !DiscountCampaignRules.validTargets(targets, request.scopeKinds())
                || new HashSet<>(targets).size() != targets.size()
                || new HashSet<>(request.scopeKinds()).size() != request.scopeKinds().size()) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        validateCatalog(targets);
    }

    private void validateCatalog(List<DiscountCampaignRules.Product> targets) {
        var planKeys = targets.stream().filter(target -> target.kind() == BillingProductKind.PLAN)
                .map(DiscountCampaignRules.Product::key).toList();
        var addonKeys = targets.stream().filter(target -> target.kind() == BillingProductKind.ADDON)
                .map(DiscountCampaignRules.Product::key).toList();
        var activePlanKeys = plans.findAllById(planKeys).stream()
                .filter(plan -> Boolean.TRUE.equals(plan.getEnabled()) && !"FREE".equals(plan.getPlanKey()))
                .map(plan -> plan.getPlanKey()).collect(Collectors.toSet());
        var activeAddonKeys = features.findAllById(addonKeys).stream()
                .filter(addon -> Boolean.TRUE.equals(addon.getEnabled()) && Boolean.TRUE.equals(addon.getAddonAvailable()))
                .filter(addon -> !Integer.valueOf(0).equals(addon.getAddonPriceJpy()))
                .filter(addon -> !addon.getFeatureKey().startsWith(FeatureKeys.CATALOG_HIDDEN_PREFIX))
                .map(addon -> addon.getFeatureKey()).collect(Collectors.toSet());
        if (!activePlanKeys.containsAll(planKeys) || !activeAddonKeys.containsAll(addonKeys)) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    private UUID readCursor(String cursor) {
        try {
            UUID id = UUID.fromString(cursor);
            if (id.toString().equals(cursor)) {
                return id;
            }
        } catch (IllegalArgumentException invalidUuid) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        throw new BusinessException(CommonErrorCode.COMMON_001);
    }
}
