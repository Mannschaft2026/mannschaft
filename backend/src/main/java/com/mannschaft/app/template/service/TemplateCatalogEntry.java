package com.mannschaft.app.template.service;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * テンプレート一覧のキャッシュ値（キャッシュ名 {@code templates}。陣 A4-7 T1）。
 *
 * <p>応答 {@code TemplateSummaryResponse} の {@code moduleCount} は、閉鎖中は範囲外を除いた件数になる。キャッシュの中では開閉を
 * 読まないため、件数ではなく構成モジュールの slug をキャッシュに持ち、{@link ModuleScopeView#templates} が表示版に従って数える。
 * Valkey から復元できるよう、{@code moduleSlugs} は可変の {@code ArrayList} で渡すこと（issue #2544）。</p>
 */
@Getter
@RequiredArgsConstructor
public class TemplateCatalogEntry {

    private final Long id;
    private final String name;
    private final String slug;
    private final String category;
    /** 構成モジュールの slug（構成の行の順。モジュール定義が無い行は含めない）。 */
    private final List<String> moduleSlugs;
}
