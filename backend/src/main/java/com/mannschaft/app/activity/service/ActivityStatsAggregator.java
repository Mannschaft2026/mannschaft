package com.mannschaft.app.activity.service;

import com.mannschaft.app.activity.ActivityErrorCode;
import com.mannschaft.app.activity.ActivityScopeType;
import com.mannschaft.app.activity.repository.ActivityParticipantRepository;
import com.mannschaft.app.activity.repository.ActivityResultRepository;
import com.mannschaft.app.activity.repository.ActivityTemplateRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * 活動統計（F06.4 §15.2）の集計問い合わせを、1 つの読み取りトランザクション＝同じスナップショットで実行する。
 *
 * <p>総数・テンプレート別・活動日別・延べ／実人数・上位参加者を別々のトランザクションで読むと、その間に記録が公開・削除された
 * 場合に {@code totalActivities} と {@code byPeriod} の合計が食い違い、平均も別時点の件数と参加数から計算されてしまう。
 * ここでは活動ドメインの表だけを {@code REPEATABLE READ} の読み取り専用トランザクションで読み、全集計を同じ時点の
 * 一貫した読み取りにそろえる。</p>
 *
 * <p>既定期間の「今日」（チームのタイムゾーン）と上位参加者の名前は team / auth ドメインの表を読むため、このトランザクションに
 * 入れない（ドメインをまたぐトランザクション入口を作らない。CLAUDE.md 原則 5・番人 D-3T）。それらは呼び出し側の
 * {@link ActivityStatsService} がトランザクションの外で解決する。</p>
 */
@Component
@RequiredArgsConstructor
public class ActivityStatsAggregator {

    /** F06.4 §15.2 の集計クエリのタイムアウト（秒）。 */
    static final int STATS_TIMEOUT_SECONDS = 3;

    private final ActivityResultRepository resultRepository;
    private final ActivityTemplateRepository templateRepository;
    private final ActivityParticipantRepository participantRepository;

    /**
     * 同じスナップショットで読んだ集計の生の行。
     *
     * @param templateRows    (1) [templateId, templateName, count]
     * @param dateRows        (2) [activityDate, count, participations]
     * @param participantRows (3) [totalParticipations, uniqueParticipants]（0 行のこともある）
     * @param topRows         (4) [userId, participationCount]。上位参加者を読まない場合は null
     */
    public record Snapshot(List<Object[]> templateRows, List<Object[]> dateRows, List<Object[]> participantRows,
                           List<Object[]> topRows) {
    }

    /**
     * テンプレートのスコープ確認と (1)〜(4) の集計を同じ読み取りトランザクションで行う。
     *
     * @param topLimit 上位参加者を読む人数。0 以下なら (4) を実行せず {@code topRows=null}
     */
    // F06.4 §15.2: 集計は 3 秒でタイムアウト（遅い集計が DB 接続を占有し続けないよう、配下の全クエリに効かせる）
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = STATS_TIMEOUT_SECONDS)
    public Snapshot read(ActivityScopeType scopeType, Long scopeId, LocalDate from, LocalDate to, Long templateId,
                         int topLimit) {
        List<Object[]> templateRows;
        if (templateId != null) {
            // 帰属確認とテンプレート別集計を 1 本にまとめる（AC-0159-82: 本数をテンプレート指定の有無で増やさない）。
            // 0 行＝テンプレートが不在・他スコープ（404 ACTIVITY_002）。有効だが対象記録 0 件なら count=0 の行 → 返却からは除く
            List<Object[]> scoped = resultRepository.countStatsForScopedTemplate(scopeType, scopeId, from, to, templateId);
            if (scoped.isEmpty()) {
                throw new BusinessException(ActivityErrorCode.TEMPLATE_NOT_FOUND);
            }
            templateRows = scoped.stream().filter(row -> ((Number) row[2]).longValue() > 0).toList();
        } else {
            templateRows = resultRepository.countStatsByTemplate(scopeType, scopeId, from, to, null);
        }
        List<Object[]> dateRows = resultRepository.countStatsByActivityDate(scopeType, scopeId, from, to, templateId);
        List<Object[]> participantRows = participantRepository.countStatsParticipants(
                scopeType, scopeId, from, to, templateId);
        List<Object[]> topRows = topLimit > 0
                ? participantRepository.findStatsTopParticipants(scopeType, scopeId, from, to, templateId,
                        PageRequests.of(0, topLimit))
                : null;
        return new Snapshot(templateRows, dateRows, participantRows, topRows);
    }

    /** テンプレートがこのスコープのものであること（他スコープは存在しない ID と同一の 404 ACTIVITY_002）。 */
    public void requireTemplateInScope(ActivityScopeType scopeType, Long scopeId, Long templateId) {
        templateRepository.findById(templateId)
                .filter(t -> t.getScopeType() == scopeType && Objects.equals(t.getScopeId(), scopeId))
                .orElseThrow(() -> new BusinessException(ActivityErrorCode.TEMPLATE_NOT_FOUND));
    }
}
