package com.mannschaft.app.knowledgebase.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.knowledgebase.dto.KbPageReference;
import com.mannschaft.app.knowledgebase.entity.KbPageEntity;
import com.mannschaft.app.knowledgebase.repository.KbPageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** スコープをまたいだページの参照（お気に入りウィジェット用）。閲覧できないページは返さない。 */
@Service
@RequiredArgsConstructor
public class KbPageReferenceService {

    private static final String TEAM = "TEAM";

    private final KbPageRepository pageRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final AccessControlService accessControlService;

    /** 指定したページのうち、利用者が閲覧できるものだけを返す（問い合わせはスコープの種別ごとに一定）。 */
    public List<KbPageReference> findVisible(Collection<Long> pageIds, Long userId) {
        Map<String, List<KbPageEntity>> byScopeType = pageRepository.findAllById(pageIds).stream()
                .collect(Collectors.groupingBy(KbPageEntity::getScopeType));
        List<KbPageReference> result = new ArrayList<>();
        byScopeType.forEach((scopeType, pages) -> {
            Set<Long> readable = readableScopeIds(userId, scopeType,
                    pages.stream().map(KbPageEntity::getScopeId).collect(Collectors.toSet()));
            if (readable.isEmpty()) {
                return;
            }
            Set<Long> administered = accessControlService.findAdminOrAboveScopeIds(userId, scopeType);
            for (KbPageEntity page : pages) {
                boolean admin = administered.contains(page.getScopeId());
                if (readable.contains(page.getScopeId()) && KbAccessGuard.isVisible(page, admin)) {
                    result.add(new KbPageReference(page.getId(), page.getTitle(), scopeType, page.getScopeId(), admin));
                }
            }
        });
        return result;
    }

    /** 在籍（チームは親チームの公開範囲も）を満たすスコープ。ロールの行だけが残った元管理者は含まない。 */
    private Set<Long> readableScopeIds(Long userId, String scopeType, Set<Long> scopeIds) {
        return TEAM.equals(scopeType)
                ? scopeContentAccessGate.filterAccessibleTeamIds(userId, scopeIds)
                : accessControlService.findActiveMembershipJoinedAtByScope(userId, scopeType).keySet();
    }
}
