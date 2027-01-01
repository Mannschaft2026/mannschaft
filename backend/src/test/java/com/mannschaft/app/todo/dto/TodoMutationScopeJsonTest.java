package com.mannschaft.app.todo.dto;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.service.TodoMutationScope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 内部contextをJSONへ公開せず、JSONから偽造できず、欠落時に保存へ進めないことを固定する。 */
class TodoMutationScopeJsonTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 内部contextの偽造は無視されて欠落として拒否する(boolean create) throws Exception {
        String json = """
                {"title":"契約試験","mutationScope":{"scopeType":"PERSONAL","scopeId":777,"generation":0}}
                """;
        Object request = readRequest(create, json);
        assertThatThrownBy(() -> scope(request)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 内部contextはサーバーからだけ設定されJSONへ出ない(boolean create) throws Exception {
        Object request = readRequest(create, "{\"title\":\"契約試験\"}");
        TodoMutationScope expected = new TodoMutationScope(TodoScopeType.TEAM, 12L, 3L);
        if (request instanceof CreateTodoRequest value) {
            value.withMutationScope(expected);
        } else {
            ((UpdateTodoRequest) request).withMutationScope(expected);
        }
        assertThat(scope(request)).isSameAs(expected);
        var json = mapper.readTree(mapper.writeValueAsString(request));
        assertThat(json.has("mutationScope")).isFalse();
        assertThat(json.path("title").asText()).isEqualTo("契約試験");
    }

    @Test
    void 引継ぎの内部contextはJSONで入出力しない() throws Exception {
        TodoHandoffRequest request = mapper.readValue("""
                {"toUserIds":[21],"statusLabelId":12,
                 "mutationScope":{"scopeType":"TEAM","scopeId":23,"generation":0}}
                """, TodoHandoffRequest.class);
        assertThat(request.getMutationScope()).isNull();
        TodoMutationScope scope = new TodoMutationScope(TodoScopeType.TEAM, 23L, 3L);
        assertThat(request.withMutationScope(scope).getMutationScope()).isSameAs(scope);
        var json = mapper.readTree(mapper.writeValueAsString(request));
        assertThat(json.has("mutationScope")).isFalse();
        assertThat(json.path("statusLabelId").asLong()).isEqualTo(12L);
    }

    private Object readRequest(boolean create, String json) throws Exception {
        return create ? mapper.readValue(json, CreateTodoRequest.class) : mapper.readValue(json, UpdateTodoRequest.class);
    }

    private TodoMutationScope scope(Object request) {
        return request instanceof CreateTodoRequest value ? value.getMutationScope()
                : ((UpdateTodoRequest) request).getMutationScope();
    }
}
