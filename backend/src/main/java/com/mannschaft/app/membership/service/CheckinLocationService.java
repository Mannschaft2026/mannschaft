package com.mannschaft.app.membership.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService.ExpectedGeneration;
import com.mannschaft.app.membership.MembershipErrorCode;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.dto.CheckinLocationResponse;
import com.mannschaft.app.membership.dto.CreateCheckinLocationRequest;
import com.mannschaft.app.membership.dto.DeleteLocationResponse;
import com.mannschaft.app.membership.dto.LocationQrResponse;
import com.mannschaft.app.membership.dto.UpdateCheckinLocationRequest;
import com.mannschaft.app.membership.entity.CheckinLocationEntity;
import com.mannschaft.app.membership.repository.CheckinLocationRepository;
import com.mannschaft.app.membership.repository.MemberCardCheckinRepository;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * セルフチェックイン拠点サービス。拠点のCRUD・QRトークン発行を担当する。
 */
@Service
@RequiredArgsConstructor
public class CheckinLocationService {

    /** 署名と状態を検証したTEAM受付。 */
    public record VerifiedTeamLocation(Long locationId, Long teamId) { }

    /** 受付申請投影用の現在のTEAM受付状態。 */
    public record TeamLocationState(boolean active, Long teamId, String name) { }

