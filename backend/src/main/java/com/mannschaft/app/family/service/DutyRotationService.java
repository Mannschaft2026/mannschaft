package com.mannschaft.app.family.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.family.FamilyErrorCode;
import com.mannschaft.app.family.RotationType;
import com.mannschaft.app.family.dto.DutyRotationRequest;
import com.mannschaft.app.family.dto.DutyRotationResponse;
import com.mannschaft.app.family.dto.DutyTodayResponse;
import com.mannschaft.app.family.entity.DutyRotationEntity;
import com.mannschaft.app.family.repository.DutyRotationRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 当番ローテーションの段取り役。権限・担当メンバーの確認と、今日の担当者の計算を行う。
 *
 * <p>他ドメイン（role / membership）の読み取りを自ドメインの TX に巻き込まないため、本クラスは
 * {@code @Transactional} を持たない（BACKEND_CODING_CONVENTION の例外規定・番人 D-3T）。
 * 書き込みは {@link DutyRotationWriter} の TX で行う。</p>
 */
@Service
@RequiredArgsConstructor
public class DutyRotationService {

    private static final String SCOPE_TYPE_TEAM = "TEAM";
    private final DutyRotationRepository dutyRotationRepository;
    private final DutyRotationWriter dutyRotationWriter;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final ObjectMapper objectMapper;

    public ApiResponse<List<DutyRotationResponse>> getDuties(Long teamId, Long actorUserId) {
        // 認可根治 Wave2-2C: 閲覧=checkMembership
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TYPE_TEAM);
        List<DutyRotationEntity> duties = dutyRotationRepository.findByTeamIdAndDeletedAtIsNullOrderByCreatedAtAsc(teamId);
        return ApiResponse.of(duties.stream().map(this::toResponse).toList());
    }

    public ApiResponse<DutyRotationResponse> createDuty(Long teamId, Long userId, DutyRotationRequest request) {
        // 認可根治 Wave2-2C: 当番作成は ADMIN 用 EP（既存仕様）のため checkAdminOrAbove
        accessControlService.checkAdminOrAbove(userId, teamId, SCOPE_TYPE_TEAM);
        requireRegularMembers(teamId, request.getMemberOrder());
        RotationType rotationType = parseRotationType(request.getRotationType());
        return ApiResponse.of(toResponse(dutyRotationWriter.create(teamId, userId, request,
                rotationType != null ? rotationType : RotationType.DAILY, toJson(request.getMemberOrder()))));
    }

    public ApiResponse<DutyRotationResponse> updateDuty(Long teamId, Long dutyId, Long actorUserId,
                                                        DutyRotationRequest request) {
        requireDutyInTeam(teamId, dutyId);
        accessControlService.checkAdminOrAbove(actorUserId, teamId, SCOPE_TYPE_TEAM);
        requireRegularMembers(teamId, request.getMemberOrder());
        return ApiResponse.of(toResponse(dutyRotationWriter.update(teamId, dutyId, request,
                parseRotationType(request.getRotationType()), toJson(request.getMemberOrder()))));
    }

    public void deleteDuty(Long teamId, Long dutyId, Long actorUserId) {
        requireDutyInTeam(teamId, dutyId);
        accessControlService.checkAdminOrAbove(actorUserId, teamId, SCOPE_TYPE_TEAM);
        dutyRotationWriter.delete(teamId, dutyId);
    }

    public ApiResponse<List<DutyTodayResponse>> getTodayDuties(Long teamId, Long actorUserId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, teamId, SCOPE_TYPE_TEAM);
        List<DutyRotationEntity> duties = dutyRotationRepository
                .findByTeamIdAndDeletedAtIsNullAndIsEnabledTrueOrderByCreatedAtAsc(teamId);
        List<DutyTodayResponse> responses = duties.stream().map(duty -> {
            List<Long> members = fromJson(duty.getMemberOrder());
            Long assignee = calculateTodayAssignee(duty, members);
            return new DutyTodayResponse(duty.getId(), duty.getDutyName(), duty.getIcon(), assignee, duty.getRotationType().name());
        }).toList();
        return ApiResponse.of(responses);
    }

    private Long calculateTodayAssignee(DutyRotationEntity entity, List<Long> members) {
        if (members == null || members.isEmpty()) { return null; }
        long daysDiff = ChronoUnit.DAYS.between(entity.getStartDate(), LocalDate.now(TimezoneContextHolder.get()));
        if (daysDiff < 0) { return members.get(0); }
        int rotationDays = RotationType.WEEKLY.equals(entity.getRotationType()) ? 7 : 1;
        int index = (int) ((daysDiff / rotationDays) % members.size());
        return members.get(index);
    }

    /**
     * 当番がパスのチームのものかを確かめる。不在も他チームの当番 ID 指定（BOLA）も、存在秘匿のため
     * FAMILY_016（404）を返す。書き込みの直前には {@link DutyRotationWriter} がもう一度確かめる。
     */
    private void requireDutyInTeam(Long teamId, Long dutyId) {
        dutyRotationRepository.findByIdAndDeletedAtIsNull(dutyId)
                .filter(duty -> duty.getTeamId().equals(teamId))
                .orElseThrow(() -> new BusinessException(FamilyErrorCode.FAMILY_016));
    }

    /**
     * 担当者が全員、チームの正式メンバー（SUPPORTER を除く在籍者）であることを1回の一括取得で確かめる。
     * null 要素も正式メンバーではないものとして拒む。
     */
    private void requireRegularMembers(Long teamId, List<Long> memberOrder) {
        Set<Long> regularMemberIds =
                new HashSet<>(accessControlService.listActiveRegularMemberIds(teamId, SCOPE_TYPE_TEAM));
        if (!regularMemberIds.containsAll(memberOrder)) {
            throw new BusinessException(FamilyErrorCode.FAMILY_033);
        }
    }

    /** 種別が省略されていれば null。 */
    private static RotationType parseRotationType(String value) {
        return value == null ? null : EnumInputParser.parse(RotationType.class, value.toUpperCase(), "rotationType");
    }

    private DutyRotationResponse toResponse(DutyRotationEntity entity) {
        List<Long> members = fromJson(entity.getMemberOrder());
        Long todayAssignee = Boolean.TRUE.equals(entity.getIsEnabled()) ? calculateTodayAssignee(entity, members) : null;
        return new DutyRotationResponse(entity.getId(), entity.getTeamId(), entity.getDutyName(),
                entity.getRotationType().name(), members, entity.getStartDate(), entity.getIcon(),
                Boolean.TRUE.equals(entity.getIsEnabled()), todayAssignee, entity.getCreatedAt());
    }

    private String toJson(List<Long> list) {
        try { return objectMapper.writeValueAsString(list); }
        catch (JsonProcessingException e) { throw new IllegalStateException("JSON変換に失敗しました", e); }
    }

    private List<Long> fromJson(String json) {
        try { return objectMapper.readValue(json, new TypeReference<>() {}); }
        catch (JsonProcessingException e) { throw new IllegalStateException("JSONパースに失敗しました", e); }
    }
}
