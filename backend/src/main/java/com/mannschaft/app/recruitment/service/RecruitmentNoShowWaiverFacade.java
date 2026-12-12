package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverAnchorResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverCandidateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverConfirmRequest;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPreviewResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverResponse;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository.WaiverRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverEligibility.notFound;

/** 募集の書き込みトランザクションの外で、指定スコープの認可と表示名の解決を行う。 */
@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverFacade {

    private static final String MANAGE_PERMISSION = "MANAGE_RECRUITMENT_PENALTIES";

    private final AccessControlService access;
    /** 管理者判定に親チーム上限を AND する共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final NameResolverService names;
    private final RecruitmentNoShowWaiverService waivers;

    public PagedResponse<RecruitmentNoShowWaiverAnchorResponse> findAnchors(
            Long actorId, RecruitmentScopeType type, Long scopeId, int page) {
        authorizeScope(actorId, type, scopeId);
        var anchors = waivers.findAnchors(type, scopeId, page);
        Map<Long, String> displayNames = names.resolveUserDisplayNames(
                anchors.getContent().stream().map(WaiverRecord::getUserId).distinct().toList());
        var content = anchors.getContent().stream().map(row -> new RecruitmentNoShowWaiverAnchorResponse(
                row.getRecordId(), Instant.EPOCH.plus(row.getRecordedAtMicros(), ChronoUnit.MICROS),
                displayNames.get(row.getUserId()))).toList();
        return PagedResponse.of(content, new PagedResponse.PageMeta(
                anchors.getTotalElements(), page, anchors.getSize(), anchors.getTotalPages()));
    }

    public List<RecruitmentNoShowWaiverCandidateResponse> findCandidates(
            Long actorId, RecruitmentScopeType type, Long scopeId, Long anchorId) {
        authorizeScope(actorId, type, scopeId);
        return waivers.findCandidates(type, scopeId, anchorId);
    }

    public RecruitmentNoShowWaiverPreviewResponse preview(
            Long actorId, RecruitmentScopeType type, Long scopeId, Long anchorId, List<Long> selectedIds) {
        authorizeScope(actorId, type, scopeId);
        return waivers.preview(type, scopeId, anchorId, selectedIds);
    }

    public RecruitmentNoShowWaiverResponse confirm(
            Long actorId, RecruitmentScopeType type, Long scopeId, Long anchorId,
            RecruitmentNoShowWaiverConfirmRequest request) {
        authorizeScope(actorId, type, scopeId);
        String actorName = names.resolveUserDisplayName(actorId);
        return waivers.confirm(new RecruitmentNoShowWaiverCommand(actorId, type, scopeId, anchorId,
                request.selectedNoShowIds(), request.reason(), request.previewFingerprint(), actorName));
    }

    private void authorizeScope(Long actorId, RecruitmentScopeType type, Long scopeId) {
        if (scopeId == null || scopeId <= 0) {
            throw notFound();
        }
        boolean exists = switch (type) {
            case TEAM -> names.resolveTeamNames(List.of(scopeId)).containsKey(scopeId);
            case ORGANIZATION -> names.resolveOrganizationNames(List.of(scopeId)).containsKey(scopeId);
            default -> false;
        };
        if (!exists) {
            throw notFound();
        }
        if (!access.isSystemAdmin(actorId)
                && (!access.hasAdminOrPermissionInScope(actorId, scopeId, type.name(), MANAGE_PERMISSION)
                // 在籍を失いロールだけが残った管理者には、非公開チーム（MEMBERS_AND_ABOVE）の記録を読ませない。
                || scopeContentAccessGate.isBeyondTeamContentCap(actorId, scopeId, type.name()))) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
