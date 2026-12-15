package com.mannschaft.app.shift.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.CreateSwapRequestRequest;
import com.mannschaft.app.shift.dto.ResolveSwapRequestRequest;
import com.mannschaft.app.shift.dto.SwapRequestResponse;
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
 * <h3>認可表（スコープの許可主体を維持し、作成資格をCMP-261021-0647で明確化）</h3>
 * <pre>
 * 主体＼EP                      一覧(teamId)   作成(slot)        承諾(swap)        承認/却下(swap)   取消(swap)
 * 部外者(非メンバー)            403 COMMON_002 404 SHIFT_002     404 SHIFT_005     404 SHIFT_005     404 SHIFT_005
 * 同チーム SUPPORTER            403 COMMON_002 403 COMMON_002    403 COMMON_002    403 COMMON_002    403 COMMON_002
 * 同チーム一般メンバー          200(関係分のみ) 201(作成資格※)   200(状態次第)     403 COMMON_002    403 COMMON_002(本人以外)
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY 200(全件)      201(作成資格※)   200(状態次第)     200(状態次第)     204(状態次第)
 * MANAGE_SHIFTS 無しの DEPUTY    切替OFF=一般メンバーと同じ／閲覧切替ON=一覧のみ全件。承認/却下・他人の取消は常に 403 COMMON_002
 * 申請者本人                    200            -                (自己承諾は 400 SWAP_SELF_REQUEST) - 204(PENDING のみ。親の存在に依存しない)
 * SYSTEM_ADMIN(チームロール無し) 一覧 403／承認・取消は部外者と同じ（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない）
 * user_roles のみの ADMIN       200(全件)      403 COMMON_002   403 COMMON_002    200(状態次第)     204(状態次第)
 * 対象不在(swap/slot)           (n/a)          404 SHIFT_002    404 SHIFT_005     404 SHIFT_005     404 SHIFT_005
 * 親が不在(枠/スケジュール)     (n/a)          404 SHIFT_002    404 SHIFT_005     404 SHIFT_005     404 SHIFT_005(本人以外)
 * DB 変更: 拒否・不在はすべて変更なし。承認はswap・枠の担当・割当履歴を同時更新する。
 * </pre>
 * <p>※作成資格はPUBLISHEDかつ現在のassigned_user_idsに本人を含むこと。スコープ認可通過後の業務TXで
 * 状態を先に確認し、非PUBLISHEDは409 SHIFT_012、本人外・未割当は403 SHIFT_019とする。
 * 管理者のスコープ認可バイパスも、この業務資格を免除しない。個別指名・全体募集とも同じ条件である。</p>
 * <p>親の不在・論理削除も入力リソースの不在コードへ畳む（CMP-260903-0657）。
 * スコープ解決とtx内の読み直しで同じ応答を返し、SYSTEM_ADMINにも親削除後の子の実在を漏らさない。
 * 本人取消だけは従来どおり親の存在に依存しない。</p>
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
        ShiftSwapService.SwapScope scope = swapService.resolveSlotScope(req.getSlotId());
        // 越境（他チームの slotId）は不在と同一応答（SHIFT_SLOT_NOT_FOUND）に畳む。
        manageGate.requireMemberOrConceal(
                userId, scope.teamId(), ShiftErrorCode.SHIFT_SLOT_NOT_FOUND, true);
        return swapService.createSwapRequest(req, userId);
    }

    /**
     * 交代リクエストを承諾する（当該チームのメンバー、SUPPORTER 不可）。
     *
     * @param swapId     交代リクエスト ID
     * @param accepterId 承諾者 ID
     * @return 更新された交代リクエスト
     */
    public SwapRequestResponse acceptSwapRequest(Long swapId, Long accepterId) {
        ShiftSwapService.SwapScope scope = swapService.resolveSwapScope(swapId);
        manageGate.requireMemberOrConceal(
                accepterId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND, true);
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
        manageGate.requireManageOrConceal(adminId, scope.teamId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        Long expectedAccepterId = null;
        if ("APPROVE".equals(req.getAction())) {
            expectedAccepterId = swapService.resolveApprovalAccepterId(swapId);
            // 承諾後の脱退・資格変更を再検査する。却下は受諾者の現在資格に依存しない。
            if (!manageGate.canAccessContent(expectedAccepterId, scope.teamId())
                    || accessControlService.isSupporter(expectedAccepterId, scope.teamId(), TEAM)
                    || !userStatusLookupService.isActive(expectedAccepterId)) {
                throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
            }
        }
        return swapService.resolveSwapRequest(swapId, req, adminId, expectedAccepterId);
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
            manageGate.requireOwnerOrManageOrConceal(
                    userId, scope.teamId(), scope.requesterId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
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
