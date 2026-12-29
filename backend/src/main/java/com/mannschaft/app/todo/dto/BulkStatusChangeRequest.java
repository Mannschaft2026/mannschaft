package com.mannschaft.app.todo.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.todo.service.TodoMutationScope;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * TODO一括ステータス変更リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class BulkStatusChangeRequest {

    @JsonIgnore
    @Schema(hidden = true)
    private TodoMutationScope mutationScope;

    @JsonIgnore
    @Schema(hidden = true)
    public BulkStatusChangeRequest withMutationScope(TodoMutationScope scope) {
        this.mutationScope = java.util.Objects.requireNonNull(scope);
        return this;
    }

    @JsonIgnore
    @Schema(hidden = true)
    public TodoMutationScope getMutationScope() {
        return mutationScope;
    }

    @NotEmpty
    private final List<Long> todoIds;

    @NotBlank
    private final String status;
}
