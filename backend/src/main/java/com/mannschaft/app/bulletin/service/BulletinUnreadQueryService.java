package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.repository.BulletinReadStatusRepository;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 掲示板の既読・未読の一括照会サービス（CMP-261103-1225 / #4270 の N+1 解消用・read-only）。
 *
 * <p>ダッシュボードがスレッドごとに {@code existsByThreadIdAndUserId} を呼んでいた箇所
 * （スレッド数比例の SQL）を、まとめて 1 クエリで引けるようにする。他ドメインから bulletin の
 * Repository を直接参照しない（番人 D-5）ため本 Service を経由させ、シグネチャには ID と数値だけを出す
 * （番人 D-1 API 境界）。入力が空なら SQL を発行しない。</p>
 *
 * <p>CMP-261126-2258: ダッシュボードが掲示板の一覧・未読集計の対象スレッドを引く照会もここに置く
 * （{@link #findVisibleThreadIds} / {@link #findVisibleRecentThreads}）。親アンケートが他人の下書きのスレッドは
 * 作成者と管理権限者以外から除く（{@link BulletinSurveyDraftGate}）。dashboard から bulletin の Repository と
 * 下書きの判定を直接扱わないため（番人 D-5）。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BulletinUnreadQueryService {

    private final BulletinThreadRepository threadRepository;
    private final BulletinReadStatusRepository readStatusRepository;

    /** 親アンケートが下書きのスレッドを管理権限者には見せるための権限照会（共通の門経由。CMP-261126-2258）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * ダッシュボード表示用のスレッド要約（Entity を公開しない。番人 D-1 API 境界）。
     *
     * @param id        スレッド ID
     * @param title     タイトル
     * @param updatedAt 更新の瞬間（Entity の壁時計を {@code SERVER_ZONE} で解釈した {@link Instant}。
     *                  API 応答へ出すときは {@code LocalDateTime.ofInstant(updatedAt, SERVER_ZONE)} で戻し、従来と同じ出力にする）
     */
    public record ThreadSummary(Long id, String title, Instant updatedAt) {
    }

    /**
     * 指定スレッド群のうち、指定ユーザーが既読のスレッド ID を返す。
     *
     * @param threadIds スレッド ID 群
     * @param userId    ユーザー ID
     * @return 既読スレッド ID の集合（入力が空なら空集合）
     */
    public Set<Long> findReadThreadIds(Collection<Long> threadIds, Long userId) {
        if (threadIds == null || threadIds.isEmpty()) {
            return new HashSet<>();
        }
        return new HashSet<>(readStatusRepository.findReadThreadIds(threadIds, userId));
    }

    /**
     * 同一スコープ種別の複数スコープについて、スコープごとの先頭 {@code perScopeLimit} 件
     * （ピン留め優先 → 更新日時降順）のうち未読のスレッド数を返す。
     *
     * <p>スコープごとに {@code findByScopeTypeAndScopeIdOrderByIsPinnedDescUpdatedAtDesc} で先頭 N 件を取り、
     * 各スレッドを既読判定していた旧実装と同じ件数を 1 クエリで返す。</p>
     *
     * @param scopeType     スコープ種別
     * @param scopeIds      スコープ ID 群（空なら 0）
     * @param perScopeLimit スコープごとの走査上限
     * @param userId        ユーザー ID
     * @return 未読スレッド数
     */
    public long countUnreadInTopThreadsPerScope(ScopeType scopeType, Collection<Long> scopeIds,
                                                int perScopeLimit, Long userId) {
        // CMP-261124-0159（AC-0159-23）: 親チーム上限を越えるチームは件数バッジに含めない
        Collection<Long> readableScopeIds = excludeBeyondTeamContentCap(scopeType, scopeIds, userId);
        if (readableScopeIds.isEmpty()) {
            return 0L;
        }
        return threadRepository.countUnreadInTopThreadsPerScope(scopeType.name(), readableScopeIds, perScopeLimit,
                userId, BulletinSurveyDraftGate.manageScopeIds(scopeContentAccessGate, userId, scopeType,
                        readableScopeIds));
    }

    /**
     * 同一スコープ種別の複数スコープについて、閲覧者に見えるスレッドの ID を返す（ダッシュボードの未読集計用）。
     *
     * <p>親アンケートが他人の下書きのスレッドは、作成者と管理権限者以外から除く（CMP-261126-2258）。
     * 管理権限は候補スコープ群に対して一括で 1 回だけ解決する。</p>
     *
     * @param scopeType    スコープ種別
     * @param scopeIds     スコープ ID 群（空なら空リスト・SQL 非発行）
     * @param viewerUserId 閲覧者ユーザー ID
     * @return スレッド ID のリスト
     */
    public List<Long> findVisibleThreadIds(ScopeType scopeType, Collection<Long> scopeIds, Long viewerUserId) {
        // CMP-261124-0159（AC-0159-23）: 親チーム上限を越えるチームのスレッドは未読集計に含めない
        Collection<Long> readableScopeIds = excludeBeyondTeamContentCap(scopeType, scopeIds, viewerUserId);
        if (readableScopeIds.isEmpty()) {
            return List.of();
        }
        return threadRepository.findVisibleIdsByScopeTypeAndScopeIdIn(scopeType, readableScopeIds,
                BulletinSurveyDraftGate.viewerParam(viewerUserId),
                BulletinSurveyDraftGate.manageScopeIds(scopeContentAccessGate, viewerUserId, scopeType,
                        readableScopeIds));
    }

    /**
     * 指定スコープの、閲覧者に見えるスレッドの先頭 {@code limit} 件（ピン留め優先 → 更新日時降順）を要約で返す
     * （ダッシュボードの直近スレッド一覧・未読集計用）。
     *
     * <p>親アンケートが他人の下書きのスレッドは、作成者と管理権限者以外から除く（CMP-261126-2258）。</p>
     *
     * @param scopeType    スコープ種別
     * @param scopeId      スコープ ID
     * @param viewerUserId 閲覧者ユーザー ID
     * @param limit        取得件数の上限
     * @return スレッド要約のリスト（クエリ順）
     */
    public List<ThreadSummary> findVisibleRecentThreads(ScopeType scopeType, Long scopeId, Long viewerUserId,
                                                        int limit) {
        return threadRepository.findVisibleByScope(scopeType, scopeId,
                        BulletinSurveyDraftGate.viewerParam(viewerUserId),
                        BulletinSurveyDraftGate.manageScopeIdsOf(scopeContentAccessGate, viewerUserId, scopeType,
                                scopeId),
                        PageRequest.of(0, limit))
                .getContent().stream()
                .map(thread -> new ThreadSummary(thread.getId(), thread.getTitle(),
                        thread.getUpdatedAt() == null ? null
                                : thread.getUpdatedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()))
                .toList();
    }

    /**
     * 複数チームを横断する未読集計（ダッシュボードの件数バッジ）から、親チーム上限を越えるチームを除く
     * （CMP-261124-0159・AC-0159-23）。チーム ID をまとめて共通の門で 1 回だけ判定する（スコープ数に比例しない）。
     * TEAM 以外・公開側のチームは除かない（挙動不変）。
     */
    private Collection<Long> excludeBeyondTeamContentCap(ScopeType scopeType, Collection<Long> scopeIds, Long userId) {
        if (scopeIds == null || scopeIds.isEmpty()) {
            return List.of();
        }
        if (scopeType != ScopeType.TEAM) {
            return scopeIds;
        }
        Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCap(userId, scopeIds);
        if (beyond.isEmpty()) {
            return scopeIds;
        }
        return scopeIds.stream().filter(scopeId -> !beyond.contains(scopeId)).toList();
    }
}
