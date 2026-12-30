package com.mannschaft.app.incident.event;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.incident.AssigneeType;
import com.mannschaft.app.incident.IncidentPriority;
import com.mannschaft.app.incident.IncidentScopeType;
import com.mannschaft.app.incident.IncidentStatus;
import com.mannschaft.app.incident.entity.IncidentAssignmentEntity;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.incident.service.IncidentAccessGuard;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.NotificationType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * インシデントの通知の配送リスナー（CMP-261230-0855。仕様 F07.6「通知トリガー一覧」）。
 *
 * <p>業務トランザクションはイベントの発行だけを行い、通知はコミット後（{@code AFTER_COMMIT}）に非同期
 * （{@code event-pool}）で作る。通知の失敗は業務操作に影響しない。金型: {@code BlogPublicationNotificationListener}。</p>
 *
 * <p><b>宛先</b>: 種別ごとの候補を、有効な（未削除かつ ACTIVE）利用者、続けてその件の詳細を今開ける人
 * （{@link IncidentAccessGuard#filterDetailViewers}）に絞り、操作した本人を除く。インシデントには通知基盤の閲覧判定（{@code ReferenceType}）が無く素通しになるため、
 * ここが唯一の門になる。管理者は ADMIN と DEPUTY_ADMIN の全員。</p>
 *
 * <p>文面は受け取る人の言語（{@code notification.incident.*}）。件名は 200 字まであるため、題ではなく本文に入れる。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IncidentNotificationListener {

    private static final String SOURCE_TYPE = "INCIDENT";

    private final IncidentRepository incidentRepository;
    private final IncidentAssignmentRepository assignmentRepository;
    private final IncidentAccessGuard incidentAccessGuard;
    private final UserStatusLookupService userStatusLookupService;
    private final RoleService roleService;
    private final TeamService teamService;
    private final OrganizationService organizationService;
    private final NotificationHelper notificationHelper;
    private final MessageSource messageSource;

    /** 報告（定期メンテナンスの手動生成を含む）を管理者へ通知する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_EXTENDED_SCOPE_ENABLED",
            reason = "失われるのは報告の通知だけで、インシデントは保存済み。閉じている間は画面も API も閉じていて通知を押しても開けない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onReported(IncidentReportedEvent event) {
        NotificationPriority priority = IncidentPriority.CRITICAL.name().equals(event.getPriority())
                ? NotificationPriority.URGENT : NotificationPriority.NORMAL;
        deliver(event.getIncidentId(), incident -> new Notice(NotificationType.INCIDENT_REPORTED, priority,
                "reported", adminsOf(incident), event.getActorId(), null));
    }

    /**
     * バッチが自動生成した定期メンテナンスの件を、1件ずつ管理者へ通知する。1件の失敗で残りを止めない。
     * 操作した人がいないため、予定の作成者も宛先に含む。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_EXTENDED_SCOPE_ENABLED",
            reason = "失われるのは自動生成の通知だけで、インシデントは保存済み。バッチは閉鎖中も動くが、閉じている間は通知を押しても開けないため、閉鎖中に生成した件は開いたあとも通知しない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onMaintenanceGenerated(MaintenanceIncidentsGeneratedEvent event) {
        for (Long incidentId : event.getIncidentIds()) {
            deliver(incidentId, incident -> new Notice(NotificationType.INCIDENT_REPORTED,
                    NotificationPriority.NORMAL, "reported", adminsOf(incident), null, null));
        }
    }

    /** 割り当てられた担当者へ通知する。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_EXTENDED_SCOPE_ENABLED",
            reason = "失われるのは割当の通知だけで、割当は保存済み。割当の API も同じキーで閉じるため、閉鎖中に新しい割当は起きない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onAssigned(IncidentAssignedEvent event) {
        deliver(event.getIncidentId(), incident -> new Notice(NotificationType.INCIDENT_ASSIGNED,
                NotificationPriority.NORMAL, "assigned", List.of(event.getAssigneeId()), event.getActorId(), null));
    }

    /** 状態の変更を、変更後の状態ごとに決まった宛先へ通知する。対応開始と報告者の確認は通知しない。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_EXTENDED_SCOPE_ENABLED",
            reason = "失われるのは状態変更の通知だけで、状態と履歴は保存済み。状態変更の API も同じキーで閉じるため、閉鎖中に状態は変わらない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onStatusChanged(IncidentStatusChangedEvent event) {
        deliver(event.getIncidentId(), incident -> statusNotice(incident, event));
    }

    /** SLA 超過を、1件ずつ管理者と担当者全員へ通知する。1件の失敗で残りを止めない。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.DROP_WHEN_DISABLED,
            gateKeys = "FEATURE_EXTENDED_SCOPE_ENABLED",
            reason = "失われるのは SLA 超過の通知だけで、超過フラグは保存済み。バッチは閉鎖中も動くが、閉じている間は通知を押しても開けないため、閉鎖中に検出した超過は開いたあとも通知しない")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSlaBreached(IncidentSlaBreachedEvent event) {
        for (Long incidentId : event.getIncidentIds()) {
            deliver(incidentId, incident -> new Notice(NotificationType.INCIDENT_SLA_BREACHED,
                    NotificationPriority.URGENT, "slaBreached",
                    union(adminsOf(incident), assigneesOf(incident)), null, null));
        }
    }

    /** 状態変更の通知の内容。通知しない遷移なら null。 */
    private Notice statusNotice(IncidentEntity incident, IncidentStatusChangedEvent event) {
        IncidentStatus to = IncidentStatus.parse(event.getNewStatus()).orElse(null);
        if (to == null) {
            return null;
        }
        List<Long> reporter = List.of(incident.getReportedBy());
        Long actorId = event.getChangedBy();
        return switch (to) {
            case ACKNOWLEDGED -> new Notice(NotificationType.INCIDENT_ACKNOWLEDGED, NotificationPriority.NORMAL,
                    "acknowledged", reporter, actorId, null);
            case RESOLVED -> new Notice(NotificationType.INCIDENT_RESOLVED, NotificationPriority.NORMAL,
                    "resolved", reporter, actorId, null);
            case REOPENED -> new Notice(NotificationType.INCIDENT_REOPENED, NotificationPriority.HIGH,
                    "reopened", union(assigneesOf(incident), adminsOf(incident)), actorId, event.getReason());
            case CLOSED -> IncidentStatus.CONFIRMED.name().equals(event.getOldStatus())
                    ? new Notice(NotificationType.INCIDENT_CLOSED, NotificationPriority.LOW,
                            "closed", reporter, actorId, null)
                    : new Notice(NotificationType.INCIDENT_FORCE_CLOSED, NotificationPriority.HIGH,
                            "forceClosed", union(reporter, assigneesOf(incident)), actorId, null);
            case REPORTED, IN_PROGRESS, CONFIRMED -> null;
        };
    }

    /**
     * 1件分の通知を作る。コミット後の非同期処理で呼び出し元が無いため、失敗はここで ERROR に残す（業務操作は確定済み）。
     *
     * @param noticeOf インシデントから通知の内容を決める関数（通知しないなら null を返す）
     */
    private void deliver(Long incidentId, Function<IncidentEntity, Notice> noticeOf) {
        try {
            // 論理削除済みの件は開けないので、通知しない
            Optional<IncidentEntity> found = incidentRepository.findByIdAndDeletedAtIsNull(incidentId);
            if (found.isEmpty()) {
                return;
            }
            IncidentEntity incident = found.get();
            Notice notice = noticeOf.apply(incident);
            if (notice == null) {
                return;
            }
            List<Long> recipients = incidentAccessGuard.filterDetailViewers(
                            incident, userStatusLookupService.filterActive(notice.candidates())).stream()
                    .filter(userId -> !userId.equals(notice.actorId()))
                    .toList();
            if (recipients.isEmpty()) {
                return;
            }
            String actionUrl = actionUrl(incident);
            if (actionUrl == null) {
                log.info("チーム・組織が既に無いためインシデントの通知を作りません: incidentId={}", incidentId);
                return;
            }
            Object[] args = {incident.getTitle(), Objects.requireNonNullElse(notice.reason(), "")};
            String messageKey = "notification.incident." + notice.messageKey();
            notificationHelper.notifyAllLocalized(recipients, notice.type().name(), notice.priority(),
                    SOURCE_TYPE, incidentId, NotificationScopeType.valueOf(incident.getScopeType()),
                    incident.getScopeId(), actionUrl, notice.actorId(),
                    (userId, locale) -> new NotificationHelper.LocalizedMessage(
                            messageSource.getMessage(messageKey + ".title", null, locale),
                            messageSource.getMessage(messageKey + ".body", args, locale)));
        } catch (Exception e) {
            log.error("インシデントの通知の配送に失敗しました: incidentId={}", incidentId, e);
        }
    }

    /** その件の詳細を直接開く画面の URL。チーム・組織が既に無ければ null。 */
    private String actionUrl(IncidentEntity incident) {
        boolean team = isTeam(incident);
        String slug = team ? teamService.getSlugById(incident.getScopeId())
                : organizationService.getSlugById(incident.getScopeId());
        return slug == null ? null
                : (team ? "/teams/" : "/organizations/") + slug + "/incidents?incidentId=" + incident.getId();
    }

    private List<Long> adminsOf(IncidentEntity incident) {
        return isTeam(incident) ? roleService.getAdminUserIdsByTeamId(incident.getScopeId())
                : roleService.getAdminUserIdsByOrganizationId(incident.getScopeId());
    }

    /** 担当者のうち利用者だけ（外部業者は通知の対象外）。 */
    private List<Long> assigneesOf(IncidentEntity incident) {
        return assignmentRepository
                .findByIncidentIdAndAssigneeTypeOrderByIdAsc(incident.getId(), AssigneeType.USER.name()).stream()
                .map(IncidentAssignmentEntity::getUserId)
                .toList();
    }

    private static boolean isTeam(IncidentEntity incident) {
        return IncidentScopeType.TEAM.name().equals(incident.getScopeType());
    }

    private static List<Long> union(List<Long> first, List<Long> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    /**
     * 1件分の通知の内容。
     *
     * @param messageKey 文面のキー（{@code notification.incident.} に続く部分）
     * @param candidates 宛先の候補（重複・開けない人を含みうる）
     * @param actorId    操作した人（宛先から除く。バッチなら null）
     * @param reason     再オープンの理由（それ以外は null）
     */
    private record Notice(NotificationType type, NotificationPriority priority, String messageKey,
                          List<Long> candidates, Long actorId, String reason) {
    }
}
