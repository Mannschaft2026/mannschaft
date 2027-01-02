package com.mannschaft.app.contact.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.contact.repository.ContactRequestRepository;
import com.mannschaft.app.dashboard.service.ContactFolderRegistrationQueryService;
import com.mannschaft.app.user.service.UserBlockQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 連絡先の関係がある相手を判定する読み取り専用の窓口（CMP-261231-2005）。
 * 連絡先への登録と、氏名・ハンドル・アイコンを伴う連絡先の表示は、この判定を通った相手に限る。
 *
 * <p>{@code me} から見て {@code x} に関係があるのは、次をすべて満たすとき。</p>
 * <ul>
 *   <li>{@code x} が {@code null} でも {@code me} 自身でもなく、実在する（論理削除された利用者は不在扱い）。</li>
 *   <li>ブロックがどちら向きにも無い。</li>
 *   <li>(a) どちら向きかに ACCEPTED の連絡先申請がある、または (b) {@code x} が自分のフォルダに {@code me} を
 *       連絡先として登録している（申請の記録が無い既存の関係）。</li>
 * </ul>
 *
 * <p>所属（同じチーム・組織）や SYSTEM_ADMIN は関係を作らない。</p>
 *
 * <p>複数ドメインを読むので、本クラスに {@code @Transactional} を付けず、{@code @Transactional} の内側からも呼ばない
 * （番人 D-3T）。候補はまとめて渡すこと。SQL の数は候補の件数に比例しない。</p>
 */
@Service
@RequiredArgsConstructor
public class ContactRelationQueryService {

    private final ContactRequestRepository contactRequestRepository;
    private final UserStatusLookupService userStatusLookupService;
    private final UserBlockQueryService userBlockQueryService;
    private final ContactFolderRegistrationQueryService contactFolderRegistrationQueryService;

    /**
     * {@code candidateIds} のうち、{@code me} と連絡先の関係がある利用者の ID を返す。
     *
     * @param me           判定の起点となる利用者
     * @param candidateIds 候補（{@code null} 要素・重複可）
     * @return 関係のある利用者 ID（{@code null} を含まない。{@code contains(null)} は false を返す）
     */
    public Set<Long> findRelatedUserIds(Long me, Collection<Long> candidateIds) {
        Set<Long> candidates = candidateIds.stream()
                .filter(Objects::nonNull)
                .filter(id -> !id.equals(me))
                .collect(Collectors.toCollection(HashSet::new));
        if (candidates.isEmpty()) {
            return new HashSet<>();
        }
        Set<Long> eligible = userStatusLookupService.filterExisting(candidates);
        eligible.removeAll(userBlockQueryService.findBlockedCounterparts(me, eligible));
        if (eligible.isEmpty()) {
            return eligible;
        }
        Set<Long> related = new HashSet<>(contactRequestRepository.findAcceptedCounterpartIds(me, eligible));
        related.addAll(contactFolderRegistrationQueryService.findOwnersRegistering(eligible, me));
        related.retainAll(eligible);
        return related;
    }
}
