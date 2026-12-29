package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SurveyRespondentQueryServiceTest {
    @Mock UserRepository userRepository;
    @InjectMocks SurveyRespondentQueryService service;

    @Test
    void 姓名のnullと取得順を保持しアバターは要求時のみ含む() {
        UserEntity first = UserEntity.builder().lastName(null).firstName("名").avatarUrl("avatar").build();
        UserEntity second = UserEntity.builder().lastName("姓").firstName(null).build();
        ReflectionTestUtils.setField(first, "id", 2L);
        ReflectionTestUtils.setField(second, "id", 1L);
        when(userRepository.findAllById(List.of(1L, 2L))).thenReturn(List.of(first, second));
        assertThat(service.findByIds(List.of(1L, 2L), true)).containsExactly(
                new SurveyRespondentQueryService.Respondent(2L, null, "名", "avatar"),
                new SurveyRespondentQueryService.Respondent(1L, "姓", null, null));
        assertThat(service.findByIds(List.of(1L, 2L), false)).containsExactly(
                new SurveyRespondentQueryService.Respondent(2L, null, "名", null),
                new SurveyRespondentQueryService.Respondent(1L, "姓", null, null));
    }

    @Test
    void 空集合では問い合わせない() {
        assertThat(service.findByIds(List.of(), true)).isEmpty();
        verifyNoInteractions(userRepository);
    }
}
