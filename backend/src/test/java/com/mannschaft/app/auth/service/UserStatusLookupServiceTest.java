package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** {@link UserStatusLookupService} の存在確認・表示名一括取得（CMP-261201-2239）。 */
@ExtendWith(MockitoExtension.class)
@DisplayName("UserStatusLookupService 単体テスト")
class UserStatusLookupServiceTest {

    @Mock private UserRepository userRepository;
    @InjectMocks private UserStatusLookupService service;

    private static UserRepository.MemberSummary summary(Long id, String name) {
        UserRepository.MemberSummary s = org.mockito.Mockito.mock(UserRepository.MemberSummary.class);
        org.mockito.Mockito.lenient().when(s.getId()).thenReturn(id);
        org.mockito.Mockito.lenient().when(s.getDisplayName()).thenReturn(name);
        return s;
    }

    @Test
    @DisplayName("exists: null・0 以下は問い合わせずに false")
    void existsRejectsNonPositiveWithoutQuery() {
        assertThat(service.exists(null)).isFalse();
        assertThat(service.exists(0L)).isFalse();
        assertThat(service.exists(-1L)).isFalse();
        verify(userRepository, never()).findMemberSummaryById(org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("exists: 存在すれば true、存在しない（論理削除含む）なら false")
    void existsReflectsRepository() {
        UserRepository.MemberSummary a = summary(5L, "A");
        given(userRepository.findMemberSummaryById(5L)).willReturn(Optional.of(a));
        given(userRepository.findMemberSummaryById(6L)).willReturn(Optional.empty());

        assertThat(service.exists(5L)).isTrue();
        assertThat(service.exists(6L)).isFalse();
    }

    @Test
    @DisplayName("findDisplayNames: null・0 以下・重複を除いて 1 回で引き、解決できた ID だけを返す")
    void findDisplayNamesBatches() {
        UserRepository.MemberSummary a = summary(5L, "選手A");
        given(userRepository.findMemberSummariesByIds(List.of(5L, 7L))).willReturn(List.of(a));

        Map<Long, String> names = service.findDisplayNames(Arrays.asList(5L, null, 0L, 5L, 7L, -2L));

        assertThat(names).containsOnlyKeys(5L).containsEntry(5L, "選手A");
    }

    @Test
    @DisplayName("findDisplayNames: 問い合わせ対象が無ければクエリを出さず空マップ")
    void findDisplayNamesEmpty() {
        assertThat(service.findDisplayNames(Arrays.asList(null, 0L))).isEmpty();
        verify(userRepository, never()).findMemberSummariesByIds(anyList());
    }
}
