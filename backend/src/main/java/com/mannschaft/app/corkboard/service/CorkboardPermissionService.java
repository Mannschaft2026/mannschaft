package com.mannschaft.app.corkboard.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.corkboard.CorkboardErrorCode;
import com.mannschaft.app.corkboard.entity.CorkboardEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * F09.8 Phase A-2: 共有ボード（TEAM/ORGANIZATION）の {@code edit_policy} を検証する。
 *
 * <p>判定ルール（設計書 §2 共有ボードの編集権限モデル）:</p>
 * <ul>
 *   <li>{@code PERSONAL} ボード &rarr; ボード所有者のみ編集可（{@link CorkboardService} 側で
 *       {@code findByIdAndOwnerId} により担保済み。本サービスではスキップ）</li>
 *   <li>{@code TEAM/ORGANIZATION} かつ {@code edit_policy = ADMIN_ONLY} &rarr;
 *       当該スコープの ADMIN/DEPUTY_ADMIN のみ</li>
 *   <li>{@code TEAM/ORGANIZATION} かつ {@code edit_policy = ALL_MEMBERS} &rarr;
 *       当該スコープのメンバー全員（SUPPORTER/GUEST 等の非メンバーは拒否）</li>
 * </ul>
 *
 * <p>違反時、当該ボードを閲覧できるメンバーには {@link CorkboardErrorCode#INSUFFICIENT_PERMISSION}
 * （CORKBOARD_009 / 403）、閲覧できない者（非メンバー・他人の個人ボード）には不在と同一の
 * {@link CorkboardErrorCode#BOARD_NOT_FOUND}（CORKBOARD_001 / 404）を返す（CMP-260820-1422 存在オラクル一掃）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CorkboardPermissionService {

    private static final String SCOPE_PERSONAL = "PERSONAL";
    private static final String SCOPE_TEAM = "TEAM";
    private static final String SCOPE_ORGANIZATION = "ORGANIZATION";

    private static final String POLICY_ADMIN_ONLY = "ADMIN_ONLY";
    private static final String POLICY_ALL_MEMBERS = "ALL_MEMBERS";

    private final AccessControlService accessControlService;
    /**
     * CMP-261124-0159: ボードの中身（カード）を読み書きできる所属の判定に使う共通の門（親チーム上限）。
     * 非公開チームでは正式メンバー以上だけがボードを閲覧できるため、編集の可否・存在秘匿の判定もこれに揃える。
     */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 共有ボードのカード/セクション CRUD・位置更新の編集権限をチェックする。
     * 違反時は {@link BusinessException}（メンバーは CORKBOARD_009 / 403、閲覧できない者は CORKBOARD_001 / 404）。
     *
     * @param board  対象ボードエンティティ
     * @param userId 操作ユーザーID
     */
    public void checkEditPermission(CorkboardEntity board, Long userId) {
        if (board == null || userId == null) {
            throw new BusinessException(CorkboardErrorCode.INSUFFICIENT_PERMISSION);
        }
        String scopeType = board.getScopeType();

        // CMP-260820-1422 存在オラクル一掃: ボードを閲覧できない者（他人の個人ボード・非メンバー・
        // 想定外スコープ）には不在と同一の BOARD_NOT_FOUND（404）を返し、boardId の実在を秘匿する。
        if (SCOPE_PERSONAL.equals(scopeType)) {
            if (board.getOwnerId() != null && !board.getOwnerId().equals(userId)) {
                throw new BusinessException(CorkboardErrorCode.BOARD_NOT_FOUND);
            }
            return;
        }

        if (!SCOPE_TEAM.equals(scopeType) && !SCOPE_ORGANIZATION.equals(scopeType)) {
            // 想定外スコープ → 拒否
            throw new BusinessException(CorkboardErrorCode.BOARD_NOT_FOUND);
        }

        Long scopeId = board.getScopeId();
        String policy = board.getEditPolicy() != null ? board.getEditPolicy() : POLICY_ADMIN_ONLY;

        boolean allowed = switch (policy) {
            case POLICY_ADMIN_ONLY -> accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
            // 編集の資格なので SYSTEM_ADMIN の上限免除をしない区分 (b)（CMP-261124-0159 PR-SA・F00 §20.2 規則 6）
            case POLICY_ALL_MEMBERS -> scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType);
            default -> false;
        };

        if (!allowed) {
            log.warn("コルクボード編集権限なし: boardId={}, userId={}, scope={}, policy={}",
                    board.getId(), userId, scopeType, policy);
            // メンバーはボードを閲覧できるため 403 を返しても存在は漏れない。非メンバーは不在と同一の 404。
            // CMP-261124-0159: 親チーム上限を越える在籍者はボードを閲覧できないため、部外者と同一の 404 にする
            boolean member = POLICY_ALL_MEMBERS.equals(policy)
                    ? false
                    : scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType);
            throw new BusinessException(member
                    ? CorkboardErrorCode.INSUFFICIENT_PERMISSION
                    : CorkboardErrorCode.BOARD_NOT_FOUND);
        }
    }

    /**
     * F09.8 件A: 編集権限を例外を投げずに boolean で返す版。
     *
     * <p>{@link #checkEditPermission(CorkboardEntity, Long)} と同じ判定ロジックだが、
     * 詳細レスポンス DTO の {@code viewerCanEdit} フィールド構築用に boolean を返す。
     * フロントの「編集ボタン disabled」表示判定で利用する。</p>
     *
     * <ul>
     *   <li>{@code PERSONAL} &rarr; 所有者のみ {@code true}</li>
     *   <li>{@code TEAM} / {@code ORGANIZATION} かつ {@code ADMIN_ONLY}
     *       &rarr; ADMIN/DEPUTY_ADMIN のみ {@code true}</li>
     *   <li>{@code TEAM} / {@code ORGANIZATION} かつ {@code ALL_MEMBERS}
     *       &rarr; メンバー全員 {@code true}</li>
     *   <li>引数 null・未知スコープ・未知ポリシー &rarr; {@code false}</li>
     * </ul>
     *
     * @param board  対象ボードエンティティ
     * @param userId 操作ユーザーID
     * @return 編集可能なら {@code true}
     */
    public boolean canEdit(CorkboardEntity board, Long userId) {
        if (board == null || userId == null) {
            return false;
        }
        String scopeType = board.getScopeType();

        if (SCOPE_PERSONAL.equals(scopeType)) {
            return board.getOwnerId() != null && board.getOwnerId().equals(userId);
        }

        if (!SCOPE_TEAM.equals(scopeType) && !SCOPE_ORGANIZATION.equals(scopeType)) {
            return false;
        }

        Long scopeId = board.getScopeId();
        if (scopeId == null) {
            return false;
        }
        String policy = board.getEditPolicy() != null ? board.getEditPolicy() : POLICY_ADMIN_ONLY;

        return switch (policy) {
            case POLICY_ADMIN_ONLY -> accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
            // checkEditPermission と同じ区分 (b)（編集の資格。表示の可否も実際の編集可否と一致させる）
            case POLICY_ALL_MEMBERS -> scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType);
            default -> false;
        };
    }
}
