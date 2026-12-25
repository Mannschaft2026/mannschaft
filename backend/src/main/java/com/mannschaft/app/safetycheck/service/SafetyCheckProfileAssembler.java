package com.mannschaft.app.safetycheck.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultItemResponse;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultsResponse;
import com.mannschaft.app.safetycheck.dto.UnrespondedUserResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 結果・未回答者の応答に、利用者の表示名とアバターを一括で付ける（CMP-261226-0027）。
 *
 * <p>照会の回数は人数に比例しない。利用者情報は他ドメインの照会なので、新しい呼び出しは安否確認の
 * {@code @Transactional} の外で行う（番人 D-3T）。結果集計は {@code SafetyCheckController} が Service の結果を
 * 受け取ったあとに通す。未回答者一覧は従来から Service の内側で解決しており、そのままにしている。</p>
 */
@Component
@RequiredArgsConstructor
public class SafetyCheckProfileAssembler {

    private final NameResolverService nameResolverService;

    /** 回答者の表示名・アバターを付けた結果を返す（件数・並び順は変えない）。 */
    public SafetyCheckResultsResponse withRespondentProfiles(SafetyCheckResultsResponse results) {
        List<Long> userIds = results.getResponses().stream().map(SafetyCheckResultItemResponse::getUserId).toList();
        Map<Long, String> names = nameResolverService.resolveUserDisplayNames(userIds);
        Map<Long, String> avatars = nameResolverService.resolveUserAvatarUrls(userIds);
        return results.withResponses(results.getResponses().stream()
                .map(item -> item.withProfile(names.getOrDefault(item.getUserId(), ""), avatars.get(item.getUserId())))
                .toList());
    }

    /** 未回答者の ID を、並び順を保って表示名・アバター付きの応答にする。 */
    public List<UnrespondedUserResponse> toUnrespondedUsers(Collection<Long> userIds) {
        Map<Long, String> names = nameResolverService.resolveUserDisplayNames(userIds);
        Map<Long, String> avatars = nameResolverService.resolveUserAvatarUrls(userIds);
        return userIds.stream()
                .map(userId -> new UnrespondedUserResponse(userId, names.getOrDefault(userId, ""), avatars.get(userId)))
                .toList();
    }
}
