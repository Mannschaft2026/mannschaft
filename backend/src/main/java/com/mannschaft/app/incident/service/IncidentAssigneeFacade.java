package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.incident.AssigneeType;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.entity.IncidentAssignmentEntity;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import com.mannschaft.app.incident.service.IncidentService.IncidentAssigneeResponse;
import com.mannschaft.app.incident.service.IncidentService.IncidentResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * インシデントの担当者の表示（応答の {@code assignees} と担当者候補）の組み立て（CMP-261225-2346）。
 *
 * <p>{@code @Transactional} を持たない「tx の外のファサード」（前例 {@code ChartStaffCandidateFacade}）。表示名の解決が
 * auth ドメインの Repository へ届くため、{@link IncidentService} の tx の中に置くと D-3T の新規違反になる。</p>
 */
@Component
@RequiredArgsConstructor
public class IncidentAssigneeFacade {

    private final IncidentService incidentService;
    private final IncidentAccessGuard incidentAccessGuard;
    private final IncidentAssignmentRepository assignmentRepository;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final NameResolverService nameResolverService;

    /**
     * 応答に担当者を付ける。
     *
     * <p>更新などの操作は、詳細を見られない人（SUPPORTER の報告者など）にも許される。担当者の名前だけがそこから
     * 漏れないよう、操作者が詳細の可視条件を満たさないときは空で返す。</p>
     *
     * @param response 認可を通過して {@link IncidentService} が返した応答
     * @param userId   操作者ユーザー ID
     * @return USER の担当者（割当順・同じ利用者は 1 つ）を {@code assignees} に入れた応答
     */
    public IncidentResponse withAssignees(IncidentResponse response, Long userId) {
        if (!incidentAccessGuard.canViewDetail(response, userId)) {
            return response.withAssignees(List.of());
        }
        return response.withAssignees(toResponses(assignedUserIds(response.id())));
    }

    /**
     * 担当者候補を利用者 ID の昇順で返す。既に担当の人は除く。
     *
     * <p>認可: ADMIN 相当（割当と同じ）。所属しない利用者（SYSTEM_ADMIN を含む）は存在秘匿のため 404、所属していて
     * ADMIN / DEPUTY_ADMIN でなければ 403。候補の条件は割当の検証と同じ
     * {@code TeamRecipientAccessQuery#findActiveRegularMemberIds} を共有する（候補に出る ⇔ 割り当てられる）。</p>
     *
     * @param incidentId インシデント ID
     * @param userId     操作者ユーザー ID
     * @return 担当者候補（0 人なら空）
     */
    public List<IncidentAssigneeResponse> listCandidates(Long incidentId, Long userId) {
        IncidentEntity incident = incidentService.findIncidentOrThrow(incidentId);
        // GET だが管理操作（割当）の下準備なので、割当（POST）と同じく SYSTEM_ADMIN の閲覧免除を効かせない。
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(
                userId, incident.getScopeId(), incident.getScopeType())) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_002);
        }
        accessControlService.checkAdminOrAbove(userId, incident.getScopeId(), incident.getScopeType());

        List<Long> assigned = assignedUserIds(incidentId);
        return toResponses(scopeContentAccessGate
                .listActiveRegularMemberIds(incident.getScopeId(), incident.getScopeType()).stream()
                .filter(candidateId -> !assigned.contains(candidateId))
                .toList());
    }

    private List<Long> assignedUserIds(Long incidentId) {
        return assignmentRepository
                .findByIncidentIdAndAssigneeTypeOrderByIdAsc(incidentId, AssigneeType.USER.name()).stream()
                .map(IncidentAssignmentEntity::getUserId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    /** 退会などで名前を引けない利用者の表示名は null（文言は画面が表示言語で出す）。 */
    private List<IncidentAssigneeResponse> toResponses(Collection<Long> userIds) {
        Map<Long, String> names = nameResolverService.resolveUserFullNames(userIds);
        return userIds.stream()
                .map(id -> new IncidentAssigneeResponse(id, names.get(id)))
                .toList();
    }
}
