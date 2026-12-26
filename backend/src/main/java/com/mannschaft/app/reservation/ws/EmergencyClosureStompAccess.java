package com.mannschaft.app.reservation.ws;

import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import com.mannschaft.app.reservation.service.ReservationManageAccessGate;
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
 * <p>予約を管理できる人（{@link ReservationManageAccessGate#canManage}。ADMIN と MANAGE_RESERVATIONS を持つ在籍中の
 * DEPUTY_ADMIN。CMP-261225-0240）だけが受信する。確認状況の一覧（{@code GET .../confirmations}）と同じ判定で、権限のない
 * DEPUTY_ADMIN・在籍を失ってロールだけ残った ADMIN・SYSTEM_ADMIN は受信しない。在籍（MEMBER 種別）を要するので、
 * 親チーム上限（非公開チームでは正式メンバー以上）も満たす。未ログインは受信しない。</p>
 */
@Component
@RequiredArgsConstructor
public class EmergencyClosureStompAccess implements StompDestinationAuthorizer {

    /** 確認状況の宛先（teamId / closureId は数値）。 */
    static final Pattern CONFIRMATIONS_DESTINATION = Pattern.compile(
            "^/topic/teams/(\\d+)/emergency-closures/(\\d+)/confirmations$");

    private final ReservationManageAccessGate reservationManageAccessGate;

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
        return userId != null && reservationManageAccessGate.canManage(userId, teamId);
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
