package com.mannschaft.app.supportaccess.service;

import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.supportaccess.SupportAccessStatus;
import com.mannschaft.app.supportaccess.repository.SupportAccessAuditOutboxRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessGrantRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessLogRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessNotificationOutboxRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * F10.9 保存期間（依頼・許可3年、閲覧記録1年）を過ぎた行の日次物理削除と、退会30日後の本人分の削除。
 *
 * <p>閲覧記録は grant への FK を持つため、常に logs → grants の順で消す。</p>
 */
@Slf4j
@Service
@Transactional
public class SupportAccessRetentionService {

    /** 閲覧記録の保存年数。 */
    static final int LOG_RETENTION_YEARS = 1;
    /** 終了した依頼・許可の保存年数。 */
    static final int GRANT_RETENTION_YEARS = 3;

    /** 保存期間の対象にする終了済みの状態（PENDING/APPROVED は開いているので消さない）。 */
    private static final List<SupportAccessStatus> ENDED_STATUSES = List.of(
            SupportAccessStatus.DENIED, SupportAccessStatus.REVOKED,
            SupportAccessStatus.EXPIRED, SupportAccessStatus.CANCELLED);

    /** 退会時の匿名化で 1 回に読む行数。 */
    static final int ANONYMIZE_BATCH_SIZE = 500;

    /** audit_logs へ反映済みの監査 outbox を残す日数（反映済みの事実は audit_logs が持つ）。 */
    static final int PUBLISHED_OUTBOX_RETENTION_DAYS = 30;

    private final SupportAccessGrantRepository grantRepository;
    private final SupportAccessLogRepository logRepository;
    private final SupportAccessAuditOutboxRepository auditOutboxRepository;
    private final SupportAccessNotificationOutboxRepository notificationOutboxRepository;
    private final SupportAccessPathWordCatalog pathWordCatalog;
    private final Clock clock;

    public SupportAccessRetentionService(SupportAccessGrantRepository grantRepository,
                                         SupportAccessLogRepository logRepository,
                                         SupportAccessAuditOutboxRepository auditOutboxRepository,
                                         SupportAccessNotificationOutboxRepository notificationOutboxRepository,
                                         SupportAccessPathWordCatalog pathWordCatalog,
                                         Clock clock) {
        this.grantRepository = grantRepository;
        this.logRepository = logRepository;
        this.auditOutboxRepository = auditOutboxRepository;
        this.notificationOutboxRepository = notificationOutboxRepository;
        this.pathWordCatalog = pathWordCatalog;
        this.clock = clock;
    }

    /** 日次バッチ: 閲覧記録は1年、終了した依頼・許可は3年を過ぎたら物理削除する。 */
    public void purgeExpiredRecords() {
        Instant now = Instant.now(clock);
        int logs = logRepository.deleteByOccurredAtBefore(now.atZone(java.time.ZoneOffset.UTC).minusYears(LOG_RETENTION_YEARS).toInstant());
        int grants = grantRepository.deleteByStatusInAndUpdatedAtBefore(ENDED_STATUSES, now.atZone(java.time.ZoneOffset.UTC).minusYears(GRANT_RETENTION_YEARS).toInstant());
        Instant outboxThreshold = now.minus(java.time.Duration.ofDays(PUBLISHED_OUTBOX_RETENTION_DAYS));
        int outbox = auditOutboxRepository.deletePublishedBefore(outboxThreshold);
        int notifications = notificationOutboxRepository.deletePublishedBefore(outboxThreshold);
        log.info("サポート閲覧の保存期間削除: 閲覧記録={}件, 依頼・許可={}件, 反映済みの監査 outbox={}件, 配送済みの通知 outbox={}件",
                logs, grants, outbox, notifications);
    }

