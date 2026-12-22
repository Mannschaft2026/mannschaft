package com.mannschaft.app.survey;

import com.mannschaft.app.common.NameResolverService;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * アンケート系の通知が指す FE の遷移先（{@code actionUrl}）の<b>唯一の定義</b>（CMP-261206-0224）。
 *
 * <p>FE のアンケート詳細ページ（{@code frontend/app/pages/surveys/[surveyId].vue}）は
 * {@code ?scope=}（{@code TEAM} / {@code ORGANIZATION}。大文字小文字は問わない）と
 * {@code ?scopeSlug=}（スコープの slug）が無いとトップへ戻す（「スコープ情報が不足しています」のトースト）。
 * そのため通知の遷移先は必ずこのクラスで組み立て、スコープを付ける。</p>
 *
 * <p>{@code scopeSlug} には<b>slug だけ</b>を入れる。FE はこの値でスコープの API
 * （{@code GET /api/v1/organizations/{slug}/surveys} など）を引くが、BE の URL 識別子は slug 一本化のため
 * 内部 ID では 404 になり「アンケート情報を取得できませんでした」になる。slug が引けない（スコープが削除済みなど）
 * ときは内部 ID で代用せず、スコープ無しの遷移先（{@code /surveys/{id}}）にする（開けない URL を作らない。
 * FE は既存の scopeMissing トーストでトップへ戻す）。</p>
 */
public final class SurveyNotificationLinks {

    private SurveyNotificationLinks() {
    }

    /**
     * アンケート詳細ページの遷移先を組み立てる。slug はスコープから解決し、引けなければ（削除済みなど）
     * スコープ無しの遷移先にする（内部 ID を {@code scopeSlug} に入れない）。
     *
     * @param nameResolver slug 解決の窓口
     * @param surveyId     アンケート ID
     * @param scopeType    {@code TEAM} / {@code ORGANIZATION}
     * @param scopeId      スコープの内部 ID
     */
    public static String detail(NameResolverService nameResolver, long surveyId, String scopeType, long scopeId) {
        return detail(surveyId, scopeType, nameResolver.resolveScopeSlug(scopeType, scopeId));
    }

    /**
     * slug が解決済みの場合の組み立て。
     *
     * @param surveyId  アンケート ID
     * @param scopeType {@code TEAM} / {@code ORGANIZATION}
     * @param scopeSlug スコープの slug。{@code null}・空白ならスコープ無しの {@code /surveys/{id}} を返す
     */
    public static String detail(long surveyId, String scopeType, String scopeSlug) {
        if (scopeSlug == null || scopeSlug.isBlank()) {
            return "/surveys/" + surveyId;
        }
        return "/surveys/" + surveyId + "?scope=" + scopeType + "&scopeSlug="
                + URLEncoder.encode(scopeSlug, StandardCharsets.UTF_8);
    }
}
