package com.mannschaft.app.moderation.person;

import com.mannschaft.app.auth.service.UserOperationRunner;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.service.MembershipService;
import com.mannschaft.app.moderation.ModerationErrorCode;
import com.mannschaft.app.organization.service.OrganizationInviteQueryService;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.publicview.service.PublicUserProfileQueryService;
import com.mannschaft.app.social.service.SocialProfileService;
import com.mannschaft.app.team.service.TeamInviteQueryService;
import com.mannschaft.app.team.service.TeamService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Service;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static com.mannschaft.app.moderation.person.PersonReportDtos.*;

/** 人通報のスコープ判定と保存。 */
@Service
@RequiredArgsConstructor
public class PersonReportService {
    private final PersonReportRepository reports;
    private final PersonReportTransaction transaction;
    private final PersonReportHistoryRepository history;
    private final UserOperationRunner users;
    private final MembershipScopeQueryService scopes;
    private final MembershipService memberships;
    private final ScopeContentAccessGate gate;
    private final AccessControlService access;
    private final NameResolverService names;
    private final PublicUserProfileQueryService publicProfiles;
    private final SocialProfileService socialProfiles;
    private final TeamService teams;
    private final OrganizationService organizations;
    private final TeamInviteQueryService teamBlocks;
    private final OrganizationInviteQueryService organizationBlocks;

    private Long target(String type, String key) {
        try {
            if ("USER".equals(type)) return publicProfiles.getPublicProfile(Long.valueOf(key)).userId();
            if ("SOCIAL_PROFILE".equals(type)) return socialProfiles.getProfileByHandle(key).getUserId();
            throw new BusinessException(CommonErrorCode.COMMON_001);
        } catch (NumberFormatException e) {
            return null;
        } catch (BusinessException e) {
            if (e.getErrorCode() == PublicViewErrorCode.PUBLIC_007 || e.getErrorCode() == SocialErrorCode.PROFILE_NOT_FOUND
                    || e.getErrorCode() == SocialErrorCode.PROFILE_INACTIVE) return null;
            throw e;
        }
    }

    public Page<ScopeOption> eligible(Long actor, String type, String key, int page, int size) {
        var pageable = PageRequests.of(page, size, 50);
        Long target = target(type, key);
        if (target == null || target.equals(actor) || !access.isActiveUser(target)) return Page.empty(pageable);
        var found = scopes.findCommonActiveScopes(actor, target, pageable);
        List<Long> teamIds = found.stream().filter(s -> s.scopeType().equals("TEAM")).map(MembershipScopeQueryService.CommonScope::scopeId).toList();
        List<Long> orgIds = found.stream().filter(s -> s.scopeType().equals("ORGANIZATION")).map(MembershipScopeQueryService.CommonScope::scopeId).toList();
        Map<Long, String> teamNames = names.resolveTeamNames(teamIds);
        Map<Long, String> orgNames = names.resolveOrganizationNames(orgIds);
        return found.map(s -> new ScopeOption(s.scopeType(), String.valueOf(s.scopeId()),
                (s.scopeType().equals("TEAM") ? teamNames : orgNames).get(s.scopeId())));
    }

    public Created create(Long actor, Create request) {
        Long target = target(request.targetType(), request.targetKey());
        if (target == null || target.equals(actor)) throw missingTarget();
        ScopeType type;
        Long scope;
        try {
            type = ScopeType.valueOf(request.scopeType());
            if (type != ScopeType.TEAM && type != ScopeType.ORGANIZATION) throw new IllegalArgumentException();
            scope = Long.valueOf(request.scopeId());
        } catch (IllegalArgumentException e) { throw missingTarget(); }
        return withCreateErrors(() -> users.withActiveUsers(actor, target, () -> {
            Long currentTarget = target(request.targetType(), request.targetKey());
            if (!target.equals(currentTarget)) throw missingTarget();
            if (!scopes.isReportScopeActive(type.name(), scope) || !memberships.isActiveMember(actor, type, scope) || !memberships.isActiveMember(target, type, scope))
                throw missingTarget();
            return transaction.create(actor, target, type.name(), scope, request);
        }));
    }

    public Created createPlatform(Long actor, PlatformCreate request) {
        Long target = target(request.targetType(), request.targetKey());
        if (target == null || target.equals(actor)) throw missingTarget();
        return withCreateErrors(() -> users.withActiveUsers(actor, target, () -> {
            if (!target.equals(target(request.targetType(), request.targetKey()))) throw missingTarget();
            return transaction.createPlatform(actor, target, request);
        }));
    }

    private Created withCreateErrors(java.util.function.Supplier<Created> operation) {
        try {
            return operation.get();
        } catch (DataIntegrityViolationException e) {
            Throwable cause = e.getMostSpecificCause();
            if (cause instanceof java.sql.SQLException sql && sql.getErrorCode() == 1062
                    && sql.getMessage() != null && sql.getMessage().contains("uq_person_reports_active"))
                throw new BusinessException(ModerationErrorCode.REPORT_ALREADY_EXISTS);
            throw e;
        } catch (BusinessException e) {
            if (e.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) throw missingTarget();
            throw e;
        }
    }

    private void authorizePlatform(Long actor) {
        access.checkSystemAdmin(actor);
        if (!access.isActiveUser(actor)) throw new BusinessException(CommonErrorCode.COMMON_002);
    }

