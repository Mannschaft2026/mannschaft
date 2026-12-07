package com.mannschaft.app.village.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.village.entity.VillageNewsletterIssueEntity;
import com.mannschaft.app.village.entity.VillageNewsletterOptOutEntity;
import com.mannschaft.app.village.entity.enums.VillageNewsletterFrequency;
import com.mannschaft.app.village.entity.enums.VillageNewsletterIssueStatus;
import com.mannschaft.app.village.repository.VillageMembershipRepository;
import com.mannschaft.app.village.repository.VillageNewsletterIssueRepository;
import com.mannschaft.app.village.repository.VillageNewsletterOptOutRepository;
import com.mannschaft.app.village.service.VillageNewsletterBodyComposer;
import com.mannschaft.app.village.service.VillageNewsletterPublishService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * F17.1 ②-3 — 村ニュースレター配信バッチ（設計書 §6.2 / §7）。
 *
 * <p>「集計 → 凍結 → ラグ → 配信」の最終段。②-2 の集計・凍結バッチが作った <b>FROZEN 号</b> のうち、
 * <b>配信予定（{@code scheduled_publish_at}）が到来したもの</b>を号単位で配信し、PUBLISHED 化する。
 * 従来の「頻度（frequency）を毎回走査する」方式から <b>号（issue）駆動</b> へ改めた（設計書 §6.2）。</p>
 *
 * <h2>手間ゼロ既定（要件③・マスター御裁可）</h2>
 * <p>コメントの有無で分岐せず、<b>FROZEN 号は配信日に必ず飛ぶ</b>。コメントがあれば本文に連結、無ければ
 * ダイジェスト単体。活動ゼロの号でも定型文で配信する（規則性）。村長の操作は不要。</p>
 *
 * <h2>配線（型の壁の回避・設計書 §7.2）</h2>
 * <p>{@link NotificationHelper#notifyPreAuthorized}（受信者ごとの事前認可済み通知）を用いる。受信者は
 * 「村メンバー − opt-out」で呼び出し側で確定済みのため可視性フィルタ（canView）を通さない版が適切。
 * 村 ID・号 ID は {@code UUID} だが通知の {@code sourceId}/{@code scopeId} は {@code Long} のため、
 * これらは {@code null} とし、号への導線は {@code actionUrl} に載せる。{@code scopeType} は VILLAGE が
 * enum に無いため {@link NotificationScopeType#SYSTEM} を用いる。</p>
 *
 * <h2>fault isolation・トランザクション（設計書 §7.5・原則5）</h2>
 * <ul>
 *   <li>受信者ごとに {@code notifyPreAuthorized} を呼び、try/catch で成否を数える（AC-13: 1 件失敗しても継続）。
 *       通知は best-effort で <b>トランザクション外</b>。</li>
 *   <li>号の PUBLISHED 化・送信ログ・監査は {@link VillageNewsletterPublishService}（村ドメインの
 *       {@code @Transactional}・別 Bean）へプロキシ経由で委譲し、通知失敗が村トランザクションを巻き込まない
 *       ようにする。</li>
 *   <li>号 1 件の配信が失敗しても次の号は続行する（error-continue）。</li>
 *   <li>ShedLock で複数インスタンス起動時の二重実行を防ぐ。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VillageNewsletterDispatchBatchService {

    private final VillageNewsletterIssueRepository issueRepository;
    private final VillageNewsletterOptOutRepository optOutRepository;
    private final VillageMembershipRepository membershipRepository;
    private final NotificationHelper notificationHelper;
    private final VillageNewsletterBodyComposer bodyComposer;
    private final VillageNewsletterPublishService publishService;

    /**
     * 毎日 18:00 UTC に、配信予定が到来した凍結号を配信・公開する。
     */
    @BatchEndpoint(name = "village-newsletter-dispatch-daily",
            description = "配信予定が到来した凍結済み村ニュースレター号を配信・公開する（毎日 18:00 UTC）")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "閉鎖中は村の便りの配信が止まる。再開しても安全な根拠は陣 A2b-1 の下限是正: 配信するのは scheduled_publish_at が 1 周期以内の FROZEN 号だけで、古い号は配信せず CANCELED にし、同一の村・頻度で複数あれば最新の 1 号だけを配信する")
    @Scheduled(cron = "0 0 18 * * *", zone = "UTC")
    @SchedulerLock(
            name = "villageNewsletterDispatch",
            lockAtLeastFor = "PT1M",
            lockAtMostFor = "PT30M")
    public void runDailyDispatch() {
        int published = dispatchForDate(LocalDateTime.now(ZoneOffset.UTC));
        log.info("ニュースレター配信バッチ完了: 配信号数={}", published);
    }

    /**
     * 指定時刻を「今」として配信を実行する（テスト・再実行用に時刻を注入可能にした委譲先）。
     *
     * <p>配信予定が {@code now} 以前の FROZEN 号を号単位で配信・公開する。1 件失敗しても次へ進む。</p>
     *
     * <h3>再開時の下限（陣 A2b・マスター裁可 2026-12-05「最新1号だけ」）</h3>
     * <ul>
     *   <li>配信予定が 1 周期（WEEKLY=1週・MONTHLY=1か月）より古い FROZEN 号は配信せず {@code CANCELED} にする。
     *       停止・閉鎖明けに、期限の過ぎた村だよりを遅れて配らないため。</li>
     *   <li>同一村×頻度で、それより新しい号（集計期間の終端が後）が既に PUBLISHED 済みの FROZEN 号は配信せず
     *       {@code CANCELED} にする。</li>
     *   <li>同一村×頻度で複数の号が到来していれば、配信予定が最も新しい 1 号だけを配信し、他は
     *       {@code CANCELED} にする（同じ村へ一度に何通も届けない）。</li>
     * </ul>
     *
     * @param now 配信基準時刻
     * @return 配信・公開した号数
     */
    public int dispatchForDate(LocalDateTime now) {
        List<VillageNewsletterIssueEntity> due = issueRepository
                .findByStatusAndScheduledPublishAtLessThanEqualAndDeletedAtIsNull(
                        VillageNewsletterIssueStatus.FROZEN, now);
        log.info("ニュースレター配信バッチ開始: 対象号数={} now={}", due.size(), now);

        // 1. 下限より古い号と、同一村×頻度で最新でない号を取り消す。
        Map<String, VillageNewsletterIssueEntity> latestByVillageAndFrequency = new LinkedHashMap<>();
        List<VillageNewsletterIssueEntity> toCancel = new ArrayList<>();
        for (VillageNewsletterIssueEntity issue : due) {
            if (issue.getScheduledPublishAt().isBefore(onePeriodBefore(issue.getFrequency(), now))) {
                toCancel.add(issue);
                continue;
            }
            if (hasNewerPublishedIssue(issue)) {
                // 同一村×頻度でこの号より新しい号が既に PUBLISHED 済み（再開前に先に配られた）。古い号は配らない。
                toCancel.add(issue);
                continue;
            }
            String key = issue.getVillageId() + "|" + issue.getFrequency();
            VillageNewsletterIssueEntity current = latestByVillageAndFrequency.get(key);
            if (current == null) {
                latestByVillageAndFrequency.put(key, issue);
            } else if (isNewer(issue, current)) {
                toCancel.add(current);
                latestByVillageAndFrequency.put(key, issue);
            } else {
                toCancel.add(issue);
            }
        }
        for (VillageNewsletterIssueEntity issue : toCancel) {
            try {
                publishService.cancelIssue(issue.getId());
            } catch (Exception e) {
                log.error("ニュースレター号の取り消し失敗（次回再判定）: issueId={} villageId={}",
                        issue.getId(), issue.getVillageId(), e);
            }
        }

        // 2. 残った号（村×頻度ごとに最新 1 号）を配信する。
        int published = 0;
        for (VillageNewsletterIssueEntity issue : latestByVillageAndFrequency.values()) {
            try {
                dispatchIssue(issue);
                published++;
            } catch (Exception e) {
                log.error("ニュースレター号配信失敗: issueId={} villageId={}",
                        issue.getId(), issue.getVillageId(), e);
            }
        }
        return published;
    }

    /** 同一村×頻度で、この号より新しい（集計期間の終端が後の）号が既に PUBLISHED 済みか。 */
    private boolean hasNewerPublishedIssue(VillageNewsletterIssueEntity issue) {
        if (issue.getFrequency() == null || issue.getPeriodEnd() == null) {
            return false;
        }
        return issueRepository
                .existsByVillageIdAndFrequencyAndStatusAndPeriodEndGreaterThanAndDeletedAtIsNull(
                        issue.getVillageId(), issue.getFrequency(),
                        VillageNewsletterIssueStatus.PUBLISHED, issue.getPeriodEnd());
    }

    /** 頻度 1 周期ぶん前の時刻（配信の下限）。 */
    private static LocalDateTime onePeriodBefore(VillageNewsletterFrequency frequency, LocalDateTime now) {
        return frequency == VillageNewsletterFrequency.WEEKLY ? now.minusWeeks(1) : now.minusMonths(1);
    }

    /** a が b より新しい号か（配信予定 → 集計期間の終端の順に比べる）。 */
    private static boolean isNewer(VillageNewsletterIssueEntity a, VillageNewsletterIssueEntity b) {
        int byScheduled = a.getScheduledPublishAt().compareTo(b.getScheduledPublishAt());
        if (byScheduled != 0) {
            return byScheduled > 0;
        }
        return a.getPeriodEnd() != null && b.getPeriodEnd() != null && a.getPeriodEnd().isAfter(b.getPeriodEnd());
    }

    /**
     * 1 号の配信処理。受信者抽出 → opt-out 除外 → 受信者ごと通知（best-effort）→ 号の PUBLISHED 化。
     */
    private void dispatchIssue(VillageNewsletterIssueEntity issue) {
        UUID villageId = issue.getVillageId();

        // 1. 受信者母集団（村の現役ユーザーメンバー）
        List<Long> activeUserIds = membershipRepository.findActiveUserSubjectIdsByVillageId(villageId);

        // 2. opt-out 除外（既存ロジック流用・AC-12）
        Set<Long> optedOut = new HashSet<>();
        for (VillageNewsletterOptOutEntity o : optOutRepository.findByVillageId(villageId)) {
            optedOut.add(o.getUserId());
        }

        // 3. 通知の本文・タイトル・導線（型の壁回避: 村UUID・号UUIDは actionUrl に載せる）
        String title = bodyComposer.composeTitle(issue);
        String body = bodyComposer.composeBody(issue);
        String actionUrl = "/villages/" + villageId + "/newsletter/issues/" + issue.getId();

        // 4. 受信者ごとに配信（best-effort・トランザクション外。1 件失敗しても継続し failure を数える＝AC-13）
        int recipientCount = 0;
        int successCount = 0;
        int failureCount = 0;
        for (Long userId : activeUserIds) {
            if (optedOut.contains(userId)) {
                continue;
            }
            recipientCount++;
            try {
                notificationHelper.notifyPreAuthorized(
                        userId, "VILLAGE_NEWSLETTER", NotificationPriority.NORMAL,
                        title, body,
                        "VILLAGE_NEWSLETTER", null,
                        NotificationScopeType.SYSTEM, null,
                        actionUrl, null);
                successCount++;
            } catch (Exception e) {
                failureCount++;
                log.warn("ニュースレター個別配信失敗（継続）: villageId={} userId={}", villageId, userId, e);
            }
        }

        // 5. 号の PUBLISHED 化・送信ログ・監査は村ドメインの @Transactional（別 Bean）へプロキシ経由で委譲。
        //    通知（4）は best-effort でこのトランザクションの外なので、通知失敗は号の確定を巻き込まない（§7.5）。
        publishService.publishIssue(issue, recipientCount, successCount, failureCount);

        log.info("ニュースレター号を配信: villageId={} issueId={} recipients={} success={} failure={}",
                villageId, issue.getId(), recipientCount, successCount, failureCount);
    }
}
