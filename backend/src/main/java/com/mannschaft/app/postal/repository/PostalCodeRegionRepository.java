package com.mannschaft.app.postal.repository;

import com.mannschaft.app.postal.entity.PostalCodeRegionEntity;
import com.mannschaft.app.postal.entity.PostalCodeRegionId;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

/**
 * {@code postal_code_regions} マスタのリポジトリ（CMP-261216-1824）。
 *
 * <p>マスタ例外として {@code organization_id} を持たないため素の {@link JpaRepository} を継承する。</p>
 */
@Repository
public interface PostalCodeRegionRepository extends JpaRepository<PostalCodeRegionEntity, PostalCodeRegionId> {

    /** 郵便番号（ハイフンなし7桁）に該当する全行（複数市区町村にまたがる番号は複数行）。 */
    List<PostalCodeRegionEntity> findByPostalCode(String postalCode);

    /** 複数の郵便番号をまとめて引く（バックフィルでの一括参照用。N に比例する問い合わせを避ける）。 */
    List<PostalCodeRegionEntity> findByPostalCodeIn(Collection<String> postalCodes);
}
