package com.mannschaft.app.survey.service;

import com.mannschaft.app.auth.service.SurveyRespondentQueryService;
import com.mannschaft.app.auth.service.SurveyRespondentQueryService.Respondent;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.survey.DistributionMode;
import com.mannschaft.app.survey.QuestionType;
import com.mannschaft.app.survey.ResultsWithheldReason;
import com.mannschaft.app.survey.SurveyErrorCode;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.UnrespondedVisibility;
import com.mannschaft.app.survey.dto.RespondentResponse;
import com.mannschaft.app.survey.dto.SurveyResultResponse;
import com.mannschaft.app.survey.dto.SurveyResultResponse.OptionResultResponse;
import com.mannschaft.app.survey.dto.SurveyResultResponse.QuestionResultResponse;
import com.mannschaft.app.survey.dto.SurveyTeamBreakdownResponse;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyOptionEntity;
import com.mannschaft.app.survey.entity.SurveyQuestionEntity;
import com.mannschaft.app.survey.entity.SurveyResponseEntity;
import com.mannschaft.app.survey.repository.SurveyOptionRepository;
import com.mannschaft.app.survey.repository.SurveyQuestionRepository;
import com.mannschaft.app.survey.repository.SurveyResponseRepository;
import com.mannschaft.app.survey.repository.SurveyResultViewerRepository;
import com.mannschaft.app.survey.repository.SurveyRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.format.DateTimeFormatter;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * アンケート結果サービス。結果の集計・閲覧権限管理を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SurveyResultService {

    /** CMP-041: ADMIN+ 委任判定に用いる permission 名。 */
    private static final String PERMISSION_MANAGE_SURVEYS = "MANAGE_SURVEYS";

    private final SurveyRepository surveyRepository;
    private final SurveyQuestionRepository questionRepository;
    private final SurveyOptionRepository optionRepository;
    private final SurveyResponseRepository responseRepository;
    private final SurveyResultViewerRepository resultViewerRepository;
    private final SurveyService surveyService;
    private final AccessControlService accessControlService;
    private final SurveyRespondentQueryService respondentQueryService;
    /** 結果閲覧可否の唯一の判定点（詳細応答の viewerCanViewResults と共用）。 */
    private final SurveyResultAccessGuard resultAccessGuard;
    private final OrganizationMembershipService organizationMembershipService;

    /** 母集団解決の唯一の窓口（公開時の target_count スナップショットと同一定義）。 */
    private final SurveyUniverseResolver universeResolver;
    private final MediaUrlResolver mediaUrlResolver;

    /**
     * アンケート結果を取得する。閲覧権限チェックを行う。
     *
     * @param surveyId アンケートID
     * @param userId   閲覧者ユーザーID
     * @return アンケート結果レスポンス
     */
    public SurveyResultResponse getResults(Long surveyId, Long userId) {
        SurveyEntity survey = surveyService.findSurveyEntityOrThrow(surveyId);
        requireNotHiddenDraft(survey, userId);

        validateResultAccess(survey, userId);
        resultAccessGuard.requireResultsDisclosed(survey);

        return buildResultResponse(survey);
    }

    /**
     * 結果閲覧権限を検証する。
     *
     * <p>F00 Phase C (2026-05-04): {@code ContentVisibilityChecker} 経由の判定に切り替えた。
     * Resolver ({@link com.mannschaft.app.survey.visibility.SurveyVisibilityResolver}) が
     * status × {@code ResultsVisibility} 合成を一元処理する。</p>
     *
     * <p>Issue #2779: その 2 段（作成者高速パス → 可視性基盤への委譲）を
     * {@link SurveyResultAccessGuard} へ抽出した。アンケート詳細応答の
     * {@code viewerCanViewResults} も同じメソッドを呼ぶため、
     * <b>「見られる」と応答したのに 403</b>（またはその逆）が構造的に起こらない。</p>
     */
    private void validateResultAccess(SurveyEntity survey, Long userId) {
        resultAccessGuard.requireNotConcealedFromSupportAccess(survey);
        // Issue #2779: 「作成者高速パス → ContentVisibilityChecker 委譲」の 2 段は
        // SurveyResultAccessGuard に抽出済み。詳細応答の viewerCanViewResults も
        // 同じメソッドを呼ぶため、応答と実際の 403 が構造的に食い違わない。
        // canView=false の場合は既存と同じ SurveyErrorCode.RESULT_ACCESS_DENIED で返す
        // （根治治療: 既存挙動と同じ ErrorCode を投げ、上位 API 契約を保つ）。
        if (!resultAccessGuard.canViewResults(survey, userId)) {
            throw new BusinessException(resultAccessGuard.isBeyondTeamContentCap(survey, userId)
                    ? cappedDenial(survey, SurveyErrorCode.RESULT_ACCESS_DENIED)
                    : SurveyErrorCode.RESULT_ACCESS_DENIED);
        }
    }

    /**
     * 親チーム上限で拒否するときの応答コード（F00 §20.4: 部外者と同一応答）。下書きは部外者に対して既存の下書き秘匿
     * （{@link SurveyErrorCode#SURVEY_NOT_FOUND}・404）なので、作成者でも上限を越えるなら同じ応答にする。
     */
    private static SurveyErrorCode cappedDenial(SurveyEntity survey, SurveyErrorCode denied) {
        return survey.getStatus() == SurveyStatus.DRAFT ? SurveyErrorCode.SURVEY_NOT_FOUND : denied;
    }

    /**
     * 回答者一覧（未回答者を含む）を取得する。F05.4 §7.2「未回答者一覧の可視化」。
     *
     * <p>認可:
     * <ul>
     *   <li>ADMIN+ / 作成者 / survey_result_viewers → 全件返却（has_responded 付き）</li>
     *   <li>{@code unresponded_visibility = ALL_MEMBERS} かつ MEMBER（本人が survey_targets に含まれる）
     *       → 未回答者のみ（user_id, display_name, avatar_url のみ。responded_at は null）</li>
     *   <li>それ以外 → {@link SurveyErrorCode#RESPONDENTS_ACCESS_DENIED}</li>
     *   <li>匿名アンケート → 回答の有無は返すが {@code respondedAt} は常に null（CMP-261231-0026）</li>
     *   <li>サポート閲覧（F10.9）中の匿名アンケート → 立場によらず 403（SUPPORT_ACCESS_004。CMP-261228-0549）</li>
     * </ul>
     *
     * <p>母集団の決定（設計書 §1035-1036 に準拠）:
     * <ul>
     *   <li>{@link DistributionMode#ALL} → スコープ内全メンバー（組織は配下 ACTIVE チームまで再帰展開）</li>
     *   <li>{@link DistributionMode#TARGETED} → {@code survey_targets} 登録ユーザー</li>
     * </ul>
     *
     * @param surveyId 対象アンケートID
     * @param userId   閲覧者ユーザーID
     * @return 回答者一覧
     */
    public List<RespondentResponse> getRespondents(Long surveyId, Long userId) {
        SurveyEntity survey = surveyService.findSurveyEntityOrThrow(surveyId);
        requireNotHiddenDraft(survey, userId);
        resultAccessGuard.requireNotConcealedFromSupportAccess(survey);

        // 親チーム上限（F00 §20.4・AC-0159-16）: 作成者・結果閲覧者・管理者の成功経路にも上限を AND する。
        // 非公開チームの MEMBER 未満には、権限なしと同一の RESPONDENTS_ACCESS_DENIED（存在・本文を出さない）。
        if (resultAccessGuard.isBeyondTeamContentCap(survey, userId)) {
            throw new BusinessException(cappedDenial(survey, SurveyErrorCode.RESPONDENTS_ACCESS_DENIED));
        }

        boolean isCreator = survey.getCreatedBy() != null && survey.getCreatedBy().equals(userId);
        // MANAGE_SURVEYS 保有 DEPUTY_ADMIN へ委任（CMP-041）
        boolean isAdmin = accessControlService.hasAdminOrPermissionInScope(
                userId, survey.getScopeId(), survey.getScopeType(), PERMISSION_MANAGE_SURVEYS);
        boolean isViewer = resultViewerRepository.existsBySurveyIdAndUserId(survey.getId(), userId);

        boolean fullAccess = isAdmin || isCreator || isViewer;

        if (!fullAccess) {
            // MEMBER 経路: ALL_MEMBERS かつ自分が母集団に含まれる場合のみ未回答者リスト閲覧可
            if (survey.getUnrespondedVisibility() != UnrespondedVisibility.ALL_MEMBERS
                    || !isUserInUniverse(survey, userId)) {
                throw new BusinessException(SurveyErrorCode.RESPONDENTS_ACCESS_DENIED);
            }
        }

        List<SurveyResponseEntity> allResponses = responseRepository.findBySurveyIdOrderByCreatedAtAsc(surveyId);

        Set<Long> respondedUserIds = new HashSet<>();
        Map<Long, SurveyResponseEntity> firstResponseByUser = new HashMap<>();
        boolean isAnonymous = Boolean.TRUE.equals(survey.getIsAnonymous());
        for (SurveyResponseEntity r : allResponses) {
            respondedUserIds.add(r.getUserId());
            firstResponseByUser.putIfAbsent(r.getUserId(), r);
        }

        List<Long> universeUserIds = resolveUniverseUserIds(survey);

        List<Respondent> users = respondentQueryService.findByIds(universeUserIds, true);
        Map<Long, Respondent> userById = users.stream()
                .collect(Collectors.toMap(Respondent::id, u -> u));

        List<RespondentResponse> result = new ArrayList<>();
        for (Long uid : universeUserIds) {
            Respondent u = userById.get(uid);
            if (u == null) {
                continue;
            }
            boolean hasResponded = respondedUserIds.contains(uid);

            if (!fullAccess) {
                // MEMBER 経路: 未回答者のみ・respondedAt は null
                if (hasResponded) {
                    continue;
                }
                result.add(new RespondentResponse(u.id(), u.lastName() + " " + u.firstName(), mediaUrlResolver.resolve(u.avatarUrl()), false, null));
            } else {
                // 匿名では回答時刻も回答の手がかりになるため返さない（CMP-261231-0026）
                java.time.LocalDateTime respondedAt = hasResponded && !isAnonymous
                        ? firstResponseByUser.get(uid).getCreatedAt()
                        : null;
                result.add(new RespondentResponse(u.id(), u.lastName() + " " + u.firstName(), mediaUrlResolver.resolve(u.avatarUrl()),
                        hasResponded, respondedAt));
            }
        }
        return result;
    }

    /**
     * 集計結果と全回答の生データを CSV として返す（F05.4 §4.5 results/export）。
     *
     * <p>認可: ADMIN+ / 作成者 / {@code survey_result_viewers} 登録者。
     * 匿名アンケート（{@code is_anonymous=true}）の場合は「回答者」列を「匿名」と表示し、「回答日時」列を出さず、
     * 行を内容の順に並べる。5名未満の場合と匿名アンケートの締切前は、匿名性保証のため集計サマリのみ返す。</p>
     *
     * <p>BOM 付き UTF-8 で出力し、Excel での文字化けを防ぐ。</p>
     *
     * @param scopeType     スコープ種別
     * @param scopeId       スコープ ID
     * @param surveyId      対象アンケート ID
     * @param currentUserId 操作実行者ユーザー ID
     * @return CSV バイト列（BOM 付き UTF-8）
     */
    public byte[] exportResultsCsv(String scopeType, Long scopeId, Long surveyId, Long currentUserId) {
        SurveyEntity survey = surveyRepository.findByIdAndScopeTypeAndScopeId(surveyId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(SurveyErrorCode.SURVEY_NOT_FOUND));
        // CMP-261126-2258: 非著者かつ管理権限なしの他人の下書きは不在と同一応答（認可判定より前）
        requireNotHiddenDraft(survey, currentUserId);

        // 親チーム上限（F00 §20.4・AC-0159-16）: 作成者・結果閲覧者・管理者の成功経路にも上限を AND する。
        if (resultAccessGuard.isBeyondTeamContentCap(survey, currentUserId)) {
            throw new BusinessException(cappedDenial(survey, SurveyErrorCode.RESULT_ACCESS_DENIED));
        }

        // 認可（MANAGE_SURVEYS 保有 DEPUTY_ADMIN へ委任・CMP-041）
        boolean isCreator = survey.getCreatedBy() != null && survey.getCreatedBy().equals(currentUserId);
        boolean isAdmin = accessControlService.hasAdminOrPermissionInScope(
                currentUserId, survey.getScopeId(), survey.getScopeType(), PERMISSION_MANAGE_SURVEYS);
        boolean isViewer = resultViewerRepository.existsBySurveyIdAndUserId(surveyId, currentUserId);
        if (!isAdmin && !isCreator && !isViewer) {
            throw new BusinessException(SurveyErrorCode.RESULT_ACCESS_DENIED);
        }

        List<SurveyQuestionEntity> questions =
                questionRepository.findBySurveyIdOrderByDisplayOrderAsc(surveyId);
        long uniqueRespondents = responseRepository.countDistinctUsersBySurveyId(surveyId);
        boolean isAnonymous = Boolean.TRUE.equals(survey.getIsAnonymous());
        boolean beforeClose = resultAccessGuard.resultsWithheldReason(survey) == ResultsWithheldReason.BEFORE_CLOSE;
        boolean maskDetails = beforeClose
                || uniqueRespondents < SurveyResultAccessGuard.MIN_RESPONDENTS_FOR_DETAIL_EXPORT;

        StringBuilder sb = new StringBuilder();
        // BOM 付き UTF-8 のため、先頭に "﻿" を付ける（後で getBytes(UTF_8)）
        sb.append('﻿');

        if (maskDetails) {
            // 5名未満・匿名の締切前: 集計サマリのみ
            sb.append("項目,値\n");
            sb.append("アンケート名,").append(escape(survey.getTitle())).append('\n');
            sb.append("回答者数,").append(uniqueRespondents).append('\n');
            sb.append(beforeClose
                    ? "注記,匿名性保証のため締切後まで集計詳細を表示していません\n"
                    : "注記,匿名性保証のため5名未満の場合は集計詳細を表示していません\n");
            return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        // ヘッダー行: 回答日時（記名のみ）, 回答者, Q1_..., Q2_..., ...
        sb.append(isAnonymous ? "回答者" : "回答日時,回答者");
        for (SurveyQuestionEntity q : questions) {
            sb.append(',').append(escape("Q" + q.getDisplayOrder() + "_" + q.getQuestionText()));
        }
        sb.append('\n');

        // 回答者ごとに行を構築
        List<SurveyResponseEntity> allResponses =
                responseRepository.findBySurveyIdOrderByCreatedAtAsc(surveyId);
        Map<Long, List<SurveyResponseEntity>> byUser = allResponses.stream()
                .collect(Collectors.groupingBy(SurveyResponseEntity::getUserId));

        // 匿名では個人情報を取得せず、非匿名でも回答者をまとめて取得する。
        Map<Long, Respondent> usersById = new HashMap<>();
        if (!isAnonymous && !byUser.isEmpty()) {
            for (Respondent user : respondentQueryService.findByIds(byUser.keySet(), false)) {
                usersById.put(user.id(), user);
            }
        }

        // 回答順と重複を保持するため、選択肢は ID で引けるようにする。
        Set<Long> choiceQuestionIds = questions.stream()
                .filter(q -> q.getQuestionType() == QuestionType.SINGLE_CHOICE
                        || q.getQuestionType() == QuestionType.MULTIPLE_CHOICE)
                .map(SurveyQuestionEntity::getId)
                .collect(Collectors.toSet());
        Set<Long> optionIds = allResponses.stream()
                .filter(r -> choiceQuestionIds.contains(r.getQuestionId()))
                .map(SurveyResponseEntity::getOptionId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, SurveyOptionEntity> optionsById = new HashMap<>();
        if (!optionIds.isEmpty()) {
            for (SurveyOptionEntity option : optionRepository.findAllById(optionIds)) {
                optionsById.put(option.getId(), option);
            }
        }

        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

        List<String> rows = new ArrayList<>();
        for (Map.Entry<Long, List<SurveyResponseEntity>> entry : byUser.entrySet()) {
            Long uid = entry.getKey();
            List<SurveyResponseEntity> userResponses = entry.getValue();
            StringBuilder row = new StringBuilder();

            // 回答日時（記名のみ）・回答者カラム
            if (isAnonymous) {
                row.append("匿名");
            } else {
                java.time.LocalDateTime respondedAt = userResponses.get(0).getCreatedAt();
                row.append(respondedAt != null ? respondedAt.format(fmt) : "").append(',');
                Respondent u = usersById.get(uid);
                String name = u != null
                        ? ((u.lastName() != null ? u.lastName() : "") + " "
                           + (u.firstName() != null ? u.firstName() : "")).trim()
                        : "";
                row.append(escape(name));
            }

            // 設問ごとの回答
            Map<Long, List<SurveyResponseEntity>> byQuestion = userResponses.stream()
                    .collect(Collectors.groupingBy(SurveyResponseEntity::getQuestionId));
            for (SurveyQuestionEntity q : questions) {
                row.append(',');
                List<SurveyResponseEntity> qResponses = byQuestion.getOrDefault(q.getId(), List.of());
                row.append(escape(formatAnswerForCsv(q, qResponses, optionsById, isAnonymous)));
            }
            rows.add(row.append('\n').toString());
        }
        if (isAnonymous) {
            // 回答順・userId 順を読み取れないよう、内容そのもので並べる
            rows.sort(null);
        }
        rows.forEach(sb::append);

        log.info("アンケート結果 CSV エクスポート: surveyId={}, rows={}, by={}",
                surveyId, byUser.size(), currentUserId);
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * 設問単位の回答を CSV セル用文字列にフォーマットする。
     * 匿名では、選んだ順を読み取れないよう選択肢を表示順に並べる。
     */
    private String formatAnswerForCsv(SurveyQuestionEntity question, List<SurveyResponseEntity> responses,
                                      Map<Long, SurveyOptionEntity> optionsById, boolean isAnonymous) {
        if (responses.isEmpty()) {
            return "";
        }
        if (question.getQuestionType() == QuestionType.SINGLE_CHOICE
                || question.getQuestionType() == QuestionType.MULTIPLE_CHOICE) {
            List<SurveyOptionEntity> selected = new ArrayList<>();
            for (SurveyResponseEntity r : responses) {
                if (r.getOptionId() != null) {
                    SurveyOptionEntity option = optionsById.get(r.getOptionId());
                    if (option != null) {
                        selected.add(option);
                    }
                }
            }
            if (isAnonymous) {
                // 表示順が同じ選択肢どうしは選択肢 ID（回答とは無関係）で決める
                selected.sort(Comparator.comparing(SurveyOptionEntity::getDisplayOrder)
                        .thenComparing(SurveyOptionEntity::getId));
            }
            return selected.stream().map(SurveyOptionEntity::getOptionText).collect(Collectors.joining(","));
        }
        // FREE_TEXT / SCALE は最初の textResponse を使用
        return responses.get(0).getTextResponse() != null ? responses.get(0).getTextResponse() : "";
    }

    /**
     * CSV セルとしてエスケープする（カンマ・改行・ダブルクォート対応）。
     */
    private String escape(String input) {
        if (input == null) {
            return "";
        }
        boolean needsQuote = input.contains(",") || input.contains("\n")
                || input.contains("\r") || input.contains("\"");
        String escaped = input.replace("\"", "\"\"");
        return needsQuote ? "\"" + escaped + "\"" : escaped;
    }

    /**
     * アンケート結果レスポンスを構築する。
     */
    private SurveyResultResponse buildResultResponse(SurveyEntity survey) {
        List<SurveyQuestionEntity> questions =
                questionRepository.findBySurveyIdOrderByDisplayOrderAsc(survey.getId());

        long totalRespondents = responseRepository.countDistinctUsersBySurveyId(survey.getId());

        List<QuestionResultResponse> questionResults = new ArrayList<>();
        for (SurveyQuestionEntity question : questions) {
            questionResults.add(buildQuestionResult(survey, question, totalRespondents));
        }

        return new SurveyResultResponse(
                survey.getId(),
                survey.getTitle(),
                survey.getResponseCount(),
                survey.getTargetCount(),
                questionResults
        );
    }

    /**
     * 設問ごとの結果を構築する。
     */
    private QuestionResultResponse buildQuestionResult(SurveyEntity survey, SurveyQuestionEntity question,
                                                        long totalRespondents) {
        Long surveyId = survey.getId();
        List<OptionResultResponse> optionResults = new ArrayList<>();
        List<String> textResponses = new ArrayList<>();

        if (question.getQuestionType() == QuestionType.SINGLE_CHOICE
                || question.getQuestionType() == QuestionType.MULTIPLE_CHOICE) {
            List<SurveyOptionEntity> options =
                    optionRepository.findByQuestionIdOrderByDisplayOrderAsc(question.getId());

            for (SurveyOptionEntity option : options) {
                long count = responseRepository.countBySurveyIdAndQuestionIdAndOptionId(
                        surveyId, question.getId(), option.getId());
                double percentage = totalRespondents > 0
                        ? (double) count / totalRespondents * 100.0 : 0.0;
                optionResults.add(new OptionResultResponse(
                        option.getId(), option.getOptionText(), count, percentage));
            }
        }

        if (question.getQuestionType() == QuestionType.FREE_TEXT
                || question.getQuestionType() == QuestionType.SCALE) {
            List<SurveyResponseEntity> responses =
                    responseRepository.findBySurveyIdAndQuestionId(surveyId, question.getId());
            for (SurveyResponseEntity resp : responses) {
                if (resp.getTextResponse() != null) {
                    textResponses.add(resp.getTextResponse());
                }
            }
            if (Boolean.TRUE.equals(survey.getIsAnonymous())) {
                // 回答順を読み取れないよう、内容そのもので並べる（CMP-261231-0026）
                textResponses.sort(null);
            }
        }

        return new QuestionResultResponse(
                question.getId(),
                question.getQuestionText(),
                question.getQuestionType().name(),
                optionResults,
                textResponses
        );
    }

    // ===================================================================================
    // (B) 組織→参加チーム配信 案C フェーズB（アンケートのチーム別内訳 by_team）
    // ===================================================================================

    /**
     * アンケート結果をチーム別内訳（by_team）で集計取得する
     * （(B) 組織→参加チーム配信 案C フェーズB・御裁可A/B）。
     *
     * <p>全体集計（{@code total}・実人数 DISTINCT）＋チームごとの内訳（{@code byTeam}・重複計上あり）を返す。
     * 個別回答者（user_id・氏名）は含まない。</p>
     *
     * <p><b>byTeam を返す条件</b>: {@code team_breakdown_enabled = TRUE} かつ組織スコープ
     * （{@code scope_type = ORGANIZATION}）かつ<b>非匿名</b>のときのみ。トグル OFF（既定）・
     * 非組織スコープ・匿名アンケートは {@code byTeam = null}（従来挙動・後方互換）。匿名 ×
     * トグル ON はそもそも作成時バリデーション（{@link SurveyService#createSurvey}）で禁止されるが、
     * 既存データ・将来の経路を考慮し集計側でも二重防御で byTeam を出さない（御裁可B）。</p>
     *
     * <p><b>御裁可A（全チーム計上）</b>: 配下の複数チームに所属する回答者は所属全チームへ 1 票ずつ計上する
     * （{@link OrganizationMembershipService#resolveMemberTeams(Long, boolean)} の重複計上前提）。
     * したがって byTeam 各チームの回答者数の合計は total の実回答者数以上になりうる。</p>
     *
     * <p><b>御裁可B（5名未満マスク）</b>: 非匿名でも回答者 {@value SurveyResultAccessGuard#MIN_RESPONDENTS_FOR_DETAIL_EXPORT}
     * 名未満のチームは {@code masked = true} とし、設問ごとの内訳（optionResults）を出さない。</p>
     *
     * <p><b>チーム別回答率の分母</b>: 当該チームの実回答者数（チーム内 DISTINCT user_id）。
     * 全体回答率の分母は全体の実回答者数。</p>
     *
     * <p><b>認可</b>: チーム別内訳は組織の管理ビューであり、当該組織（{@code scopeType}/{@code scopeId}）の
     * ADMIN / DEPUTY_ADMIN のみ取得できる。これは結果閲覧可否（{@code ResultsVisibility}）よりも厳格な
     * 管理ビュー専用ゲートであり、ResultsVisibility と独立して常に ADMIN を要求する（権限がない場合 403）。
     * survey ドメインの既存 EP（{@code exportResultsCsv} / {@code getRespondents}）と同じく Service 層で認可する。</p>
     *
     * @param surveyId アンケートID
     * @param userId   閲覧者ユーザーID（当該組織の ADMIN/DEPUTY_ADMIN でなければ 403）
     * @return チーム別内訳レスポンス
     */
    public SurveyTeamBreakdownResponse getTeamBreakdown(Long surveyId, Long userId) {
        SurveyEntity survey = surveyService.findSurveyEntityOrThrow(surveyId);
        requireNotHiddenDraft(survey, userId);
        resultAccessGuard.requireNotConcealedFromSupportAccess(survey);

        // 親チーム上限: 在籍を失い管理者ロールだけ残った利用者にも返さない（権限なしと同一の応答）
        if (resultAccessGuard.isBeyondTeamContentCap(survey, userId)) {
            throw new BusinessException(survey.getStatus() == SurveyStatus.DRAFT
                    ? SurveyErrorCode.SURVEY_NOT_FOUND : CommonErrorCode.COMMON_002);
        }

        // 認可: 組織の管理ビューゆえ ADMIN/DEPUTY_ADMIN を強制（ResultsVisibility より厳格）。
        // MANAGE_SURVEYS 保有 DEPUTY_ADMIN へ委任（CMP-041）。COMMON_002 は従来どおり維持。
        accessControlService.checkAdminOrHasPermissionInScope(
                userId, survey.getScopeId(), survey.getScopeType(), PERMISSION_MANAGE_SURVEYS);
        // 匿名は total も選択肢ごとの集計を含むため、結果取得と同じ条件で断る（CMP-261231-0026）
        resultAccessGuard.requireResultsDisclosed(survey);

        List<SurveyQuestionEntity> questions =
                questionRepository.findBySurveyIdOrderByDisplayOrderAsc(survey.getId());
        // 設問ID → 選択肢一覧（出現順）。全体・チーム両方の集計で使い回す（N+1 回避）。
        Map<Long, List<SurveyOptionEntity>> optionsByQuestion = new LinkedHashMap<>();
        for (SurveyQuestionEntity q : questions) {
            optionsByQuestion.put(q.getId(),
                    optionRepository.findByQuestionIdOrderByDisplayOrderAsc(q.getId()));
        }

        // 全回答行（全体・チーム両方で使う）。
        List<SurveyResponseEntity> allResponses =
                responseRepository.findBySurveyIdOrderByCreatedAtAsc(surveyId);

        // 全体の実回答者数（DISTINCT user_id）。御裁可A の total 別建て。
        Set<Long> allRespondentUserIds = new HashSet<>();
        for (SurveyResponseEntity r : allResponses) {
            allRespondentUserIds.add(r.getUserId());
        }
        int totalRespondentCount = allRespondentUserIds.size();

        // 全体集計（全回答行を 1 バケットに集約）。
        SurveyTeamBreakdownResponse.TeamQuestionResults total = new SurveyTeamBreakdownResponse.TeamQuestionResults(
                totalRespondentCount,
                aggregateQuestionResults(questions, optionsByQuestion, allResponses, totalRespondentCount));

        // byTeam を返さない条件（トグル OFF / 非組織 / 匿名）。
        boolean teamBreakdownEnabled = Boolean.TRUE.equals(survey.getTeamBreakdownEnabled());
        boolean isOrganizationScope = "ORGANIZATION".equals(survey.getScopeType());
        boolean isAnonymous = Boolean.TRUE.equals(survey.getIsAnonymous());
        if (!teamBreakdownEnabled || !isOrganizationScope || isAnonymous) {
            return new SurveyTeamBreakdownResponse(survey.getId(), survey.getTitle(), total, null);
        }

        // userId → 所属配下チーム（複数・組織直属は teamId=null 枠）。SUPPORTER 包含は配信トグルに従う。
        boolean includeSupporters = Boolean.TRUE.equals(survey.getIncludeSupporters());
        Map<Long, List<OrganizationMembershipService.TeamRef>> memberTeams =
                organizationMembershipService.resolveMemberTeams(survey.getScopeId(), includeSupporters);

        // teamKey（null=組織直接枠）→ 当該チームに帰属する回答行のバケット（御裁可A: 全チームへ計上）。
        Map<Long, List<SurveyResponseEntity>> responsesByTeam = new LinkedHashMap<>();
        Map<Long, Set<Long>> respondentsByTeam = new LinkedHashMap<>();
        Map<Long, String> teamNameById = new HashMap<>();
        // 回答行を userId でまとめ、各回答者の所属全チームへ複製計上する。
        Map<Long, List<SurveyResponseEntity>> responsesByUser = allResponses.stream()
                .collect(Collectors.groupingBy(SurveyResponseEntity::getUserId));
        for (Map.Entry<Long, List<SurveyResponseEntity>> entry : responsesByUser.entrySet()) {
            Long respondentUserId = entry.getKey();
            List<OrganizationMembershipService.TeamRef> teams = memberTeams.get(respondentUserId);
            if (teams == null || teams.isEmpty()) {
                // 配信母集団に属さない回答者（母集団変更・退会等）。byTeam では計上しない。
                continue;
            }
            for (OrganizationMembershipService.TeamRef ref : teams) {
                Long teamKey = ref.teamId(); // null = 組織直接メンバー枠
                responsesByTeam.computeIfAbsent(teamKey, k -> new ArrayList<>()).addAll(entry.getValue());
                respondentsByTeam.computeIfAbsent(teamKey, k -> new HashSet<>()).add(respondentUserId);
                if (teamKey != null && ref.teamName() != null) {
                    teamNameById.putIfAbsent(teamKey, ref.teamName());
                }
            }
        }

        List<SurveyTeamBreakdownResponse.TeamBreakdownItem> byTeam = new ArrayList<>();
        for (Map.Entry<Long, List<SurveyResponseEntity>> e : responsesByTeam.entrySet()) {
            Long teamKey = e.getKey();
            int teamRespondentCount = respondentsByTeam.getOrDefault(teamKey, Set.of()).size();
            // 御裁可B: 5名未満のチームは内訳をマスク（設問内訳を出さない）。
            boolean masked = teamRespondentCount < SurveyResultAccessGuard.MIN_RESPONDENTS_FOR_DETAIL_EXPORT;
            List<SurveyTeamBreakdownResponse.TeamQuestionResult> teamQuestionResults = masked
                    ? List.of()
                    : aggregateQuestionResults(questions, optionsByQuestion, e.getValue(), teamRespondentCount);
            byTeam.add(new SurveyTeamBreakdownResponse.TeamBreakdownItem(
                    teamKey,
                    teamKey == null ? null : teamNameById.get(teamKey),
                    teamRespondentCount,
                    masked,
                    teamQuestionResults));
        }

        return new SurveyTeamBreakdownResponse(survey.getId(), survey.getTitle(), total, byTeam);
    }

    /**
     * 与えられた回答行集合（全体 or 1 チーム分）から、設問ごとの選択肢集計を構築する。
     *
     * <p>選択式設問（SINGLE_CHOICE / MULTIPLE_CHOICE）のみ optionResults を算出する。
     * 自由記述（FREE_TEXT / SCALE）はチーム別内訳・匿名性の観点から対象外とし optionResults は空。
     * 回答率の分母は引数 {@code respondentCount}（全体 or 当該チームの実回答者数）。</p>
     */
    private List<SurveyTeamBreakdownResponse.TeamQuestionResult> aggregateQuestionResults(
            List<SurveyQuestionEntity> questions,
            Map<Long, List<SurveyOptionEntity>> optionsByQuestion,
            List<SurveyResponseEntity> responses,
            int respondentCount) {
        // (questionId, optionId) → 選択数。
        Map<Long, Map<Long, Long>> optionCounts = new HashMap<>();
        for (SurveyResponseEntity r : responses) {
            if (r.getOptionId() == null) {
                continue;
            }
            optionCounts.computeIfAbsent(r.getQuestionId(), k -> new HashMap<>())
                    .merge(r.getOptionId(), 1L, Long::sum);
        }

        List<SurveyTeamBreakdownResponse.TeamQuestionResult> results = new ArrayList<>();
        for (SurveyQuestionEntity q : questions) {
            List<SurveyTeamBreakdownResponse.TeamOptionResult> optionResults = new ArrayList<>();
            if (q.getQuestionType() == QuestionType.SINGLE_CHOICE
                    || q.getQuestionType() == QuestionType.MULTIPLE_CHOICE) {
                Map<Long, Long> countsForQuestion =
                        optionCounts.getOrDefault(q.getId(), Map.of());
                for (SurveyOptionEntity option : optionsByQuestion.getOrDefault(q.getId(), List.of())) {
                    long count = countsForQuestion.getOrDefault(option.getId(), 0L);
                    double percentage = respondentCount > 0
                            ? (double) count / respondentCount * 100.0 : 0.0;
                    optionResults.add(new SurveyTeamBreakdownResponse.TeamOptionResult(
                            option.getId(), option.getOptionText(), count, percentage));
                }
            }
            results.add(new SurveyTeamBreakdownResponse.TeamQuestionResult(
                    q.getId(),
                    q.getQuestionText(),
                    q.getQuestionType().name(),
                    optionResults));
        }
        return results;
    }

    /**
     * distribution_mode に応じて母集団ユーザーIDリストを取得する。
     *
     * <p>母集団の定義は {@link SurveyUniverseResolver} に一元化されている
     * （Issue #2787 / CMP-042）。公開時に {@code target_count} へスナップショットする分母と
     * ここで数える母集団は<b>同一定義</b>でなければならない。ここに自前の分岐を書き戻すと、
     * 「分母と未回答者リストが別々の母集団を見る」食い違いが再発する。</p>
     *
     * @param survey 対象アンケート
     * @return 母集団ユーザーIDリスト
     */
    private List<Long> resolveUniverseUserIds(SurveyEntity survey) {
        return universeResolver.resolveUniverseUserIds(survey);
    }

    /**
     * 指定ユーザーが当該アンケートの母集団に属するか判定する。
     *
     * <p>MEMBER 経路の認可（{@code unresponded_visibility = ALL_MEMBERS}）で
     * 「自分が母集団内のメンバーかどうか」をチェックする際に使用する。
     * 判定の定義は {@link SurveyUniverseResolver#isUserInUniverse} に一元化されており、
     * {@link #resolveUniverseUserIds(SurveyEntity)} が返す集合と整合する
     * （分母・未回答者リスト・回答可否が同じ母集団を見る）。</p>
     *
     * @param survey 対象アンケート
     * @param userId 判定対象ユーザー ID
     * @return 母集団に属するなら true
     */
    private boolean isUserInUniverse(SurveyEntity survey, Long userId) {
        return universeResolver.isUserInUniverse(survey, userId);
    }

    /**
     * 非著者かつ管理権限なしの他人の下書きは「存在しない」ものとして扱う（CMP-261126-2258 / MC-261201-1917 (a)）。
     * 不在と同一の {@link SurveyErrorCode#SURVEY_NOT_FOUND}（404）を、認可判定より前に投げる。
     */
    private void requireNotHiddenDraft(SurveyEntity survey, Long viewerUserId) {
        // 管理権限の照会は SurveyService が持つ共通の門を経由する（番人 D-3T）
        if (SurveyDraftVisibility.isHidden(survey, viewerUserId, surveyService.draftAccessGate())) {
            throw new BusinessException(SurveyErrorCode.SURVEY_NOT_FOUND);
        }
    }
}
