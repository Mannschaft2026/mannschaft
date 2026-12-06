package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 掲示板スレッドが「アンケートの専用スレッド」なら親アンケートの ID を他ドメインへ答える窓口
 * （ドメイン境界の Service 経由の参照。ALIC-1 / CMP-261126-2258 の取りこぼし）。
 *
 * <p>お知らせ（F02.6）が BULLETIN_THREAD の元公開判定で、専用スレッドの親アンケートが公開済みかを
 * アンケート側の {@code SurveyPublicationStatusService} へ問うために使う。公開済みとみなす状態はアンケート側が持ち、
 * 本クラスはスレッドと親アンケートの対応だけを返す（掲示板はアンケートのクラスを参照しない）。
 * アンケートと無関係のスレッド・論理削除済み・存在しない ID は対応に含めない。</p>
 */
@Service
@RequiredArgsConstructor
public class BulletinThreadSurveySourceService {

    private final BulletinThreadRepository bulletinThreadRepository;

    /** アンケートの専用スレッドなら親アンケート ID、そうでなければ空（ID が null なら照会しない）。 */
    @Transactional(readOnly = true)
    public Optional<Long> findParentSurveyId(Long threadId) {
        if (threadId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(findParentSurveyIds(List.of(threadId)).get(threadId));
    }

    /** 指定スレッドのうちアンケートの専用スレッドの {@code スレッド ID → 親アンケート ID}（一括。空入力なら照会しない）。 */
    @Transactional(readOnly = true)
    public Map<Long, Long> findParentSurveyIds(Collection<Long> threadIds) {
        if (threadIds == null || threadIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> parents = new HashMap<>();
        for (Object[] row : bulletinThreadRepository.findSurveySourceIdsByIdIn(threadIds)) {
            parents.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
        }
        return parents;
    }
}
