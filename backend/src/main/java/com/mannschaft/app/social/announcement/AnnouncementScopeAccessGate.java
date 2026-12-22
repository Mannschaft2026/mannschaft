package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * お知らせ一覧 API（チーム／組織）で、スコープの状態・可視性を確かめる門（CMP-261206-1822）。
 *
 * <p>設計（承認済み）: {@code BlogScopeAccessGuard#resolveVisible} の数値 ID 経路と同じ順で評価する。</p>
 * <ol>
 *   <li>チーム: {@link TeamService#assertActiveTeamExists} → {@link ContentVisibilityChecker#canView}(TEAM)</li>
 *   <li>組織: {@link OrganizationService#assertActiveOrganizationExists} → canView(ORGANIZATION)</li>
 * </ol>
 * <p>拒否・判定中の例外（{@code BusinessException} を含むすべての {@link RuntimeException}）は、不在 slug と区別できないよう
 * {@code CommonErrorCode.COMMON_005}（404「リソースが見つかりません」）に畳む。拒否は debug、障害は原因付き error でログに残す。
 * {@code @Transactional} は付けない（判定はチーム／組織ドメインと F00 の自前の読み取り取引に委ねる。
 * social のトランザクションを他ドメインへ越境させない: D-3T）。そのため Controller の入口で、クラス単位 readOnly の
 * {@code AnnouncementFeedService} を呼ぶ前に評価する（Service の中では呼ばない）。</p>
 *
 * <p>スコープ種別 null・COMMITTEE・ADVERTISER_AD、スコープ ID null も、不在と同じ {@code COMMON_005} に畳む
 * （一覧 API の門はチーム／組織だけを扱う。fail-closed）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AnnouncementScopeAccessGate {

    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final ContentVisibilityChecker visibilityChecker;

    /**
     * スコープが実在・ACTIVE・閲覧者に可視であることを確かめる。
     *
     * @param scopeType    スコープ種別（TEAM / ORGANIZATION）
     * @param scopeId      スコープの内部 ID
     * @param viewerUserId 閲覧者
     * @throws com.mannschaft.app.common.BusinessException 不在・PROVISIONED・論理削除・不可視・判定中の例外
     *                                                     （すべて {@code COMMON_005}）
     */
    public void assertVisible(AnnouncementScopeType scopeType, Long scopeId, Long viewerUserId) {
        final ReferenceType referenceType = toReferenceType(scopeType);
        if (referenceType == null || scopeId == null) {
            log.debug("お知らせのスコープの門で入力を拒否したため 404 にします: scopeType={}, scopeId={}, viewerUserId={}",
                    scopeType, scopeId, viewerUserId);
            throw new BusinessException(CommonErrorCode.COMMON_005);
        }
        final boolean visible;
        try {
            if (referenceType == ReferenceType.TEAM) {
                teamService.assertActiveTeamExists(scopeId);
            } else {
                organizationService.assertActiveOrganizationExists(scopeId);
            }
            visible = visibilityChecker.canView(referenceType, scopeId, viewerUserId);
        } catch (BusinessException e) {
            // 不在・論理削除・PROVISIONED の区別を応答に出さない（存在秘匿・fail-closed）。拒否は想定内なので debug に留める
            log.debug("お知らせのスコープの門で拒否したため 404 にします: scopeType={}, scopeId={}, viewerUserId={}, code={}",
                    scopeType, scopeId, viewerUserId, e.getErrorCode().getCode());
            throw new BusinessException(CommonErrorCode.COMMON_005, e);
        } catch (RuntimeException e) {
            // 判定障害も 404 に畳む（存在秘匿・fail-closed）が、障害を見落とさないよう原因例外付きの error で残す
            log.error("お知らせのスコープの門の判定で障害が発生したため 404 にします: scopeType={}, scopeId={}, viewerUserId={}",
                    scopeType, scopeId, viewerUserId, e);
            throw new BusinessException(CommonErrorCode.COMMON_005, e);
        }
        if (!visible) {
            log.debug("お知らせのスコープが閲覧者に不可視のため 404 にします: scopeType={}, scopeId={}, viewerUserId={}",
                    scopeType, scopeId, viewerUserId);
            throw new BusinessException(CommonErrorCode.COMMON_005);
        }
    }

    /** 門が扱うスコープ種別を F00 の参照種別へ写す。扱わない種別・null は null。 */
    private static ReferenceType toReferenceType(AnnouncementScopeType scopeType) {
        if (scopeType == null) {
            return null;
        }
        return switch (scopeType) {
            case TEAM -> ReferenceType.TEAM;
            case ORGANIZATION -> ReferenceType.ORGANIZATION;
            default -> null;
        };
    }
}
