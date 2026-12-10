package com.mannschaft.app.corkboard.ws;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.websocket.StompAccessKeys;
import com.mannschaft.app.common.websocket.StompDestinationAuthorizer;
import com.mannschaft.app.corkboard.entity.CorkboardEntity;
import com.mannschaft.app.corkboard.repository.CorkboardRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * STOMP 経路でコルクボード {@code /topic/corkboard/{boardId}} を受信してよいかの判定
 * （購読認可・送出直前の判定・既存購読の再認可で共有する述語。CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <ul>
 *   <li>チーム・組織のボード: そのスコープの中身を読む共通の門 {@link ScopeContentAccessGate#canAccessScopeContent}
 *       （REST の {@code CorkboardScopedBoardVisibilityGuard} と同じ門。非公開チームは正式メンバー以上だけ。
 *       SYSTEM_ADMIN を特別扱いしない）。ボードの帰属スコープは購読先のボード実体から求める（宛先の申告を鵜呑みにしない）。</li>
 *   <li>個人ボード: 所有者本人だけ（個人ボードは配信しないが、購読も本人に限る）。</li>
 *   <li>未ログイン・不在・論理削除済み・想定外スコープ: 受信しない（存在を漏らさない）。</li>
 * </ul>
 *
 * <p>REST の閲覧の門はスコープの ADMIN / DEPUTY_ADMIN ロールだけ（在籍なし）でも通すが、WebSocket は在籍を要求する
 * （ロールだけで在籍の無い不整合な状態の利用者には配信しない。閲覧不可側に倒す）。</p>
 */
@Component
@RequiredArgsConstructor
public class CorkboardStompAccess implements StompDestinationAuthorizer {

    /** コルクボードの宛先（末尾厳密一致。boardId は数値）。 */
    static final Pattern BOARD_DESTINATION = Pattern.compile("^/topic/corkboard/(\\d+)$");

    /** コルクボードの名前空間（{@code /topic/corkboard} とその配下）。 */
    private static final Pattern BOARD_NAMESPACE = Pattern.compile("^/topic/corkboard(?:/.*)?$");

    private static final String SCOPE_PERSONAL = "PERSONAL";
    private static final String SCOPE_TEAM = "TEAM";
    private static final String SCOPE_ORGANIZATION = "ORGANIZATION";

    private final CorkboardRepository corkboardRepository;
    private final ScopeContentAccessGate scopeContentAccessGate;
    /** 組織のボードの一括判定（在籍者 ID の一括取得。単体の {@code canAccessScopeContent} と同じ在籍の判定）。 */
    private final AccessControlService accessControlService;

    @Override
    public boolean handles(String destination) {
        return destination != null && BOARD_DESTINATION.matcher(destination).matches();
    }

    @Override
    public Set<String> invalidationKeys(String destination) {
        return board(destination).map(board -> {
            if (SCOPE_PERSONAL.equals(board.getScopeType()) || board.getScopeId() == null) {
                return Set.<String>of();
            }
            return Set.of(StompAccessKeys.scope(board.getScopeType(), board.getScopeId()));
        }).orElse(Set.of());
    }

    @Override
    public boolean permits(Long userId, String destination) {
        if (userId == null) {
            return false;
        }
        return board(destination).map(board -> permits(board, userId)).orElse(false);
    }

    @Override
    public Set<Long> filterPermitted(String destination, Collection<Long> userIds) {
        Optional<CorkboardEntity> board = board(destination);
        Set<Long> ids = new HashSet<>();
        userIds.stream().filter(Objects::nonNull).forEach(ids::add);
        if (board.isEmpty() || ids.isEmpty()) {
            return Set.of();
        }
        CorkboardEntity entity = board.get();
        if (SCOPE_TEAM.equals(entity.getScopeType()) && entity.getScopeId() != null) {
            // チームのボードは購読者数に比例しない一括判定（結果は canAccessScopeContent と一致）
            return scopeContentAccessGate.filterAccessibleUserIdsInTeam(entity.getScopeId(), ids);
        }
        if (SCOPE_ORGANIZATION.equals(entity.getScopeType()) && entity.getScopeId() != null) {
            // 組織のボードは在籍だけで決まる（親チーム上限は TEAM だけ）。在籍者 ID の一括取得 1 本と突き合わせる
            Set<Long> members = new HashSet<>(
                    accessControlService.listActiveMemberIds(entity.getScopeId(), SCOPE_ORGANIZATION));
            Set<Long> permitted = new HashSet<>(ids);
            permitted.retainAll(members);
            return permitted;
        }
        Set<Long> permitted = new HashSet<>();
        for (Long userId : ids) {
            if (permits(entity, userId)) {
                permitted.add(userId);
            }
        }
        return permitted;
    }

    /** 購読の宛先がコルクボードの名前空間（{@code /topic/corkboard} とその配下）に入るか。 */
    static boolean inNamespace(String destination) {
        return destination != null && BOARD_NAMESPACE.matcher(destination).matches();
    }

    private boolean permits(CorkboardEntity board, Long userId) {
        String scopeType = board.getScopeType();
        if (SCOPE_PERSONAL.equals(scopeType)) {
            return userId.equals(board.getOwnerId());
        }
        if (!SCOPE_TEAM.equals(scopeType) && !SCOPE_ORGANIZATION.equals(scopeType)) {
            return false;
        }
        return scopeContentAccessGate.canAccessScopeContent(userId, board.getScopeId(), scopeType);
    }

    private Optional<CorkboardEntity> board(String destination) {
        if (destination == null) {
            return Optional.empty();
        }
        Matcher matcher = BOARD_DESTINATION.matcher(destination);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        long boardId;
        try {
            boardId = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        // @SQLRestriction で論理削除済みは引けない
        return corkboardRepository.findById(boardId);
    }
}
