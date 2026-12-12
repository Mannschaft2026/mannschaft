package com.mannschaft.app.reservation.ws;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * STOMP 経路で臨時休業の確認状況 {@code /topic/teams/{teamId}/emergency-closures/{closureId}/confirmations} を
 * 受信してよいかの判定（購読認可・送出直前の判定・既存購読の再認可で共有する述語。CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>当該チームの ADMIN / DEPUTY_ADMIN（{@link AccessControlService#isAdminOrAbove}）であることに、チームの中身を読む
 * 共通の門の親チーム上限（{@link ScopeContentAccessGate#isBeyondTeamContentCap}。非公開チームでは正式メンバー以上）を AND する。
 * 上限で SYSTEM_ADMIN を免除しない。未ログインは受信しない。</p>
 */
@Component
@RequiredArgsConstructor
public class EmergencyClosureStompAccess implements StompDestinationAuthorizer {

    /** 確認状況の宛先（teamId / closureId は数値）。 */
    static final Pattern CONFIRMATIONS_DESTINATION = Pattern.compile(
            "^/topic/teams/(\\d+)/emergency-closures/(\\d+)/confirmations$");

    private static final String SCOPE_TEAM = "TEAM";

    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    @Override
    public boolean handles(String destination) {
        return destination != null && CONFIRMATIONS_DESTINATION.matcher(destination).matches();
    }

    @Override
    public Set<String> invalidationKeys(String destination) {
        return teamIdOf(destination).map(teamId -> Set.of(StompAccessKeys.team(teamId))).orElse(Set.of());
    }

    @Override
    public boolean permits(Long userId, String destination) {
        return teamIdOf(destination).map(teamId -> permitsTeam(userId, teamId)).orElse(false);
    }

    /**
     * 利用者がチームの確認状況を受信してよいか。
     *
     * @param userId 利用者（未ログインは null）
     * @param teamId チーム ID（宛先由来）
     * @return 受信してよければ true
     */
    boolean permitsTeam(Long userId, long teamId) {
        return userId != null
                && accessControlService.isAdminOrAbove(userId, teamId, SCOPE_TEAM)
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, SCOPE_TEAM);
    }

    /** 宛先のチーム ID（形に一致しない・数値範囲外は空）。 */
    static Optional<Long> teamIdOf(String destination) {
        if (destination == null) {
            return Optional.empty();
        }
        Matcher matcher = CONFIRMATIONS_DESTINATION.matcher(destination);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
