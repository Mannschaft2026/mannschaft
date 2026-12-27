package com.mannschaft.app.postal.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 日本郵便 KEN_ALL の「郵便番号→地方公共団体コード」マスタ（CMP-261216-1824）。
 *
 * <p>1つの郵便番号が複数の市区町村にまたがる行が実在するため、主キーは {@code (postalCode, cityCode)}。
 * 政令指定都市は区のコード（例 横浜市鶴見区 14101）を持つ。</p>
 *
 * <p>{@code updated_at} は DB の {@code DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP} に任せ、
 * Entity にはマップしない（取り込みの upsert は SQL で行う想定）。</p>
 */
@Entity
@Table(name = "postal_code_regions")
@IdClass(PostalCodeRegionId.class)
@Getter
@Builder
@AllArgsConstructor
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PostalCodeRegionEntity {

    /** ハイフンなし7桁の郵便番号。 */
    @Id
    @Column(name = "postal_code", length = 7, nullable = false, columnDefinition = "CHAR(7)")
    private String postalCode;

    /** JIS X 0402 市区町村コード（5桁。政令市は区のコード）。 */
    @Id
    @Column(name = "city_code", length = 5, nullable = false, columnDefinition = "CHAR(5)")
    private String cityCode;

    /** JIS X 0401 都道府県コード（2桁）。 */
    @Column(name = "prefecture_code", length = 2, nullable = false, columnDefinition = "CHAR(2)")
    private String prefectureCode;
}
