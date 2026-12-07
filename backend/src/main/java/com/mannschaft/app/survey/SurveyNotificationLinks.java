package com.mannschaft.app.survey;

import com.mannschaft.app.common.NameResolverService;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * アンケート系の通知が指す FE の遷移先（{@code actionUrl}）の<b>唯一の定義</b>（CMP-261206-0224）。
 *
 * <p>FE のアンケート詳細ページ（{@code frontend/app/pages/surveys/[surveyId].vue}）は
 * {@code ?scope=}（{@code TEAM} / {@code ORGANIZATION}。大文字小文字は問わない）と
 * {@code ?scopeSlug=}（スコープの slug。内部 ID も受け付ける）が無いとトップへ戻す。
 * そのため通知の遷移先は必ずこのクラスで組み立て、スコープを付ける。</p>
 */
public final class SurveyNotificationLinks {

    private SurveyNotificationLinks() {
    }

    /**
     * アンケート詳細ページの遷移先を組み立てる。slug はスコープから解決し、引けなければ（削除済みなど）
     * 内部 ID で指定する（URL が無効になって通知が開けなくなることを避ける）。
     *
     * @param nameResolver slug 解決の窓口
     * @param surveyId     アンケート ID
     * @param scopeType    {@code TEAM} / {@code ORGANIZATION}
     * @param scopeId      スコープの内部 ID
     */
    public static String detail(NameResolverService nameResolver, long surveyId, String scopeType, long scopeId) {
        String slug = nameResolver.resolveScopeSlug(scopeType, scopeId);
        return detail(surveyId, scopeType, slug != null && !slug.isBlank() ? slug : String.valueOf(scopeId));
    }

    /** slug（または内部 ID）が確定している場合の組み立て。 */
    public static String detail(long surveyId, String scopeType, String scopeSlugOrId) {
        return "/surveys/" + surveyId + "?scope=" + scopeType + "&scopeSlug="
                + URLEncoder.encode(scopeSlugOrId, StandardCharsets.UTF_8);
    }
}
