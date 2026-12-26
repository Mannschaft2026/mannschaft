package com.mannschaft.app.publicview.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import com.mannschaft.app.publicview.dto.PublicPostCommentResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 公開コメント一覧の応答を組み立てる（CMP-261218-1621）。
 *
 * <p><b>作者の生 ID を返さない</b>: 応答には作者 ID を載せず、閲覧者が「有効な投稿者本人」かどうかを
 * サーバで計算した {@code mine} だけを返す（F19.1 §6.3 の公開 DTO 禁則）。有効とは users 行があり
 * {@code deleted_at} が無いこと（凍結等の未退会ユーザーは有効のまま）。退会受付中・パージ済み・ID 0 の作者は
 * 共通の匿名ラベルを表示し {@code mine=false}（本人のトークンで見ても同じ）。</p>
 *
 * <p><b>照会</b>: 表示名と有効判定は auth の窓口 {@link UserStatusLookupService#findDisplayNames} でページ単位に
 * 1 回だけ一括照会する（重複 ID は集約、正の ID が無ければ照会しない）。照会の例外は握りつぶさず伝播し、
 * 部分応答にしない。</p>
 *
 * <p><b>取引の外で呼ぶ</b>: 本クラスは {@code @Transactional} を持たず、Controller から
 * {@code PublicPostCommentService#getComments} の取引が閉じた後に呼ぶ。publicview の取引の中から auth を
 * 呼び足さない（D-3T 番人、CLAUDE.md DB 設計の原則 #5）。</p>
 */
@Component
@RequiredArgsConstructor
public class PublicPostCommentResponseAssembler {

    private final UserStatusLookupService userStatusLookupService;
    private final WithdrawnAuthorLabel withdrawnAuthorLabel;

    /**
     * コメント行のページを公開応答のページへ変換する（ページ情報・順序は保つ）。
     *
     * @param rows         サービスが返したコメント行
     * @param viewerUserId 閲覧者のユーザー ID（未ログインは null）
     * @return 作者 ID を含まない公開応答のページ
     */
    public Page<PublicPostCommentResponse> toResponses(Page<PublicPostCommentRow> rows, Long viewerUserId) {
        Set<Long> authorIds = rows.getContent().stream()
                .map(PublicPostCommentRow::authorId)
                .filter(id -> id != null && id > 0)
                .collect(Collectors.toSet());
        Map<Long, String> activeAuthorNames = authorIds.isEmpty()
                ? Map.of()
                : userStatusLookupService.findDisplayNames(authorIds);
        return rows.map(row -> {
            Long authorId = row.authorId();
            String activeName = authorId == null ? null : activeAuthorNames.get(authorId);
            boolean mine = activeName != null && viewerUserId != null && Objects.equals(viewerUserId, authorId);
            return new PublicPostCommentResponse(
                    row.commentId(),
                    activeName != null ? activeName : withdrawnAuthorLabel.get(),
                    row.content(),
                    row.createdAt(),
                    mine);
        });
    }
}
