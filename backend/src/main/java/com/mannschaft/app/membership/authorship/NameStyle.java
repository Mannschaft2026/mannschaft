package com.mannschaft.app.membership.authorship;

/**
 * 在籍している著者の名前の種類（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>各面は現状の名前の種類を維持する（第1弾ではアンケートのみ {@link #FULL_NAME}）。</p>
 */
public enum NameStyle {

    /** 表示名（users.display_name）。 */
    DISPLAY_NAME,

    /** 実名（「姓 名」。NameResolverService#resolveUserFullNames と同じ形）。 */
    FULL_NAME
}
