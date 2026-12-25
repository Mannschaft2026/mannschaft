package com.mannschaft.app.survey.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.survey.dto.SubmitResponseRequest;
import com.mannschaft.app.survey.dto.SurveyResponseEntry;
import com.mannschaft.app.survey.dto.UserResponseDetailResponse;
import com.mannschaft.app.survey.service.SurveyRespondentAuthorDecorator;
import com.mannschaft.app.survey.service.SurveyResponseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * アンケート回答コントローラー。回答の送信・取得APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/surveys/{surveyId}/responses")
@Tag(name = "アンケート回答管理", description = "F05.4 アンケート回答の送信・取得")
@RequiredArgsConstructor
public class SurveyResponseController {

    private final SurveyResponseService responseService;
    private final SurveyRespondentAuthorDecorator authorDecorator;

    /**
     * アンケートに回答を送信する。
     */
    @PostMapping
    @Operation(summary = "回答送信")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "送信成功")
    public ResponseEntity<ApiResponse<List<SurveyResponseEntry>>> submitResponse(
            @PathVariable Long surveyId,
            @Valid @RequestBody SubmitResponseRequest request) {
        List<SurveyResponseEntry> responses = responseService.submitResponse(
                surveyId, SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(responses));
    }

    /**
     * F05.4 §4.8 指定ユーザーの個別回答取得。
     *
     * <p>非匿名アンケート専用。ADMIN+ / 作成者 / {@code survey_result_viewers} 登録者のみ閲覧可。
     * 匿名アンケートの場合は 403 を返す。</p>
     */
    @GetMapping("/{userId}")
    @Operation(summary = "指定ユーザーの個別回答取得",
            description = "F05.4 §4.8 特定ユーザーの回答詳細を取得（非匿名のみ）")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<UserResponseDetailResponse>> getResponseByUser(
            @PathVariable Long surveyId,
            @PathVariable Long userId) {
        // 素材の取得（TX 内）→ 回答者名の解決（TX 外）
        UserResponseDetailResponse response = authorDecorator.responseByUser(
                responseService.getResponseByUser(surveyId, userId, SecurityUtils.getCurrentUserId()));
        return ResponseEntity.ok(ApiResponse.of(response));
    }

    /**
     * 自分の回答を取得する。
     *
     * <p><b>認可（{@link AuthorizedInService} 付与の根拠・認可根治戦役 Wave7 監査済）</b>:
     * 通常入力はサーバ側で確定した {@link SecurityUtils#getCurrentUserId()} の自己スコープで閉じる。
     * 代理入力は MVC の事前認可で同意の本人・組合・SURVEY機能・実行権限を検証し、
     * 認証主体・同意・アンケート・閲覧操作へ束縛した印を Service が再確認して本人IDで検索する。
     * 任意のユーザーIDを直接検索条件として受け取らない。
     * 未ログインは {@code SecurityUtils.getCurrentUserId()} が 401 を投げる。
     * 他ユーザーの回答を引く経路は別 EP（{@link #getResponseByUser}）として分離されており、
     * そちらは ADMIN+ / 作成者 / 結果閲覧者のみに限定されている。
     * Service で通常の自己スコープ又は検証済みの代理スコープへ限定するため、
     * 本マーカーで認可責務を明示する。</p>
     */
    @GetMapping("/me")
    @Operation(summary = "自分の回答取得")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    @AuthorizedInService
    public ResponseEntity<ApiResponse<List<SurveyResponseEntry>>> getMyResponses(
            @PathVariable Long surveyId) {
        List<SurveyResponseEntry> responses = responseService.getMyResponses(
                surveyId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(responses));
    }
}
