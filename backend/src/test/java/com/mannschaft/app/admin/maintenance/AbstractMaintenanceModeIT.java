package com.mannschaft.app.admin.maintenance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 稼働モードの試練の土台（CMP-261224-2207 第1陣）。実 MySQL・実 Security フィルタを通し、自前の Bean・DB・認可は
 * モックしない。データは commit するので（{@code @Transactional} を付けない）、作った行を {@link AfterEach} で消す。
 */
abstract class AbstractMaintenanceModeIT extends AbstractMySqlIntegrationTest {

    protected static final String TODOS = "/api/v1/todos";
    protected static final String MY_TODOS = "/api/v1/todos/my";
    protected static final String MODE_API = "/api/v1/system-admin/maintenance-mode";
    protected static final String SCHEDULES_API = "/api/v1/system-admin/maintenance-schedules";
    protected static final String STATUS_API = "/api/v1/public/maintenance-status";

    @Autowired protected MockMvc mockMvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected AuthTokenService tokens;
    @Autowired protected UserRepository users;
    @Autowired protected ApplicationContext context;

    protected MaintenanceModeFixture mode;
    protected long memberId;
    protected long operatorId;
    protected String memberToken;
    protected String operatorToken;
    private final List<Long> ownedUsers = new ArrayList<>();

    @BeforeEach
    void prepareMaintenanceMode() {
        mode = new MaintenanceModeFixture(context);
        mode.enter(SystemOperationMode.NORMAL);
        memberId = createUser();
        operatorId = createUser();
        memberToken = tokens.issueAccessToken(memberId, List.of("USER"));
        operatorToken = tokens.issueAccessToken(operatorId, List.of("SYSTEM_ADMIN"));
    }

    @AfterEach
    void restoreMaintenanceMode() {
        mode.restoreNormal();
        for (Long id : ownedUsers) {
            jdbc.update("DELETE FROM audit_logs WHERE user_id = ?", id);
            jdbc.update("DELETE FROM todo_assignees WHERE user_id = ?", id);
            jdbc.update("DELETE FROM todos WHERE created_by = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        ownedUsers.clear();
    }

    private long createUser() {
        long id = users.save(UserEntity.builder().email("maintenance-" + UUID.randomUUID() + "@example.com")
                .lastName("試練").firstName("保守").displayName("メンテナンス試練").isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build()).getId();
        ownedUsers.add(id);
        return id;
    }

    /** 1件送る。servletPath は Tomcat と同じく全体のパスを入れる（MockMvc の既定は空文字。
     * {@code servletPath(..)} は末尾の {@code /} を受け付けないので、要求へ直接入れる）。 */
    protected MvcResult send(HttpMethod method, String path, String token, String json) throws Exception {
        return mockMvc.perform(builder(method, path, token, json)).andReturn();
    }

    protected MockHttpServletRequestBuilder builder(HttpMethod method, String path, String token, String json) {
        MockHttpServletRequestBuilder builder = request(method, path).with(incoming -> {
            incoming.setServletPath(path);
            incoming.setPathInfo(null);
            return incoming;
        });
        if (token != null) {
            builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        }
        if (json != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return builder;
    }

    protected MvcResult get(String path, String token) throws Exception {
        return send(HttpMethod.GET, path, token, null);
    }

    protected MvcResult post(String path, String token, String json) throws Exception {
        return send(HttpMethod.POST, path, token, json);
    }

    protected static int statusOf(MvcResult result) {
        return result.getResponse().getStatus();
    }

    protected JsonNode json(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
    }

    /** 503 と、そのモードのエラーコード・文言を既存のエラー形式で返すこと。 */
    protected void assertBlocked(MvcResult result, SystemOperationMode by, String what) throws Exception {
        assertThat(statusOf(result)).as("%s 中の %s は 503", by, what).isEqualTo(503);
        JsonNode error = json(result).path("error");
        assertThat(error.path("code").asText()).as("%s 中の %s のコード", by, what)
                .isEqualTo(MaintenanceModeFixture.codeOf(by));
        assertThat(error.path("message").asText()).as("利用者向けの文言").isNotBlank();
        assertThat(error.path("fieldErrors").isArray()).as("既存のエラー形式").isTrue();
    }

    /**
     * 前提: モードが実際に効いていること。例外の検査（通ること・401/403 のままであること）は、モードが効いて
     * いなくても成り立ってしまうため、先にこれを確かめて空振りの緑を防ぐ。
     */
    protected void enterAndProve(SystemOperationMode target) throws Exception {
        mode.enter(target);
        assertBlocked(post(TODOS, memberToken, todoJson("前提の確認")), target, "前提の POST /todos");
    }

    protected static String todoJson(String title) {
        return "{\"title\":\"" + title + "\"}";
    }
}
