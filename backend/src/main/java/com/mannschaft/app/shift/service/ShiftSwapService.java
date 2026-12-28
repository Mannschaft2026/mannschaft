package com.mannschaft.app.shift.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.shift.ShiftAssignedUserIds;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftMapper;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.ShiftSwapTargetUserIds;
import com.mannschaft.app.shift.SwapRequestStatus;
import com.mannschaft.app.shift.dto.CreateSwapRequestRequest;
import com.mannschaft.app.shift.dto.ResolveSwapRequestRequest;
import com.mannschaft.app.shift.dto.SwapRequestResponse;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * シフト交代リクエストの <b>トランザクション本体</b>（自ドメイン = shift の Entity・Repository だけに触れる）。
 *
 * <p><b>スコープ認可はここに置かない（CMP-260923-0954 W2 / 認可をトランザクションの外へ）:</b>
 * 所属・ロールの確認は非トランザクションの {@link ShiftSwapFacade} が行い、通ったものだけを本クラスの
 * {@code @Transactional} メソッドが実行する。{@code AccessControlService} / {@code ScopeConcealingAccessGate}
 * への依存と認可用の private メソッドは本クラスに持たない（D-3T 番人と {@code ShiftTxFacadeArchTest} が固定）。
 * 作成資格（PUBLISHED・本人担当）は自ドメインの業務不変条件として書き込みTX内で確認する。
 * ADMIN / DEPUTY_ADMIN / SYSTEM_ADMIN もこの資格は免除しない。</p>
 *
 * <p><b>scope の解決と読み直し:</b> Facade は認可の前に {@link #resolveSwapScope} 等（readOnly・自ドメインのみ）で
 * 「対象 → シフト枠 → スケジュール → チーム」をたどって teamId を得る。書き込み tx では必ず
 * <b>同じ経路で読み直し</b>、どこかが不在・論理削除済みなら Facade の解決時と<b>同じコード</b>の 404 を投げて DB を変えない
 * （認可の後・tx の前に親が消える競合。K1/K5）。scope の列（slot→schedule→team）は不変という前提で、
 * 所属（memberships）の変化は従来どおりロックしない。</p>
 *
 * <p>認可の契約（主体 × 結果）は {@link ShiftSwapFacade} の Javadoc を参照。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ShiftSwapService {

    private static final String ACTION_APPROVE = "APPROVE";
    private static final String ACTION_REJECT = "REJECT";

    /** resolve の action として受け付ける値（ACTION_* と同名。不正値・小文字は入力エラー 400 にする）。 */
    private enum ResolveAction {
        APPROVE, REJECT
    }

    private final ShiftSwapRequestRepository swapRepository;
    private final ShiftSlotRepository slotRepository;
    private final ShiftScheduleRepository scheduleRepository;
    private final ShiftMapper shiftMapper;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    private final ShiftSlotService slotService;
    private final ScopeLifecycleLockService scopeLifecycleLockService;

    /**
     * 指定チームの交代リクエスト一覧を取得する。
     *
     * <p>取得範囲は必ず単一チームに閉じる（他テナントのデータには到達できない）。
     * そのうえで<b>閲覧者の立場によって可視範囲を BE 側で絞り込む</b>:</p>
     * <ul>
     *   <li><b>当該チームの管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・閲覧切替 ON の DEPUTY_ADMIN）</b>: 当該チームの全件。</li>
     *   <li><b>当該チームの一般メンバー（SUPPORTER 不可）</b>: <b>自分に関係する依頼のみ</b>。
     *       すなわち (1) 自分が指名されている（SPECIFIC かつ targetUserIds に自分が含まれる）、
     *       (2) 指名なし（OPEN_CALL。BE の承諾認可上、同一チームの誰でも承諾できる）、
     *       (3) 自分が申請した、(4) 自分が承諾済み、のいずれか。</li>
     *   <li>上記以外（部外者・SUPPORTER）: 403。</li>
     * </ul>
     *
     * <p><b>絞り込みを BE で行う理由:</b> 交代理由（{@code reason}）には体調・家庭の事情など
     * 私的な内容が書かれうる。FE で表示を隠すだけではレスポンス本文に他人の理由が乗り、
     * 開発者ツールから読めてしまう。したがって関係のない依頼は<b>返さない</b>。</p>
     *
     * <p>認可は {@link ShiftSwapFacade#listSwapRequests} が済ませており、その結果（全件可視か）を
     * {@code privileged} で受け取る。</p>
     *
     * <p><b>未公開シフト表の枠の依頼（CMP-260903-0701）:</b> 閲覧権限の無い人（{@code privileged=false}）には、親シフト表が
     * 未公開（DRAFT・公開を経ない ARCHIVED）の枠の依頼を、自分の申請でも返さない（枠の日時は未公開シフト表の骨格のため）。
     * 是正前（#4053 より前）は未公開の枠にも交代申請を作れたので、その既存データをここで絞る。述語は
     * {@code ShiftScheduleEntity#NOT_HIDDEN_JPQL}（SQL で絞り、クエリ本数は変えない）。</p>
     *
     * @param teamId     対象チームID（Facade が認可済み）
     * @param status     ステータスフィルタ（省略時は当該チームの全件）
     * @param userId     操作者ユーザーID（一般メンバーの絞り込みに使う）
     * @param privileged 当該チームの管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN・閲覧切替 ON の DEPUTY_ADMIN）なら true（全件可視）
     * @return 交代リクエスト一覧（一般メンバーは自分に関係するもののみ）
     */
    public List<SwapRequestResponse> listSwapRequests(Long teamId, String status, Long userId, boolean privileged) {
        List<ShiftSwapRequestEntity> entities;
        if (status != null) {
            SwapRequestStatus parsed = EnumInputParser.parse(SwapRequestStatus.class, status, "status");
            entities = privileged
                    ? swapRepository.findByTeamIdAndStatusOrderByCreatedAtAsc(teamId, parsed)
                    : swapRepository.findNotHiddenByTeamIdAndStatusOrderByCreatedAtAsc(teamId, parsed);
        } else {
            entities = privileged
                    ? swapRepository.findByTeamIdOrderByCreatedAtAsc(teamId)
                    : swapRepository.findNotHiddenByTeamIdOrderByCreatedAtAsc(teamId);
        }
        if (!privileged) {
            entities = entities.stream()
                    .filter(entity -> isRelatedToUser(entity, userId))
                    .toList();
        }
        List<SwapRequestResponse> responses = shiftMapper.toSwapResponseList(entities);
        List<Long> slotIds = responses.stream().map(SwapRequestResponse::getSlotId)
                .filter(Objects::nonNull).distinct().toList();
        if (slotIds.isEmpty()) {
            return responses;
        }
        Map<Long, ShiftSlotEntity> slots = slotRepository.findAllByIdIn(slotIds).stream()
                .collect(Collectors.toMap(ShiftSlotEntity::getId, slot -> slot));
        return responses.stream().map(response -> {
            ShiftSlotEntity slot = slots.get(response.getSlotId());
            if (slot == null) {
                return response;
            }
            return response.toBuilder().slotDate(slot.getSlotDate()).startTime(slot.getStartTime())
                    .endTime(slot.getEndTime()).endsNextDay(slot.getEndsNextDay()).build();
        }).toList();
    }

    /**
     * 自分の交代リクエスト一覧を取得する。
     *
     * @param userId ユーザーID
     * @return 交代リクエスト一覧
     */
    public List<SwapRequestResponse> listMySwapRequests(Long userId) {
        List<ShiftSwapRequestEntity> entities = swapRepository.findByRequesterIdOrderByCreatedAtDesc(userId);
        return shiftMapper.toSwapResponseList(entities);
    }

    /**
     * 交代リクエストを作成する。
     *
     * <p>受信者モードは以下のルールで決定する:
     * <ul>
     *   <li>openCall=true → OPEN_CALL（全体公開）</li>
     *   <li>openCall=false → SPECIFIC（特定ユーザー指定）</li>
     * </ul>
     * targetUserIds が指定されている場合は JSON 配列文字列に変換して保存する。
     * 後方互換のため targetUserIds が null でも SPECIFIC として扱う。
     *
     * @param req    作成リクエスト
     * @param userId リクエスターID
     * @return 作成された交代リクエスト
     */
    // 親ロック待ち前のsnapshotを未決照会へ持ち越さず、別スケジュールの作成を妨げるgap lockも避ける。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SwapRequestResponse createSwapRequest(CreateSwapRequestRequest req, Long userId) {
        // スコープ認可はFacade済み。親→子の順で既存の割当更新・親削除と直列化し、
        // 公開取消や担当変更のcommit後の値で作成資格を確定する（親不在も入力枠のSHIFT_002へ畳む）。
        ShiftSlotEntity slot = slotRepository.findById(req.getSlotId())
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));
        ShiftScheduleEntity schedule = scheduleRepository.findByIdForUpdate(slot.getScheduleId())
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND));
        try {
            // 親ロック待ち前の1次キャッシュ・MySQLのsnapshotを使わず、現在の割当を読み直す。
            entityManager.refresh(slot, LockModeType.PESSIMISTIC_READ);
        } catch (EntityNotFoundException e) {
            // 親ロック待ち中に枠だけが消えた場合も、既存の不在応答を維持する。
            throw new BusinessException(ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        }
        if (schedule.getStatus() != ShiftScheduleStatus.PUBLISHED) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
        if (!ShiftAssignedUserIds.parse(slot.getAssignedUserIds()).contains(userId)) {
            throw new BusinessException(ShiftErrorCode.ACCESS_DENIED);
        }

        // 宛先や募集モードにかかわらず同じ担当者の未決依頼は1件に限定する。
        // 親の排他をcommitまで保持するので、同じスケジュールの作成は判定から保存まで直列化される。
        if (swapRepository.existsBySlotIdAndRequesterIdAndStatusIn(
                slot.getId(), userId, List.of(SwapRequestStatus.PENDING, SwapRequestStatus.ACCEPTED))) {
            throw new BusinessException(ShiftErrorCode.INVALID_SWAP_STATUS);
        }

        // 受信者モードの決定
        String recipientMode = req.isOpenCall() ? "OPEN_CALL" : "SPECIFIC";

        ShiftSwapRequestEntity entity = ShiftSwapRequestEntity.builder()
                .slotId(req.getSlotId())
                .requesterId(userId)
                .reason(req.getReason())
                .isOpenCall(req.isOpenCall())
                .recipientMode(recipientMode)
                .build();

        // SPECIFIC モードで targetUserIds が指定されている場合は JSON 文字列に変換して保存
        if (req.getTargetUserIds() != null && !req.getTargetUserIds().isEmpty()) {
            try {
                entity.setTargetUserIds(objectMapper.writeValueAsString(req.getTargetUserIds()));
            } catch (JsonProcessingException e) {
                log.warn("targetUserIds の JSON 変換に失敗しました: {}", e.getMessage());
            }
        }

        entity = swapRepository.save(entity);
        log.info("交代リクエスト作成: id={}, slotId={}, requesterId={}, recipientMode={}",
                entity.getId(), req.getSlotId(), userId, recipientMode);
        return shiftMapper.toSwapResponse(entity);
    }

    /**
     * 交代リクエストを承諾する（交代相手）。
     *
     * <p>CMP-261223-1753: 申請者以外は、読み直した依頼で承諾資格（全体募集、または指名に自分が含まれる）を再判定し、
     * 無ければ不在と同じ 404 {@code SHIFT_005} にする。状態の 409 より前に判定し、指名外の人に状態の差で実在を読ませない。
     * Facade も同じ判定（閲覧できる人には 403）を済ませているので、ここで落ちるのは判定の重複による防御だけである。
     * 申請者本人は従来どおり（状態の 409 が先、PENDING なら自己承諾の 400）。</p>
     *
     * @param swapId     交代リクエストID
     * @param accepterId 承諾者ID
     * @return 更新された交代リクエスト
     */
    @Transactional
    public SwapRequestResponse acceptSwapRequest(Long swapId, Long accepterId) {
        ShiftSwapRequestEntity entity = findSwapOrThrow(swapId);
        // 認可は Facade 済み。認可の後に親（枠・スケジュール）が消えた競合を 404 にするため読み直す。
        resolveTeamIdBySwap(entity);
        if (!accepterId.equals(entity.getRequesterId()) && !isAcceptableBy(entity, accepterId)) {
            throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        }
        validatePendingStatus(entity);

        if (entity.getRequesterId().equals(accepterId)) {
            throw new BusinessException(ShiftErrorCode.SWAP_SELF_REQUEST);
        }

        entity.accept(accepterId);
        entity = swapRepository.save(entity);

        log.info("交代リクエスト承諾: id={}, accepterId={}", swapId, accepterId);
        return shiftMapper.toSwapResponse(entity);
    }

    /**
     * 交代リクエストを承認・却下する（管理者）。
     *
     * @param swapId  交代リクエストID
     * @param req     承認・却下リクエスト
     * @param adminId 管理者ID
     * @param expectedAccepterId Facadeが現在資格を確認した受諾者（却下時はnull）
     * @param expectedTeamId 認可したチームID
     * @param expectedGeneration 認可前に取得したチーム削除世代
     * @return 更新された交代リクエスト
     */
    @Transactional
    public SwapRequestResponse resolveSwapRequest(
            Long swapId, ResolveSwapRequestRequest req, Long adminId, Long expectedAccepterId,
            Long expectedTeamId, long expectedGeneration) {
        // 認可は Facade 済み。入力の action は状態の読取・更新より前に検証する（不正値は 400 COMMON_001）。
        EnumInputParser.parse(ResolveAction.class, req.getAction(), "action");
        // チーム→シフト表→枠→依頼の順に取得し、チーム削除と承認・却下の確定を直列化する。
        scopeLifecycleLockService.lockAndCheckGeneration(ScopeLifecycleKind.TEAM, expectedTeamId,
                expectedGeneration, ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        ShiftSwapRequestEntity entity = findSwapOrThrow(swapId);
        // 認可は Facade 済み。認可の後に親（枠・スケジュール）が消えた競合を 404 にするため読み直す。
        if (!expectedTeamId.equals(resolveTeamIdBySwap(entity))) {
            throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        }

        ShiftSlotEntity approvalSlot = null;
        ShiftScheduleEntity approvalSchedule = null;
        if (ACTION_APPROVE.equals(req.getAction())) {
            approvalSlot = slotRepository.findById(entity.getSlotId())
                    .orElseThrow(() -> new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
            approvalSchedule = scheduleRepository.findById(approvalSlot.getScheduleId())
                    .orElseThrow(() -> new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
            // ここまで親はscope読取だけ。古いmanaged親へロックを追加するとHibernateが先に
            // version不一致を投げるため、未編集の親だけを外して現在値をロック取得する。
            entityManager.detach(approvalSchedule);
            approvalSchedule = scheduleRepository.findByIdForUpdate(approvalSlot.getScheduleId())
                    .orElseThrow(() -> new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
            // scope解決で親・枠が既にPCへ載るため、ロック取得だけでは古い状態が残る。
            // 親→枠の順に現在読み取りし、先行commitの公開取消・手動編集・削除を反映する。
            try {
                entityManager.refresh(approvalSchedule, LockModeType.PESSIMISTIC_WRITE);
            } catch (EntityNotFoundException e) {
                throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
            try {
                entityManager.refresh(approvalSlot, LockModeType.PESSIMISTIC_WRITE);
            } catch (EntityNotFoundException e) {
                throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
            try {
                entityManager.refresh(entity, LockModeType.PESSIMISTIC_WRITE);
            } catch (EntityNotFoundException e) {
                throw new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
            }
        }
        validateAcceptedStatus(entity);

        switch (req.getAction()) {
            case ACTION_APPROVE -> {
                validateApprovalAccepter(entity);
                if (!entity.getAccepterId().equals(expectedAccepterId)) {
                    throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
                }
                // CMP-261223-1753（マスター裁可 2026-12-23）: 指名外の人が承諾した ACCEPTED（是正前の既存データ）は承認しない。
                // Facade も同じ判定を済ませている。宛先は作成後に変わらないので、ここで落ちるのは防御の重複だけ。
                if (!isAcceptableBy(entity, entity.getAccepterId())) {
                    throw new BusinessException(CommonErrorCode.COMMON_002);
                }
                if (approvalSchedule.getStatus() != ShiftScheduleStatus.PUBLISHED) {
                    throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
                }
                slotService.replaceAssignmentForSwap(
                        approvalSlot.getId(), entity.getRequesterId(), entity.getAccepterId(), adminId);
                entity.approve(adminId, req.getAdminNote());
            }
            case ACTION_REJECT -> entity.reject(adminId, req.getAdminNote());
            default -> throw new BusinessException(ShiftErrorCode.INVALID_SWAP_STATUS);
        }

        entity = swapRepository.save(entity);
        // swapの競合も同じTX中に検出し、枠と割当履歴をまとめてrollbackする。
        swapRepository.flush();
        log.info("交代リクエスト処理: id={}, action={}", swapId, req.getAction());
        return shiftMapper.toSwapResponse(entity);
    }

    /**
     * 交代リクエストをキャンセルする。
     *
     * @param swapId 交代リクエストID
     * @param userId 操作者ID
     */
    @Transactional
    public void cancelSwapRequest(Long swapId, Long userId) {
        ShiftSwapRequestEntity entity = findSwapOrThrow(swapId);
        // 認可は Facade 済み。申請者本人は所属を問わず許可（親の存在に依存しない）ので scope 解決を行わない。
        // 本人以外（当該チームの ADMIN 以上として許可された者）は、親が消えた競合を 404 にするため読み直す。
        if (!entity.getRequesterId().equals(userId)) {
            resolveTeamIdBySwap(entity);
        }
        validatePendingStatus(entity);

        entity.cancel();
        swapRepository.save(entity);
        log.info("交代リクエストキャンセル: id={}", swapId);
    }

    // ═════════════════════════════════════════════════════════════════════
    // scope 解決（Facade が認可の前に呼ぶ readOnly の読み取り。戻り値は record で Entity は返さない）
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 交代リクエストの scope（所属チーム ID・申請者 ID・親シフト表の公開状態・募集モードと宛先）。
     *
     * @param teamId        所属チーム ID（申請者本人の取消経路など、scope が不要なときは null）
     * @param requesterId   申請者 ID（承諾・承認/却下・取消の Facade が操作者との同一性を見るために返す）
     * @param schedule      親シフト表の scope（未公開の秘匿に使う。CMP-260903-0701）。申請者本人の取消経路は親を
     *                      読まないので null
     * @param openCall      全体募集（OPEN_CALL。{@code recipientMode} か旧行の {@code isOpenCall}）なら true。
     *                      申請者本人の取消経路は宛先を使わないので false（{@code schedule} と同じく読まない）
     * @param targetUserIds 指名された相手（解析済み。null・空・壊れた値は空リスト＝誰も指名されていない）。
     *                      CMP-261223-1753: 承諾・承認の Facade が指名を確かめるために返す（同じ実体から作るのでクエリは増えない）。
     *                      申請者本人の取消経路は宛先を使わないので空（解析しない。この経路の scope で
     *                      {@link #isAcceptableBy} を使ってはならない）
     */
    public record SwapScope(Long teamId, Long requesterId, ShiftScheduleScope schedule,
                            boolean openCall, List<Long> targetUserIds) {

        public SwapScope {
            targetUserIds = targetUserIds == null ? List.of() : List.copyOf(targetUserIds);
        }

        /**
         * 当該ユーザーが承諾資格（全体募集、または指名に含まれる）を持つか。在籍・SUPPORTER・申請者本人かは見ない
         * （それらは Facade のゲートと自己承諾の判定が受け持つ）。
         *
         * @param userId 承諾者（承認時は受諾者）
         * @return 承諾資格があれば true
         */
        public boolean isAcceptableBy(Long userId) {
            return ShiftSwapService.isAcceptableBy(openCall, targetUserIds, userId);
        }
    }

    /** 認可後に承認対象の受諾者を返す。資格確認は非TXのFacadeで行う。 */
    public Long resolveApprovalAccepterId(Long swapId) {
        ShiftSwapRequestEntity entity = findSwapOrThrow(swapId);
        // 認可後に親が消えた場合は、状態・受諾者の不整合より既存の404を優先する。
        resolveTeamIdBySwap(entity);
        validateAcceptedStatus(entity);
        validateApprovalAccepter(entity);
        return entity.getAccepterId();
    }

    private void validateAcceptedStatus(ShiftSwapRequestEntity entity) {
        if (entity.getStatus() != SwapRequestStatus.ACCEPTED) {
            throw new BusinessException(ShiftErrorCode.INVALID_SWAP_STATUS);
        }
    }

    private void validateApprovalAccepter(ShiftSwapRequestEntity entity) {
        if (entity.getAccepterId() == null || entity.getAccepterId().equals(entity.getRequesterId())) {
            throw new BusinessException(ShiftErrorCode.INVALID_SWAP_STATUS);
        }
    }

    /**
     * swapId から scope を解決する（承諾・承認/却下用）。親（枠・スケジュール）の不在・論理削除も
     * 入力swapの {@code SWAP_REQUEST_NOT_FOUND} へ畳み、実在を秘匿する。tx内の読み直しも同じコードとする。
     *
     * @param swapId 交代リクエスト ID
     * @return scope
     */
    public SwapScope resolveSwapScope(Long swapId) {
        ShiftSwapRequestEntity entity = findSwapOrThrow(swapId);
        return toSwapScope(entity);
    }

    /**
     * 取消の scope を解決する。申請者本人は、親チーム上限の判定のため論理削除済みの親も含めてチームを 1 クエリで解決する
     * （親が本当に存在しなければ {@code teamId=null}）。
     *
     * @param swapId 交代リクエスト ID
     * @param userId 操作者 ID
     * @return scope（本人で親が存在しなければ teamId は null）
     */
    public SwapScope resolveCancelScope(Long swapId, Long userId) {
        ShiftSwapRequestEntity entity = findSwapOrThrow(swapId);
        if (entity.getRequesterId().equals(userId)) {
            // 本人の成功経路にも親チーム上限を AND するため、論理削除済みの親も含めてチームを解決する
            // （親が本当に存在しなければ null。従来どおり親の存在に依存せず取り消せる。AC-0159-94）。
            Long teamId = scheduleRepository.findTeamIdBySlotIdIncludingDeleted(entity.getSlotId()).orElse(null);
            // 取消は宛先を使わないので解析しない（schedule と同じく、本人経路では読まない）。
            return new SwapScope(teamId, entity.getRequesterId(), null, false, List.of());
        }
        return toSwapScope(entity);
    }

    /**
     * 作成対象のシフト枠から、親シフト表の scope（所属チーム ID と公開状態）を解決する。枠・親スケジュールの不在・論理削除は
     * 入力枠の {@code SHIFT_SLOT_NOT_FOUND} へ畳む。
     *
     * <p>CMP-260903-0701: Facade は本 scope を 1 回だけ解決し、未公開の秘匿（{@code ShiftManageAccessGate#concealHiddenFromNonViewer}）と
     * スコープ認可の両方に使う（2 回目の解決をしない）。クエリは枠・シフト表の 2 本で是正前と同じ。</p>
     *
     * @param slotId シフト枠 ID
     * @return 親シフト表の scope
     */
    public ShiftScheduleScope resolveSlotScope(Long slotId) {
        return resolveScheduleScopeBySlotId(slotId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
    }

    /** 交代リクエスト実体から scope を作る（親シフト表の公開状態を含む。クエリは枠・シフト表の 2 本）。 */
    private SwapScope toSwapScope(ShiftSwapRequestEntity entity) {
        ShiftScheduleScope schedule =
                resolveScheduleScopeBySlotId(entity.getSlotId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND);
        return new SwapScope(schedule.teamId(), entity.getRequesterId(), schedule,
                isOpenCall(entity), specificTargetUserIds(entity));
    }

    /**
     * 交代リクエスト実体から所属チーム ID を解決する。
     *
     * @param entity 交代リクエスト
     * @return 所属チーム ID
     */
    private Long resolveTeamIdBySwap(ShiftSwapRequestEntity entity) {
        return resolveScheduleScopeBySlotId(entity.getSlotId(), ShiftErrorCode.SWAP_REQUEST_NOT_FOUND).teamId();
    }

    /**
     * シフト枠 ID から所属チーム ID を解決する。
     *
     * <p>scope をパス変数・クエリ入力でなく<b>シフト枠→スケジュール実体由来</b>にすることで、
     * 「他チームの swapId を直接指定して越境する」BOLA を封鎖する。</p>
     *
     * @param slotId シフト枠 ID
     * @param notFoundCode 入力リソースの不在コード（親の不在でも同じ応答にする）
     * @return 親シフト表の scope（所属チーム ID と公開状態）
     */
    private ShiftScheduleScope resolveScheduleScopeBySlotId(Long slotId, ShiftErrorCode notFoundCode) {
        Long scheduleId = slotRepository.findById(slotId)
                .orElseThrow(() -> new BusinessException(notFoundCode))
                .getScheduleId();
        ShiftScheduleEntity schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new BusinessException(notFoundCode));
        return new ShiftScheduleScope(schedule.getId(), schedule.getTeamId(), schedule.getStatus(),
                schedule.getPublishedAt() != null);
    }

    /**
     * 当該ユーザーに関係する交代依頼か判定する（一般メンバーの一覧可視範囲）。
     *
     * @param entity 交代リクエスト
     * @param userId 閲覧者ユーザー ID
     * @return 関係する依頼なら true
     */
    private boolean isRelatedToUser(ShiftSwapRequestEntity entity, Long userId) {
        if (userId.equals(entity.getRequesterId()) || userId.equals(entity.getAccepterId())) {
            return true;
        }
        // 承諾資格と同じ宛先判定を使う（CMP-261223-1753: 一覧に見える PENDING＝承諾できる依頼、を構造で揃える）。
        return isAcceptableBy(entity, userId);
    }

    /** 交代依頼の実体から承諾資格を判定する（{@link #isAcceptableBy(boolean, List, Long)} へ委ねる）。 */
    private boolean isAcceptableBy(ShiftSwapRequestEntity entity, Long userId) {
        return isAcceptableBy(isOpenCall(entity), specificTargetUserIds(entity), userId);
    }

    /**
     * 承諾資格の宛先判定（CMP-261223-1753。承諾・承認・一覧の関係者判定の唯一の正本）。
     *
     * <p>全体募集（OPEN_CALL）なら誰でも、相手を指名した依頼（SPECIFIC）なら指名に含まれる人だけが真。
     * 宛先が null・空・壊れた値の SPECIFIC、募集モードが未知・null の依頼は誰も承諾できない
     * （可視範囲・承諾を広げる方向に倒さない。宛先は {@link #specificTargetUserIds} で作る）。
     * 在籍・SUPPORTER・申請者本人かはここでは見ない。</p>
     *
     * @param openCall      全体募集か
     * @param targetUserIds 解析済みの宛先
     * @param userId        判定するユーザー
     * @return 承諾資格があれば true
     */
    private static boolean isAcceptableBy(boolean openCall, List<Long> targetUserIds, Long userId) {
        return openCall || (userId != null && targetUserIds.contains(userId));
    }

    /**
     * 指名された相手を返す。募集モードが SPECIFIC の依頼だけが宛先を持つ。
     *
     * <p>{@code recipient_mode} は CHECK 制約のない文字列なので、未知・null の値は宛先を解析せず
     * 空にする（FE の {@code isAddressedTo} と同じく、未知のモードは指名とみなさない）。</p>
     *
     * @param entity 交代リクエスト
     * @return 指名された相手。SPECIFIC でなければ空
     */
    private List<Long> specificTargetUserIds(ShiftSwapRequestEntity entity) {
        return "SPECIFIC".equals(entity.getRecipientMode())
                ? ShiftSwapTargetUserIds.parse(objectMapper, entity.getTargetUserIds())
                : List.of();
    }

    /**
     * 指名なし（OPEN_CALL）の依頼か判定する。
     *
     * <p>{@code recipientMode} は後発カラムのため、移行前の行は {@code isOpenCall} だけが
     * 立っている可能性がある。両方を見る。</p>
     *
     * @param entity 交代リクエスト
     * @return 指名なしなら true
     */
    private boolean isOpenCall(ShiftSwapRequestEntity entity) {
        return "OPEN_CALL".equals(entity.getRecipientMode())
                || Boolean.TRUE.equals(entity.getIsOpenCall());
    }

    /**
     * 交代リクエストを取得する。存在しない場合は例外をスローする。
     */
    private ShiftSwapRequestEntity findSwapOrThrow(Long id) {
        return swapRepository.findById(id)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SWAP_REQUEST_NOT_FOUND));
    }

    /**
     * PENDINGステータスであることを検証する。
     */
    private void validatePendingStatus(ShiftSwapRequestEntity entity) {
        if (entity.getStatus() != SwapRequestStatus.PENDING) {
            throw new BusinessException(ShiftErrorCode.INVALID_SWAP_STATUS);
        }
    }
}
