package com.mannschaft.app.joinrequest.dto;

import com.mannschaft.app.joinrequest.entity.JoinRequestStatus;

import java.time.Instant;
import java.util.UUID;

/**
 * 申請者本人の参加申請一覧（全スコープ横断）の1行（CMP-260910-1118）。
 *
 * <p>マイページ「自分の参加申請」で、どこに申請したかと各申請の状態を追えるよう、
 * スコープ名と遷移用の slug を付けて返す。スコープが論理削除済みで名前を引けない場合、
 * {@code scopeName} / {@code scopeSlug} は {@code null}（申請行そのものは落とさない）。</p>
 *
 * <p>スキーマ名は村の参加申請の {@code JoinRequestResponse} と衝突しない名前にしている
 * （同名だと springdoc の出力で後勝ちに上書きされ、FE の生成型が実体と食い違うため）。</p>
 */
public record MyJoinRequestSummaryResponse(
        UUID id,
        /** "TEAM" / "ORGANIZATION"。 */
        String scopeType,
        Long scopeId,
        /** スコープの名前。論理削除済みなら null。 */
        String scopeName,
        /** スコープ詳細ページへの遷移用 slug。論理削除済みなら null。 */
        String scopeSlug,
        JoinRequestStatus status,
        Instant createdAt,
        Instant reviewedAt,
        Instant withdrawnAt
) {
}
