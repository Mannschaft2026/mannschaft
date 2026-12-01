package com.mannschaft.app.signage.repository;

import com.mannschaft.app.signage.entity.SignageAccessTokenEntity;
import com.mannschaft.app.signage.websocket.SignageSocketAccess;
import org.springframework.data.jpa.repository.JpaRepository;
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

    /** CONNECT用。端末トークンのハッシュと画面状態を同時に照合する。 */
    @Query("""
            select new com.mannschaft.app.signage.websocket.SignageSocketAccess(
                t.id, t.screenId, t.expiredAt, t.allowedIps)
            from SignageAccessTokenEntity t join SignageScreenEntity s on s.id = t.screenId
            where t.tokenHash = :tokenHash and t.isActive = true and s.isActive = true and s.deletedAt is null
            """)
    Optional<SignageSocketAccess> findSocketAccessByTokenHash(@Param("tokenHash") String tokenHash);

    /** SUBSCRIBE/配送用。保存済みIDを使い、tokenと画面の有効状態を1queryで読み直す。 */
    @Query("""
            select new com.mannschaft.app.signage.websocket.SignageSocketAccess(
                t.id, t.screenId, t.expiredAt, t.allowedIps)
            from SignageAccessTokenEntity t join SignageScreenEntity s on s.id = t.screenId
            where t.id = :tokenId and t.screenId = :screenId
                and t.isActive = true and s.isActive = true and s.deletedAt is null
            """)
    Optional<SignageSocketAccess> findSocketAccessById(@Param("tokenId") Long tokenId, @Param("screenId") Long screenId);
}
