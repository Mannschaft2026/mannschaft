package com.mannschaft.app.contact.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.contact.repository.ContactRequestRepository;
import com.mannschaft.app.dashboard.service.ContactFolderRegistrationQueryService;
import com.mannschaft.app.user.service.UserBlockQueryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ContactRelationQueryService} の単体テスト（CMP-261231-2005）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ContactRelationQueryService 単体テスト")
class ContactRelationQueryServiceTest {

    private static final Long ME = 1L;

    @Mock private ContactRequestRepository contactRequestRepository;
    @Mock private UserStatusLookupService userStatusLookupService;
    @Mock private UserBlockQueryService userBlockQueryService;
    @Mock private ContactFolderRegistrationQueryService contactFolderRegistrationQueryService;

    @InjectMocks private ContactRelationQueryService service;

    @Test
    @DisplayName("候補が空・null・自分自身だけなら、何も照会せず空を返す")
    void 候補が無ければ照会しない() {
        assertThat(service.findRelatedUserIds(ME, List.of())).isEmpty();
        assertThat(service.findRelatedUserIds(ME, Arrays.asList(null, ME))).isEmpty();
        // 返る集合は contains(null) を受け付ける
        assertThat(service.findRelatedUserIds(ME, List.of()).contains(null)).isFalse();

        verifyNoInteractions(contactRequestRepository, userStatusLookupService, userBlockQueryService,
                contactFolderRegistrationQueryService);
    }

    @Test
    @DisplayName("実在しない相手だけなら、関係の照会をせず空を返す")
    void 実在しない相手() {
        given(userStatusLookupService.filterExisting(Set.of(2L))).willReturn(new HashSet<>());

        assertThat(service.findRelatedUserIds(ME, List.of(2L))).isEmpty();

        verifyNoInteractions(contactRequestRepository, contactFolderRegistrationQueryService);
    }

    @Test
    @DisplayName("ブロック中の相手を除き、承認済みの申請(a)か相手側の登録(b)がある相手だけを返す")
    void ブロックを除きaかbを満たす相手() {
        // 2: (a)、3: (b)、4: 関係なし、5: 記録はあるがブロック中
        given(userStatusLookupService.filterExisting(Set.of(2L, 3L, 4L, 5L)))
                .willReturn(new HashSet<>(Set.of(2L, 3L, 4L, 5L)));
        given(userBlockQueryService.findBlockedCounterparts(ME, Set.of(2L, 3L, 4L, 5L))).willReturn(Set.of(5L));
        given(contactRequestRepository.findAcceptedCounterpartIds(ME, Set.of(2L, 3L, 4L)))
                .willReturn(List.of(2L, 2L));
        given(contactFolderRegistrationQueryService.findOwnersRegistering(Set.of(2L, 3L, 4L), ME))
                .willReturn(Set.of(3L));

        assertThat(service.findRelatedUserIds(ME, Arrays.asList(2L, 3L, 4L, 5L, 2L, null, ME)))
                .containsExactlyInAnyOrder(2L, 3L);
    }
}
