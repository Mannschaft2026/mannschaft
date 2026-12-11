package com.mannschaft.app.tournament.leaguetransfer;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.tournament.TournamentErrorCode;
import com.mannschaft.app.tournament.leaguetransfer.dto.LeagueTransferResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チーム側リーグ移籍閲覧コントローラー（F08.7.1 / 03 §6）。
 *
 * <p>自チームの送り出し/受入状況を閲覧する（当該チーム MEMBER 以上・読み取り専用）。
 * 承認・拒否はあくまで org（主催者）が行う＝対称モデルの徹底（チームは閲覧のみ）。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}")
@Tag(name = "リーグ移籍（チーム側閲覧）", description = "F08.7.1/03 自チームの移籍状況閲覧")
@RequiredArgsConstructor
public class TeamLeagueTransferController {

    private final LeagueTransferService transferService;
    /** 閲覧に親チーム上限を課す共通の門（CMP-261124-0159 PR-W9。{@link LeagueTransferService} はコンストラクタ署名が凍結ストアの照合キーのため触らない）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    @GetMapping("/league-transfers")
    @Operation(summary = "自チームの移籍状況一覧", description = "当該チーム MEMBER 以上のみ。閲覧専用")
    public ResponseEntity<ApiResponse<List<LeagueTransferResponse>>> listTeamTransfers(
            @PathVariable Long teamId) {
        Long userId = SecurityUtils.getCurrentUserId();
        // ロール（hasRoleOrAbove）だけで通る在籍を失った MEMBER 以上にも、非公開チーム（MEMBERS_AND_ABOVE）の上限を AND する。
        // 拒否は従来の閲覧拒否（部外者と同一応答）。
        // Z-C1: main #5590 の SYSTEM_ADMIN の上限免除は撤去（SYSTEM_ADMIN はチーム・組織に入らない運用管理専用。非所属なら部外者と同一）。
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, "TEAM")) {
            throw new BusinessException(TournamentErrorCode.LEAGUE_TRANSFER_VIEW_FORBIDDEN);
        }
        return ResponseEntity.ok(ApiResponse.of(
                transferService.listTeamTransfers(teamId, userId)));
    }
}
