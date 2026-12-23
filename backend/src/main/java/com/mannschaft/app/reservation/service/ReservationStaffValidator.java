package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.reservation.ReservationErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 予約の担当スタッフの検証（CMP-261216-1048 PR-2）。
 *
 * <p>予約枠（{@code reservation_slots.staff_user_id}）・週間テンプレート（{@code reservation_slot_templates.staff_user_id}）・
 * 予約ライン（{@code reservation_lines.default_staff_user_id}）の作成と更新で、担当者になれない人を入れさせない。</p>
 *
 * <p>判定は新しく書かず、カルテ・施術記録と同じ {@link ScopeContentAccessGate#isActiveTeamStaff}（正本は
 * {@code TeamRecipientAccessQuery#findActiveTeamStaff}）を使う。担当者になれるのは、在籍中（アーカイブ・SUPPORTER 行なし）
 * で本人が未削除かつ ACTIVE の、チームの ADMIN / DEPUTY_ADMIN、またはチームの MEMBER 向け権限グループで担当スタッフの権限
 * （SERVE_AS_STAFF）を持つ MEMBER。存在しない利用者・他チームの人も同じ {@link ReservationErrorCode#STAFF_NOT_ASSIGNABLE}
 * （422）にする。</p>
 *
 * <p>トランザクションを開かない（呼び出し側の書き込みトランザクションの中で判定し、拒否なら行を変えずに終わる）。</p>
 */
@Component
@RequiredArgsConstructor
public class ReservationStaffValidator {

    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 担当スタッフが担当者になれる人であることを確かめる。null は担当なし（作成）・据え置き（更新）なので検証しない。
     *
     * @param teamId      チーム ID
     * @param staffUserId 担当スタッフの利用者 ID（null 可）
     * @throws BusinessException 担当者になれない人なら {@link ReservationErrorCode#STAFF_NOT_ASSIGNABLE}
     */
    public void requireAssignable(Long teamId, Long staffUserId) {
        if (staffUserId == null) {
            return;
        }
        if (!scopeContentAccessGate.isActiveTeamStaff(staffUserId, teamId)) {
            throw new BusinessException(ReservationErrorCode.STAFF_NOT_ASSIGNABLE);
        }
    }
}
