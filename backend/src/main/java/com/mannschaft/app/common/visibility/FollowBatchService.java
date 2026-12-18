package com.mannschaft.app.common.visibility;

import java.util.Collection;
import java.util.Set;

/**
 * F00 共通可視性基盤の {@link StandardVisibility#FOLLOWERS_ONLY} 評価用 SPI。
 *
 * <p>{@link AbstractContentVisibilityResolver} は本 IF を任意依存として受け取り、
 * 機能側 visibility が {@code FOLLOWERS_ONLY} に正規化された個人記事に対して
 * 「閲覧者がその作者の FOLLOWERS_ONLY を読めるか」を一括で判定する
 * （CMP-261008-1704 軍議案 §2.2。D-3T の読取側認可境界 {@code AUTHORIZATION_BOUNDARIES} の 3 件目）。</p>
 *
 * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §4.6 / §19.1。</p>
 *
 * <p>実装は {@code com.mannschaft.app.social.visibility.FollowReadabilityQueryImpl}（唯一の具象実装）。
 * 実装には {@code @Transactional} を付けず、呼出元の取引の中で各ドメインの readOnly な公開 Service を経由して読む。</p>
 */
public interface FollowBatchService {

    /**
     * 単一の {@code viewerUserId} が {@code authorUserId} の FOLLOWERS_ONLY を読めるか判定する。
     *
     * <p>CMP-261008-1704 で一括版 {@link #findReadableAuthorIds(Long, Collection)} が正本になった。
     * 残す場合は一括版へ委譲すること（判定条件を二重に持たない）。{@code null} を含む場合は {@code false}。</p>
     *
     * @param viewerUserId 閲覧者 user_id
     * @param authorUserId 作成者 user_id
     * @return 読めるなら {@code true}
     */
    boolean isFollower(Long viewerUserId, Long authorUserId);

    /**
     * viewer が FOLLOWERS_ONLY を読める作者だけを返す。次の条件をすべて満たす作者が対象:
     * <ul>
     *   <li>viewer→author の USER→USER フォロー行がある</li>
     *   <li>どちら向きにも user_blocks の行が無い</li>
     *   <li>viewer と author の両端が「有効」である: users 行があり、{@code status = ACTIVE} かつ
     *       {@code deleted_at IS NULL}（軍議案 §1.3 の一本化した定義。退会申請中・物理削除済み・FROZEN・ARCHIVED・
     *       DECEASED・RELOCATED・承認待ちはすべて除く）</li>
     * </ul>
     *
     * <p>viewer が {@code null}、または作者の集合が空なら、照会せずに空集合を返す。{@code null} の作者は無視し、
     * 他の作者の判定に影響させない。作者は重複を除いてから照会する。照会はフォロー・ブロック・有効ユーザーの
     * 各 1 本までとする。照会が失敗したら例外を伝播させる（握りつぶして空集合にしない）。</p>
     *
     * @param viewerUserId  閲覧者 user_id（{@code null} 可）
     * @param authorUserIds 作者 user_id の集合（{@code null} 要素可）
     * @return 読める作者 user_id の集合（{@code null} は返さない）
     */
    Set<Long> findReadableAuthorIds(Long viewerUserId, Collection<Long> authorUserIds);
}