    /** 固定受付QRを検証する。チェックインは作成しない。 */
    @Transactional(readOnly = true)
    public VerifiedTeamLocation resolveTeamLocationQr(String locationToken) {
        if (locationToken == null || locationToken.length() > 256) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_013);
        }
        QrTokenService.LocationTokenPayload payload = qrTokenService.parseLocationToken(locationToken);
        if (payload == null) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_013);
        }
        CheckinLocationEntity location = locationRepository
                .findByLocationCodeAndDeletedAtIsNull(payload.locationCode())
                .filter(found -> found.getDeletedAt() == null)
                .orElseThrow(() -> new BusinessException(MembershipErrorCode.MEMBERSHIP_013));
        if (!qrTokenService.verifyLocationSignature(payload, location.getLocationSecret())
                || location.getScopeType() != ScopeType.TEAM || location.getScopeId() == null) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_013);
        }
        if (!Boolean.TRUE.equals(location.getIsActive())) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_014);
        }
        return new VerifiedTeamLocation(location.getId(), location.getScopeId());
    }

    /** 候補ページの受付状態を集合照会する。 */
    @Transactional(readOnly = true)
    public java.util.Map<Long, TeamLocationState> getTeamLocationStates(java.util.Collection<Long> locationIds) {
        if (locationIds == null || locationIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Set<Long> ids = locationIds.stream().filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        if (ids.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<Long, TeamLocationState> states = new java.util.LinkedHashMap<>();
        for (CheckinLocationRepository.TeamLocationStateRow row : locationRepository.findTeamLocationStateRows(ids)) {
            boolean active = Boolean.TRUE.equals(row.getActive()) && row.getTeamId() != null;
            states.put(row.getId(), new TeamLocationState(active, row.getTeamId(), active ? row.getName() : null));
        }
        return java.util.Map.copyOf(states);
    }

    private final CheckinLocationRepository locationRepository;
    private final MemberCardCheckinRepository checkinRepository;
    private final QrTokenService qrTokenService;
    private final NameResolverService nameResolverService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ScopeLifecycleLockService lifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teams;
    private final OrganizationWaiverScopeLifecycleQuery organizations;
    private final CheckinLocationWriter writer;
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 拠点一覧を取得する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は {@link AccessControlService} を注入すらしておらず
     * 認可ゼロだった。スコープが呼び出し元から明示的に宣言される EP のため、その scope で
     * checkMembership する（閲覧のみのため checkAdminOrAbove ではなく checkMembership）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 拠点一覧
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<CheckinLocationResponse>> getLocations(ScopeType scopeType, Long scopeId) {
        scopeContentAccessGate.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), scopeId, scopeType.name());

        List<CheckinLocationEntity> locations = locationRepository
                .findByScopeTypeAndScopeIdAndDeletedAtIsNullOrderByCreatedAtAsc(scopeType, scopeId);

        LocalDateTime todayStart = LocalDate.now(wallClock).atStartOfDay();

        List<CheckinLocationResponse> responses = locations.stream()
                .map(loc -> {
                    long todayCount = checkinRepository.countByCheckinLocationIdAndCheckedInAtAfter(
                            loc.getId(), todayStart);
                    return new CheckinLocationResponse(
                            loc.getId(), loc.getName(), loc.getLocationCode(),
                            loc.getIsActive(), loc.getAutoCompleteReservation(),
                            todayCount, loc.getCreatedAt());
                })
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * 拠点を作成する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロ（任意の認証ユーザーが任意スコープの拠点＝
     * 自動チェックイン用QR発行元を作成できた）。拠点の作成は QR 秘密の発行を伴う機微操作の
     * ため checkAdminOrAbove する。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param request   作成リクエスト
     * @param userId    作成者ユーザーID
     * @return 作成された拠点
     */
    public ApiResponse<CheckinLocationResponse> createLocation(
            ScopeType scopeType, Long scopeId,
            CreateCheckinLocationRequest request, Long userId) {
        var expected = authorizeWrite(scopeType, scopeId, userId);
        return writer.createLocation(expected, scopeType, scopeId, request, userId);
    }

    /**
     * 拠点を更新する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロだった。checkAdminOrAbove する
     * （拠点の有効/無効切替・自動完了設定は管理操作）。</p>
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param locationId 拠点ID
     * @param request    更新リクエスト
     * @return 更新された拠点
     */
    public ApiResponse<CheckinLocationResponse> updateLocation(
            ScopeType scopeType, Long scopeId, Long locationId,
            UpdateCheckinLocationRequest request) {
        var expected = authorizeWrite(scopeType, scopeId, SecurityUtils.getCurrentUserId());
        return writer.updateLocation(expected, scopeType, scopeId, locationId, request);
    }

    /**
     * 拠点を論理削除する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロだった。checkAdminOrAbove する。</p>
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param locationId 拠点ID
     * @return 削除結果
     */
    public ApiResponse<DeleteLocationResponse> deleteLocation(
            ScopeType scopeType, Long scopeId, Long locationId) {
        var expected = authorizeWrite(scopeType, scopeId, SecurityUtils.getCurrentUserId());
        return writer.deleteLocation(expected, scopeType, scopeId, locationId);
    }

    /**
     * 拠点QRコードの印刷用データを取得する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロ（任意の認証ユーザーが任意スコープの
     * 拠点QR＝自動チェックイン用の秘密トークンを取得できた）。QR発行は機微操作のため
     * checkAdminOrAbove する。</p>
     *
     * @param scopeType  スコープ種別
     * @param scopeId    スコープID
     * @param locationId 拠点ID
     * @return QRトークン情報
     */
    @Transactional(readOnly = true)
    public ApiResponse<LocationQrResponse> getLocationQr(
            ScopeType scopeType, Long scopeId, Long locationId) {
        scopeContentAccessGate.checkScopeAdminOrAboveContentAccess(SecurityUtils.getCurrentUserId(), scopeId, scopeType.name());

        CheckinLocationEntity location = findLocationOrThrow(locationRepository, scopeType, scopeId, locationId);

        String qrToken = qrTokenService.generateLocationQrToken(
                location.getLocationCode(), location.getLocationSecret());

        String scopeName = nameResolverService.resolveScopeName(scopeType.name(), scopeId);

        LocationQrResponse response = new LocationQrResponse(
                location.getId(),
                location.getName(),
                qrToken,
                scopeName,
                "このQRコードを印刷し、入口に掲示してください。会員がスマートフォンで読み取ると自動でチェックインされます。"
        );

        return ApiResponse.of(response);
    }

    // ========== private methods ==========

    private Optional<ExpectedGeneration> authorizeWrite(ScopeType scopeType, Long scopeId, Long userId) {
        var expected = switch (scopeType) {
            case TEAM -> Optional.of(new ExpectedGeneration(ScopeLifecycleKind.TEAM, scopeId,
                    lifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, scopeId), TeamErrorCode.TEAM_001));
            case ORGANIZATION -> Optional.of(new ExpectedGeneration(ScopeLifecycleKind.ORGANIZATION, scopeId,
                    lifecycleLockService.readGeneration(ScopeLifecycleKind.ORGANIZATION, scopeId), OrgErrorCode.ORG_001));
            case PLATFORM, COMMITTEE -> Optional.<ExpectedGeneration>empty();
        };
        accessControlService.checkAdminOrAbove(userId, scopeId, scopeType.name());
        expected.ifPresent(this::requireLiveParent);
        return expected;
    }

    private void requireLiveParent(ExpectedGeneration scope) {
        var state = switch (scope.kind()) {
            case TEAM -> teams.readCommittedState(scope.id());
            case ORGANIZATION -> organizations.readCommittedState(scope.id());
        };
        if (state.isEmpty() || state.get().deleted()) {
            throw new BusinessException(scope.rejectionCode());
        }
    }

    static CheckinLocationEntity findLocationOrThrow(
            CheckinLocationRepository locationRepository, ScopeType scopeType, Long scopeId, Long locationId) {
        return locationRepository.findByIdAndScopeTypeAndScopeIdAndDeletedAtIsNull(locationId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(MembershipErrorCode.MEMBERSHIP_019));
    }
}
