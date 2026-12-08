package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.reservation.ReservationErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 予約閲覧の view ゲート（会員 or 公開）を一箇所に集約した<b>単一述語</b>。
 *
 * <p>「@PreAuthorize の単純ロール式では表現できない」予約閲覧可否
 * （{@code isMember} または {@code allow_public_reservation}）を Service 層で判定する。
 * 予約作成（{@code ReservationService.createReservation}）と機能C グリッド
 * （{@code ReservationGridService}）が<b>同一述語を共有</b>し、判定の二重実装を避ける
 * （§4.C / §2 self-gate）。</p>
 *
 * <p>非許可（非会員かつ非公開）は {@link ReservationErrorCode#RESERVATION_PERMISSION_DENIED}
 * （RESERVATION_021・HTTP 403）を投げる。未認証は呼出元の認証層で 401。</p>
 *
 * <p><b>配置意図（認可ゲートは public read 入口に置く）:</b> 本ガードは予約作成・グリッドという
 * <b>public な read/write 入口</b>からのみ呼ばれ、{@code userId} を引数で受ける。バッチ/リスナー
 * （SecurityContext 無し）が踏む共有 private mapper には置かない。</p>
 */
@Component
@RequiredArgsConstructor
public class ReservationViewAccessGuard {

    private static final String TEAM = "TEAM";

    private final ReservationTeamSettingService settingService;
    /** 在籍と親チーム上限の判定（CMP-261124-0159・F00 §20.3 の共通の門。isMember の直呼び禁止）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * ユーザーが当該チームの予約を閲覧/申込できるかを判定し、不可なら 403 を投げる。
     *
     * <p>既定（{@code allow_public_reservation = false}）→ チーム所属（SUPPORTER 以上＝memberships 存在）必須。
     * 裏設定で公開（{@code true}）にした場合はログイン済みなら誰でも可（匿名は認証層で 401）。</p>
     *
     * <p><b>親チーム上限（CMP-261124-0159 PR-W2）:</b> チームの公開範囲が非公開（{@code MEMBERS_AND_ABOVE}）のとき、
     * 中身を見せるのは ADMIN / DEPUTY_ADMIN / MEMBER だけ。会員判定は共通の門
     * （{@link ScopeContentAccessGate#canAccessScopeContent}）で行い、在籍サポーター・ゲスト・部外者は
     * 非会員と同一の拒否（RESERVATION_021）になる。{@code allow_public_reservation = true} の公開予約でも、
     * 非公開チームでは上限が勝つ（公開予約は「会員でなくても見える」だけで、チームの公開範囲の上限は越えられない）。
     * 公開側のチーム（{@code SUPPORTERS_AND_ABOVE} 以上）では本戦役前と同一。</p>
     *
     * @param teamId チームID
     * @param userId 判定対象ユーザーID
     * @throws BusinessException 非会員かつ非公開、または親チーム上限を越える場合
     *         （{@link ReservationErrorCode#RESERVATION_PERMISSION_DENIED}）
     */
    public void assertCanView(Long teamId, Long userId) {
        // 公開予約 ON では従来「ログイン済みなら誰でも可」で、非在籍の SYSTEM_ADMIN も通っていた。この既存の扱いを
        // 上限より前に残す（F00 §20.2 規則 6）。公開予約 OFF では従来どおり在籍が必須で、SYSTEM_ADMIN にも新たな許可は足さない。
        boolean allowed = settingService.isAllowPublic(teamId)
                ? (!scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM)
                        || scopeContentAccessGate.isSystemAdmin(userId))
                : scopeContentAccessGate.canAccessScopeContent(userId, teamId, TEAM);
        if (!allowed) {
            throw new BusinessException(ReservationErrorCode.RESERVATION_PERMISSION_DENIED);
        }
    }

    /**
     * 親チーム上限を越えるか（非公開チームで MEMBER 未満）。本人・管理者の高速パスの成功経路に AND するための照会
     * （F00 §20.4・AC-0159-94）。在籍の有無は問わず、{@link ScopeContentAccessGate#isBeyondTeamContentCap} と同一。
     *
     * @param teamId チームID
     * @param userId 判定対象ユーザーID
     * @return 上限を越えるなら true
     */
    /** SYSTEM_ADMIN か（共通の門への委譲。管理者経路の上限で SYSTEM_ADMIN の従来の成否を保つ用）。 */
    public boolean isPlatformAdmin(Long userId) {
        return scopeContentAccessGate.isSystemAdmin(userId);
    }

    public boolean isBeyondContentCap(Long teamId, Long userId) {
        return scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM);
    }
}
