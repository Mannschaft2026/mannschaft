package com.mannschaft.app.safetycheck.event;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.MessageSource;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 安否確認の発動・リマインドの通知を配送する（CMP-261226-0027）。
 *
 * <p>業務トランザクションの commit 後に非同期で動くため、通知の失敗は発動・リマインドの記録を巻き戻さない。</p>
 *
 * <h2>一括経路を使う理由</h2>
 * <p>発動はスコープの全員が宛先で、災害時は大人数へ同時に届ける必要がある。受信者ごとに 1 トランザクション・複数照会を使う
 * {@code NotificationDeliveryRunner} ではなく、チャンク単位でまとめて INSERT・配信する
 * {@link NotificationHelper#notifyAllPreAuthorized} を使う。この経路は可視性の再判定（{@code canView}）を通さないが、
 * {@code SAFETY_CHECK} は可視性判定の対象に登録された種別ではなく、どの経路でも判定は掛からない。宛先は publish 側が
 * 「いま回答できる在籍者」に絞った集合（{@code SafetyCheckAudienceResolver}）で、非公開チームの上限は配信側でも再判定される。</p>
 *
 * <p>本文の先頭には種別とチーム名・組織名を入れる（CMP-261229-0547）。複数に所属する人がどこからの確認かを
 * 見分けるためで、プッシュ通知は本文の後ろが切られるので先頭に置く。名前は 1 回の配送につき 1 回だけ引く。
 * 引けないときは名前なしの文面で届ける（名前のために安否確認を止めない）。</p>
 *
 * <p>文面は言語ごとに 1 回だけ組み立てる（受信者による差は言語だけ）。ある言語の組み立て失敗は他の言語の配送を止めない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SafetyCheckNotificationListener {

    private static final String SOURCE_TYPE = "SAFETY_CHECK";
    private static final String DEFAULT_LOCALE = "ja";
    private static final String DRILL_TITLE_KEY = "notification.safetycheck.drill.title";

    private final NotificationHelper notificationHelper;
    private final UserLocaleCache userLocaleCache;
    private final MessageSource messageSource;
    private final NameResolverService nameResolverService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "安否確認は棚卸し台帳で beta=コア・gate_key 未発行であり、かつ生存確認という性質上"
                    + "発動・リマインドの取りこぼしが許されないため常時実行する")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSafetyCheckNotification(SafetyCheckNotificationEvent event) {
        List<Long> recipients = event.recipientUserIds();
        if (recipients.isEmpty()) {
            return;
        }
        try {
            deliver(event, recipients);
        } catch (Exception e) {
            // 非同期リスナーの失敗は呼び出し元に届かないため、ここで監査記録を残す（業務トランザクションの外）。
            log.error("安否確認の通知を配送できませんでした: kind={}, safetyCheckId={}, scopeType={}, scopeId={}, recipients={}",
                    event.kind(), event.safetyCheckId(), event.scopeType(), event.scopeId(), recipients.size(), e);
        }
    }

    private void deliver(SafetyCheckNotificationEvent event, List<Long> recipients) {
        String actionUrl = resolveActionUrl(event);
        String scopeName = resolveScopeName(event);
        int failed = 0;
        for (Map.Entry<String, List<Long>> group : groupByLocale(event, recipients).entrySet()) {
            try {
                Locale locale = Locale.forLanguageTag(group.getKey());
                failed += notificationHelper.notifyAllPreAuthorized(
                        group.getValue(), event.kind().notificationType(), NotificationPriority.URGENT,
                        buildTitle(event, locale), buildBody(event, scopeName, locale),
                        SOURCE_TYPE, event.safetyCheckId(),
                        NotificationScopeType.valueOf(event.scopeType()), event.scopeId(),
                        actionUrl, event.actorUserId());
            } catch (Exception e) {
                failed += group.getValue().size();
                log.error("安否確認の通知を配送できませんでした（他の言語は継続）: kind={}, safetyCheckId={}, locale={}, recipients={}",
                        event.kind(), event.safetyCheckId(), group.getKey(), group.getValue().size(), e);
            }
        }
        if (failed > 0) {
            log.error("安否確認の通知に未達があります: kind={}, safetyCheckId={}, total={}, failed={}",
                    event.kind(), event.safetyCheckId(), recipients.size(), failed);
        } else {
            log.info("安否確認の通知を配送しました: kind={}, safetyCheckId={}, total={}",
                    event.kind(), event.safetyCheckId(), recipients.size());
        }
    }

    /** 受信者を言語ごとにまとめる。言語は一括で引き、引けないときは既定の言語で届けることを優先する。 */
    private Map<String, List<Long>> groupByLocale(SafetyCheckNotificationEvent event, List<Long> recipients) {
        Map<Long, String> locales;
        try {
            locales = userLocaleCache.getLocales(recipients);
        } catch (Exception e) {
            log.warn("安否確認の通知の言語を引けないため既定の言語で送ります: kind={}, safetyCheckId={}",
                    event.kind(), event.safetyCheckId(), e);
            return Map.of(DEFAULT_LOCALE, recipients);
        }
        return recipients.stream().collect(Collectors.groupingBy(
                userId -> locales.getOrDefault(userId, DEFAULT_LOCALE), LinkedHashMap::new, Collectors.toList()));
    }

    private String buildTitle(SafetyCheckNotificationEvent event, Locale locale) {
        String title = messageSource.getMessage(event.kind().titleKey(), null, locale);
        return event.drill() ? messageSource.getMessage(DRILL_TITLE_KEY, new Object[]{title}, locale) : title;
    }

    private String buildBody(SafetyCheckNotificationEvent event, String scopeName, Locale locale) {
        if (scopeName == null) {
            return messageSource.getMessage(event.kind().bodyKey(), new Object[]{event.title()}, locale);
        }
        return messageSource.getMessage(
                event.kind().scopedBodyKey(event.scopeType()), new Object[]{scopeName, event.title()}, locale);
    }

    /**
     * 本文に入れるチーム名・組織名（正式名）。引けないときは null。
     * {@code resolveScopeName} は見つからないとき日本語の代替名を返し、他の言語の文面に混ざるので使わない。
     */
    private String resolveScopeName(SafetyCheckNotificationEvent event) {
        Map<Long, String> names;
        try {
            List<Long> ids = List.of(event.scopeId());
            names = "TEAM".equals(event.scopeType())
                    ? nameResolverService.resolveTeamNames(ids)
                    : nameResolverService.resolveOrganizationNames(ids);
        } catch (Exception e) {
            log.error("安否確認の通知に入れる名前を引けないため名前なしで送ります: safetyCheckId={}, scopeType={}, scopeId={}",
                    event.safetyCheckId(), event.scopeType(), event.scopeId(), e);
            return null;
        }
        String name = names.get(event.scopeId());
        if (name == null || name.isBlank()) {
            log.warn("安否確認の通知に入れる名前が無いため名前なしで送ります: safetyCheckId={}, scopeType={}, scopeId={}",
                    event.safetyCheckId(), event.scopeType(), event.scopeId());
            return null;
        }
        return name;
    }

    /** 安否確認の画面を、対象の記録を選んだ状態で開くリンク。slug が引けないときはリンクなしで届ける。 */
    private String resolveActionUrl(SafetyCheckNotificationEvent event) {
        String slug;
        try {
            slug = nameResolverService.resolveScopeSlug(event.scopeType(), event.scopeId());
        } catch (Exception e) {
            log.error("安否確認の通知のリンク先を解決できないためリンクなしで送ります: safetyCheckId={}, scopeType={}, scopeId={}",
                    event.safetyCheckId(), event.scopeType(), event.scopeId(), e);
            return null;
        }
        if (slug == null) {
            log.warn("安否確認の通知のリンク先が無いためリンクなしで送ります: safetyCheckId={}, scopeType={}, scopeId={}",
                    event.safetyCheckId(), event.scopeType(), event.scopeId());
            return null;
        }
        String base = "TEAM".equals(event.scopeType()) ? "/teams/" : "/organizations/";
        return base + slug + "/safety?check=" + event.safetyCheckId();
    }
}
