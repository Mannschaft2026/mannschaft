package com.mannschaft.app.onboarding.event;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationDeliveryRequest;
import com.mannschaft.app.notification.service.NotificationDeliveryResult;
import com.mannschaft.app.notification.service.NotificationDeliveryRunner;
import com.mannschaft.app.onboarding.entity.OnboardingProgressEntity;
import com.mannschaft.app.onboarding.repository.OnboardingProgressRepository;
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

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * オンボーディングリマインダーの通知配送リスナー（Issue #2834 / CMP-056 第1群ロットA・第2群ロット2）。
 *
 * <p>手動一括リマインド（{@code OnboardingProgressService#sendReminders}）と日次バッチ
 * （{@code OnboardingReminderRunner}）の<b>両方</b>の配送経路を兼ねる。業務トランザクションが
 * commit された後（{@code AFTER_COMMIT}）に非同期（{@code event-pool}）で発火する。
 * <b>複数受信者</b>の金型として型確立PR #2910 の {@code EventAdvanceNoticeNotificationListener} と同型
 * （受信者リストの解決は全体で1回・外側 try、受信者ごとに組み立て＋配送を内側 try で隔離）。</p>
 *
 * <h2>是正前の欠陥</h2>
 * <p>是正前は {@code sendReminders} / {@code processReminders} の {@code @Transactional} 内で
 * 受信者をループし、{@code notificationHelper.notify} の失敗を1件ずつ catch して継続していた。
 * {@code createNotification} は既定の {@code REQUIRED} 伝播で業務トランザクションに参加するため、
 * 1 受信者の DB 例外が rollback-only を残し、catch して続行した<b>他の受信者の通知もコミット時に
 * まとめて消えていた</b>（{@code UnexpectedRollbackException}。#2655 / #2660 / #2664 と同型）。</p>
 *
 * <h2>ロケールのバルク解決は全体で1回（外側 try）</h2>
 * <p>受信者数に比例した DB 往復（N+1）を防ぐため {@link UserLocaleCache#getLocales} で一括解決する。
 * バルク解決自体が失敗した場合は既定 locale（ja）で全員ぶん継続する（PR #2873 の
 * Codex 検分是正で入った挙動を維持する）。</p>
 *
 * <h2>期限日の読み直し</h2>
 * <p>{@link OnboardingReminderNotificationEvent.Kind#DEADLINE_APPROACHING} の本文には期限日を埋める。
 * 日時は業務データでありイベントに載せないため、進捗を<b>読み直して</b>取得する。読み直し自体が
 * 失敗した場合は握りつぶさず ERROR ログを残して配送を中止する。</p>
 *
 * <h2>期限超過通知はスコープ管理者にも届ける（陣 A2b・マスター裁可 2026-12-05）</h2>
 * <p>仕様 F02.4 は期限超過通知の宛先を ADMIN としていたが、実装は本人だけに送っていた。裁可により
 * <b>本人とスコープ（チーム／組織）の管理者の両方</b>へ送る形に仕様・実装をそろえた。管理者は
 * role ドメインの照会 Service（{@link RoleService#getAdminUserIdsByTeamId} /
 * {@link RoleService#getAdminUserIdsByOrganizationId}）で解決し、Repository を越境注入しない（D-5）。
 * 管理者向けは管理者用の文言（{@code notification.onboarding.overdueAdmin.*}）にし、本人が管理者を
 * 兼ねる場合は本人向けの1通だけにする（同じ人へ二重に届けない）。管理者の解決に失敗しても本人への
 * 配送は止めず、ERROR ログを残して失敗として集計する。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OnboardingReminderNotificationListener {

    private final NotificationDeliveryRunner notificationDeliveryRunner;
    private final OnboardingProgressRepository progressRepository;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;
    private final RoleService roleService;
    private final NameResolverService nameResolverService;
    private final TeamService teamService;
    private final OrganizationService organizationService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "オンボーディングは棚卸し台帳に独立した gate_key を持たない常時提供の導入導線であり、リマインド通知だけを止める停止条件が存在しないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOnboardingReminderNotification(OnboardingReminderNotificationEvent event) {
        if (event.recipients() == null || event.recipients().isEmpty()) {
            return;
        }

        // 期限超過通知だけ、スコープ管理者を宛先に加える（全体で1回解決）。
        List<Long> adminUserIds = List.of();
        boolean adminResolutionFailed = false;
        if (event.kind() == OnboardingReminderNotificationEvent.Kind.OVERDUE) {
            try {
                adminUserIds = resolveScopeAdminUserIds(event.scopeType(), event.scopeId());
            } catch (Exception e) {
                adminResolutionFailed = true;
                log.error("オンボーディング期限超過通知の管理者解決に失敗しました（本人への配送は継続）: "
                                + "scopeType={}, scopeId={}", event.scopeType(), event.scopeId(), e);
            }
        }

        // 受信者リスト共通の前処理は全体で1回。失敗しても既定 locale で継続できるため配送は止めない。
        Map<Long, String> locales;
        try {
            List<Long> localeTargets = new ArrayList<>(
                    event.recipients().stream().map(OnboardingReminderNotificationEvent.Recipient::userId).toList());
            localeTargets.addAll(adminUserIds);
            locales = userLocaleCache.getLocales(localeTargets);
        } catch (Exception e) {
            log.warn("オンボーディングリマインドの locale 一括解決に失敗（既定 locale で継続）: "
                            + "kind={}, scopeType={}, scopeId={}, error={}",
                    event.kind(), event.scopeType(), event.scopeId(), e.getMessage());
            locales = Map.of();
        }

        // 管理者向け本文のメンバー表示名と、管理者向けの遷移先（スコープの slug）。管理者へ送る場合だけ解決する。
        // 解決に失敗しても本人向けは止めない（表示名は代替語、遷移先は無しで継続）。
        Map<Long, String> memberNames = Map.of();
        String scopeSlug = null;
        if (!adminUserIds.isEmpty()) {
            try {
                memberNames = nameResolverService.resolveUserFullNames(
                        event.recipients().stream().map(OnboardingReminderNotificationEvent.Recipient::userId)
                                .distinct().toList());
            } catch (Exception e) {
                log.warn("オンボーディング期限超過通知のメンバー表示名の解決に失敗（代替語で継続）: scopeType={}, scopeId={}, error={}",
                        event.scopeType(), event.scopeId(), e.getMessage());
            }
            try {
                scopeSlug = resolveScopeSlug(event.scopeType(), event.scopeId());
            } catch (Exception e) {
                log.warn("オンボーディング期限超過通知のスコープ slug の解決に失敗（遷移先なしで継続）: scopeType={}, scopeId={}, error={}",
                        event.scopeType(), event.scopeId(), e.getMessage());
            }
        }

        // 期限日は業務データのためイベントに載せず読み直す。読み直しの失敗は配送中止（握りつぶさない）。
        Map<Long, LocalDateTime> deadlines;
        if (event.kind() == OnboardingReminderNotificationEvent.Kind.DEADLINE_APPROACHING) {
            try {
                Map<Long, LocalDateTime> resolved = new HashMap<>();
                for (OnboardingProgressEntity progress : progressRepository.findAllById(
                        event.recipients().stream()
                                .map(OnboardingReminderNotificationEvent.Recipient::progressId).toList())) {
                    resolved.put(progress.getId(), progress.getDeadlineAt());
                }
                deadlines = resolved;
            } catch (Exception e) {
                log.error("オンボーディングリマインドの期限日読み直しに失敗しました（配送中止）: "
                                + "scopeType={}, scopeId={}, total={}",
                        event.scopeType(), event.scopeId(), event.recipients().size(), e);
                return;
            }
        } else {
            deadlines = Map.of();
        }

        NotificationScopeType notifScope = "TEAM".equals(event.scopeType())
                ? NotificationScopeType.TEAM : NotificationScopeType.ORGANIZATION;

        // 配送単位（宛先ユーザー × 進捗 × 管理者向けか）。本人が管理者を兼ねる場合は本人向けだけにする。
        List<Delivery> deliveries = new ArrayList<>();
        for (OnboardingReminderNotificationEvent.Recipient recipient : event.recipients()) {
            deliveries.add(new Delivery(recipient, recipient.userId(), false));
            for (Long adminUserId : adminUserIds) {
                if (!adminUserId.equals(recipient.userId())) {
                    deliveries.add(new Delivery(recipient, adminUserId, true));
                }
            }
        }

        int denied = 0;
        int failed = adminResolutionFailed ? 1 : 0;
        Long firstFailedProgressId = null;
        for (Delivery delivery : deliveries) {
            OnboardingReminderNotificationEvent.Recipient recipient = delivery.recipient();
            try {
                // 組み立ても受信者単位で内側 try に入れる（1人ぶんの組み立て失敗が他を巻き添えにしない）。
                if (event.kind() == OnboardingReminderNotificationEvent.Kind.DEADLINE_APPROACHING
                        && deadlines.get(recipient.progressId()) == null) {
                    failed++;
                    if (firstFailedProgressId == null) {
                        firstFailedProgressId = recipient.progressId();
                    }
                    log.error("オンボーディング期限前リマインドの期限日が読み直し時点で取得できません（この受信者はスキップ）: "
                                    + "recipientUserId={}, progressId={}",
                            recipient.userId(), recipient.progressId());
                    continue;
                }
                NotificationDeliveryRequest request = buildRequest(
                        event.kind(), delivery, notifScope, event.scopeId(),
                        deadlines.get(recipient.progressId()),
                        Locale.forLanguageTag(locales.getOrDefault(delivery.recipientUserId(), "ja")),
                        memberNames.get(recipient.userId()), scopeSlug);
                NotificationDeliveryResult result = notificationDeliveryRunner.sendOne(request);
                if (result == NotificationDeliveryResult.VISIBILITY_DENIED) {
                    // visibility deny（例外ではない）。NotificationService 側で既に WARN 済み。
                    denied++;
                    log.warn("オンボーディングリマインド通知が visibility deny によりスキップされました: "
                                    + "recipientUserId={}, notificationType={}, sourceType={}, sourceId={}",
                            request.recipientUserId(), request.notificationType(),
                            request.sourceType(), request.sourceId());
                }
            } catch (Exception e) {
                failed++;
                if (firstFailedProgressId == null) {
                    firstFailedProgressId = recipient.progressId();
                }
                log.error("オンボーディングリマインド通知の配送に失敗しました: "
                                + "kind={}, recipientUserId={}, progressId={}, scopeType={}, scopeId={}",
                        event.kind(), delivery.recipientUserId(), recipient.progressId(),
                        event.scopeType(), event.scopeId(), e);
            }
        }

        // 集計ログのレベルは個別ログと揃える。visibility deny は例外ではなく正常系なので
        // WARN に留め、例外が1件でもあるときだけ ERROR（非同期イベント失敗の監査記録・規約上必須）とする。
        // 両者を ERROR に混ぜると「deny（WARN）と例外（ERROR）を区別して観測できる」という方針が潰れる。
        if (failed > 0 || denied > 0) {
            // 1件ずつ大量記録せず、イベント単位で失敗数と代表IDをまとめる
            // （確定設計「複数件イベントなら…代表IDをまとめる」）。
            String summary = "オンボーディングリマインド一括配送の結果: kind={}, scopeType={}, scopeId={}, "
                    + "total={}, failed={}, denied={}, firstFailedProgressId={}";
            if (failed > 0) {
                log.error(summary, event.kind(), event.scopeType(), event.scopeId(), deliveries.size(),
                        failed, denied, firstFailedProgressId);
            } else {
                log.warn(summary, event.kind(), event.scopeType(), event.scopeId(), deliveries.size(),
                        failed, denied, firstFailedProgressId);
            }
        }
    }

    /**
     * 配送単位。
     *
     * @param recipient       対象の進捗と本人
     * @param recipientUserId 実際の宛先（本人、または管理者）
     * @param forAdmin        管理者向け（管理者用の文言）か
     */
    private record Delivery(OnboardingReminderNotificationEvent.Recipient recipient,
                            Long recipientUserId, boolean forAdmin) {
    }

    /** スコープ（TEAM / ORGANIZATION）の管理者ユーザーID一覧を返す。 */
    private List<Long> resolveScopeAdminUserIds(String scopeType, Long scopeId) {
        List<Long> ids = "TEAM".equals(scopeType)
                ? roleService.getAdminUserIdsByTeamId(scopeId)
                : roleService.getAdminUserIdsByOrganizationId(scopeId);
        return ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
    }

    /** スコープ（TEAM / ORGANIZATION）の slug を返す（解決できなければ null）。 */
    private String resolveScopeSlug(String scopeType, Long scopeId) {
        Map<Long, String> slugs = "TEAM".equals(scopeType)
                ? teamService.getSlugsByIds(List.of(scopeId))
                : organizationService.getSlugsByIds(List.of(scopeId));
        return slugs == null ? null : slugs.get(scopeId);
    }

    /** 通知配送要求を組み立てる（業務TX外・AFTER_COMMIT 後に実行される）。 */
    private NotificationDeliveryRequest buildRequest(
            OnboardingReminderNotificationEvent.Kind kind,
            Delivery delivery,
            NotificationScopeType notifScope,
            Long scopeId,
            LocalDateTime deadlineAt,
            Locale locale,
            String memberName,
            String scopeSlug) {
        String notificationType;
        String title;
        String body;
        OnboardingReminderNotificationEvent.Recipient recipient = delivery.recipient();
        if (kind == OnboardingReminderNotificationEvent.Kind.OVERDUE && delivery.forAdmin()) {
            notificationType = "ONBOARDING_OVERDUE";
            title = messageSource.getMessage(
                    "notification.onboarding.overdueAdmin.title", null,
                    "メンバーのオンボーディング期限超過", locale);
            String displayName = memberName != null ? memberName
                    : messageSource.getMessage("notification.onboarding.overdueAdmin.unknownMember", null,
                            "メンバー", locale);
            body = messageSource.getMessage(
                    "notification.onboarding.overdueAdmin.body", new Object[]{displayName},
                    displayName + " さんのオンボーディングが期限を過ぎています。進捗を確認してください。", locale);
        } else if (kind == OnboardingReminderNotificationEvent.Kind.OVERDUE) {
            notificationType = "ONBOARDING_OVERDUE";
            title = messageSource.getMessage(
                    "notification.onboarding.overdue.title", null, "オンボーディング期限超過", locale);
            body = messageSource.getMessage(
                    "notification.onboarding.overdue.body", null,
                    "オンボーディングの期限が過ぎています。早めに完了してください。", locale);
        } else {
            notificationType = "ONBOARDING_REMINDER";
            title = messageSource.getMessage(
                    "notification.onboarding.reminder.title", null, "オンボーディングリマインド", locale);
            if (kind == OnboardingReminderNotificationEvent.Kind.DEADLINE_APPROACHING) {
                // AC-7（Issue #2715）: 期限日の表記もロケール化する（値そのものは変えない）。
                String deadlinePattern = messageSource.getMessage(
                        "notification.onboarding.reminder.deadlinePattern", null, "yyyy年M月d日", locale);
                String formattedDeadline = deadlineAt.toLocalDate()
                        .format(DateTimeFormatter.ofPattern(deadlinePattern, locale));
                body = messageSource.getMessage(
                        "notification.onboarding.reminder.deadlineBody",
                        new Object[]{formattedDeadline},
                        "オンボーディングの期限が近づいています（期限: " + formattedDeadline + "）。", locale);
            } else {
                body = messageSource.getMessage(
                        "notification.onboarding.reminder.body", null,
                        "未完了のオンボーディングステップがあります。", locale);
            }
        }
        return new NotificationDeliveryRequest(
                delivery.recipientUserId(),
                notificationType,
                NotificationPriority.NORMAL,
                title,
                body,
                "ONBOARDING",
                recipient.progressId(),
                notifScope,
                scopeId,
                actionUrl(delivery, notifScope, scopeSlug),
                null);
    }

    /**
     * 遷移先。本人向けは自分の進捗画面 {@code /my/onboarding}、管理者向けはスコープのオンボーディング管理画面
     * （{@code /teams/{slug}/onboarding} / {@code /organizations/{slug}/onboarding}）。slug が解決できなければ null。
     */
    private static String actionUrl(Delivery delivery, NotificationScopeType notifScope, String scopeSlug) {
        if (!delivery.forAdmin()) {
            return "/my/onboarding";
        }
        if (scopeSlug == null) {
            return null;
        }
        return (notifScope == NotificationScopeType.TEAM ? "/teams/" : "/organizations/")
                + scopeSlug + "/onboarding";
    }
}
