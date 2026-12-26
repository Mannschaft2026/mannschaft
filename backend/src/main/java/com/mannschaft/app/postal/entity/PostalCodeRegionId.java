package com.mannschaft.app.postal.entity;

import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;

/**
 * {@link PostalCodeRegionEntity} の複合主キー {@code (postalCode, cityCode)}（CMP-261216-1824）。
 *
 * <p>マスタ表のため UUIDv7 ではなく自然キーを使う（CLAUDE.md 原則 6 のマスタ例外条項）。</p>
 */
@Getter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class PostalCodeRegionId implements Serializable {

    private static final long serialVersionUID = 1L;

    private String postalCode;
    private String cityCode;
}
