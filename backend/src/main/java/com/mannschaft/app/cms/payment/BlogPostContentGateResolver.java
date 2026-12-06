package com.mannschaft.app.cms.payment;

import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.spi.ContentGateResolver;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.team.service.TeamService;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ブログ記事の課金ゲート用スコープResolver。
 */
@Component
@RequiredArgsConstructor
public class BlogPostContentGateResolver implements ContentGateResolver {

    private final BlogPostRepository blogPostRepository;
    /** PROVISIONED スコープの記事を除外するために使う（CMP-261125-2120 範囲B。{@code BlogPostService#assertScopeNotProvisioned} と同じ判定）。 */
    private final TeamService teamService;
    private final OrganizationService organizationService;

    @Override
    public String contentType() {
        return ContentGateType.POST;
    }

    /**
     * 未削除で、所有スコープが PROVISIONED（販促プロビジョニング中で未公開）でない記事の所有スコープを返す。
     *
     * <p>PROVISIONED スコープの記事は記事 API（{@code BlogPostService#assertScopeNotProvisioned}）と同じく「存在しない」と扱い、
     * 課金ゲート判定 API が存在オラクルにならないようにする（CMP-261125-2120 範囲B）。PROVISIONED 判定の例外は握りつぶさず
     * 呼び出し側（{@code ContentGateAccessService#check}）へ伝え、そこで不在と同じ 404 に畳む（解決できた扱いにはしない）。</p>
     *
     * <p><b>門との重複について</b>: PROVISIONED のスコープは後段のスコープの門（{@code ContentGateScopeGate}。
     * {@code assertActiveTeamExists} / {@code assertActiveOrganizationExists} が非 ACTIVE を拒否する）でも 404 になるため、
     * 本除外は判定としては重複する。それでも Resolver 単体で PROVISIONED スコープの記事を「解決できた」と返さないよう、
     * マスター承認の多層防御として残している。代償として、チーム記事なら teams、組織記事なら organizations の読み込みが
     * 門と合わせて 1 本重複する（判定 API 1 回あたりの定数本で、許容している）。</p>
     */
    @Override
    public Optional<ContentGateTarget> resolveForAccess(Long contentId) {
        return blogPostRepository.findById(contentId)
                .filter(post -> post.getDeletedAt() == null)
                .filter(post -> !isScopeProvisioned(post.getTeamId(), post.getOrganizationId()))
                .map(post -> new ContentGateTarget(post.getId(), post.getTeamId(), post.getOrganizationId()));
    }

    private boolean isScopeProvisioned(Long teamId, Long organizationId) {
        if (teamId != null) {
            return teamService.isProvisioned(teamId);
        }
        return organizationId != null && organizationService.isProvisioned(organizationId);
    }

    /** 未削除の記事だけを SQL 1 本で解決する（team_id / organization_id は生値のまま渡し、scope の不整合は判定側に任せる）。 */
    @Override
    public Map<Long, ContentGateTarget> resolveForAccessBatch(Collection<Long> contentIds) {
        List<Long> ids = contentIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, ContentGateTarget> targets = new HashMap<>();
        for (Object[] row : blogPostRepository.findGateTargetRowsByIdIn(ids)) {
            Long id = (Long) row[0];
            targets.put(id, new ContentGateTarget(id, (Long) row[1], (Long) row[2]));
        }
        return targets;
    }

    @Override
    public boolean existsInScope(Long contentId, Long teamId, Long organizationId) {
        if (teamId != null) {
            return blogPostRepository.existsByIdAndTeamId(contentId, teamId);
        }
        return organizationId != null
                && blogPostRepository.existsByIdAndOrganizationId(contentId, organizationId);
    }
}
