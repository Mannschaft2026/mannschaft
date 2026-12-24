package com.mannschaft.app.survey.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * アンケート回答者一覧の1エントリ。
 * F05.4 §7.2 「未回答者一覧の可視化」で使用。
 *
 * <p>MEMBER 経路（{@code unresponded_visibility = ALL_MEMBERS}）では、
 * 未回答者のみが {@code hasResponded = false} で返却され、{@code respondedAt} は null。
 * ADMIN+ / 作成者経路では、全配信対象者を回答有無付きで返却する。</p>
 *
 * <p>名無しの行（{@code anonymous = true}・CMP-261222-2300）は {@code userId} / {@code fullName} /
 * {@code avatarUrl} がすべて null。行の識別には {@code rowKey} を使う。</p>
 */
@Getter
@RequiredArgsConstructor
public class RespondentResponse {

    /** 行のキー。応答内でのみ一意な不透明な値（userId に依存しない）。 */
    private final String rowKey;

    /** 名無しの行かどうか（スコープに在籍していない人）。 */
    private final Boolean anonymous;

    /** 対象ユーザーID（名無しの行は null）。 */
    private final Long userId;

    /** 実名（lastName + firstName。名無しの行は null）。 */
    private final String fullName;

    /** アバターURL（設定なし・名無しの行は null）。 */
    private final String avatarUrl;

    /** 回答済みかどうか。 */
    private final Boolean hasResponded;

    /**
     * 回答日時。
     * 未回答 / MEMBER 経路の場合は null。
     */
    private final LocalDateTime respondedAt;
}
