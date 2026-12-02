package com.mannschaft.app.committee.dto;

import com.mannschaft.app.committee.entity.CommitteeRole;

/**
 * 委員会を閲覧する人に見せる範囲。
 *
 * <p>判定は {@link #resolve(boolean, CommitteeRole)} の 1 か所に集約し、詳細（{@code CommitteeService}）と
 * 一覧（{@code CommitteeController}）で共有する。</p>
 */
public enum CommitteeViewLevel {

    /** 全項目表示（現役委員で親組織に在籍、または組織 ADMIN / DEPUTY_ADMIN）。 */
    FULL,

    /** 縮小表示（上記以外の組織メンバー。名前と、委員会が開示を選んだ項目だけ）。 */
    LIMITED;

    /**
     * 閲覧段階を決める。組織 ADMIN / DEPUTY_ADMIN、または現役委員は全項目、それ以外は縮小表示。
     *
     * <p>呼び出し側が、組織への在籍（ADMIN 以外）を確認済みであること。退会済み委員は現役でないため
     * {@code activeRole = null} で渡す（非委員と同じ縮小表示になる）。</p>
     *
     * @param isAdmin    組織 ADMIN / DEPUTY_ADMIN か
     * @param activeRole 現役委員としてのロール。現役委員でなければ null
     */
    public static CommitteeViewLevel resolve(boolean isAdmin, CommitteeRole activeRole) {
        return isAdmin || activeRole != null ? FULL : LIMITED;
    }
}
