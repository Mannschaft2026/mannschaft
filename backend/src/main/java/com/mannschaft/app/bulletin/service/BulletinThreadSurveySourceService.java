package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 掲示板スレッドの<b>実在</b>と、「アンケートの専用スレッド」なら親アンケートの ID を他ドメインへ答える窓口
 * （ドメイン境界の Service 経由の参照。ALIC-1 / CMP-261126-2258 の取りこぼし・CMP-261231-1138）。
 *
 * <p>お知らせ（F02.6）が BULLETIN_THREAD の元公開判定で、スレッドが生きているか、専用スレッドなら親アンケートが
 * 公開済みか（アンケート側の {@code SurveyPublicationStatusService} へ問う）を確かめるために使う。公開済みとみなす
 * アンケートの状態はアンケート側が持つ（掲示板はアンケートのクラスを参照しない）。
 * 論理削除済み・存在しない ID は答えに含めない。</p>
 */
@Service
@RequiredArgsConstructor
public class BulletinThreadSurveySourceService {

    private static final String SURVEY_SOURCE_TYPE = "SURVEY";

    private final BulletinThreadRepository bulletinThreadRepository;

    /**
     * 生きているスレッドの内訳。
     *
     * @param plainThreadIds アンケートの専用スレッドではないスレッドの ID
     * @param surveyParents  アンケートの専用スレッドの {@code スレッド ID → 親アンケート ID}
     *                       （親の ID を持たない専用スレッドはどちらにも含めない）
     */
    public record LiveThreads(Set<Long> plainThreadIds, Map<Long, Long> surveyParents) {
    }

    /** 指定 ID のうち生きているスレッドを一括で返す（空入力なら照会しない）。 */
    @Transactional(readOnly = true)
    public LiveThreads findLiveThreads(Collection<Long> threadIds) {
        Set<Long> plain = new HashSet<>();
        Map<Long, Long> parents = new HashMap<>();
        if (threadIds != null && !threadIds.isEmpty()) {
            for (Object[] row : bulletinThreadRepository.findLiveSourcesByIdIn(threadIds)) {
                Long threadId = ((Number) row[0]).longValue();
                if (!SURVEY_SOURCE_TYPE.equals(row[1])) {
                    plain.add(threadId);
                } else if (row[2] != null) {
                    parents.put(threadId, ((Number) row[2]).longValue());
                }
            }
        }
        return new LiveThreads(plain, parents);
    }
}
