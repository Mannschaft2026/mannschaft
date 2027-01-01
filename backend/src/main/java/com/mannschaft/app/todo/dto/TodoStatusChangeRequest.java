package com.mannschaft.app.todo.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.todo.service.TodoMutationScope;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import lombok.Getter;

/**
 * TODOステータス変更リクエストDTO。
 *
 * <p>F02.3.1 でカスタムステータスラベル対応のため、{@code status} と
 * {@code statusLabelId} のいずれか一方以上を必須とする（両方指定可・整合確認は Service 層）。</p>
 */
@Getter
public class TodoStatusChangeRequest {

    @JsonIgnore
    @Schema(hidden = true)
    private TodoMutationScope mutationScope;

    @JsonIgnore
    @Schema(hidden = true)
    public TodoStatusChangeRequest withMutationScope(TodoMutationScope scope) {
        this.mutationScope = java.util.Objects.requireNonNull(scope);
        return this;
    }

    @JsonIgnore
    @Schema(hidden = true)
    public TodoMutationScope getMutationScope() {
        return mutationScope;
    }

    @JsonIgnore
    @Schema(hidden = true)
    private TodoMutationScope authorizationScope;

    /** TODO の親と別のスコープで認可したとき、その親の削除も直列化する。 */
    @JsonIgnore
    @Schema(hidden = true)
    public TodoStatusChangeRequest withAuthorizationScope(TodoMutationScope scope) {
        this.authorizationScope = java.util.Objects.requireNonNull(scope);
        return this;
    }

    @JsonIgnore
    @Schema(hidden = true)
    public TodoMutationScope getAuthorizationScope() {
        return authorizationScope;
    }

    /**
     * 直接指定するステータス（後方互換）。
     * NULL の場合は {@code statusLabelId} からバケット経由で導出する。
     */
    private final String status;

    /**
     * 指定するカスタムステータスラベル ID（F02.3.1）。
     * NULL の場合は {@code status} のみで動作し、現ラベルは新 status と同じバケットなら保持、食い違えば外れる。
     */
    private final Long statusLabelId;

    /**
     * Jackson デシリアライズ + 通常呼び出し兼用の正規コンストラクタ。
     */
    @JsonCreator
    public TodoStatusChangeRequest(
            @JsonProperty("status") String status,
            @JsonProperty("statusLabelId") Long statusLabelId) {
        this.status = status;
        this.statusLabelId = statusLabelId;
    }

    /**
     * status のみで作成する後方互換コンストラクタ（F02.3.1 以前の呼び出し元向け）。
     *
     * @param status ステータス文字列
     */
    public TodoStatusChangeRequest(String status) {
        this(status, null);
    }

    /**
     * status または statusLabelId のいずれか1つ以上が指定されていることを検証する。
     */
    @AssertTrue(message = "status または statusLabelId のいずれかを指定してください")
    public boolean isValidRequest() {
        boolean hasStatus = status != null && !status.isBlank();
        boolean hasLabel = statusLabelId != null;
        return hasStatus || hasLabel;
    }
}
