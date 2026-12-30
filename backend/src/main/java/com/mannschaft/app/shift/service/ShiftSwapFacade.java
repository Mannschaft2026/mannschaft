package com.mannschaft.app.shift.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.CreateSwapRequestRequest;
import com.mannschaft.app.shift.dto.ResolveSwapRequestRequest;
import com.mannschaft.app.shift.dto.SwapRequestResponse;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * シフト交代リクエストの <b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W2: 認可（{@code AccessControlService} / {@code ScopeConcealingAccessGate}）を
 * {@code @Transactional} の外へ出す。本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。
 * 流れは「{@link ShiftSwapService} の readOnly な scope 解決（自ドメインのみ）→ 認可 →
 * {@link ShiftSwapService} の書き込み tx（中で読み直す）」。Controller は本クラスだけを呼ぶ。
 * 名前を {@code *AccessService} / {@code *AccessGate} にしないのは、呼んだだけで認可シグナル扱いになり
 * 本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。</p>
 *
 * <h3>認可表（CMP-261224-1608 で承諾・承認/却下・取消の拒否を「閲覧できない人には不在と同一」にそろえた）</h3>
 * <pre>
 * 主体＼EP                      一覧(teamId)   作成(slot)        承諾(swap)        承認/却下(swap)   取消(swap)
 * 部外者・他チーム              403 COMMON_002 404 SHIFT_002     404 SHIFT_005     404 SHIFT_005     404 SHIFT_005
 * SYSTEM_ADMIN(チームロール無し) 403 COMMON_002 404 SHIFT_002     404 SHIFT_005     404 SHIFT_005     404 SHIFT_005（特別扱いしない）
 * 同チーム SUPPORTER            403 COMMON_002 403 COMMON_002    404 SHIFT_005§    404 SHIFT_005     404 SHIFT_005
 * user_roles のみの ADMIN 等    403 COMMON_002 403 COMMON_002    404 SHIFT_005     404 SHIFT_005     404 SHIFT_005
 * 同チーム一般メンバー          200(関係分のみ) 201(作成資格※)   200(承諾資格††)   404 SHIFT_005     404 SHIFT_005(本人以外)
 *   （指名された相手・承諾者・全体募集を見ている人を含む。切替 OFF の権限なし DEPUTY も同じ）
 * 閲覧切替 ON の権限なし DEPUTY  200(全件)      201(作成資格※)   200(承諾資格††)   403 COMMON_002    403 COMMON_002
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY 200(全件)    201(作成資格※)   200(承諾資格††)   200(状態次第‡)    204(状態次第)
 * 申請者本人                    200            -                400 SWAP_SELF_REQUEST 403 COMMON_002(管理者でなければ) 204(PENDING のみ。親の存在に依存しない)
 * 対象不在(swap/slot)           (n/a)          404 SHIFT_002    404 SHIFT_005     404 SHIFT_005     404 SHIFT_005
 * 親が不在(枠/スケジュール)     (n/a)          404 SHIFT_002    404 SHIFT_005     404 SHIFT_005     404 SHIFT_005(本人以外)
 * DB 変更: 拒否・不在はすべて変更なし。承認はswap・枠の担当・割当履歴を同時更新する。
 * </pre>
 * <p><b>承諾・承認/却下・取消の拒否（CMP-261224-1608。マスター裁定 2026-12-29 Q1 A′・Q2 a・Q3 是・Q4）</b>: 申請者本人以外で、依頼を
 * <b>管理者の形で閲覧できない人</b>は、公開状態・依頼の状態・action に依らず不在の依頼と status・本文・Content-Type まで同一の 404
 * {@code SHIFT_005}（状態の 409・action の 400 に届かない。DB 不変）。403 {@code COMMON_002} を残すのは、管理者の形で閲覧できる人
 * （閲覧切替 ON の権限なし DEPUTY の承認/却下・取消、管理者の形の人の承諾の指名外、指名外の受諾の承認）と、依頼者本人の承認/却下
 * （本人は作成時に実在を知っている）だけ。判定は承認/却下・取消が {@link ShiftManageAccessGate#requireManageOrConcealFromNonViewer}、
 * 承諾が {@link ShiftManageAccessGate#concealHiddenAsAbsentFromNonViewer} → {@link ShiftManageAccessGate#requireMemberOrConcealFromNonViewer}。
 * 順序は scope の解決（各 EP 1 回）→ 門 → 状態の確認 → 保存。</p>
 * <p>§承諾の SUPPORTER は、memberships は SUPPORTER・user_roles は DEPUTY_ADMIN といった食い違いで管理者の形で閲覧できる人だけ 403
 * {@code COMMON_002}（承諾できる人の条件は変えない。Codex M-1）。</p>
 * <p>††承諾資格（CMP-261223-1753）: 全体募集（OPEN_CALL。旧行の isOpenCall を含む）なら誰でも、相手を指名した依頼（SPECIFIC）は
 * 指名に自分が含まれるときだけ。宛先が null・空・壊れた値の SPECIFIC は誰も承諾できない。資格の無い人は、依頼を閲覧できる
 * （{@code canView}）なら 403 {@code COMMON_002}、閲覧できなければ不在の依頼と同じ 404 {@code SHIFT_005}。状態（409）より前に
 * 判定し、指名外の人には状態の差でも実在を読ませない。書き込み tx でも読み直した依頼で再判定する。
 * ‡承認（APPROVE）は受諾者に承諾資格が無ければ（指名外の人が承諾した是正前のデータ）403 {@code COMMON_002}。却下はできる。</p>
 * <p>※作成資格はPUBLISHEDかつ現在のassigned_user_idsに本人を含むこと。スコープ認可通過後の業務TXで
 * 状態を先に確認し、非PUBLISHEDは409 SHIFT_012、本人外・未割当は403 SHIFT_019とする。
 * 管理者のスコープ認可バイパスも、この業務資格を免除しない。個別指名・全体募集とも同じ条件である。</p>
 * <p>user_roles のみの ADMIN（在籍の無い所属者）は、シフトが在籍を要求するため管理者の形にならない（CMP-261125-2114。
 * {@link ShiftManageAccessGate#canManage}・{@code canView} は在籍を AND する）。一覧・作成は所属者向けの 403 {@code COMMON_002}、
 * 承諾・承認/却下・取消は CMP-261224-1608 から不在と同一の 404（Q2 a）。</p>
 * <p>親の不在・論理削除も入力リソースの不在コードへ畳む（CMP-260903-0657）。
 * スコープ解決とtx内の読み直しで同じ応答を返し、SYSTEM_ADMINにも親削除後の子の実在を漏らさない。
 * 本人取消だけは従来どおり親の存在に依存しない。</p>
 *
 * <h3>未公開のシフト表（CMP-260903-0701）</h3>
 * <p>親シフト表が未公開（DRAFT・公開を経ない ARCHIVED・status null）のときの作成は、閲覧権限（{@code canView}）の無い人に
 * 不在の枠と同じ 404 {@code SHIFT_002}（共通の入口は {@link ShiftManageAccessGate#concealHiddenFromNonViewer}。scope は各 EP で
 * 1 回だけ解決する）。承諾・承認/却下・取消は上の規則が公開状態に依らないので、未公開でも同じ表になる。違いは次のとおり。</p>
 * <pre>
 * 主体＼EP（親が未公開）          一覧(teamId)          作成(slot)       承諾(swap)        承認/却下(swap)   取消(swap)
 * 一般メンバー・切替OFFの権限なしDEPUTY 200(未公開の枠を除く) 404 SHIFT_002    404 SHIFT_005     404 SHIFT_005     404 SHIFT_005
 * 申請者本人（同上の立場）        200(未公開の枠を除く) -                400 SWAP_SELF     403 COMMON_002    204(PENDING のみ)
 * 閲覧切替 ON の権限なし DEPUTY   200(全件)             409 SHIFT_012    200(承諾資格††)   403 COMMON_002    403 COMMON_002
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY 200(全件)            409 SHIFT_012    200(承諾資格††)   却下200/承認409‡  204(状態次第)
 * SUPPORTER・user_roles のみの ADMIN 作成は 403（D-2127-1）、承諾・承認/却下・取消は公開側と同じ 404
 * 越境・SYSTEM_ADMIN(チームロール無し) 公開側と同じ（全状態で不在と同一の 404）
 * </pre>
 * <p>‡未公開でも、受諾者に承諾資格が無い（指名外の人が承諾した是正前のデータ）承認は 409 {@code SHIFT_012} より先に
 * 403 {@code COMMON_002} になる（指名の確認は業務 tx へ入る前の Facade で行うため。DB 不変。CMP-261223-1753）。</p>
 * <p>作成の 404 は不在の枠と status・本文 JSON 全体・Content-Type まで同一（担当・担当外とも、業務 tx へ入らず DB 不変）。
 * 公開側（COLLECTING・ADJUSTING・公開済み ARCHIVED）の作成は従来どおり業務 tx で 409 SHIFT_012。
 * 申請者本人の経路は親の状態を読まない（本人は作成時に実在を知っているため新しいオラクルにならない）。</p>
 */
@Service
@RequiredArgsConstructor
public class ShiftSwapFacade {

    private static final String TEAM = "TEAM";

    private final ShiftSwapService swapService;
    private final ShiftManageAccessGate manageGate;
    private final AccessControlService accessControlService;
    private final UserStatusLookupService userStatusLookupService;
    private final NameResolverService nameResolverService;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;

    /**
     * 指定チームの交代リクエスト一覧を取得する。
     *
     * <p>管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）は全件、一般メンバー（SUPPORTER 不可）は
     * 自分に関係する依頼のみ、それ以外は 403（{@code COMMON_002}）。一覧は ID を叩く EP ではなく
     * チームの存在有無が応答で割れないため、403 のまま。</p>
     *
     * @param teamId 対象チーム ID
     * @param status ステータスフィルタ
     * @param userId 操作者ユーザー ID
     * @return 交代リクエスト一覧
     */
    public List<SwapRequestResponse> listSwapRequests(Long teamId, String status, Long userId) {
        boolean privileged = checkListAccessAndIsPrivileged(teamId, userId);
        List<SwapRequestResponse> responses = swapService.listSwapRequests(teamId, status, userId, privileged);
        List<Long> userIds = responses.stream()
                .flatMap(response -> Stream.of(response.getRequesterId(), response.getAccepterId()))
                .filter(Objects::nonNull).distinct().toList();
        if (userIds.isEmpty()) {
            return responses;
        }
        Map<Long, String> names = nameResolverService.resolveUserFullNames(userIds);
        return responses.stream().map(response -> response.toBuilder()
                .requesterName(response.getRequesterId() == null ? null : names.get(response.getRequesterId()))
                .accepterName(response.getAccepterId() == null ? null : names.get(response.getAccepterId()))
                .build()).toList();
    }

    /**
     * 交代リクエストを作成する（対象チームのスコープ認可後、Serviceが公開済み・本人担当を確認）。
     *
     * @param req    作成リクエスト
     * @param userId 申請者 ID
     * @return 作成された交代リクエスト
     */
    public SwapRequestResponse createSwapRequest(CreateSwapRequestRequest req, Long userId) {
        ShiftScheduleScope scope = swapService.resolveSlotScope(req.getSlotId());
        // CMP-260903-0701: 未公開のシフト表の枠は、閲覧権限の無い人には不在の枠と同じ 404（業務 tx の 409 との差で実在を
        // 読ませない。担当・担当外とも）。SUPPORTER は直後のゲートで状態に依らず 403。閲覧権限のある人は業務 tx で 409。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        // 越境（他チームの slotId）は不在と同一応答（SHIFT_SLOT_NOT_FOUND）に畳む。閲覧者は秘匿ゲートで在籍を確認済みなので
        // その結果を渡し、在籍を読み直さない（SUPPORTER の判定は従来どおり行う）。
        manageGate.requireMemberOrConceal(
                userId, scope.teamId(), ShiftErrorCode.SHIFT_SLOT_NOT_FOUND, true, access);
        return swapService.createSwapRequest(req, userId);
    }

    /**
     * 交代リクエストを承諾する（当該チームのメンバー、SUPPORTER 不可。全体募集か、指名された人だけ。CMP-261223-1753）。
     *
     * @param swapId     交代リクエスト ID
     * @param accepterId 承諾者 ID
     * @return 更新された交代リクエスト
     */
    public SwapRequestResponse acceptSwapRequest(Long swapId, Long accepterId) {
        ShiftSwapService.SwapScope scope = swapService.resolveSwapScope(swapId);
        if (accepterId.equals(scope.requesterId())) {
            // 申請者本人は従来どおり（親の状態を読まず、自己承諾は tx の 400 SWAP_SELF_REQUEST）。
            manageGate.requireMemberOrConceal(accepterId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND, true);
            return swapService.acceptSwapRequest(swapId, accepterId);
        }
        // CMP-261224-1608（Q3 是）: 申請者以外の拒否は、依頼を管理者の形で閲覧できる人なら 403、閲覧できない人
        // （一般メンバー・SUPPORTER・user_roles だけの元管理者・越境）は不在の依頼と同じ 404。承諾できる人の条件は変えない。
        // 未公開の親は閲覧権限を 1 回だけ評価し（CMP-260903-0701）、閲覧できない人は所属を読み直さずに 404 で確定する。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenAsAbsentFromNonViewer(accepterId, scope.schedule());
        manageGate.requireMemberOrConcealFromNonViewer(
                accepterId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND, access);
        if (!scope.isAcceptableBy(accepterId)) {
            // CMP-261223-1753: 相手を指名した依頼は、指名された人しか承諾できない（全体募集は誰でも）。依頼を閲覧できる人
            // （管理者の形）には 403、閲覧できない人には不在の依頼と同じ 404（指名の有無・状態の差で実在を読ませない）。
            // 秘匿ゲートで評価した閲覧権限を使い、canView を 2 回評価しない。書き込み tx へは入らない。
            if (manageGate.canView(accepterId, scope.teamId(), access)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        }
        return swapService.acceptSwapRequest(swapId, accepterId);
    }

    /**
     * 交代リクエストを承認・却下する（当該チームの ADMIN／MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param swapId  交代リクエスト ID
     * @param req     承認・却下リクエスト
     * @param adminId 管理者 ID
     * @return 更新された交代リクエスト
     */
    public SwapRequestResponse resolveSwapRequest(Long swapId, ResolveSwapRequestRequest req, Long adminId) {
        ShiftSwapService.SwapScope scope = swapService.resolveSwapScope(swapId);
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, scope.teamId());
        if (adminId.equals(scope.requesterId())) {
            // 申請者本人は従来どおり（管理者でなければ所属者向けの 403。本人は作成時に実在を知っている。Q1 A′）。
            manageGate.requireManageOrConceal(adminId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        } else {
            // CMP-261224-1608: 申請者以外は、依頼を管理者の形で閲覧できない人（一般メンバー・指名された相手・SUPPORTER・
            // user_roles だけの元管理者・越境）に公開状態に依らず不在の依頼と同じ 404。閲覧だけできる人は 403。
            // 状態（409）・action（400）の確認より前に判定する。
            manageGate.requireManageOrConcealFromNonViewer(
                    adminId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        }
        if (teamLifecycleQuery.readCommittedState(scope.teamId()).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        }
        Long expectedAccepterId = null;
        if ("APPROVE".equals(req.getAction())) {
            expectedAccepterId = swapService.resolveApprovalAccepterId(swapId);
            // CMP-261223-1753（マスター裁可 2026-12-23）: 指名外の人が承諾した ACCEPTED（是正前の既存データ）は承認しない。
            // 承認者は管理者（依頼を閲覧できる）なので 403。却下はできる。宛先は作成後に変わらないので scope の値で判定する。
            if (!scope.isAcceptableBy(expectedAccepterId)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            // 承諾後の脱退・資格変更を再検査する。却下は受諾者の現在資格に依存しない。
            if (!manageGate.canAccessContent(expectedAccepterId, scope.teamId())
                    || accessControlService.isSupporter(expectedAccepterId, scope.teamId(), TEAM)
                    || !userStatusLookupService.isActive(expectedAccepterId)) {
                throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
            }
        }
        return swapService.resolveSwapRequest(swapId, req, adminId, expectedAccepterId, scope.teamId(), generation);
    }

    /**
     * 交代リクエストをキャンセルする（申請者本人は所属を問わず許可、それ以外は当該チームの ADMIN／MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param swapId 交代リクエスト ID
     * @param userId 操作者 ID
     */
    public void cancelSwapRequest(Long swapId, Long userId) {
        ShiftSwapService.SwapScope scope = swapService.resolveCancelScope(swapId, userId);
        if (!userId.equals(scope.requesterId())) {
            // 申請者以外は管理操作の認可。CMP-261224-1608: 依頼を管理者の形で閲覧できない人には、公開状態・依頼の状態に
            // 依らず不在の依頼と同じ 404（取消の 403・409 との差で実在を読ませない）。閲覧だけできる人は 403。
            manageGate.requireManageOrConcealFromNonViewer(
                    userId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        } else if (scope.teamId() != null && manageGate.isBeyondContentCap(userId, scope.teamId())
                && !manageGate.canManage(userId, scope.teamId())) {
            // 申請者本人の成功経路にも親チーム上限を AND する（AC-0159-94）。上限を越える本人は、管理操作の資格もなければ
            // 残存ロールの所属者向け 403 にもせず、不在と同一の 404（変更依頼の取下げと同じ扱い）。
            throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        }
        swapService.cancelSwapRequest(swapId, userId);
    }

    /**
     * 一覧 API の per-scope 認可を行い、「全件を見てよい立場か」を返す。
     *
     * @param teamId 対象チーム ID
     * @param userId 操作者ユーザー ID
     * @return 管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）なら true
     * @throws BusinessException 当該チームのメンバーでない、または SUPPORTER の場合（COMMON_002 / 403）。
     *                           チームロールを持たない SYSTEM_ADMIN も同様（CMP-261125-2114）
     */
    private boolean checkListAccessAndIsPrivileged(Long teamId, Long userId) {
        if (manageGate.canView(userId, teamId)) {
            return true;
        }
        // 一般メンバー（SUPPORTER は不可）。承諾できる立場と同じ条件に揃える。
        if (!manageGate.canAccessContent(userId, teamId)
                || accessControlService.isSupporter(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return false;
    }
}
