package com.mannschaft.app.membership.authorship;

import com.mannschaft.app.auth.service.UserProfileLookupService;
import com.mannschaft.app.auth.service.UserProfileLookupService.UserProfile;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.membership.repository.MembershipRepository.ActiveScopeUserPair;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.organization.service.OrganizationMembershipService.OrgDistributionScopes;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 「書いた物」の投稿者名を、書いた物が置かれたスコープの在籍で決める正準の入口（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p><b>在籍の定義（マスター裁定 R4・R5）</b>:</p>
 * <ul>
 *   <li>TEAM: そのチームの memberships が MEMBER / SUPPORTER で {@code left_at IS NULL}。</li>
 *   <li>ORGANIZATION: その組織、またはその配下（全子孫組織・配下に ACTIVE で参加しているチーム）の
 *       memberships が MEMBER / SUPPORTER で {@code left_at IS NULL}。配下の定義は
 *       {@link OrganizationMembershipService#resolveOrgDistributionScopes} が持つ配信母集団の定義をそのまま使う。</li>
 *   <li>いずれも users 行が引けること（{@code @SQLRestriction} により退会受付中・物理削除済みは引けず、名無し）。</li>
 *   <li>{@code user_roles} だけの元管理者・GUEST・SYSTEM_ADMIN は memberships に行が無いので名無し。
 *       {@code archived_at} は見ない（アーカイブ在籍は在籍扱い）。</li>
 * </ul>
 *
 * <p><b>SQL 本数（AC8）</b>: 1 回の解決で、空集合 0 本／TEAM のみ 2 本（users・memberships）／
 * ORGANIZATION を含むと 3 本（users・配下スコープ・memberships）。件数で変わらない。
 * 判定対象の著者が 1 人も users で引けなければ、在籍の SQL は撃たない。</p>
 *
 * <p><b>失敗時（AC16）</b>: 判定中の例外は握りつぶさず上へ投げる（本名へ倒さない。REST は 500 になる）。
 * アバター URL の解決失敗だけは {@link MediaUrlResolver} が null へ縮退する（avatarUrl だけ null）。</p>
 *
 * <p>DB の名前は書き換えない（{@code UserEntity#anonymize()} は呼ばない）。表示のたびに決める。</p>
 *
 * <p><b>置き場所</b>: 在籍（memberships）の判定は membership ドメインの業務なので、この入口と値の型は
 * {@code common}（業務を知らない kernel。L1-G の KernelNoBusinessDependencyArchTest）ではなく membership に置く。
 * ユーザーの素材は認証ドメインの窓口 {@link UserProfileLookupService} から受け取り、{@code UserRepository} や
 * {@code UserEntity} を直接持たない（D-1 / D-3 / D-5）。このクラス自身はトランザクションを開かない
 * （auth・organization・membership をまたぐ読み取りを 1 つのトランザクションにしない。各読み取りは各ドメインの
 * 読み取り専用トランザクションで行う）。</p>
 */
@Service
@RequiredArgsConstructor
public class ScopedAuthorResolver {

    private final UserProfileLookupService userProfileLookupService;
    private final MembershipRepository membershipRepository;
    private final OrganizationMembershipService organizationMembershipService;
    private final MediaUrlResolver mediaUrlResolver;

    /**
     * 複数スコープにまたがる（スコープ, 著者）の組をまとめて解決する。
     *
     * @param refs  判定したい組（null・空なら SQL を撃たず空の対応を返す。著者 null の組は名無し）
     * @param style 在籍者の名前の種類
     * @return 解決済みの対応（在籍していない組は {@link AuthorView#ANONYMOUS}）
     */
    public AuthorDirectory resolve(Collection<AuthorRef> refs, NameStyle style) {
        Objects.requireNonNull(style, "style");
        if (refs == null || refs.isEmpty()) {
            return AuthorDirectory.empty();
        }
        Set<AuthorRef> targets = new LinkedHashSet<>();
        for (AuthorRef ref : refs) {
            if (ref != null && ref.userId() != null) {
                targets.add(ref);
            }
        }
        if (targets.isEmpty()) {
            return AuthorDirectory.empty();
        }

        // 1 本目: users（退会受付中・物理削除済みは @SQLRestriction で返らない）
        Set<Long> userIds = new HashSet<>();
        targets.forEach(ref -> userIds.add(ref.userId()));
        Map<Long, UserProfile> users = new HashMap<>();
        for (UserProfile user : userProfileLookupService.findProfiles(userIds)) {
            users.put(user.id(), user);
        }
        if (users.isEmpty()) {
            return AuthorDirectory.empty();
        }
        targets.removeIf(ref -> !users.containsKey(ref.userId()));

        Set<Long> teamIds = new HashSet<>();
        Set<Long> rootOrgIds = new HashSet<>();
        for (AuthorRef ref : targets) {
            (ref.scope().type() == ScopeType.TEAM ? teamIds : rootOrgIds).add(ref.scope().id());
        }

        // 2 本目（ORGANIZATION を含むときだけ）: 配下スコープ（全子孫組織・配下 ACTIVE チーム）
        Map<Long, OrgDistributionScopes> orgScopes = organizationMembershipService
                .resolveOrgDistributionScopes(rootOrgIds);
        Set<Long> allTeamIds = new HashSet<>(teamIds);
        Set<Long> allOrgIds = new HashSet<>(rootOrgIds);
        orgScopes.values().forEach(scopes -> {
            allOrgIds.addAll(scopes.organizationIds());
            allTeamIds.addAll(scopes.teamIds());
        });

        // 最後の 1 本: memberships の在籍（種別が混ざっても 1 本）
        Set<Long> aliveUserIds = users.keySet();
        List<ActiveScopeUserPair> pairs;
        if (allOrgIds.isEmpty()) {
            pairs = membershipRepository.findActiveScopeUserPairs(ScopeType.TEAM, allTeamIds, aliveUserIds);
        } else if (allTeamIds.isEmpty()) {
            pairs = membershipRepository.findActiveScopeUserPairs(ScopeType.ORGANIZATION, allOrgIds, aliveUserIds);
        } else {
            pairs = membershipRepository.findActiveTeamAndOrganizationUserPairs(allTeamIds, allOrgIds, aliveUserIds);
        }
        Set<Membership> active = new HashSet<>();
        for (ActiveScopeUserPair pair : pairs) {
            active.add(new Membership(pair.getScopeType(), pair.getScopeId(), pair.getUserId()));
        }

        Map<AuthorRef, AuthorView> named = new HashMap<>();
        Map<Long, AuthorView> viewByUser = new HashMap<>();
        for (AuthorRef ref : targets) {
            if (isActive(ref, active, orgScopes)) {
                named.put(ref, viewByUser.computeIfAbsent(ref.userId(), id -> toView(users.get(id), style)));
            }
        }
        return AuthorDirectory.of(named);
    }

    /**
     * 1 つのスコープの著者をまとめて解決する。
     *
     * @param scope   書いた物が置かれたスコープ
     * @param userIds 著者のユーザー ID（null・空なら SQL を撃たない。null 要素は無視）
     * @param style   在籍者の名前の種類
     * @return 解決済みの対応（{@link AuthorDirectory#get(AuthorScope, Long)} で引く）
     */
    public AuthorDirectory resolveInScope(AuthorScope scope, Collection<Long> userIds, NameStyle style) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(style, "style");
        if (userIds == null || userIds.isEmpty()) {
            return AuthorDirectory.empty();
        }
        List<AuthorRef> refs = userIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .map(userId -> new AuthorRef(scope, userId))
                .toList();
        return resolve(refs, style);
    }

    private static boolean isActive(AuthorRef ref, Set<Membership> active,
                                    Map<Long, OrgDistributionScopes> orgScopes) {
        Long userId = ref.userId();
        Long scopeId = ref.scope().id();
        if (ref.scope().type() == ScopeType.TEAM) {
            return active.contains(new Membership(ScopeType.TEAM, scopeId, userId));
        }
        if (active.contains(new Membership(ScopeType.ORGANIZATION, scopeId, userId))) {
            return true;
        }
        OrgDistributionScopes scopes = orgScopes.get(scopeId);
        if (scopes == null) {
            return false;
        }
        for (Long orgId : scopes.organizationIds()) {
            if (active.contains(new Membership(ScopeType.ORGANIZATION, orgId, userId))) {
                return true;
            }
        }
        for (Long teamId : scopes.teamIds()) {
            if (active.contains(new Membership(ScopeType.TEAM, teamId, userId))) {
                return true;
            }
        }
        return false;
    }

    private AuthorView toView(UserProfile user, NameStyle style) {
        String name = style == NameStyle.FULL_NAME
                ? user.lastName() + " " + user.firstName()
                : user.displayName();
        return AuthorView.named(user.id(), name, mediaUrlResolver.resolve(user.avatarUrl()));
    }

    /** 在籍の組（スコープ種別, スコープ ID, ユーザー ID）。 */
    private record Membership(ScopeType type, Long scopeId, Long userId) {
    }
}
