package com.mannschaft.app.service.service;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.service.dto.ServiceRecordResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自分のサービス履歴（{@code GET /api/v1/service-records/me}）の入口。
 *
 * <p>在籍とチーム名は別ドメインなので、{@link ServiceRecordService} のトランザクションの外で解決する
 * （業務トランザクションから他ドメインの Repository へ届かせない。D-3T）。本クラスには {@code @Transactional} を付けない。</p>
 */
@Service
@RequiredArgsConstructor
public class MyServiceRecordQueryService {

    private final ServiceRecordService recordService;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final NameResolverService nameResolverService;

    /**
     * 自分の確定済みのサービス履歴を、チーム名付きで取得する。
     *
     * @param teamId 対象のチーム。null なら今在籍しているチーム（削除済みを除く）の全部
     */
    public Page<ServiceRecordResponse> getMyRecords(Long userId, Long teamId, Pageable pageable) {
        Map<Long, String> teamNames = nameResolverService.resolveTeamNames(
                teamId != null ? List.of(teamId) : findReadableTeamIds(userId));
        // チームを削除しても在籍の行は残る。名前が引けるのは削除されていないチームだけなので、省略時はそれだけを対象にする
        List<Long> teamIds = teamId != null ? List.of(teamId) : List.copyOf(teamNames.keySet());
        Page<ServiceRecordResponse> page = recordService.getMyRecords(userId, teamIds, pageable);
        return page.map(record -> record.toBuilder().teamName(teamNames.get(record.getTeamId())).build());
    }

    /**
     * 今在籍していて、親チーム上限を越えないチーム。脱退したチームの記録は出さないので、脱退後に管理者のロールだけが
     * 残ったチームは除く。SYSTEM_ADMIN も一般の利用者と同じ扱いにするため、上限は免除なしで判定する。
     */
    private List<Long> findReadableTeamIds(Long userId) {
        Set<Long> joined = new HashSet<>(membershipScopeQueryService.findCurrentMembershipTeamIds(userId));
        List<Long> candidates = membershipScopeQueryService.findActiveTeamIds(userId).stream()
                .filter(joined::contains).toList();
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId, candidates);
        return candidates.stream().filter(id -> !beyond.contains(id)).toList();
    }
}
