package com.mannschaft.app.parking.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.parking.ParkingErrorCode;
import com.mannschaft.app.parking.ParkingMapper;
import com.mannschaft.app.parking.PaymentMethod;
import com.mannschaft.app.parking.SubleaseApplicationStatus;
import com.mannschaft.app.parking.SubleaseStatus;
import com.mannschaft.app.parking.dto.ApplySubleaseRequest;
import com.mannschaft.app.parking.dto.ApproveSubleaseRequest;
import com.mannschaft.app.parking.dto.CreateSubleaseRequest;
import com.mannschaft.app.parking.dto.SubleaseApplicationResponse;
import com.mannschaft.app.parking.dto.SubleaseDetailResponse;
import com.mannschaft.app.parking.dto.SubleasePaymentResponse;
import com.mannschaft.app.parking.dto.SubleaseResponse;
import com.mannschaft.app.parking.dto.UpdateSubleaseRequest;
import com.mannschaft.app.parking.entity.ParkingAssignmentEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseApplicationEntity;
import com.mannschaft.app.parking.entity.ParkingSubleaseEntity;
import com.mannschaft.app.parking.repository.ParkingAssignmentRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseApplicationRepository;
import com.mannschaft.app.parking.repository.ParkingSubleasePaymentRepository;
import com.mannschaft.app.parking.repository.ParkingSubleaseRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * サブリースサービス。サブリースのCRUD・申請・承認・終了・決済一覧を担当する。
 *
 * <p>認可根治戦役 Wave2 トランシェ2B: approve は {@code request.getApplicationId()} を
 * {@code subleaseApplicationRepository.findById} で無条件取得しており、対象 applicationId が
 * 自スコープ外・別サブリースの申請でも紐付け検証なく承認・照合（scope串刺しBOLA兼データ破損）できた欠陥を
 * 修正した。取得した申請の {@code subleaseId} が対象 subleaseId と一致するかを検証する。</p>
 *
 * <p>CMP-261209-0503: 承認は ADMIN または MANAGE_PARKING 保有者（管理者）のみ（F09.3 §2）。更新・削除・終了は管理者と
 * 提供者本人（{@code offeredBy}。ユーザー決定 2026-12-11）。管理者の判定は D-3T 回避のため入口の
 * {@link ParkingApplicationAccessPolicy#canManage} が行い、結果を {@code canManage} で受ける。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ParkingSubleaseService {

    private final ParkingSubleaseRepository subleaseRepository;
    private final ParkingSubleaseApplicationRepository subleaseApplicationRepository;
    private final ParkingSubleasePaymentRepository subleasePaymentRepository;
    private final ParkingAssignmentRepository assignmentRepository;
    private final ParkingMapper parkingMapper;

    /**
     * サブリース一覧をページング取得する。
     */
    public Page<SubleaseResponse> list(List<Long> spaceIds, String status, Pageable pageable) {
        if (spaceIds.isEmpty()) {
            return Page.empty(pageable);
        }
        Page<ParkingSubleaseEntity> page;
        if (status != null) {
            page = subleaseRepository.findBySpaceIdInAndStatus(spaceIds, SubleaseStatus.valueOf(status), pageable);
        } else {
            page = subleaseRepository.findBySpaceIdIn(spaceIds, pageable);
        }
        return page.map(parkingMapper::toSubleaseResponse);
    }

    /**
     * サブリースを作成する。
     */
    @Transactional
    public SubleaseResponse create(List<Long> spaceIds, Long userId, CreateSubleaseRequest request) {
        if (!spaceIds.contains(request.getSpaceId())) {
            throw new BusinessException(ParkingErrorCode.SCOPE_MISMATCH);
        }

        ParkingAssignmentEntity assignment = assignmentRepository.findBySpaceIdAndReleasedAtIsNull(request.getSpaceId())
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.ASSIGNMENT_NOT_FOUND));

        if (!assignment.getUserId().equals(userId)) {
            throw new BusinessException(ParkingErrorCode.NOT_OWN_ASSIGNMENT);
        }

        ParkingSubleaseEntity entity = ParkingSubleaseEntity.builder()
                .spaceId(request.getSpaceId())
                .assignmentId(assignment.getId())
                .offeredBy(userId)
                .title(request.getTitle())
                .description(request.getDescription())
                .pricePerMonth(request.getPricePerMonth())
                .paymentMethod(request.getPaymentMethod() != null ? EnumInputParser.parse(PaymentMethod.class, request.getPaymentMethod(), "paymentMethod") : PaymentMethod.DIRECT)
                .availableFrom(request.getAvailableFrom())
                .availableTo(request.getAvailableTo())
                .build();
        ParkingSubleaseEntity saved = subleaseRepository.save(entity);
        log.info("サブリース作成: spaceId={}, userId={}", request.getSpaceId(), userId);
        return parkingMapper.toSubleaseResponse(saved);
    }

    /**
     * サブリース詳細を取得する。
     */
    public SubleaseDetailResponse getDetail(List<Long> spaceIds, Long id) {
        ParkingSubleaseEntity entity = subleaseRepository.findByIdAndSpaceIdIn(id, spaceIds)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SUBLEASE_NOT_FOUND));
        return parkingMapper.toSubleaseDetailResponse(entity);
    }

    /**
     * サブリースを更新する（管理者または提供者本人。CMP-261209-0503）。
     *
     * @param currentUserId 操作ユーザー（提供者本人かの判定に使う）
     * @param canManage 管理権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public SubleaseResponse update(List<Long> spaceIds, Long id, UpdateSubleaseRequest request, Long currentUserId,
                                   boolean canManage) {
        ParkingSubleaseEntity entity = findManageableOrThrow(spaceIds, id, currentUserId, canManage);
        if (entity.getStatus() != SubleaseStatus.OPEN) {
            throw new BusinessException(ParkingErrorCode.INVALID_SUBLEASE_STATUS);
        }
        entity.update(request.getTitle(), request.getDescription(), request.getPricePerMonth(),
                request.getPaymentMethod() != null ? EnumInputParser.parse(PaymentMethod.class, request.getPaymentMethod(), "paymentMethod") : entity.getPaymentMethod(),
                request.getAvailableFrom(), request.getAvailableTo());
        ParkingSubleaseEntity saved = subleaseRepository.save(entity);
        log.info("サブリース更新: id={}", id);
        return parkingMapper.toSubleaseResponse(saved);
    }

    /**
     * サブリースを削除する（管理者または提供者本人。CMP-261209-0503）。
     *
     * @param currentUserId 操作ユーザー（提供者本人かの判定に使う）
     * @param canManage 管理権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public void delete(List<Long> spaceIds, Long id, Long currentUserId, boolean canManage) {
        ParkingSubleaseEntity entity = findManageableOrThrow(spaceIds, id, currentUserId, canManage);
        entity.softDelete();
        subleaseRepository.save(entity);
        log.info("サブリース削除: id={}", id);
    }

    /**
     * サブリースに申し込む。
     */
    @Transactional
    public SubleaseApplicationResponse apply(List<Long> spaceIds, Long subleaseId,
                                              Long userId, ApplySubleaseRequest request) {
        ParkingSubleaseEntity sublease = subleaseRepository.findByIdAndSpaceIdIn(subleaseId, spaceIds)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SUBLEASE_NOT_FOUND));
        if (sublease.getStatus() != SubleaseStatus.OPEN) {
            throw new BusinessException(ParkingErrorCode.INVALID_SUBLEASE_STATUS);
        }

        ParkingSubleaseApplicationEntity entity = ParkingSubleaseApplicationEntity.builder()
                .subleaseId(subleaseId)
                .userId(userId)
                .vehicleId(request.getVehicleId())
                .message(request.getMessage())
                .build();
        ParkingSubleaseApplicationEntity saved = subleaseApplicationRepository.save(entity);
        log.info("サブリース申込: subleaseId={}, userId={}", subleaseId, userId);
        return parkingMapper.toSubleaseApplicationResponse(saved);
    }

    /**
     * サブリース申請を承認する（ADMIN または MANAGE_PARKING 保有者のみ。CMP-261209-0503）。
     *
     * @param canManage 操作権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public SubleaseDetailResponse approve(List<Long> spaceIds, Long subleaseId, ApproveSubleaseRequest request,
                                          boolean canManage) {
        requireManage(canManage);
        ParkingSubleaseEntity sublease = subleaseRepository.findByIdAndSpaceIdIn(subleaseId, spaceIds)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SUBLEASE_NOT_FOUND));
        if (sublease.getStatus() != SubleaseStatus.OPEN) {
            throw new BusinessException(ParkingErrorCode.INVALID_SUBLEASE_STATUS);
        }

        ParkingSubleaseApplicationEntity application = subleaseApplicationRepository.findById(request.getApplicationId())
                .filter(app -> app.getSubleaseId().equals(subleaseId))
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SUBLEASE_APPLICATION_NOT_FOUND));
        if (application.getStatus() != SubleaseApplicationStatus.PENDING) {
            throw new BusinessException(ParkingErrorCode.INVALID_SUBLEASE_APPLICATION_STATUS);
        }

        application.approve();
        subleaseApplicationRepository.save(application);

        sublease.match(application.getId());
        ParkingSubleaseEntity saved = subleaseRepository.save(sublease);

        // 他の申請を拒否
        List<ParkingSubleaseApplicationEntity> others = subleaseApplicationRepository.findBySubleaseId(subleaseId);
        for (ParkingSubleaseApplicationEntity other : others) {
            if (!other.getId().equals(application.getId()) && other.getStatus() == SubleaseApplicationStatus.PENDING) {
                other.reject();
                subleaseApplicationRepository.save(other);
            }
        }

        log.info("サブリース承認: subleaseId={}, applicationId={}", subleaseId, request.getApplicationId());
        return parkingMapper.toSubleaseDetailResponse(saved);
    }

    /**
     * サブリースを終了する（管理者または提供者本人。F09.3「提供者本人 or ADMIN」。CMP-261209-0503）。
     *
     * @param currentUserId 操作ユーザー（提供者本人かの判定に使う）
     * @param canManage 管理権限の有無（{@link ParkingApplicationAccessPolicy#canManage} の結果）
     */
    @Transactional
    public SubleaseDetailResponse terminate(List<Long> spaceIds, Long subleaseId, Long currentUserId,
                                            boolean canManage) {
        ParkingSubleaseEntity sublease = findManageableOrThrow(spaceIds, subleaseId, currentUserId, canManage);
        sublease.cancel();
        ParkingSubleaseEntity saved = subleaseRepository.save(sublease);
        log.info("サブリース終了: id={}", subleaseId);
        return parkingMapper.toSubleaseDetailResponse(saved);
    }

    /**
     * サブリースの決済一覧を取得する。
     *
     * <p>CMP-261202-0040: 決済明細は当事者の金銭情報のため、閲覧できるのは F09.3 のとおり
     * 「提供者（{@code offeredBy}）・借り手（成立した申込 {@code matchedApplicationId} の申込者）・スコープ ADMIN・MANAGE_PARKING を持つ DEPUTY_ADMIN」だけ。
     * 判定順は「スコープ内のサブリースの存在（不在・他スコープは同一の 404 {@code PARKING_025}）→ 当事者性（403
     * {@code COMMON_002}）→ 明細取得」。明細と件数の取得は当事者性の判定より後に置き、拒否時は件数（meta）も返さない。
     * 403 はスコープ所属者にだけ届き、所属者はサブリース一覧で実在を既に知り得るため存在オラクルにならない。</p>
     *
     * @param viewerUserId       閲覧者
     * @param viewerIsScopeManager 閲覧者が URL パスのスコープの ADMIN または MANAGE_PARKING を持つ DEPUTY_ADMIN か（Controller が tx の外で判定）
     */
    public Page<SubleasePaymentResponse> getPayments(List<Long> spaceIds, Long subleaseId,
                                                     Long viewerUserId, boolean viewerIsScopeManager,
                                                     Pageable pageable) {
        ParkingSubleaseEntity sublease = subleaseRepository.findByIdAndSpaceIdIn(subleaseId, spaceIds)
                .orElseThrow(() -> new BusinessException(ParkingErrorCode.SUBLEASE_NOT_FOUND));
        if (!viewerIsScopeManager && !isSubleaseParty(sublease, subleaseId, viewerUserId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return subleasePaymentRepository.findBySubleaseId(subleaseId, pageable)
                .map(parkingMapper::toSubleasePaymentResponse);
    }

    /** 提供者、または成立した申込の申込者（借り手）か。選ばれなかった申込者は当事者ではない。 */
    private boolean isSubleaseParty(ParkingSubleaseEntity sublease, Long subleaseId, Long userId) {
        if (userId == null) {
            return false;
        }
        if (userId.equals(sublease.getOfferedBy())) {
            return true;
        }
        Long matchedApplicationId = sublease.getMatchedApplicationId();
        if (matchedApplicationId == null) {
            return false;
        }
        return subleaseApplicationRepository.findById(matchedApplicationId)
                .filter(app -> subleaseId.equals(app.getSubleaseId()))
                .map(app -> userId.equals(app.getUserId()))
                .orElse(false);
    }

    /**
     * 更新・削除・終了の対象を、操作者の権限に応じて取得する（CMP-261209-0503）。
     *
     * <ol>
     *   <li>{@code canManage=true}（管理者）は、スコープ内のサブリースなら誰のものでも対象。不在・他スコープは 404（{@code PARKING_025}）。</li>
     *   <li>それ以外は提供者本人（{@code offeredBy}）のサブリースだけが対象。不在・他スコープ・他人のサブリースは区別せず
     *       403（{@code COMMON_002}）にする（提供者かどうかは取得しないと判定できないため、取得の結果を問わず同じ応答に揃え、
     *       存在オラクルを作らない）。</li>
     * </ol>
     * 状態の検証は呼び出し側が行う。
     */
    private ParkingSubleaseEntity findManageableOrThrow(List<Long> spaceIds, Long id, Long currentUserId,
                                                        boolean canManage) {
        if (canManage) {
            return subleaseRepository.findByIdAndSpaceIdIn(id, spaceIds)
                    .orElseThrow(() -> new BusinessException(ParkingErrorCode.SUBLEASE_NOT_FOUND));
        }
        return subleaseRepository.findByIdAndSpaceIdIn(id, spaceIds)
                .filter(entity -> entity.getOfferedBy().equals(currentUserId))
                .orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_002));
    }

    /**
     * 承認の権限を要求する（CMP-261209-0503）。非該当は 403（COMMON_002）。
     * サブリース ID の存在を問わず同じ 403 にするため、サブリースの取得より前に呼ぶ（存在オラクルを作らない）。
     */
    private static void requireManage(boolean canManage) {
        if (!canManage) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
