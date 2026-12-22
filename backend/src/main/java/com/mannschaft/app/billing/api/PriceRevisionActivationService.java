package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceBandVersionEntity;
import com.mannschaft.app.billing.BillingPriceBandVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionEntity;
import com.mannschaft.app.billing.BillingPriceVersionRepository;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.PriceRevisionErrorCode;
import com.mannschaft.app.billing.api.dto.PriceRevisionBandResponse;
import com.mannschaft.app.billing.api.dto.PriceRevisionResponse;
import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * 試練隊（第2陣）G群: {@code POST /price-revisions/{id}/activate}。
 *
 * <p>全 band READY のときだけ activate が成功する（AC-105）。即時 activate は本サービス自身が
 * 同一トランザクションで旧 ACTIVE → RETIRED・対象 → ACTIVE を直接書き込む。
 * {@code BillingPricePromotionService.promoteDue} は一切呼ばない（決定4・AC-108/AC-117。
 * 依存を持たないことでコンストラクタレベルで固定する）。</p>
 *
 * <p>正本: {@code .claude/campaigns/price-rev-plan-v3.md} 決定4・AC-105〜AC-110・AC-114〜AC-119・AC-108a。</p>
 */
@Service
public class PriceRevisionActivationService {

    @Value("${mannschaft.billing.multiple-future-reservations-enabled:false}")
    private boolean multipleFutureReservationsEnabled;

    private final BillingPriceVersionRepository versionRepository;
    private final BillingPriceBandVersionRepository bandRepository;
    private final Clock clock;
    private final AuditLogService auditLogService;

    public PriceRevisionActivationService(
            BillingPriceVersionRepository versionRepository,
            BillingPriceBandVersionRepository bandRepository,
            Clock clock,
            AuditLogService auditLogService) {
        this.versionRepository = versionRepository;
        this.bandRepository = bandRepository;
        this.clock = clock;
        this.auditLogService = auditLogService;
    }

