package com.mannschaft.app.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

@DisplayName("個人データの出力に渡す通知（CMP-261231-2120）")
class NotificationPersonalDataServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    @DisplayName("出力の項目と値は、通知の行をそのまま直列化していた従来の形と同じ（列を足したらここで気づく）")
    void 出力の形は従来と同じ() {
        NotificationEntity row = NotificationEntity.builder().id(1L).userId(2L).notificationType("TODO")
                .title("題名").body("本文").sourceType("TODO").sourceId(3L).scopeType(NotificationScopeType.PERSONAL)
                .actionUrl("/todos/3").isRead(true).readAt(LocalDateTime.of(2027, 1, 1, 9, 0))
                .createdAt(LocalDateTime.of(2026, 12, 31, 9, 0)).build();
        NotificationRepository repository = mock(NotificationRepository.class);
        given(repository.findAllByUserIdForExport(2L)).willReturn(List.of(row));

        JsonNode actual = MAPPER.valueToTree(new NotificationPersonalDataService(repository).collectForExport(2L));

        assertThat(actual).isEqualTo(MAPPER.valueToTree(List.of(row)));
    }
}
