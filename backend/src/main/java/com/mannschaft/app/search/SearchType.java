package com.mannschaft.app.search;

import java.util.EnumSet;
import java.util.Set;

/**
 * F04.6 グローバル検索の検索対象種別（設計書 §3）。
 *
 * <p>API の {@code type} パラメータと応答の {@code type} / {@code typeCounts} のキーに、
 * この列挙子名（大文字）をそのまま使う。未定義値・小文字は 400。</p>
 */
public enum SearchType {
    /** タイムライン投稿。 */
    POST,
    /** チャットメッセージ。 */
    MESSAGE,
    /** 掲示板スレッド。 */
    THREAD,
    /** ブログ記事。 */
    ARTICLE,
    /** ファイル。 */
    FILE,
    /** ユーザー。 */
    USER,
    /** チーム。 */
    TEAM,
    /** 組織。 */
    ORGANIZATION,
    /** 活動記録。 */
    ACTIVITY;

    /**
     * 範囲外の機能の種別（先行リリース 戦役 CMP-261201-2347 陣 A4-7 T14）。FILE は範囲外の filesharing の共有ファイル。
     *
     * <p>範囲外の判定はここ 1 か所に寄せる（Contributor ごとに書かない）。担当 Contributor の所属パッケージが範囲の正本
     * {@code docs/features/early_release/scope-in.txt} の範囲外であることと、この集合が一致することは
     * {@code SearchTypeExtendedScopeTest} が確かめる（範囲外のパッケージに Contributor を足して印を付け忘れると赤）。</p>
     */
    private static final Set<SearchType> EXTENDED_SCOPE = EnumSet.of(FILE);

    /**
     * 範囲外の機能に属する種別か。
     *
     * @return 範囲外なら true
     */
    public boolean isExtendedScope() {
        return EXTENDED_SCOPE.contains(this);
    }

    /**
     * 範囲外の開閉に照らして、この種別を検索の結果・件数・種別一覧・サジェストに出してよいか。
     *
     * @param extendedScopeOpen {@code ExtendedScopeView#current().isOpen()} の値（要求ごとに 1 回評価した開閉）
     * @return 範囲内の種別、または範囲外が開いているなら true
     */
    public boolean isAvailable(boolean extendedScopeOpen) {
        return extendedScopeOpen || !isExtendedScope();
    }
}
