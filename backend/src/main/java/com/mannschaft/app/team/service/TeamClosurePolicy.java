package com.mannschaft.app.team.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.team.dto.TeamResponse;
import com.mannschaft.app.team.dto.TeamSummaryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * チーム応答に対する先行リリースの閉鎖の適用（陣 A3-4 追補。検分 M1・M2）。
 *
 * <p>サポーター（応援者）は範囲外機能なので、閉鎖中はチーム詳細・一覧のサポーター数を 0 にする。チーム詳細は
 * {@code team-detail} キャッシュを通る値なので、キャッシュの<b>後ろ</b>（Controller から呼ぶこの部品）で適用する。
 * これでキャッシュに開放中の値が残っていても閉鎖中は 0 を返し、キャッシュ側に閉鎖の条件を持たせずに済む。</p>
 *
 * <p>{@code TeamService} のコンストラクタは D-3 / D-5 の凍結の鍵に含まれるため変えず、閉鎖の判定
 * （{@link ExtendedScopeGate}）はこの別部品がコンストラクタ注入で持つ。Repository には依存しない。</p>
 */
@Component
@RequiredArgsConstructor
public class TeamClosurePolicy {

    private final ExtendedScopeGate extendedScopeGate;

    /** 範囲外機能が閉じているか。 */
    public boolean isClosed() {
        return extendedScopeGate.isClosed();
    }

    /** 閉鎖中はチーム詳細のサポーター数を 0 にして返す。開放中はそのまま。 */
    public ApiResponse<TeamResponse> applySupporterCount(ApiResponse<TeamResponse> response) {
        if (!isClosed() || response == null || response.getData() == null || response.getData().getSocial() == null) {
            return response;
        }
        TeamResponse team = response.getData();
        return ApiResponse.of(team.toBuilder()
                .social(new TeamResponse.TeamSocialDto(team.getSocial().teamFriendCount(), 0L))
                .build());
    }

    /** 閉鎖中はチーム一覧のサポーター数を 0 にして返す。開放中はそのまま。 */
    public PagedResponse<TeamSummaryResponse> applySupporterCount(PagedResponse<TeamSummaryResponse> page) {
        if (!isClosed() || page == null) {
            return page;
        }
        List<TeamSummaryResponse> data = page.getData().stream()
                .map(t -> new TeamSummaryResponse(t.getId(), t.getSlug(), t.getName(), t.getTemplate(),
                        t.getVisibility(), t.getMemberCount(), t.getTeamFriendCount(), 0L))
                .toList();
        return PagedResponse.of(data, page.getMeta());
    }
}
