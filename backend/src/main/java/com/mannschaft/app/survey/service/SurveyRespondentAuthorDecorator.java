package com.mannschaft.app.survey.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.membership.authorship.AuthorDirectory;
import com.mannschaft.app.membership.authorship.AuthorView;
import com.mannschaft.app.membership.authorship.NameStyle;
import com.mannschaft.app.membership.authorship.ScopedAuthorResolver;
import com.mannschaft.app.survey.SurveyErrorCode;
import com.mannschaft.app.survey.dto.RespondentResponse;
import com.mannschaft.app.survey.dto.UserResponseDetailResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * アンケート回答者の名前を、アンケートのスコープの在籍で決めて応答を組み立てる（名無しさん第1弾 CMP-261222-2300）。
 *
 * <p>在籍の判定は membership・organization・auth の Repository を読む。survey の {@code @Transactional} 入口の中から
 * 呼ぶと入口が他ドメインの Repository へ届く（番人 D-3T の新規違反）ため、本クラスは {@code @Transactional} を
 * 持たず、Controller が Service から素材を受け取った後に呼ぶ。判定の例外は握りつぶさず上へ投げ、本名へ倒さない。
 * 在籍の解決は一覧 1 回につき 1 回で、件数に比例しない。</p>
 */
@Component
@RequiredArgsConstructor
public class SurveyRespondentAuthorDecorator {

    /**
     * CSV の回答者列で、名無しの回答者に出す表記。
     * CSV は FE のロケールを通らないので、匿名アンケートの「匿名」と同じく BE が持つ。
     */
    private static final String CSV_ANONYMOUS_AUTHOR = "名無しさん";

    private final ScopedAuthorResolver authorResolver;

    /**
     * 回答者一覧の応答を組み立てる。名無しの行も落とさず、行のキーは応答内の連番（{@code rowKey}）。
     *
     * @param material {@link SurveyResultService#getRespondents} の素材
     */
    public List<RespondentResponse> respondents(SurveyResultService.RespondentMaterial material) {
        List<Long> userIds = material.rows().stream().map(SurveyResultService.RespondentRow::userId).toList();
        AuthorDirectory authors = authorResolver.resolveInScope(material.scope(), userIds, NameStyle.FULL_NAME);

        List<RespondentResponse> result = new ArrayList<>(material.rows().size());
        for (SurveyResultService.RespondentRow row : material.rows()) {
            AuthorView author = authors.get(material.scope(), row.userId());
            result.add(new RespondentResponse(String.valueOf(result.size() + 1), author.anonymous(),
                    author.userId(), author.displayName(), author.avatarUrl(),
                    row.hasResponded(), row.respondedAt()));
        }
        return result;
    }

    /**
     * 結果 CSV の回答者列を埋めて BOM 付き UTF-8 のバイト列にする。匿名アンケートは名前を引かない。
     *
     * @param material {@link SurveyResultService#exportResultsCsv} の素材
     */
    public byte[] resultsCsv(SurveyResultService.CsvMaterial material) {
        AuthorDirectory authors = material.anonymousSurvey()
                ? AuthorDirectory.empty()
                : authorResolver.resolveInScope(material.scope(),
                        material.rows().stream().map(SurveyResultService.CsvRow::userId).toList(),
                        NameStyle.FULL_NAME);

        StringBuilder sb = new StringBuilder(material.head());
        for (SurveyResultService.CsvRow row : material.rows()) {
            sb.append(row.beforeName());
            if (material.anonymousSurvey()) {
                sb.append("匿名");
            } else {
                AuthorView author = authors.get(material.scope(), row.userId());
                sb.append(SurveyResultService.escape(
                        author.anonymous() ? CSV_ANONYMOUS_AUTHOR : author.displayName().trim()));
            }
            sb.append(row.afterName());
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 個別回答の応答を組み立てる。名無しの対象は、未回答と同じ 404 にする
     * （回答の有無と身元を結び付けさせない）。
     *
     * @param material {@link SurveyResponseService#getResponseByUser} の素材
     */
    public UserResponseDetailResponse responseByUser(SurveyResponseService.ResponseByUserMaterial material) {
        AuthorView author = authorResolver
                .resolveInScope(material.scope(), List.of(material.userId()), NameStyle.FULL_NAME)
                .get(material.scope(), material.userId());
        if (author.anonymous()) {
            throw new BusinessException(SurveyErrorCode.USER_RESPONSE_NOT_FOUND);
        }
        return new UserResponseDetailResponse(material.surveyId(),
                new UserResponseDetailResponse.UserSummary(material.userId(), author.displayName().trim()),
                material.respondedAt(), material.answers());
    }
}
