package com.mannschaft.app.chart.service;

import com.mannschaft.app.chart.dto.ChartStaffCandidateResponse;
import com.mannschaft.app.common.NameResolverService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * カルテの担当者候補の組み立て（CMP-261207-0105）。
 *
 * <p>カルテの管理者（{@link ChartAccessAuthorizer#requireManage}）だけが呼べる。候補は作成・更新・コピーの担当者の検証
 * （{@link ChartAccessAuthorizer#requireStaffInTeam}）と同じ判定 {@code ScopeContentAccessGate#isActiveTeamStaff} が
 * 真の人と完全一致する（候補に出る ⇔ 担当者に指定できる）。返すのは利用者 ID と表示名だけ。</p>
 *
 * <p>{@code @Transactional} を持たない「tx の外のファサード」（前例 {@link ChartMyFacade}）。表示名の解決が auth ドメインの
 * Repository へ届くため、tx の入口に置くと D-3T の新規違反になる。読み取りは各呼び出しの暗黙 tx で足りる。</p>
 */
@Component
@RequiredArgsConstructor
public class ChartStaffCandidateFacade {

    private final ChartAccessAuthorizer chartAccessAuthorizer;
    private final NameResolverService nameResolverService;

    /**
     * 担当者候補を返す（利用者 ID の昇順）。
     *
     * @param teamId      経路のチーム ID
     * @param actorUserId 操作者
     * @return 担当者候補
     */
    public List<ChartStaffCandidateResponse> listStaffCandidates(Long teamId, Long actorUserId) {
        chartAccessAuthorizer.requireManage(actorUserId, teamId);
        List<Long> userIds = chartAccessAuthorizer.listStaffCandidateIds(teamId);
        if (userIds.isEmpty()) {
            return List.of();
        }
        Map<Long, String> displayNames = nameResolverService.resolveUserDisplayNames(userIds);
        return userIds.stream()
                .map(userId -> new ChartStaffCandidateResponse(userId, displayNames.get(userId)))
                .toList();
    }
}
