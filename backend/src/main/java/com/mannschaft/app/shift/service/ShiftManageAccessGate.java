package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.team.dto.DeputyShiftViewToggles;
import com.mannschaft.app.team.service.TeamShiftSettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * シフト管理の<b>認可ゲート</b>（トランザクションの外。CMP-261125-2114）。
 *
 * <h2>方針（マスター裁定 2026-11-25）</h2>
 * <ul>
 *   <li><b>管理操作</b>（作成・更新・削除・遷移・割当・自動割当・承認・勤務制約・時給の登録・訂正・ポジション・設定変更・
 *       リマインド）は ADMIN と {@value #MANAGE_SHIFTS} を持つ DEPUTY_ADMIN だけに許可する
 *       （{@link AccessControlService#hasAdminOrPermissionInScope}）。DEPUTY_ADMIN だというだけでは許可しない。</li>
 *   <li><b>閲覧</b>（未公開シフト表・割当の非マスク・他人の交代/変更依頼・希望一覧/サマリー・PDF の管理者出力・
 *       ダッシュボード要対応のシフト希望）と<b>時給の閲覧</b>は、管理者に加えて、チームのシフト設定の切替
 *       （{@link DeputyShiftViewToggles}、既定 OFF）が ON のときに限り MANAGE_SHIFTS 無しの DEPUTY_ADMIN にも許す。
 *       OFF なら一般メンバーと同じ。切替は閲覧だけで、操作は常に MANAGE_SHIFTS が必要。</li>
 *   <li><b>在籍を要求する</b>。ADMIN の判定（{@code AccessControlService#isAdmin}）は user_roles だけを見て在籍を問わないため、
 *       チームを離脱してロールだけ残った ADMIN は管理も閲覧も不可（所属者としては 403）。通知の受信者
 *       （{@code RoleService#getAdminAndPermittedDeputyUserIdsByTeamId}、在籍中の ADMIN のみ）と審査できる人を一致させる。</li>
 *   <li><b>SYSTEM_ADMIN を特別扱いしない</b>（docs/security/03_role_authority_model.md §3.6）。チームの ADMIN でも
 *       MANAGE_SHIFTS 付き DEPUTY_ADMIN でもない SYSTEM_ADMIN は、操作も閲覧も他の部外者と同じに拒否する。</li>
 * </ul>
 *
 * <h2>拒否の作り分け（存在オラクルの封鎖。{@code ScopeConcealingAccessGate} と同じ規約）</h2>
 * <p>所属していない（越境）は呼び出し側の不在コード、所属者の権限不足は 403 {@code COMMON_002}。
 * 所属は「共通の門で中身を読める在籍」、または user_roles の ADMIN/DEPUTY_ADMIN のいずれか（両者が食い違う副管理者を
 * 越境と誤判定して 404 にしない）。</p>
 * <p>例外: 交代依頼の承諾・承認/却下・取消（申請者以外）は、所属者でも依頼を管理者の形で閲覧できなければ不在と同一の
 * {@code notFoundCode}（CMP-261224-1608。{@link #requireManageOrConcealFromNonViewer}・{@link #concealHiddenAsAbsentFromNonViewer}・
 * {@link #requireMemberOrConcealFromNonViewer}）。シフト希望の更新・削除（本人以外）も同じ
 * （CMP-261229-1304。{@link #requireOwnerOrManageOrConceal}）。</p>
 *
 * <h2>在籍判定は共通の門を通す（CMP-261124-0159・F00 §20.4・AC-0159-94）</h2>
 * <p>在籍の判定は {@code AccessControlService#isMember} を直接呼ばず、共通の門
 * {@link ScopeContentAccessGate#canAccessScopeContent}（在籍 かつ 親チーム上限の内側）で行う。非公開チーム
 * （{@code MEMBERS_AND_ABOVE}）に在籍する MEMBER 未満（是正前データのサポーター・ゲスト）は、一般メンバーの操作・
 * 本人の操作の成功経路でも、拒否経路でも、越境と同じく不在と同一の {@code notFoundCode} に倒す
 * （{@code ScopeConcealingAccessGate} の上限の扱いと同一）。ADMIN / DEPUTY_ADMIN は MEMBER 以上なので上限は掛からない。</p>
 *
 * <h2>R4（トランザクション本体は認可クラスに依存しない）</h2>
 * <p>本クラスは Facade（tx の外）から呼ぶ。閲覧切替の値や privileged の結果は Facade で解決し、
 * tx 本体へは引数として渡すこと。tx 本体から本クラスや設定を引いてはならない。
 * 例外として、認可を tx 本体の中で行う既存の Service（勤務制約・時給・可用性）は従来どおり本クラスを呼ぶ。</p>
 */
@Component
@RequiredArgsConstructor
public class ShiftManageAccessGate {

    /** シフト管理の権限名。 */
    public static final String MANAGE_SHIFTS = "MANAGE_SHIFTS";

    private static final String TEAM = "TEAM";

    /**
     * {@link #concealHiddenFromNonViewer} が評価した閲覧権限の結果（CMP-260905-1630）。後段のゲートへ渡し、
     * 同じ判定（{@link #canView}・{@link #canManage}）を 1 リクエストで 2 回評価しないために使う。
     *
     * <ul>
     *   <li>{@link #UNCHECKED}: 公開済みのため評価していない（後段は従来どおり評価する）</li>
     *   <li>{@link #MANAGER}: 管理操作ができる（{@link #canManage} が真。閲覧も可）</li>
     *   <li>{@link #VIEWER}: 閲覧だけできる（閲覧切替 ON の MANAGE_SHIFTS 無し DEPUTY_ADMIN）</li>
     *   <li>{@link #NON_VIEWER}: 閲覧できない（ここまで来るのは呼び出し側の既存の拒否に任せる SUPPORTER）。<b>拒否の確定</b>であり、
     *       後段のゲート（prior 付きの版）は所属を読み直さずに拒否する。読み直すと、判定の後に commit された
     *       SUPPORTER → MEMBER の昇格で再判定を通り、閲覧権限の無いまま未公開の業務処理へ進めてしまう（CMP-260903-0701 Codex P2）</li>
     * </ul>
     */
    public enum ViewAccess {
        UNCHECKED, MANAGER, VIEWER, NON_VIEWER;

        boolean evaluated() {
            return this != UNCHECKED;
        }

        boolean canView() {
            return this == MANAGER || this == VIEWER;
        }
    }

    private final AccessControlService accessControlService;
    private final TeamShiftSettingsService teamShiftSettingsService;

    /** 在籍と親チーム上限の判定（CMP-261124-0159・F00 §20.3 の共通の門）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    // ═════════════════════════════════════════════════════════════════════
    // 管理操作
    // ═════════════════════════════════════════════════════════════════════

    /**
     * ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN か（例外を投げない）。SYSTEM_ADMIN は特別扱いしない。
     */
    public boolean canManage(Long userId, Long teamId) {
        // ADMIN 判定（AccessControlService#isAdmin）は user_roles だけを見て在籍を問わないため、退会（チーム離脱）済みで
        // ロールだけ残った ADMIN を通してしまう。シフト管理は在籍中であることも要求する（共通の isAdmin は変えない）。
        // DEPUTY_ADMIN 側は existsDeputyAdminWithPermissionInTeam が在籍を見るので、ここで揃うだけ。
        // 在籍は共通の門で判定する（ADMIN / DEPUTY_ADMIN は MEMBER 以上なので親チーム上限は掛からない）。
        return accessControlService.hasAdminOrPermissionInScope(userId, teamId, TEAM, MANAGE_SHIFTS)
                && isEnrolledWithinCap(userId, teamId);
    }

    /**
     * 管理操作の認可。越境は {@code notFoundCode}、所属者の権限不足は 403 {@code COMMON_002}。
     *
     * @param notFoundCode 不在時に投げるコードと同一のコード
     */
    public void requireManageOrConceal(Long userId, Long teamId, ErrorCode notFoundCode) {
        if (canManage(userId, teamId)) {
            return;
        }
        throw denial(userId, teamId, notFoundCode);
    }

    /**
     * {@link #requireManageOrConceal(Long, Long, ErrorCode)} の、秘匿ゲートで評価済みの結果を使う版。
     * {@code prior} が評価済みなら {@link #canManage} を再評価しない（拒否の作り分けは同じ {@code denial}）。
     *
     * <p><b>{@code prior} には同じリクエストで得た {@link #concealHiddenFromNonViewer} の戻り値以外を渡さないこと。</b>
     * 渡された値を信じて判定を省くため、package-private にして呼び出し元を shift.service の Facade に限っている。</p>
     *
     * @param prior {@link #concealHiddenFromNonViewer} の戻り値（null は {@link ViewAccess#UNCHECKED} と同じ）
     */
    void requireManageOrConceal(Long userId, Long teamId, ErrorCode notFoundCode, ViewAccess prior) {
        if (prior == null || !prior.evaluated()) {
            requireManageOrConceal(userId, teamId, notFoundCode);
            return;
        }
        if (prior == ViewAccess.MANAGER) {
            return;
        }
        throw denial(userId, teamId, notFoundCode);
    }

    /**
     * 交代依頼の申請者以外による管理操作（承認/却下・取消）の認可（CMP-261224-1608。マスター裁定 2026-12-29 Q1 A′・Q2 a・Q4）。
     * 所属者の 403 を作らず、依頼を<b>管理者の形で閲覧できない人は所属の有無に依らず不在と同一の {@code notFoundCode}</b>にする。
     *
     * <ol>
     *   <li>管理操作ができる（{@link #canManage} と同じ判定）→ 通す</li>
     *   <li>管理者の形で閲覧だけできる（閲覧切替 ON の MANAGE_SHIFTS 無し DEPUTY_ADMIN。一覧で全件を見ており実在を知っている）
     *       → 403 {@code COMMON_002}</li>
     *   <li>それ以外（一般メンバー・指名された相手・承諾者・切替 OFF の権限なし DEPUTY_ADMIN・SUPPORTER・
     *       user_roles だけの元管理者・他チーム・部外者・チームロールの無い SYSTEM_ADMIN）→ {@code notFoundCode}</li>
     * </ol>
     *
     * <p>閲覧の判定は公開状態に依らない（閲覧できない人は未公開・公開側とも 404、閲覧できる人は未公開も見られる）ので、
     * 秘匿ゲート（{@link #concealHiddenFromNonViewer}）を前に置かない。判定の材料は {@link #evaluateViewAccess} と同じだが、
     * 照会を是正前より増やさないため（AC-16。マスター裁定 2026-12-29「増やさない書き方を探す」）、管理操作の可否と
     * 「在籍する ADMIN / DEPUTY_ADMIN か」を {@link AccessControlService#resolveScopeManagerRole} の 1 回の読み取りから判定する
     * （{@link #canManage}・{@link #isActiveAdminOrAbove} を別々に評価すると、同じ利用者の状態とロールを 2 回読む）。
     * 閲覧切替は権限の無い DEPUTY_ADMIN のときだけ読み、OFF なら在籍を読まずに不在へ畳む。</p>
     *
     * <p>{@code ShiftTxFacadeRaceAndQueryIT} K1 が spy の Gate にこのメソッドの直後のフックを仕掛けるため、public の
     * bean メソッドにしている（Facade から bean として呼ぶ）。</p>
     *
     * @param notFoundCode 不在時に投げるコードと同一のコード
     */
    public void requireManageOrConcealFromNonViewer(Long userId, Long teamId, ErrorCode notFoundCode) {
        AccessControlService.ScopeManagerRole role =
                accessControlService.resolveScopeManagerRole(userId, teamId, TEAM, MANAGE_SHIFTS);
        if (role.permitted()) {
            // canManage と同じ（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN で、在籍し親チーム上限の内側）。
            if (isEnrolledWithinCap(userId, teamId)) {
                return;
            }
        } else if (role == AccessControlService.ScopeManagerRole.UNPERMITTED_DEPUTY
                && teamShiftSettingsService.findDeputyViewToggles(teamId).shiftView()
                && isEnrolledWithinCap(userId, teamId)) {
            // evaluateViewAccess の VIEWER（閲覧切替 ON の在籍 DEPUTY_ADMIN）だけが 403。
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        throw new BusinessException(notFoundCode);
    }

    /**
     * シフト希望の更新・削除（{@code PATCH}・{@code DELETE /api/v1/shifts/requests/{id}}）の認可。本人、または管理操作
     * （管理者入力）ができる人を通す。本人判定はメモリ上の比較でクエリを撃たないため先に評価する。
     *
     * <ol>
     *   <li>持ち主本人（親チーム上限の内側）→ 通す（本人の tx へ）</li>
     *   <li>本人以外で管理操作ができる人（在籍する ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN）→ 通す（管理者入力の tx へ）</li>
     *   <li>本人以外で、他人の希望を管理者の形で閲覧だけできる人（閲覧切替 ON の MANAGE_SHIFTS 無し DEPUTY_ADMIN。
     *       希望一覧で全件を見ており実在を知っている）→ 403 {@code COMMON_002}</li>
     *   <li>それ以外（一般メンバー・切替 OFF の権限なし DEPUTY_ADMIN・SUPPORTER・user_roles だけの元管理者・他チーム・
     *       部外者・チームロールの無い SYSTEM_ADMIN）→ 所属の有無に依らず不在と同一の {@code notFoundCode}
     *       （CMP-261229-1304。所属者の 403 を作らず、他人の希望の存在を読ませない）</li>
     * </ol>
     *
     * <p>本人以外の判定は {@link #requireManageOrConcealFromNonViewer}（交代依頼の CMP-261224-1608 と同じ門）。公開状態に依らず、
     * 状態確認・入力値の検証・監査ログ・通知より前に決まる。</p>
     *
     * <p>本人の成功経路にも親チーム上限を AND する（AC-0159-94。{@code ScopeConcealingAccessGate#requireOwnerOrAdminOrConceal}
     * と同じ）。非公開チームで MEMBER 未満の所有者（外された元提出者・在籍サポーター）は本人として通さず、
     * 本人以外と同じ判定へ進み、拒否なら越境と同じ {@code notFoundCode}。本人の現在の在籍そのものは従来どおり問わない。</p>
     *
     * <p>メソッド名は従来のまま（K1 のフック・Facade の単体テスト・照会本数の IT がこの名前で参照する）。</p>
     */
    public void requireOwnerOrManageOrConceal(Long userId, Long teamId, Long ownerId, ErrorCode notFoundCode) {
        // 区分 (b): シフトは SYSTEM_ADMIN の上限免除をしない（離脱した提出者は SYSTEM_ADMIN でも本人として通さない。PR-SA）
        if (ownerId != null && Objects.equals(ownerId, userId)
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM)) {
            return;
        }
        requireManageOrConcealFromNonViewer(userId, teamId, notFoundCode);
    }

    /**
     * 管理操作の認可（{@code ?teamId=} 直接指定型）。越境・権限不足とも 403 {@code COMMON_002}
     * （隠蔽対象のリソース ID を持たず、応答がチームの実在で割れないため）。
     */
    public void requireManage(Long userId, Long teamId) {
        if (!canManage(userId, teamId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 管理操作の認可で、権限不足のコードを呼び出し側が決める版（勤務制約など独自の 403 コードを持つもの用）。
     */
    public void requireManage(Long userId, Long teamId, ErrorCode forbiddenCode) {
        if (!canManage(userId, teamId)) {
            throw new BusinessException(forbiddenCode);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 閲覧
    // ═════════════════════════════════════════════════════════════════════

    /**
     * シフトの閲覧を管理者の形で許すか（例外を投げない）。管理操作ができる人、または閲覧切替が ON のとき
     * 当該チームの DEPUTY_ADMIN。
     */
    public boolean canView(Long userId, Long teamId) {
        return evaluateViewAccess(userId, teamId).canView();
    }

    /**
     * {@link #canView(Long, Long)} の、秘匿ゲートで評価済みの結果を使う版。{@code prior} が評価済みなら再評価しない。
     *
     * <p><b>{@code prior} には同じリクエストで得た {@link #concealHiddenFromNonViewer} の戻り値以外を渡さないこと。</b>
     * 渡された値を信じて判定を省くため、package-private にして呼び出し元を shift.service の Facade に限っている。</p>
     *
     * @param prior {@link #concealHiddenFromNonViewer} の戻り値（null は {@link ViewAccess#UNCHECKED} と同じ）
     */
    boolean canView(Long userId, Long teamId, ViewAccess prior) {
        if (prior == null || !prior.evaluated()) {
            return canView(userId, teamId);
        }
        return prior.canView();
    }

    /** 閲覧権限を、管理操作の可否まで含めて 1 回で評価する（{@link #canView} の本体）。 */
    private ViewAccess evaluateViewAccess(Long userId, Long teamId) {
        // MANAGE_SHIFTS 付き DEPUTY・ADMIN は必ず isAdminOrAbove を満たすので、先に非管理系ロールを弾いて
        // 一般メンバーの閲覧経路のクエリを抑える（ここで偽なら canManage も偽）。
        if (!isActiveAdminOrAbove(userId, teamId)) {
            return ViewAccess.NON_VIEWER;
        }
        if (canManage(userId, teamId)) {
            return ViewAccess.MANAGER;
        }
        // ここへ来るのは MANAGE_SHIFTS を持たない DEPUTY_ADMIN。切替が ON のときだけ許す。
        return teamShiftSettingsService.findDeputyViewToggles(teamId).shiftView()
                ? ViewAccess.VIEWER : ViewAccess.NON_VIEWER;
    }

    /**
     * 他メンバーの時給の閲覧を許すか（例外を投げない）。管理操作ができる人、または時給閲覧切替が ON のとき
     * 当該チームの DEPUTY_ADMIN。時給の登録・訂正は対象外（{@link #canManage}）。
     *
     * <p>切替（team ドメインの設定）を読むので、{@code @Transactional} のサービスの中からは呼ばないこと
     * （D-3T: tx 入口から他ドメインの Repository へ到達させない）。時給の閲覧認可は
     * {@code ShiftHourlyRateFacade}（tx の外）で行い、tx 本体へは認可済みの引数だけを渡す。</p>
     */
    public boolean canViewHourlyRates(Long userId, Long teamId) {
        if (!isActiveAdminOrAbove(userId, teamId)) {
            return false;
        }
        // ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN は常に可。それ以外の DEPUTY_ADMIN は切替が ON のときだけ。
        return canManage(userId, teamId)
                || teamShiftSettingsService.findDeputyViewToggles(teamId).hourlyRateView();
    }

    /**
     * 閲覧の認可。許可されなければ {@link #requireManageOrConceal} と同じ作り分けで拒否する。
     */
    public void requireViewOrConceal(Long userId, Long teamId, ErrorCode notFoundCode) {
        if (canView(userId, teamId)) {
            return;
        }
        throw denial(userId, teamId, notFoundCode);
    }

    /**
     * {@link #requireViewOrConceal(Long, Long, ErrorCode)} の、秘匿ゲートで評価済みの結果を使う版。
     * {@code prior} が評価済みなら {@link #canView} を再評価しない（拒否の作り分けは同じ {@code denial}）。
     *
     * <p><b>{@code prior} には同じリクエストで得た {@link #concealHiddenFromNonViewer} の戻り値以外を渡さないこと。</b>
     * 渡された値を信じて判定を省くため、package-private にして呼び出し元を shift.service の Facade に限っている。</p>
     *
     * @param prior {@link #concealHiddenFromNonViewer} の戻り値（null は {@link ViewAccess#UNCHECKED} と同じ）
     */
    void requireViewOrConceal(Long userId, Long teamId, ErrorCode notFoundCode, ViewAccess prior) {
        if (canView(userId, teamId, prior)) {
            return;
        }
        throw denial(userId, teamId, notFoundCode);
    }

    /**
     * 未公開のシフト表を、閲覧権限（{@link #canView}）の無い人から<b>不在と同じ応答で隠す</b>（CMP-260905-1630）。
     * シフト表 ID を入力に取る参照系（とその派生）の共通の入口。公開済み、または閲覧権限がある人には何もしない。
     *
     * <p>隠す順序は詳細（{@code ShiftScheduleFacade#getSchedule}）と同じ。越境は {@code notFoundCode}、
     * 在籍の無い所属者（user_roles のみの管理者）は所属者向けの 403 {@code COMMON_002}、在籍する一般メンバーは
     * {@code notFoundCode}。SUPPORTER は公開状態に依らず呼び出し側の既存の拒否（403）に任せ、ここでは通す
     * （D-2127-1: SUPPORTER に 403/404 の差で公開状態を読ませない）。判定は {@code scope.isHidden()} の 1 回だけで、
     * scope の再解決はしない（呼び出し側が 1 回解決した scope を渡す）。</p>
     *
     * @param userId       操作者
     * @param scope        呼び出し側が 1 回だけ解決したシフト表の scope
     * @param notFoundCode 不在時に投げるコードと同一のコード
     * @return 評価した閲覧権限。後段の {@code requireViewOrConceal} / {@code requireManageOrConceal} / {@code canView}
     *         の {@code prior} 付きの版へ渡し、同じ判定を 2 回評価しない（公開済みなら {@link ViewAccess#UNCHECKED}）
     */
    public ViewAccess concealHiddenFromNonViewer(Long userId, ShiftScheduleScope scope, ErrorCode notFoundCode) {
        return concealHiddenFromNonViewer(userId, scope, notFoundCode, true);
    }

    /**
     * {@link #concealHiddenFromNonViewer(Long, ShiftScheduleScope, ErrorCode)} の SUPPORTER の扱いを選べる版。
     *
     * @param supporterDeniedDownstream SUPPORTER が呼び出し側で状態に依らず 403 になるなら true（ここでは通す）。
     *                                  公開側で SUPPORTER にも中身を返す EP（変更依頼一覧）は false にし、
     *                                  未公開では SUPPORTER も一般メンバーと同じ {@code notFoundCode} にする
     */
    public ViewAccess concealHiddenFromNonViewer(Long userId, ShiftScheduleScope scope, ErrorCode notFoundCode,
                                                 boolean supporterDeniedDownstream) {
        if (!scope.isHidden()) {
            return ViewAccess.UNCHECKED;
        }
        ViewAccess access = evaluateViewAccess(userId, scope.teamId());
        if (access.canView()) {
            return access;
        }
        // 越境は不在と同じ、在籍の無い所属者（user_roles のみの管理者）は所属者向けの 403。
        requireMemberOrConceal(userId, scope.teamId(), notFoundCode);
        if (supporterDeniedDownstream && accessControlService.isSupporter(userId, scope.teamId(), TEAM)) {
            return access;
        }
        throw new BusinessException(notFoundCode);
    }

    /**
     * 他メンバーの時給の閲覧の認可（チーム単位の一覧。権限不足は越境・所属者とも 403 {@code COMMON_002}）。
     * {@link #canViewHourlyRates} を満たさなければ拒否する。
     */
    public void requireHourlyRateViewOrDeny(Long userId, Long teamId) {
        if (!canViewHourlyRates(userId, teamId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 所属
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 当該チームの所属者として扱うか。共通の門で中身を読める在籍（{@link #isEnrolledWithinCap}）、
     * または user_roles の ADMIN/DEPUTY_ADMIN。両系統が食い違う副管理者も所属者とみなし、越境（404）に化けさせない。
     * 非公開チームに在籍する MEMBER 未満は所属者とみなさない（越境と同じ 404。AC-0159-94）。
     */
    public boolean belongsToTeam(Long userId, Long teamId) {
        return isEnrolledWithinCap(userId, teamId)
                || accessControlService.isAdminOrAbove(userId, teamId, TEAM);
    }

    /**
     * 一般メンバーの参照の認可（在籍中で、親チーム上限の内側であること。SYSTEM_ADMIN を特別扱いしない）。
     * 許可されなければ、user_roles のみの管理者は 403、それ以外（非公開チームに在籍する MEMBER 未満を含む）は
     * 越境として {@code notFoundCode}。
     */
    public void requireMemberOrConceal(Long userId, Long teamId, ErrorCode notFoundCode) {
        if (isEnrolledWithinCap(userId, teamId)) {
            return;
        }
        throw denial(userId, teamId, notFoundCode);
    }

    /**
     * 一般メンバーの操作の認可（在籍中であること。{@code excludeSupporter} が true なら SUPPORTER は 403）。
     * SYSTEM_ADMIN を特別扱いしない。{@code ScopeConcealingAccessGate#requireMemberOrConceal} の代わりに shift ではこちらを使う
     * （同ゲートは SYSTEM_ADMIN を素通しするため）。越境は {@code notFoundCode}、所属者の権限不足は 403 {@code COMMON_002}。
     */
    public void requireMemberOrConceal(Long userId, Long teamId, ErrorCode notFoundCode, boolean excludeSupporter) {
        requireMemberOrConceal(userId, teamId, notFoundCode);
        if (excludeSupporter && accessControlService.isSupporter(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * {@link #requireMemberOrConceal(Long, Long, ErrorCode, boolean)} の、秘匿ゲートで評価済みの結果を使う版（CMP-260903-0701）。
     * {@code prior} が閲覧できる（MANAGER・VIEWER）なら、秘匿ゲートの {@link #evaluateViewAccess} が在籍（親チーム上限の内側）を
     * 確認済みなので在籍の読み直しを省く。SUPPORTER の判定は省かない（在籍の確認とは別の述語のため、従来どおり評価する）。
     * {@code prior} が {@link ViewAccess#NON_VIEWER}（秘匿ゲートが判定時点で SUPPORTER と判定し、後段の拒否に任せた）なら、
     * 所属を読み直さずに判定時点の事実どおり SUPPORTER 向けの 403 {@code COMMON_002} で拒否を確定する（D-2127-1: SUPPORTER は
     * 公開状態に依らず 403）。読み直すと、判定の後に commit された SUPPORTER → MEMBER の昇格
     * （{@code MembershipService#endForRoleKindChange}）で再判定を通り、閲覧権限の無いまま未公開の交代申請を承諾でき、
     * 作成でも不在の 404 と異なる 409 が返る（CMP-260903-0701 Codex P2）。
     * それ以外（UNCHECKED・null）は従来の版へ委ねる。
     *
     * <p><b>{@code prior} には同じリクエストで得た {@link #concealHiddenFromNonViewer} の戻り値以外を渡さないこと。</b>
     * 渡された値を信じて判定を省くため、package-private にして呼び出し元を shift.service の Facade に限っている。</p>
     */
    void requireMemberOrConceal(Long userId, Long teamId, ErrorCode notFoundCode, boolean excludeSupporter,
                                ViewAccess prior) {
        if (prior == ViewAccess.NON_VIEWER) {
            // 未公開 × 判定時点の SUPPORTER。再判定の結果に依らず業務処理へ進ませない。
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        if (prior == null || !prior.canView()) {
            requireMemberOrConceal(userId, teamId, notFoundCode, excludeSupporter);
            return;
        }
        if (excludeSupporter && accessControlService.isSupporter(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 交代依頼の承諾（申請者以外。CMP-261224-1608 Q3 是）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 未公開のシフト表の交代依頼を、管理者の形で閲覧できない人から隠す（承諾の申請者以外用。CMP-261224-1608 Q3 是）。
     * {@link #concealHiddenFromNonViewer} と違い、在籍の無い所属者（user_roles だけの元管理者）にも SUPPORTER にも
     * 所属者向けの 403 を作らない。
     *
     * <p>公開済みなら評価せず {@link ViewAccess#UNCHECKED}。未公開なら閲覧権限を 1 回だけ評価し、閲覧できれば
     * {@link ViewAccess#MANAGER} / {@link ViewAccess#VIEWER}、閲覧できなければ {@link ViewAccess#NON_VIEWER} を返す
     * （ここでは投げない）。戻り値は必ず後段の {@link #requireMemberOrConcealFromNonViewer(Long, Long, ErrorCode, ViewAccess)}
     * へ渡すこと。後段は {@link ViewAccess#NON_VIEWER} を、所属を読み直さずに不在と同一の 404 で確定する
     * （判定の後に commit された SUPPORTER → MEMBER の昇格で再判定を通さない。CMP-260903-0701 Codex P2）。
     * 判定と拒否の確定を分けているのは、{@code ShiftTxFacadeRaceAndQueryIT} K7 がこのメソッドの直後に昇格を挟むため。</p>
     *
     * @param userId 操作者（申請者以外）
     * @param scope  呼び出し側が 1 回だけ解決したシフト表の scope
     * @return 評価した閲覧権限（公開済みなら {@link ViewAccess#UNCHECKED}）
     */
    public ViewAccess concealHiddenAsAbsentFromNonViewer(Long userId, ShiftScheduleScope scope) {
        if (!scope.isHidden()) {
            return ViewAccess.UNCHECKED;
        }
        ViewAccess access = evaluateViewAccess(userId, scope.teamId());
        return access.canView() ? access : ViewAccess.NON_VIEWER;
    }

    /**
     * 交代依頼の承諾（申請者以外）の在籍の認可（CMP-261224-1608 Q3 是。マスター裁定 2026-12-29）。
     * 承諾できる人の条件（在籍中・親チーム上限の内側・SUPPORTER でない）は {@link #requireMemberOrConceal(Long, Long, ErrorCode, boolean)}
     * と同一で、<b>変えるのは拒否の応答だけ</b>（Codex M-1）。
     *
     * <ul>
     *   <li>在籍していない・親チーム上限を越える（越境・部外者・user_roles だけの元管理者・SYSTEM_ADMIN・非公開チームの MEMBER 未満）:
     *       {@code notFoundCode}（在籍の無い人は管理者の形にならないので、閲覧の判定は要らない）</li>
     *   <li>SUPPORTER: 管理者の形で閲覧できる人（memberships は SUPPORTER・user_roles は DEPUTY_ADMIN といった食い違い）なら
     *       403 {@code COMMON_002}、それ以外は不在と同一の {@code notFoundCode}</li>
     * </ul>
     *
     * <p><b>在籍と SUPPORTER であることは同じ在籍の読み取りから判定する</b>
     * （{@link ScopeContentAccessGate#resolveContentEnrollmentWithoutExemption}。CMP-261224-1608 Codex P1）。別々に読むと、
     * 在籍の無い人の SUPPORTER としての加入が 2 つの読み取りの間に commit されたとき、「SUPPORTER でない」と「在籍する」が
     * 両方とも真になり、承諾できない人を業務処理へ通してしまう（tx 本体は在籍資格を再確認しない）。
     * 1 回の読み取りにしたので、照会も是正前（在籍 → SUPPORTER の 2 回）より増えない（AC-16）。
     * SUPPORTER の閲覧の判定は、在籍（上限の内側）を確認済みなので {@link #canViewEnrolled} で行う。</p>
     *
     * <p>{@code ShiftTxFacadeRaceAndQueryIT} K1 がこのメソッドの直後のフックを仕掛けるため public の bean メソッドにしている。</p>
     *
     * @param notFoundCode 不在時に投げるコードと同一のコード
     */
    public void requireMemberOrConcealFromNonViewer(Long userId, Long teamId, ErrorCode notFoundCode) {
        ScopeContentAccessGate.ContentEnrollment enrollment =
                scopeContentAccessGate.resolveContentEnrollmentWithoutExemption(userId, teamId, TEAM);
        if (!enrollment.withinCap()) {
            throw new BusinessException(notFoundCode);
        }
        if (enrollment.supporter()) {
            if (canViewEnrolled(userId, teamId)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw new BusinessException(notFoundCode);
        }
    }

    /**
     * 在籍（親チーム上限の内側）を確認済みの人の {@link #canView}（CMP-261224-1608）。{@link #evaluateViewAccess} の
     * 「在籍する ADMIN / DEPUTY_ADMIN」「管理操作ができる」の判定を {@link AccessControlService#resolveScopeManagerRole} の
     * 1 回の読み取りで行い、在籍は読み直さない。閲覧切替は権限の無い DEPUTY_ADMIN のときだけ読む。
     */
    private boolean canViewEnrolled(Long userId, Long teamId) {
        AccessControlService.ScopeManagerRole role =
                accessControlService.resolveScopeManagerRole(userId, teamId, TEAM, MANAGE_SHIFTS);
        if (role.permitted()) {
            return true;
        }
        return role == AccessControlService.ScopeManagerRole.UNPERMITTED_DEPUTY
                && teamShiftSettingsService.findDeputyViewToggles(teamId).shiftView();
    }

    /**
     * {@link #requireMemberOrConcealFromNonViewer(Long, Long, ErrorCode)} の、{@link #concealHiddenAsAbsentFromNonViewer} で
     * 評価済みの結果を使う版。
     *
     * <ul>
     *   <li>{@link ViewAccess#NON_VIEWER}（未公開で閲覧できない）: 所属を読み直さずに {@code notFoundCode} で確定する</li>
     *   <li>閲覧できる（MANAGER・VIEWER）: 在籍は評価済み。SUPPORTER なら 403 {@code COMMON_002}（管理者の形で閲覧できる人の拒否）</li>
     *   <li>それ以外（UNCHECKED・null）: 公開版へ委ねる</li>
     * </ul>
     *
     * <p><b>{@code prior} には同じリクエストで得た {@link #concealHiddenAsAbsentFromNonViewer} の戻り値以外を渡さないこと。</b>
     * 渡された値を信じて判定を省くため、package-private にして呼び出し元を shift.service の Facade に限っている。</p>
     */
    void requireMemberOrConcealFromNonViewer(Long userId, Long teamId, ErrorCode notFoundCode, ViewAccess prior) {
        if (prior == ViewAccess.NON_VIEWER) {
            throw new BusinessException(notFoundCode);
        }
        if (prior == null || !prior.canView()) {
            requireMemberOrConcealFromNonViewer(userId, teamId, notFoundCode);
            return;
        }
        if (accessControlService.isSupporter(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 中身（シフト・勤務制約・時給など）を読める在籍者か（在籍中で、かつ親チーム上限の内側）。例外を投げない。
     * 共通の門 {@link ScopeContentAccessGate#canAccessScopeContent} への委譲で、SYSTEM_ADMIN を特別扱いしない
     * （CMP-261124-0159 PR-W5。各クラスが {@code isMember} を直接呼ばず本メソッドを通す）。
     */
    public boolean canAccessContent(Long userId, Long teamId) {
        return isEnrolledWithinCap(userId, teamId);
    }

    /**
     * 中身を読める在籍者であることを要求する。違反は 403 {@code COMMON_002}
     * （従来の {@code checkMembership} の非所属拒否と同一）。
     */
    public void requireContentAccess(Long userId, Long teamId) {
        if (!isEnrolledWithinCap(userId, teamId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 親チーム上限を越えるか（非公開チームで正式メンバー以上でない。在籍の有無は問わない）。
     * 所有者・依頼者本人の成功経路に上限を AND するための判定（AC-0159-94）。
     */
    public boolean isBeyondContentCap(Long userId, Long teamId) {
        return scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM);
    }

    /** ADMIN / DEPUTY_ADMIN で、かつ在籍中か（退会済みでロールだけ残った管理者は含めない）。 */
    private boolean isActiveAdminOrAbove(Long userId, Long teamId) {
        return accessControlService.isAdminOrAbove(userId, teamId, TEAM)
                && isEnrolledWithinCap(userId, teamId);
    }

    /**
     * 在籍中で、かつ親チーム上限の内側か（共通の門 {@link ScopeContentAccessGate#canAccessScopeContentWithoutExemption}）。
     * 非公開チームでは MEMBER 以上の在籍者だけが真。公開側のチームでは在籍と同一。シフトはプラットフォーム権限の短絡を
     * 認めないため、SYSTEM_ADMIN の上限免除をしない区分 (b) を使う（CMP-261124-0159 PR-SA・F03.5 04_security_operations）。
     */
    private boolean isEnrolledWithinCap(Long userId, Long teamId) {
        return scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, teamId, TEAM);
    }

    private BusinessException denial(Long userId, Long teamId, ErrorCode notFoundCode) {
        if (!belongsToTeam(userId, teamId)) {
            // 越境（他スコープ／無所属）: 存在自体を隠す側。不在時と完全同一のコード。
            return new BusinessException(notFoundCode);
        }
        return new BusinessException(CommonErrorCode.COMMON_002);
    }
}
