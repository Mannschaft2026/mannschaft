package com.mannschaft.app.billing;

import com.mannschaft.app.role.service.RoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

/**
 * 柱③-B 請求担当引継: 引継先候補（＝承諾できる者）の単一の定義（設計書 §5.2・§5.5・§5.6）。
 *
 * <p>設計書は引継の受け手を一貫して「対象スコープの他 ADMIN」と定める。
 * このクラスは申請と再要求の通知先を取得する。承諾では
 * {@link BillingOperationAuthorizer} が同じ条件を操作者の保護下で再確認する。</p>
 *
 * <p><b>旧 payer を除外する理由</b>: 引継は「旧 payer から他者へ支払responsibilityを移す」操作であり、
 * 旧 payer 自身が承諾しても支払担当は変わらない。§5.5 ①（ADMIN が退会者1人だけ）を
 * 「候補なし＝ FAILED」と定義していることからも、旧 payer は候補に含まれない。</p>
 */
@Component
@RequiredArgsConstructor
public class BillingPayerHandoverCandidateResolver {

    /** 引継先候補として認めるロール。{@code requireCanManage} が通る権限より狭い。 */
    private static final String ADMIN_ROLE = "ADMIN";

    private final RoleService roleService;

    /**
     * 対象スコープの引継先候補（旧 payer を除いた ADMIN）の user_id 一覧を返す（設計書 §5.5 ①②・AC-10/17/18）。
     *
     * <p><b>越境は Service 経由</b>（{@link RoleService}）で行う。{@code role} ドメインの Repository を
     * 直接 DI するのは {@code CrossDomainRepositoryDependencyArchTest}（D-5）違反である。</p>
     *
     * <p><b>「退会予定」の除外はクエリ側で成立している</b>: {@link RoleService} の候補クエリは
     * いずれも {@code users.deleted_at IS NULL AND users.status = 'ACTIVE'} で絞る。退会申請
     * （{@code UserService#requestWithdrawal} → {@code UserEntity#requestDeletion}）は撤回ウィンドウ中でも
     * {@code deleted_at} を立てるため、退会予定の ADMIN はそもそもこの一覧に現れない。よって
     * 「ADMIN が0人」（分岐①）と「他 ADMIN 全員が退会予定」（分岐②）は同じ空リストとして現れ、
     * どちらも {@code HANDOVER_NO_CANDIDATE} になる。</p>
     *
     * <p><b>ORG / TEAM とも ADMIN ロールのみに厳密に絞る</b>（設計書 §5.6「当該スコープの ADMIN ロールを
     * 持つユーザーのみ許可」・AC-11）。ORG 側で {@code getAdminUserIdsByOrganizationId} を使ってはならない
     * 同メソッドは DEPUTY_ADMIN も返すため、引継先候補に混入する（Codex検分2巡目 P1-1）。
     * ロール名を明示する {@code getUserIdsByOrganizationIdAndRoleName} を使い、TEAM 側の
     * {@code getUserIdsByTeamIdAndRoleName} と母集合の定義を揃える。</p>
     *
     * @param oldPayerUserId 除外する旧 payer（{@code null} なら除外しない。自分へは引き継げない）
     * @return 候補の user_id（重複なし。該当なしなら空リスト）
     */
    public List<Long> candidateAdminUserIds(
            EntitlementScopeKind scopeKind, Long scopeId, Long oldPayerUserId) {

        List<Long> admins = switch (scopeKind) {
            case TEAM -> roleService.getUserIdsByTeamIdAndRoleName(scopeId, ADMIN_ROLE);
            case ORG -> roleService.getUserIdsByOrganizationIdAndRoleName(scopeId, ADMIN_ROLE);
            case USER -> List.of(); // 呼び出し前に弾いているが switch の網羅のため。
        };
        if (admins == null) {
            return List.of();
        }
        return admins.stream()
                .filter(Objects::nonNull)
                .filter(userId -> !userId.equals(oldPayerUserId))
                .distinct()
                .toList();
    }
}
