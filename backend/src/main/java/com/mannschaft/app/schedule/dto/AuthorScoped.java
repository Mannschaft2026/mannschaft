package com.mannschaft.app.schedule.dto;

import com.mannschaft.app.membership.authorship.AuthorScope;

/**
 * 投稿者の表示が未組立ての応答と、名無し判定先のスコープの組（名無しさん CMP-261222-2300）。
 *
 * @param scope 予定が置かれたチーム・組織
 * @param body  {@code author} が未設定の応答
 */
public record AuthorScoped<T>(AuthorScope scope, T body) {
}