    public Page<Item> platformList(Long actor, int page, int size) {
        authorizePlatform(actor);
        Page<PersonReportEntity> found = reports.findPlatformVisible(actor, PageRequests.of(page, size, 50));
        List<Long> ids = found.stream().map(PersonReportEntity::getTargetUserId).filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, String> resolved = names.resolveUserDisplayNames(ids);
        return found.map(r -> new Item(r.getId().toString(), r.getStatus(), r.getReason(), null,
                r.getTargetUserId() == null ? null : r.getTargetUserId().toString(),
                (r.getTargetUserId() == null ? null : resolved.get(r.getTargetUserId())), r.getTargetUserId() == null ? null : atUserOffset(r.getCreatedAt()),
                atUserOffset(r.getReviewedAt()), null, null));
    }

    public Item platformDetail(Long actor, UUID id) {
        authorizePlatform(actor);
        var report = reports.findPlatformVisibleOne(id, actor).orElseThrow(PersonReportService::missingReport);
        var events = history.findByReportIdOrderByCreatedAtAscIdAsc(id).stream()
                .map(event -> new HistoryEntry(event.getAction(), atUserOffset(event.getCreatedAt()))).toList();
        Long target = report.getTargetUserId();
        return item(report, target == null ? null : names.resolveUserDisplayName(target), null, events);
    }

    public PlatformOutcome platformOutcome(Long actor, UUID id, Outcome request) {
        authorizePlatform(actor);
        if (!"RESOLVED".equals(request.status()) && !"DISMISSED".equals(request.status()))
            throw new BusinessException(CommonErrorCode.COMMON_001);
        var result = users.withActiveUser(actor, () -> {
            authorizePlatform(actor);
            return transaction.outcome(actor, "PLATFORM", 0L, id, request.status());
        });
        return new PlatformOutcome(result.id().toString(), result.status(), atUserOffset(result.reviewedAt()));
    }

    private Long scopeId(String kind, String key) {
        try { return Long.valueOf(key); }
        catch (NumberFormatException e) { return "TEAM".equals(kind) ? teams.resolveTeamId(key) : organizations.resolveOrgId(key); }
    }
    private Long authorize(Long actor, String type, String key) {
        Long scope = scopeId(type, key);
        gate.checkScopeContentAccess(actor, scope, type);
        if (!memberships.isActiveMember(actor, ScopeType.valueOf(type), scope) || !gate.isScopeAdminOrAbove(actor, scope, type))
            throw new BusinessException(CommonErrorCode.COMMON_002);
        return scope;
    }
    public Page<Item> list(Long actor, String type, String key, int page, int size) {
        Long scope = authorize(actor, type, key);
        Page<PersonReportEntity> found = reports.findVisible(type, scope, actor, PageRequests.of(page, size, 50));
        List<Long> ids = found.stream().map(PersonReportEntity::getTargetUserId).filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, String> resolved = names.resolveUserDisplayNames(ids);
        return found.map(r -> item(r, (r.getTargetUserId() == null ? null : resolved.get(r.getTargetUserId())), null));
    }
    public Item detail(Long actor, String type, String key, UUID id) {
        Long scope = authorize(actor, type, key);
        var report = reports.findVisibleOne(id, type, scope, actor).orElseThrow(PersonReportService::missingReport);
        Long target = report.getTargetUserId();
        Boolean blocked = target == null ? null : ("TEAM".equals(type) ? teamBlocks.isBlocked(scope, target) : organizationBlocks.isBlocked(scope, target));
        var events = history.findByReportIdOrderByCreatedAtAscIdAsc(id).stream()
                .map(event -> new HistoryEntry(event.getAction(), atUserOffset(event.getCreatedAt()))).toList();
        return item(report, target == null ? null : names.resolveUserDisplayName(target), blocked, events);
    }
    public Item outcome(Long actor, String type, String key, UUID id, Outcome request) {
        Long scope = authorize(actor, type, key);
        if (!"RESOLVED".equals(request.status()) && !"DISMISSED".equals(request.status())) throw new BusinessException(CommonErrorCode.COMMON_001);
        var report = users.withActiveUser(actor, () -> {
            Long verifiedScope = authorize(actor, type, key);
            if (!scope.equals(verifiedScope)) throw missingReport();
            return transaction.outcome(actor, type, scope, id, request.status());
        });
        Long target = report.targetUserId();
        return new Item(report.id().toString(), report.status(), report.reason(), report.description(),
                target == null ? null : target.toString(), target == null ? null : names.resolveUserDisplayName(target),
                target == null ? null : atUserOffset(report.createdAt()), atUserOffset(report.reviewedAt()), null, null);
    }
    private static Item item(PersonReportEntity r, String name, Boolean blocked) {
        return item(r, name, blocked, null);
    }
    private static Item item(PersonReportEntity r, String name, Boolean blocked, List<HistoryEntry> history) {
        return new Item(r.getId().toString(), r.getStatus(), r.getReason(), r.getDescription(),
                r.getTargetUserId() == null ? null : r.getTargetUserId().toString(), name,
                r.getTargetUserId() == null ? null : atUserOffset(r.getCreatedAt()), atUserOffset(r.getReviewedAt()), blocked, history);
    }
    private static OffsetDateTime atUserOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, TimezoneContextHolder.get());
    }

    private static BusinessException missingTarget() { return new BusinessException(ModerationErrorCode.REPORT_TARGET_NOT_FOUND); }
    private static BusinessException missingReport() { return new BusinessException(ModerationErrorCode.REPORT_NOT_FOUND); }
}
