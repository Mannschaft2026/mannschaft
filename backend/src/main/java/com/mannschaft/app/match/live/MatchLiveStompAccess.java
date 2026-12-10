package com.mannschaft.app.match.live;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import com.mannschaft.app.match.entity.MatchEntity;
import com.mannschaft.app.match.repository.MatchRepository;
import com.mannschaft.app.match.service.MatchAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * STOMP 経路で試合速報 {@code /topic/matches/{matchId}/live} を受信してよいかの判定
 * （送出直前の判定・既存購読の再認可で共有する述語。CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>可視性は購読認可（{@link MatchLiveSubscriptionInterceptor}）と同じ {@link MatchAccessService#canView}
 * （F00 の Resolver。非公開チームの試合は Resolver の上限で見えなくなる。匿名も判定する）。加えて、試合の主体チームが
 * 非公開チームで閲覧者がその正式メンバー以上でないときに、SYSTEM_ADMIN であっても受信させない（WebSocket では
 * SYSTEM_ADMIN を免除しない。F00 §20.2 の (b)）。</p>
 */
@Component
@RequiredArgsConstructor
public class MatchLiveStompAccess implements StompDestinationAuthorizer {

    /** 試合速報の宛先（matchId は UUID）。 */
    static final Pattern MATCH_LIVE_DESTINATION = Pattern.compile(
            "^/topic/matches/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/live$");

    private static final String SCOPE_TEAM = "TEAM";

    private final MatchAccessService matchAccessService;
    private final MatchRepository matchRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;

    @Override
    public boolean handles(String destination) {
        return destination != null && MATCH_LIVE_DESTINATION.matcher(destination).matches();
    }

    @Override
    public Set<String> invalidationKeys(String destination) {
        return matchIdOf(destination).flatMap(matchRepository::findById).map(match -> {
            Set<String> keys = new HashSet<>();
            // 試合単位のキー（対戦相手の変更で失効させ、既存購読を再判定し、失効キーを引き直す）
            keys.add(StompAccessKeys.match(match.getId()));
            if (match.getTeamId() != null) {
                keys.add(StompAccessKeys.team(match.getTeamId()));
            }
            if (match.getOpponentTeamId() != null) {
                keys.add(StompAccessKeys.team(match.getOpponentTeamId()));
            }
            if (match.getOrganizationId() != null) {
                keys.add(StompAccessKeys.scope("ORGANIZATION", match.getOrganizationId()));
            }
            return Set.copyOf(keys);
        }).orElse(Set.of());
    }

    @Override
    public boolean permits(Long userId, String destination) {
        Optional<UUID> matchId = matchIdOf(destination);
        if (matchId.isEmpty() || !matchAccessService.canView(userId, matchId.get())) {
            return false;
        }
        // Resolver が SYSTEM_ADMIN を通していても、主体チームの親チーム上限は免除しない（上限を越えないときだけ追加照会しない）
        Optional<Long> owningTeamId = matchRepository.findById(matchId.get()).map(MatchEntity::getTeamId);
        return owningTeamId.isEmpty()
                || !scopeContentAccessGate.isBeyondTeamContentCap(userId, owningTeamId.get(), SCOPE_TEAM);
    }

    private static Optional<UUID> matchIdOf(String destination) {
        if (destination == null) {
            return Optional.empty();
        }
        Matcher matcher = MATCH_LIVE_DESTINATION.matcher(destination);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(matcher.group(1)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
