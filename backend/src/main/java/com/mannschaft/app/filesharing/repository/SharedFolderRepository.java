package com.mannschaft.app.filesharing.repository;

import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 共有フォルダリポジトリ。
 */
public interface SharedFolderRepository extends JpaRepository<SharedFolderEntity, Long> {

    /**
     * チームのルートフォルダ一覧を取得する。
     */
    List<SharedFolderEntity> findByTeamIdAndParentIdIsNullOrderByNameAsc(Long teamId);

    /**
     * 組織のルートフォルダ一覧を取得する。
     */
    List<SharedFolderEntity> findByOrganizationIdAndParentIdIsNullOrderByNameAsc(Long organizationId);

    /**
     * ユーザーのルートフォルダ一覧を取得する。
     */
    List<SharedFolderEntity> findByUserIdAndScopeTypeAndParentIdIsNullOrderByNameAsc(Long userId, FileScopeType scopeType);

    /**
     * 子フォルダ一覧を取得する。
     */
    List<SharedFolderEntity> findByParentIdOrderByNameAsc(Long parentId);

    /**
     * F08.7.1: スコープ種別と scope_ref_id（大会 ID / ディビジョン ID）でルートフォルダ一覧を取得する。
     */
    List<SharedFolderEntity> findByScopeTypeAndScopeRefIdAndParentIdIsNullOrderByNameAsc(
            FileScopeType scopeType, Long scopeRefId);

    /**
     * F08.7.1: スコープ種別・scope_ref_id・名前でフォルダを取得する（自動付帯の冪等チェック用）。
     */
    Optional<SharedFolderEntity> findByScopeTypeAndScopeRefIdAndParentIdIsNullAndName(
            FileScopeType scopeType, Long scopeRefId, String name);

    /**
     * 同一親配下の同名フォルダが存在するか確認する。
     */
    boolean existsByParentIdAndName(Long parentId, String name);

    /**
     * チームのルート直下に同名フォルダが存在するか確認する（CMP-261224-1829）。
     *
     * <p>ルート直下の同名判定は作成先スコープの中だけで行う。{@code existsByParentIdAndName(null, name)} は
     * 全スコープのルートを横断するため使わない。引数に null を渡さないこと（Spring Data が {@code IS NULL} にする）。
     * 呼び出しは {@code SharedFolderNameValidator} に集約する。</p>
     */
    boolean existsByScopeTypeAndTeamIdAndParentIdIsNullAndName(FileScopeType scopeType, Long teamId, String name);

    /**
     * 組織のルート直下に同名フォルダが存在するか確認する（CMP-261224-1829）。
     *
     * <p>主催大会のフォルダ（organization_id に主催組織を持つ）と混ざらないよう、{@code scope_type} と
     * {@code scope_ref_id IS NULL} で組織自身のフォルダに限る。</p>
     */
    boolean existsByScopeTypeAndOrganizationIdAndScopeRefIdIsNullAndParentIdIsNullAndName(
            FileScopeType scopeType, Long organizationId, String name);

    /**
     * 個人のルート直下に同名フォルダが存在するか確認する（CMP-261224-1829）。
     */
    boolean existsByScopeTypeAndUserIdAndParentIdIsNullAndName(FileScopeType scopeType, Long userId, String name);

    /**
     * 大会／ディビジョンのルート直下に同名フォルダが存在するか確認する（CMP-261224-1829）。
     *
     * <p>{@code idx_shared_folders_tournament(organization_id, scope_type, scope_ref_id, parent_id, name)} に乗る。</p>
     */
    boolean existsByScopeTypeAndOrganizationIdAndScopeRefIdAndParentIdIsNullAndName(
            FileScopeType scopeType, Long organizationId, Long scopeRefId, String name);

    /**
     * チームIDとフォルダIDで取得する。
     */
    Optional<SharedFolderEntity> findByIdAndTeamId(Long id, Long teamId);

    /**
     * 組織IDとフォルダIDで取得する。
     */
    Optional<SharedFolderEntity> findByIdAndOrganizationId(Long id, Long organizationId);

    /**
     * フォルダ行を共有ロック（{@code FOR SHARE}）で読む（CMP-261217-0206 S-6）。
     *
     * <p>ファイル作成・版の追加・ファイル削除が、契約行（容量）より先に親のフォルダ行を取るための入口。ロックを掛けた読み取りは
     * 最新のコミット済みの行を見るので、論理削除済みのフォルダは {@code @SQLRestriction} で空になる（呼び出し側で
     * {@code FOLDER_NOT_FOUND}）。フォルダ削除（排他ロック）とは待ち合い、循環待ちを作らない。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT f FROM SharedFolderEntity f WHERE f.id = :id")
    Optional<SharedFolderEntity> findByIdForShare(@Param("id") Long id);

    /**
     * 部分木のフォルダ行を id の昇順で排他ロック（{@code FOR UPDATE}）する（CMP-261217-0206 S-6 フォルダ削除）。
     *
     * <p>ファイルの論理削除や容量の減算より前に取り、ロック順序を「親コンテンツの行 → 契約行」にそろえる。id 昇順で取るので、
     * フォルダ削除どうしでも循環待ちを作らない。論理削除済みのフォルダは含まない。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM SharedFolderEntity f WHERE f.id IN :ids ORDER BY f.id ASC")
    List<SharedFolderEntity> findAllByIdInForUpdateOrderByIdAsc(@Param("ids") Collection<Long> ids);
}
