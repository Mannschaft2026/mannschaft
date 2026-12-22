package com.mannschaft.app.supporter.service;

import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.supporter.SupporterApplicationStatus;
import com.mannschaft.app.supporter.dto.SupporterApplicationResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * サポーター申請一覧の入口（{@code GET /{teams|organizations}/{slug}/supporter-applications}。CMP-261010-1127 AC-22）。
 *
 * <p>申請のページ（supporter ドメイン）に、申請者の氏名・アイコン（auth ドメイン）をページ分まとめて 1 本で合成する
 * （件数に比例した問い合わせをしない）。</p>
 *
 * <h2>トランザクションを持たない理由</h2>
 * <p>supporter と auth をまたいで組み立てるため、本クラスは {@code @Transactional} を付けず、{@link SupporterService} と
 * {@link UserService} がそれぞれのトランザクションで順に読む（CLAUDE.md 原則 5・D-3T。{@code OrganizationDetailFacade}
 * と同じ形）。他ドメインの Repository・Entity には触れない（D-1・D-5）。</p>
 */
@Service
@RequiredArgsConstructor
public class SupporterApplicationListFacade {

    /** 申請者が見つからない（退会済みなど）ときの氏名（従来の表示と同じ）。 */
    private static final String UNKNOWN_NAME = "不明";

    private final SupporterService supporterService;
    private final UserService userService;

    /**
     * サポーター申請一覧を取得する（認可は呼び出し側の Controller が先に行う）。
     *
     * @param scopeType TEAM または ORGANIZATION
     * @param scopeId   チームID または 組織ID
     * @param status    絞り込む状態（null なら全状態）
     * @param pageable  ページングパラメータ（ページ番号と件数だけを使う。並びは created_at DESC, id DESC 固定）
     */
    public PagedResponse<SupporterApplicationResponse> getApplications(
            String scopeType, Long scopeId, SupporterApplicationStatus status, Pageable pageable) {
        Page<SupporterService.ApplicationPageItem> page = supporterService.findApplicationPage(scopeType, scopeId, status, pageable);
        List<Long> userIds = page.getContent().stream().map(SupporterService.ApplicationPageItem::userId).distinct().toList();
        Map<Long, UserService.FullNameAndAvatarUrl> users = userService.getFullNamesAndAvatarUrls(userIds);

        List<SupporterApplicationResponse> data = page.getContent().stream()
                .map(app -> {
                    UserService.FullNameAndAvatarUrl user = users.get(app.userId());
                    return new SupporterApplicationResponse(
                            app.id(),
                            app.userId(),
                            user != null ? user.fullName() : UNKNOWN_NAME,
                            user != null ? user.avatarUrl() : null,
                            app.message(),
                            app.status(),
                            app.createdAt());
                })
                .toList();

        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                page.getTotalElements(), page.getNumber(), page.getSize(), page.getTotalPages());
        return PagedResponse.of(data, meta);
    }
}
