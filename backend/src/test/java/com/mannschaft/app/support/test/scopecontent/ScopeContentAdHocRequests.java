package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.scopecontent.AbstractScopeContentAccessMatrixIT.Response;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159 PR-W8: Matrix の 8 区分に無い利用者（在籍を失い user_roles に ADMIN だけ残った人など）で
 * 経路を叩く補助。応答の要約（status・error.code・error.message）はハーネスの {@code perform} と同じ形で返す。
 */
final class ScopeContentAdHocRequests {

    private ScopeContentAdHocRequests() {
    }

    static Response get(MockMvc mvc, ObjectMapper objectMapper, String path, Long userId) throws Exception {
        MvcResult result = mvc.perform(request(HttpMethod.GET, path).with(user(String.valueOf(userId)))).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }
}
