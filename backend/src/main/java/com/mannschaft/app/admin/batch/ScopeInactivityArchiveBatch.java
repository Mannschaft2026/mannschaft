package com.mannschaft.app.admin.batch;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.membership.api.ScopeInactivityArchiveWindow;
import com.mannschaft.app.membership.domain.ScopeType;
import java.time.Clock;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 有限ページを走査し、チームを終えてから組織を処理する月次バッチ。 */
@Slf4j
@Service
public class ScopeInactivityArchiveBatch {
    private static final int PAGE_SIZE = 100;
    private final ScopeInactivityArchiveCandidateReader reader;
    private final ScopeInactivityArchiveWorker worker;
    private final Clock clock;

    public ScopeInactivityArchiveBatch(ScopeInactivityArchiveCandidateReader reader,
            ScopeInactivityArchiveWorker worker, @Qualifier("wallClock") Clock clock) {
        this.reader = reader;
        this.worker = worker;
        this.clock = clock;
    }

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "非活動スコープの月次整理は再開後も同じ条件で検査できる")
    @BatchEndpoint(name = "scope-inactivity-archive-monthly", description = "非活動スコープを月次で整理する")
    @Scheduled(cron = "0 0 3 1 * *", zone = "Asia/Tokyo")
    @SchedulerLock(name = "scope_inactivity_archive_monthly", lockAtMostFor = "PT12H")
    public Integer run() {
        var window = ScopeInactivityArchiveWindow.from(clock);
        return runPhases(reader::upperBound, reader::findAfter,
                (type, id) -> worker.archive(type, id, window.cutoff(), window.businessDate()));
    }

    @FunctionalInterface
    interface UpperBound { long get(ScopeType type); }
    @FunctionalInterface
    interface PageReader { List<Long> get(ScopeType type, long cursor, long upper, int limit); }
    @FunctionalInterface
    interface Candidate { ScopeInactivityArchiveWorker.Outcome apply(ScopeType type, long id); }

    static int runPhases(UpperBound upperBound, PageReader reader, Candidate candidate) {
        Summary teams = process(ScopeType.TEAM, upperBound, reader, candidate);
        if (teams.failed() > 0) {
            throw new IllegalStateException("チームのアーカイブに失敗したため組織処理を中止しました");
        }
        Summary organizations = process(ScopeType.ORGANIZATION, upperBound, reader, candidate);
        if (organizations.failed() > 0) {
            throw new IllegalStateException("組織のアーカイブに失敗しました");
        }
        return teams.archived() + organizations.archived();
    }

    private static Summary process(ScopeType type, UpperBound upperBound, PageReader reader, Candidate candidate) {
        long upper = upperBound.get(type);
        if (upper < 0) throw new IllegalStateException("候補上限が不正です");
        long cursor = 0;
        int total = 0;
        int archived = 0;
        int skipped = 0;
        int failed = 0;
        while (cursor < upper) {
            List<Long> ids = reader.get(type, cursor, upper, PAGE_SIZE);
            if (ids.size() > PAGE_SIZE) throw new IllegalStateException("候補ページが上限を超えています");
            for (Long id : ids) {
                if (id == null || id <= cursor || id > upper) throw new IllegalStateException("候補ページの順序が不正です");
                cursor = id;
                total++;
                try {
                    var outcome = candidate.apply(type, id);
                    if (outcome == ScopeInactivityArchiveWorker.Outcome.ARCHIVED) archived++;
                    else if (outcome == ScopeInactivityArchiveWorker.Outcome.INELIGIBLE) skipped++;
                    else throw new IllegalStateException("処理結果が不正です");
                } catch (RuntimeException e) {
                    failed++;
                    log.error("非活動スコープの処理に失敗: type={}, id={}", type, id, e);
                }
            }
            if (ids.size() < PAGE_SIZE) break;
        }
        log.info("非活動スコープ処理: type={}, total={}, archived={}, skipped={}, failed={}",
                type, total, archived, skipped, failed);
        return new Summary(archived, skipped, failed);
    }

    private record Summary(int archived, int skipped, int failed) { }
}
