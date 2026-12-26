package com.mannschaft.app.membership.dto;

import com.mannschaft.app.membership.domain.RoleKind;

/**
 * あるスコープでのアクティブ在籍の「ユーザー ID × 所属ロール種別」（JPQL のコンストラクタ式の受け皿）。
 *
 * <p>CMP-261010-1128: サポーター申請の承認が、申請者の在籍（SUPPORTER なら在籍を作らず承認・MEMBER 等なら 409）を
 * 1 本で判定するために {@link com.mannschaft.app.membership.service.MembershipService#findActiveRoleKinds} 経由で使う。
 * 他ドメインへ Repository の型（射影 IF）を見せないため、値は record で渡す。</p>
 *
 * @param userId   ユーザー ID
 * @param roleKind 所属ロール種別（MEMBER / SUPPORTER）
 */
public record MembershipUserRoleKind(Long userId, RoleKind roleKind) {
}
