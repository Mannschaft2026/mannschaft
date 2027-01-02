package com.mannschaft.app.admin.controller;

import com.mannschaft.app.mail.outbox.EmailOutboxAdminService;
import com.mannschaft.app.mail.outbox.EmailOutboxValidationException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-261230-1648: payload 消去済みの再送は、共通エラー応答形の code 付き 409 になる（Docker 不要）。 */
@DisplayName("CMP-261230-1648 メール outbox 再送の 409 応答形")
class SystemAdminEmailOutboxRetryPurgedResponseTest {

    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("1", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("payload 消去済みの retry は 409 で error.code を返す")
    void payload消去済みはコード付き409() throws Exception {
        UUID id = UUID.randomUUID();
        EmailOutboxAdminService service = mock(EmailOutboxAdminService.class);
        doThrow(new EmailOutboxValidationException("EMAIL_OUTBOX_PAYLOAD_PURGED", "消去済み"))
                .when(service).retryDeadLetter(eq(id), any(), any(), any());

        MockMvcBuilders.standaloneSetup(new SystemAdminEmailOutboxController(service)).build()
                .perform(post("/api/v1/system-admin/email-outbox/" + id + "/retry"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("EMAIL_OUTBOX_PAYLOAD_PURGED"));
    }
}
