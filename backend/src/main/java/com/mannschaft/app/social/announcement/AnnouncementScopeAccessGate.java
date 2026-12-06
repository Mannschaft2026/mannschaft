package com.mannschaft.app.social.announcement;

import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * お知らせ一覧 API（チーム／組織）で、スコープの状態・可視性を確かめる門（CMP-261206-1822）。
 *
 * <p><b>試練段の骨格</b>: テストのコンパイルに必要な形だけを置く。判定は出陣段で実装する。</p>
 *
 * <p>設計（承認済み）: {@code BlogScopeAccessGuard#resolveVisible} の数値 ID 経路と同じ順で評価する。</p>
 * <ol>
 *   <li>チーム: {@link TeamService#assertActiveTeamExists} → {@link ContentVisibilityChecker#canView}(TEAM)</li>
 *   <li>組織: {@link OrganizationService#assertActiveOrganizationExists} → canView(ORGANIZATION)</li>
 * </ol>
 * <p>拒否・判定中の例外（{@code BusinessException} を含むすべての {@link RuntimeException}）は、不在 slug と区別できないよう
 * {@code CommonErrorCode.COMMON_005}（404「リソースが見つかりません」）に畳む。拒否は debug、障害は原因付き error でログに残す。
 * {@code @Transactional} は付けない（判定はチーム／組織ドメインと F00 の自前の読み取り取引に委ねる）。</p>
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
        throw new UnsupportedOperationException("CMP-261206-1822: 出陣段で実装する");
    }
}
