package com.mannschaft.app.admin.controller;

import com.mannschaft.app.mail.outbox.EmailOutboxAdminService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** CMP-261230-1648 ALIC-1: 一覧 API の {@code toAddress} クエリが Service へ届く（Docker 不要）。 */
@DisplayName("CMP-261230-1648 メール outbox 一覧の宛先クエリ")
class SystemAdminEmailOutboxListQueryTest {

    @Test
    @DisplayName("toAddress クエリを Service の絞り込みへ渡す")
    void toAddressを渡す() throws Exception {
        EmailOutboxAdminService service = mock(EmailOutboxAdminService.class);

        MockMvcBuilders.standaloneSetup(new SystemAdminEmailOutboxController(service))
                .setCustomArgumentResolvers(new PageableHandlerMethodArgumentResolver())
                .build()
                .perform(get("/api/v1/system-admin/email-outbox").param("toAddress", "a+b@example.com"))
                .andExpect(status().isOk());

        verify(service).listOutbox(isNull(), isNull(), isNull(), isNull(), eq("a+b@example.com"), any(Pageable.class));
    }
}