    /**
     * AccountPurgeService（強匿名化）の supportaccess ドメイン分。
     * <ul>
     *   <li>本人が target の閲覧記録（logs）は<b>消さず</b>、本人・許可との紐付け（target_user_id・grant_id）を外し、
     *       scope_id を外し、パスは route_pattern への置き換え（無い行は許可リスト方式で固定の語以外を {x} に）で伏せて残す
     *       （運営者・時刻・scope_type・route・状態・拒否コードは保存期間 1 年まで残る。「紐付けを断って残す」
     *       退会の二段モデル。マスター決定 2026-12-04）。続けて grants を消す（logs の grant_id を先に UPDATE で外す。
     *       FK のため）。本人宛の監査 outbox は
     *       audit_logs へ反映済みの行だけ消し、<b>未反映の行は本人の userId を外して残す</b>（第2回検分: 未反映まで消すと
     *       代理閲覧の監査が audit_logs に届かないまま失われる。反映後は保存期間の削除が消す）。本人宛・本人に関わる
     *       通知 outbox は消す（本文を持たず、宛先が居ない通知は配送しない）。</li>
     *   <li>保護者としてだけ記録されている行（他人が target の grant の guardian_user_id）は、子の記録を残したまま
     *       保護者の userId を外す（子の閲覧記録まで消さない）。</li>
     *   <li>運営者としての依頼ロック行を消す（grants・logs の operator_user_id は ID 参照のまま残す方針）。</li>
     * </ul>
     */
    public void purgeUser(Long userId) {
        anonymizeLogs(userId);
        auditOutboxRepository.deletePublishedByTargetUserId(userId);
        auditOutboxRepository.anonymizeUnpublishedByTargetUserId(userId);
        notificationOutboxRepository.deleteByUserId(userId);
        grantRepository.deleteByTargetUserId(userId);
        grantRepository.clearGuardianUserId(userId);
        grantRepository.deleteRequestLock(userId);
    }

    /**
     * 本人が target の閲覧記録を、紐付けを断って残す（一括 UPDATE。1 行ずつ読んで保存しないので、保存期間の日次削除と
     * 同じ行を取り合っても StaleStateException にならず、永続化コンテキストも膨らまない）。
     * <ol>
     *   <li>route_pattern がある行: 1 文で target_user_id・grant_id・scope_id を NULL にし、request_path を route_pattern にする。</li>
     *   <li>route_pattern が無い行（DENIED 行など）: 500 件ずつ id と request_path だけ読み、許可リスト方式で伏せた値ごとに
     *       まとめて id 指定の UPDATE（{@link SupportAccessPathRedactor}）。</li>
     * </ol>
     * scope_type は残す（scope_id を外すので、パスで伏せた ID は戻らない）。
     */
    private void anonymizeLogs(Long userId) {
        logRepository.anonymizeRoutedByTargetUserId(userId);
        java.util.Set<String> words = pathWordCatalog.words();
        List<SupportAccessLogRepository.AnonymizationTarget> rows =
                logRepository.findAnonymizationTargetsWithoutRoute(userId, PageRequests.of(0, ANONYMIZE_BATCH_SIZE, ANONYMIZE_BATCH_SIZE));
        while (!rows.isEmpty()) {
            java.util.Map<String, List<java.util.UUID>> idsByPath = new java.util.LinkedHashMap<>();
            for (SupportAccessLogRepository.AnonymizationTarget row : rows) {
                String redacted = SupportAccessPathRedactor.redact(row.getRequestPath(), words);
                idsByPath.computeIfAbsent(redacted, k -> new java.util.ArrayList<>()).add(row.getId());
            }
            int updated = 0;
            for (var entry : idsByPath.entrySet()) {
                updated += logRepository.anonymizeByIds(entry.getValue(), entry.getKey());
            }
            if (updated == 0) {
                // 読んだ行が全て並行して消えた。次の検索で消えた行は返らないが、無限ループを避けて抜ける
                break;
            }
            rows = logRepository.findAnonymizationTargetsWithoutRoute(userId, PageRequests.of(0, ANONYMIZE_BATCH_SIZE, ANONYMIZE_BATCH_SIZE));
        }
    }
}