    @Transactional
    public PriceRevisionResponse activate(UUID id, long lockVersion, Long actorId) {
        BillingPriceVersionRepository.RevisionSeries series = versionRepository.findRevisionSeries(id)
                .orElseThrow(() -> new BusinessException(PriceRevisionErrorCode.REVISION_NOT_FOUND));
        List<BillingPriceVersionEntity> siblings = versionRepository.findAllForUpdate(
                series.getProductKind(), series.getProductKey(), series.getScopeKind());
        BillingPriceVersionEntity revision = siblings.stream()
                .filter(sibling -> id.equals(sibling.getId()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(PriceRevisionErrorCode.REVISION_NOT_FOUND));

        if (revision.getLockVersion() == null || revision.getLockVersion() != lockVersion) {
            throw new BusinessException(PriceRevisionErrorCode.LOCK_VERSION_CONFLICT);
        }
        if (revision.getStatus() != BillingPriceVersionStatus.READY) {
            throw new BusinessException(PriceRevisionErrorCode.STATE_CONFLICT);
        }

        // 解禁前は旧版と同じ区間更新を維持する。一度解禁した系列は、
        // 作成を再び無効化しても確定済み予約の順序・終期を守る。
        boolean multipleFutureSeries = multipleFutureReservationsEnabled
                || siblings.stream().anyMatch(BillingPriceVersionEntity::isMultipleFutureAllowed);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Instant from = revision.getEffectiveFrom();
        BillingPriceVersionEntity previous = multipleFutureSeries
                ? validateScheduleOrder(revision, siblings, now)
                : siblings.stream()
                        .filter(sibling -> sibling.getStatus() == BillingPriceVersionStatus.ACTIVE)
                        .findFirst()
                        .orElse(null);

        List<BillingPriceBandVersionEntity> bands = bandRepository.findAllByPriceVersionIdForUpdate(id);
        if (bands.isEmpty() || bands.stream().anyMatch(band -> band.getStatus() != BillingPriceVersionStatus.READY)) {
            throw new BusinessException(PriceRevisionErrorCode.STATE_CONFLICT);
        }

        // AがACTIVEでも、確定済みBがあればCはBの直後に接続する。
        // BがまだSCHEDULEDの場合は、時刻境界をまたいだ適用を同じ遅延昇格経路に任せる。
        boolean immediate = !from.isAfter(now)
                && (previous == null || previous.getStatus() != BillingPriceVersionStatus.SCHEDULED);
        if (previous != null && previous.getStatus() != BillingPriceVersionStatus.RETIRED) {
            closePredecessor(previous, from, immediate, multipleFutureSeries);
        }

        BillingPriceVersionStatus targetStatus =
                immediate ? BillingPriceVersionStatus.ACTIVE : BillingPriceVersionStatus.SCHEDULED;
        revision.setStatus(targetStatus);
        for (BillingPriceBandVersionEntity band : bands) {
            band.setStatus(targetStatus);
        }
        bandRepository.saveAll(bands);
        versionRepository.save(revision);
        // 根治治療（2026-09-23）: lockVersion は @Version（JPA optimistic lock）で Hibernate が
        // flush 時にのみインクリメントする。save() 直後に revision.getLockVersion() を読んでも
        // flush 前は旧値のままのことがあり、レスポンスの lockVersion が実際に永続化された値と
        // 食い違う（クライアントが次のCAS呼び出しで確実に409になる）。明示的に flush して
        // レスポンス構築前に確定させる。
        versionRepository.flush();

        // L群AC-171: 監査記録。status（ACTIVE/SCHEDULED）のみ。秘密は載せない（AC-168）。
        auditLogService.record(AuditEventType.PRICE_REVISION_ACTIVATED.name(), actorId, null, null, null,
                null, null, null,
                "{\"revisionId\":\"" + revision.getId() + "\",\"status\":\"" + revision.getStatus() + "\"}");

        return toResponse(revision, bands);
    }

    private BillingPriceVersionEntity validateScheduleOrder(
            BillingPriceVersionEntity revision, List<BillingPriceVersionEntity> siblings, Instant now) {
        Instant from = revision.getEffectiveFrom();
        if (from.isBefore(now)) {
            throw new BusinessException(PriceRevisionErrorCode.INVALID_EFFECTIVE_PERIOD);
        }
        if (siblings.stream().anyMatch(sibling -> sibling.getStatus().isUnconfirmedPriceRevision()
                && sibling.getEffectiveFrom().isBefore(from))) {
            throw new BusinessException(PriceRevisionErrorCode.REVISION_ORDER_CONFLICT);
        }

        BillingPriceVersionEntity previous = siblings.stream()
                .filter(PriceRevisionActivationService::isPublished)
                .max(Comparator.comparing(BillingPriceVersionEntity::getEffectiveFrom))
                .orElse(null);
        if (previous != null && !from.isAfter(previous.getEffectiveFrom())) {
            throw new BusinessException(PriceRevisionErrorCode.REVISION_ORDER_CONFLICT);
        }
        if (previous != null && previous.getEffectiveUntil() != null
                && previous.getEffectiveUntil().isAfter(from)) {
            throw new BusinessException(PriceRevisionErrorCode.REVISION_OVERLAP);
        }
        return previous;
    }

    private static boolean isPublished(BillingPriceVersionEntity revision) {
        return switch (revision.getStatus()) {
            case SCHEDULED, ACTIVE, RETIRED -> true;
            default -> false;
        };
    }

    private void closePredecessor(BillingPriceVersionEntity previous, Instant from, boolean immediate,
            boolean preserveExplicitEnd) {
        boolean updateEnd = !preserveExplicitEnd || previous.getEffectiveUntil() == null;
        if (!updateEnd && !immediate) {
            return;
        }

        List<BillingPriceBandVersionEntity> previousBands =
                bandRepository.findAllByPriceVersionIdForUpdate(previous.getId());
        if (previousBands.isEmpty() || previousBands.stream().anyMatch(band ->
                band.getStatus() != previous.getStatus()
                        || !java.util.Objects.equals(band.getEffectiveFrom(), previous.getEffectiveFrom())
                        || !java.util.Objects.equals(band.getEffectiveUntil(), previous.getEffectiveUntil()))) {
            throw new BusinessException(PriceRevisionErrorCode.STATE_CONFLICT);
        }
        if (updateEnd) {
            previous.setEffectiveUntil(from);
            previousBands.forEach(band -> band.setEffectiveUntil(from));
        }
        if (immediate) {
            previous.setStatus(BillingPriceVersionStatus.RETIRED);
            previousBands.forEach(band -> band.setStatus(BillingPriceVersionStatus.RETIRED));
        }
        versionRepository.save(previous);
        bandRepository.saveAll(previousBands);
    }

    private PriceRevisionResponse toResponse(
            BillingPriceVersionEntity revision, List<BillingPriceBandVersionEntity> bands) {
        List<PriceRevisionBandResponse> bandResponses = new ArrayList<>();
        for (BillingPriceBandVersionEntity band : bands) {
            bandResponses.add(PriceRevisionBandResponse.builder()
                    .id(band.getId())
                    .bandNo(band.getBandNo())
                    .minMembers(band.getMinMembers())
                    .maxMembers(band.getMaxMembers())
                    .inputAmount(band.getInputAmount())
                    .taxBehavior(band.getTaxBehavior())
                    .taxCode(band.getTaxCodeSnapshot())
                    .amountExcludingTax(band.getAmountExcludingTax())
                    .taxAmount(band.getTaxAmount())
                    .amountIncludingTax(band.getAmountIncludingTax())
                    .taxRateBasisPoints(band.getTaxRateBasisPoints())
                    .status(band.getStatus())
                    .stripePriceRef(band.getStripePriceRef())
                    .provisionErrorCode(band.getProvisionErrorCode())
                    .provisionAttempts(band.getProvisionAttempts() == null ? 0 : band.getProvisionAttempts())
                    .build());
        }
        return PriceRevisionResponse.builder()
                .id(revision.getId())
                .productKind(revision.getProductKind())
                .productKey(revision.getProductKey())
                .scopeKind(revision.getScopeKind())
                .revisionNo(revision.getRevisionNo())
                .catalogRevision(revision.getCatalogRevision())
                .status(revision.getStatus())
                .lockVersion(revision.getLockVersion())
                .effectiveFrom(revision.getEffectiveFrom())
                .effectiveUntil(revision.getEffectiveUntil())
                .bands(bandResponses)
                .build();
    }
}
