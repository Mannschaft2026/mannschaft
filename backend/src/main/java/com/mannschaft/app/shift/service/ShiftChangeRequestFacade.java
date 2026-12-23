package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.ChangeRequestResponse;
import com.mannschaft.app.shift.dto.CreateChangeRequestRequest;
import com.mannschaft.app.shift.dto.ReviewChangeRequestRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * シフト変更依頼の <b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W2: 認可を {@code @Transactional} の外へ出す。本クラスは {@code @Transactional} を
 * <b>付けない</b>（クラスにもメソッドにも）。流れは「{@link ShiftChangeRequestService} の readOnly な scope 解決
 * （自ドメインのみ）→ 認可 → {@link ShiftChangeRequestService} の tx（中で読み直す）」。
 * Controller は本クラスだけを呼ぶ。名前を {@code *AccessService} / {@code *AccessGate} にしないのは、
 * 呼んだだけで認可シグナル扱いになり本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。</p>
 *
 * <h3>認可表（#3528 の契約。未公開の扱いは CMP-260905-1630 で下の段落のとおり追加）</h3>
 * <pre>
 * 主体＼EP                    作成(schedule)    一覧(schedule)   詳細(id)          審査(id)         取下げ(id)
 * 部外者(非メンバー)          404 SHIFT_001     404 SHIFT_001    404 SHIFT_030     404 SHIFT_030    404 SHIFT_030
 * 同チーム一般メンバー        201               200(自分の分)    200(本人)/404 SHIFT_030(他人の依頼) 403 COMMON_002 403 SHIFT_019(他人の依頼)
 * チーム ADMIN/DEPUTY_ADMIN   201               200(全件)        200              200(状態次第)    403 SHIFT_019
 * 依頼者本人                  201               200(自分の分)    200              (一般なら 403)   204(OPEN のみ)
 *                                                                                (管理者でも 403 SHIFT_045。CMP-261010-1432)
 * SYSTEM_ADMIN(チームロール無し) 部外者と同じ（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない。取下げは 404 SHIFT_030）
 * user_roles のみの ADMIN     403 COMMON_002    403 COMMON_002   404 SHIFT_030     403 COMMON_002   403 SHIFT_019（在籍を要求。CMP-261125-2114）
 * 対象不在(依頼/スケジュール) 404 SHIFT_001     404 SHIFT_001    404 SHIFT_030     404 SHIFT_030    404 SHIFT_030
 * 親だけ不在(スケジュール)    404 SHIFT_001     404 SHIFT_001    404 SHIFT_001(本人以外) 404 SHIFT_001 404 SHIFT_001(本人以外)
 * DB 変更: 拒否・不在はすべて変更なし。成功のみ変更依頼行の insert/update。
 * </pre>
 *
 * <h3>未公開のシフト表（CMP-260905-1630）</h3>
 * <p>親シフト表が未公開（DRAFT・公開を経ない ARCHIVED）のとき、閲覧権限（{@code canView}）の無い人には次のとおり
 * 不在と同じ応答で隠す（共通の入口は {@link ShiftManageAccessGate#concealHiddenFromNonViewer}）。</p>
 * <ul>
 *   <li>作成: 一般メンバーは 404 SHIFT_001（DB 不変）。SUPPORTER・user_roles のみの管理者は従来の 403。閲覧権限のある
 *       管理者の形は tx 本体の受付判定で 409 SHIFT_012（受付は COLLECTING・ADJUSTING だけ。DRAFT を外した）。</li>
 *   <li>一覧: 一般メンバー・SUPPORTER とも、自分の依頼が残っていても 404 SHIFT_001（件数で実在を読ませない）。</li>
 *   <li>詳細: 本人は従来どおり 200（本人の経路は親の状態に依存しない）。本人以外で閲覧権限が無ければ従来どおり 404 SHIFT_030。</li>
 *   <li>審査・取下げ: 本人以外の一般メンバーは 404 SHIFT_030（公開側は 403 COMMON_002 / 403 SHIFT_019 のまま）。
 *       SUPPORTER・user_roles のみの管理者は状態に依らず従来の 403。本人の取下げは従来どおり 204（OPEN のみ）。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ShiftChangeRequestFacade {

    private final ShiftChangeRequestService changeRequestService;
    private final ShiftManageAccessGate manageGate;
    /**
     * 依頼者の表示名解決（CMP-261010-1432 M）。users は auth ドメインのため、common の越境窓口を
     * <b>トランザクションの外（本 Facade）</b>で呼ぶ（tx 入口から他ドメインの Repository へ到達させない＝D-3T）。
     */
    private final NameResolverService nameResolverService;

    /**
     * 変更依頼を作成する（スケジュール所属チームのメンバー。SUPPORTER は不可 403 COMMON_002）。
     *
     * <p>在籍（memberships）が必須。SYSTEM_ADMIN を特別扱いしない（CMP-261125-2114）。チームロールの無い
     * SYSTEM_ADMIN は部外者と同じく不在と同一応答（404 SHIFT_001）。</p>
     *
     * <p>SUPPORTER は仕様（F03.5 README: 変更依頼不可）どおり、シフト表のステータスを見る前に 403 で弾く
     * （tx 本体のステータス判定の 201/409 の差で公開状態を読ませない。CMP-260826-2127 P2）。</p>
     *
     * @param request 作成リクエスト
     * @param userId  依頼者ユーザー ID
     * @return 作成された変更依頼
     */
    public ChangeRequestResponse create(CreateChangeRequestRequest request, Long userId) {
        ShiftScheduleScope scope = changeRequestService.resolveScheduleScope(request.scheduleId());
        // CMP-260905-1630: 未公開のシフト表は、閲覧権限の無い人には不在と同じ 404（作成の 409 との差で実在を読ませない）。
        // SUPPORTER は直後のゲートで状態に依らず 403。閲覧権限のある管理者の形は tx 本体の状態判定で 409。
        // 評価した閲覧権限は後段へ渡す。判定時点で SUPPORTER（NON_VIEWER）なら、所属を読み直さずに 403 で確定する
        // （判定の後に commit された MEMBER への昇格で再判定を通り、未公開の 409 へ進ませない。CMP-260903-0701 Codex P2）。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        manageGate.requireMemberOrConceal(
                userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, true, access);
        return withRequesterName(changeRequestService.create(request, userId));
    }

    /**
     * 変更依頼一覧を取得する。管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）は
     * 全件、一般メンバーは自分の依頼のみ。
     * 越境（非メンバー）は不在と同一応答（{@code SHIFT_SCHEDULE_NOT_FOUND}）に畳む。
     *
     * @param scheduleId スケジュール ID
     * @param userId     操作者ユーザー ID
     * @return 変更依頼一覧
     */
    public List<ChangeRequestResponse> list(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = changeRequestService.resolveScheduleScope(scheduleId);
        // CMP-260905-1630: 未公開のシフト表は、閲覧権限の無い人には自分の依頼が残っていても不在と同じ 404。
        // 公開側の SUPPORTER は 200（自分の依頼）なので、未公開では SUPPORTER も 404 に揃える（false）。
        ShiftManageAccessGate.ViewAccess access = manageGate.concealHiddenFromNonViewer(
                userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, false);
        Long teamId = scope.teamId();
        // 管理者の形（閲覧扱い）か、そうでなければ同一チームの在籍者。拒否経路でのみ越境判定を行う。
        // 未公開では秘匿ゲートが評価済みなので、その結果を使い canView を 2 回評価しない。
        boolean privileged = manageGate.canView(userId, teamId, access);
        if (!privileged) {
            manageGate.requireMemberOrConceal(userId, teamId, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        }
        return withRequesterNames(changeRequestService.list(scheduleId, userId, privileged));
    }

    /**
     * 変更依頼詳細を取得する。依頼者本人または管理者の形（閲覧扱い）のみ。それ以外は存在秘匿で 404
     * （{@code CHANGE_REQUEST_NOT_FOUND}）。
     *
     * @param id     変更依頼 ID
     * @param userId 操作者ユーザー ID
     * @return 変更依頼
     */
    public ChangeRequestResponse get(Long id, Long userId) {
        ShiftChangeRequestService.ChangeRequestHead head = changeRequestService.resolveHead(id);
        if (!isOwnerWithinCap(head, userId)
                && !manageGate.canView(userId, resolveScopeOrConceal(head).teamId())) {
            // 越境は存在秘匿（未存在と同一応答）。上限を越える依頼者本人も同じ応答（AC-0159-94）。
            throw new BusinessException(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
        }
        return withRequesterName(changeRequestService.get(id, userId));
    }

    /**
     * 変更依頼を審査する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     * 管理者宛の通知の受信者（{@code RoleService#getAdminAndPermittedDeputyUserIdsByTeamId}）と同じ述語。
     *
     * @param id      変更依頼 ID
     * @param request 審査リクエスト
     * @param userId  審査者ユーザー ID
     * @return 更新された変更依頼
     */
    public ChangeRequestResponse review(Long id, ReviewChangeRequestRequest request, Long userId) {
        ShiftChangeRequestService.ChangeRequestHead head = changeRequestService.resolveHead(id);
        boolean owner = userId.equals(head.requestedBy());
        ShiftScheduleScope scope = owner
                ? changeRequestService.resolveScheduleScope(head.scheduleId())
                : resolveScopeOrConceal(head);
        ShiftManageAccessGate.ViewAccess access = ShiftManageAccessGate.ViewAccess.UNCHECKED;
        if (!owner) {
            // CMP-260905-1630: 親シフト表が未公開なら、閲覧権限の無い同チームの他メンバーには依頼の実在を
            // 不在の依頼と同じ 404 で隠す（審査の 403 との差で読ませない）。SUPPORTER は直後のゲートで状態に依らず 403。
            access = manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
        }
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND, access);
        // CMP-261010-1432 B（マスター決裁 2026-10-12）: 依頼者本人による審査は禁止。SYSTEM_ADMIN も例外にしない。
        // 認可（越境の存在秘匿）の後に置き、部外者には依頼者が誰かを観測させない。
        // tx 本体の status・version 照合より先に判定する（version が古い自己審査も 403 SHIFT_045＝AC-B3）。
        if (userId.equals(head.requestedBy())) {
            throw new BusinessException(ShiftErrorCode.SELF_REVIEW_FORBIDDEN);
        }
        return withRequesterName(changeRequestService.review(id, request, userId));
    }

    /**
     * 変更依頼を取り下げる（依頼者本人のみ。管理者による代理取下げは対象外）。
     *
     * <p>本人でない場合、当該チームの所属者（user_roles のみの管理者を含む）には
     * {@code ACCESS_DENIED}（403 / SHIFT_019）、所属しない越境（チームロールの無い SYSTEM_ADMIN を含む。
     * SYSTEM_ADMIN を特別扱いしない）の場合のみ不在と同一応答（{@code CHANGE_REQUEST_NOT_FOUND}）。
     * Gate は forbidden コードを {@code COMMON_002} 固定で持つため、SHIFT_019 を維持する本メソッドは
     * 同ゲートの所属判定（{@code belongsToTeam}）だけを踏襲する。</p>
     *
     * @param id     変更依頼 ID
     * @param userId 操作者ユーザー ID
     */
    public void withdraw(Long id, Long userId) {
        ShiftChangeRequestService.ChangeRequestHead head = changeRequestService.resolveHead(id);
        if (head.requestedBy().equals(userId) && !isOwnerWithinCap(head, userId)) {
            // 親チーム上限を越える本人（非公開チームで MEMBER 未満になった元依頼者。user_roles に管理者ロールだけ残る人を含む）は、
            // 所属者向けの 403 ではなく不在と同一応答にする（AC-0159-94）。
            throw new BusinessException(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
        }
        if (!head.requestedBy().equals(userId)) {
            // 本人でなければ取下げ不可。所属者（SYSTEM_ADMIN は特別扱いしない）には ACCESS_DENIED、越境は不在と同一応答。
            ShiftScheduleScope scope = resolveScopeOrConceal(head);
            if (!manageGate.belongsToTeam(userId, scope.teamId())) {
                throw new BusinessException(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
            }
            // CMP-260905-1630: 親シフト表が未公開なら、閲覧権限の無い在籍者（一般メンバー）には不在と同じ 404。
            // SUPPORTER は状態に依らず SHIFT_019。在籍の無い所属者（user_roles のみの管理者）は従来どおり SHIFT_019。
            // 公開側では秘匿しないので在籍の読み直し（canAccessContent）をせず、追加の認可読取を未公開経路に限る。
            if (scope.isHidden() && manageGate.canAccessContent(userId, scope.teamId())) {
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
            }
            throw new BusinessException(ShiftErrorCode.ACCESS_DENIED);
        }
        changeRequestService.withdraw(id, userId);
    }

    /**
     * 依頼の親スケジュールの scope を解決する。親が削除済み・不在なら、依頼者本人以外には
     * 存在しない依頼と同じ {@code CHANGE_REQUEST_NOT_FOUND}（404 SHIFT_030）へ畳む。
     * 親スケジュール不在の {@code SHIFT_SCHEDULE_NOT_FOUND}（SHIFT_001）をそのまま返すと、
     * 「依頼は実在するが親が消えている」ことが不在依頼との差で読めるため（CMP-260826-2127）。
     * 依頼者本人にはこれを使わず、従来の診断を残す。
     */
    private ShiftScheduleScope resolveScopeOrConceal(ShiftChangeRequestService.ChangeRequestHead head) {
        try {
            return changeRequestService.resolveScheduleScope(head.scheduleId());
        } catch (BusinessException e) {
            if (e.getErrorCode() == ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND) {
                throw new BusinessException(ShiftErrorCode.CHANGE_REQUEST_NOT_FOUND);
            }
            throw e;
        }
    }

    /**
     * 依頼者本人として通してよいか（本人であり、かつ親チーム上限の内側）。本人の成功経路にも上限を AND する
     * （CMP-261124-0159 AC-0159-94。非公開チームで MEMBER 未満になった元依頼者・在籍を失った依頼者は本人として通さない）。
     * 親スケジュールが消えている本人は従来の診断を残すため、上限を判定できないものとして本人のまま通す。
     */
    private boolean isOwnerWithinCap(ShiftChangeRequestService.ChangeRequestHead head, Long userId) {
        if (!head.requestedBy().equals(userId)) {
            return false;
        }
        // 親が論理削除済みでも変更依頼は残るため、認可用のチームは論理削除済みの親からも解決する。
        // 親が本当に存在しない場合だけ上限を判定できず、従来の診断を残して本人のまま通す。
        return changeRequestService.resolveAuthzTeamId(head.scheduleId())
                .map(teamId -> !manageGate.isBeyondContentCap(userId, teamId))
                .orElse(true);
    }

    /**
     * 応答一覧に依頼者の表示名（{@code requesterName}）を付ける（CMP-261010-1432 M）。
     *
     * <p>名前解決は一覧 1 回のバッチ（件数に依らずクエリ数一定）。解決できない userId（退会者等）は
     * {@code null}。返す範囲は認可済みの一覧そのものなので、露出する名前は増えない（一般メンバーは自分の依頼だけ）。</p>
     */
    private List<ChangeRequestResponse> withRequesterNames(List<ChangeRequestResponse> responses) {
        if (responses.isEmpty()) {
            return responses;
        }
        Set<Long> requesterIds = responses.stream()
                .map(r -> r.getRequestInfo().requestedBy())
                .collect(Collectors.toSet());
        Map<Long, String> names = nameResolverService.resolveUserDisplayNames(requesterIds);
        return responses.stream()
                .map(r -> r.toBuilder().requesterName(names.get(r.getRequestInfo().requestedBy())).build())
                .toList();
    }

    /** 単票版の {@link #withRequesterNames}。 */
    private ChangeRequestResponse withRequesterName(ChangeRequestResponse response) {
        return withRequesterNames(List.of(response)).get(0);
    }
}
