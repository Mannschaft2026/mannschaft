package com.mannschaft.app.signage.repository;

import com.mannschaft.app.signage.entity.SignageAccessTokenEntity;
import com.mannschaft.app.signage.websocket.SignageSocketAccess;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * デジタルサイネージ アクセストークンリポジトリ。
 */
public interface SignageAccessTokenRepository extends JpaRepository<SignageAccessTokenEntity, Long> {

    /**
     * トークンのハッシュでアクティブなトークンを取得する。
     */
    Optional<SignageAccessTokenEntity> findByTokenHashAndIsActiveTrue(String tokenHash);

    /**
     * 画面IDに紐づくトークン一覧を取得する。
     */
    List<SignageAccessTokenEntity> findByScreenId(Long screenId);

    /**
     * チームの全画面（論理削除済みの画面を含む）の有効なトークンを一括で無効化する（CMP-261124-0159・非公開化フロー）。
     * 期限なしのトークンも対象。UPDATE 1 本で、画面数・トークン数に比例しない。
     *
     * @param teamId チーム ID
     * @return 無効化した件数
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    // 画面の Entity は論理削除済みを JPQL から隠す（@SQLRestriction）ため、削除済み画面のトークンも確実に止めるよう
    // ネイティブ SQL で書く。
    @Query(value = """
            UPDATE signage_access_tokens SET is_active = FALSE, updated_at = CURRENT_TIMESTAMP
            WHERE is_active = TRUE
              AND screen_id IN (
                  SELECT s.id FROM signage_screens s
                  WHERE s.scope_type = 'TEAM' AND s.scope_id = :teamId)
            """, nativeQuery = true)
    int deactivateActiveTokensByTeam(@Param("teamId") Long teamId);

    /**
     * CONNECT用。端末トークンのハッシュと画面状態を同時に照合する。
     *
     * <p>CMP-261124-0159: 画面の所属チームが非公開チーム（{@code MEMBERS_AND_ABOVE}）なら資格なしとする
     * （F00 §20.5.3 サイネージ行）。{@code TeamEntity} は {@code @SQLRestriction} で論理削除済みの行を隠し、非公開チームの
     * 論理削除で資格が復活するため、{@code teams} を直接引く SQL 断片（Hibernate の {@code sql()} 関数）で
     * 削除状態を問わず公開範囲だけで判定する（{@code MembersOnlyTeamQuery} と同じ意味）。</p>
     */
    @Query("""
            select new com.mannschaft.app.signage.websocket.SignageSocketAccess(
                t.id, t.screenId, t.expiredAt, t.allowedIps)
            from SignageAccessTokenEntity t join SignageScreenEntity s on s.id = t.screenId
            where t.tokenHash = :tokenHash and t.isActive = true and s.isActive = true and s.deletedAt is null
                and (s.scopeType <> 'TEAM' or cast(sql('(SELECT COUNT(*) FROM teams mt WHERE mt.id = ? AND mt.visibility = ''MEMBERS_AND_ABOVE'')', s.scopeId) as integer) = 0)
            """)
    Optional<SignageSocketAccess> findSocketAccessByTokenHash(@Param("tokenHash") String tokenHash);

    /** SUBSCRIBE/配送用。保存済みIDを使い、tokenと画面の有効状態・所属チームの公開範囲を1queryで読み直す。 */
    @Query("""
            select new com.mannschaft.app.signage.websocket.SignageSocketAccess(
                t.id, t.screenId, t.expiredAt, t.allowedIps)
            from SignageAccessTokenEntity t join SignageScreenEntity s on s.id = t.screenId
            where t.id = :tokenId and t.screenId = :screenId
                and t.isActive = true and s.isActive = true and s.deletedAt is null
                and (s.scopeType <> 'TEAM' or cast(sql('(SELECT COUNT(*) FROM teams mt WHERE mt.id = ? AND mt.visibility = ''MEMBERS_AND_ABOVE'')', s.scopeId) as integer) = 0)
            """)
    Optional<SignageSocketAccess> findSocketAccessById(@Param("tokenId") Long tokenId, @Param("screenId") Long screenId);
}
