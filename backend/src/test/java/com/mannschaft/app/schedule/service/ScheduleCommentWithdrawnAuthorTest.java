package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class ScheduleCommentWithdrawnAuthorTest {
    @Mock private NameResolverService names;
    @Mock private SharedAuthorWithdrawalLookup lookup;
    @Mock private WithdrawnAuthorLabel label;
    @InjectMocks private ScheduleCommentService service;

    @Test
    void withdrawalHidesOldIdentityButPreservesOtherAuthors() {
        Set<Long> ids = Set.of(1L, 2L, 0L);
        given(names.resolveUserDisplayNames(ids)).willReturn(Map.of(1L, "現役", 2L, "旧名"));
        given(names.resolveUserAvatarUrls(ids)).willReturn(Map.of(2L, "旧画像"));
        given(lookup.findWithdrawn(ids)).willReturn(Set.of(0L, 2L));
        given(label.get()).willReturn("名無しさん");
        var authors = service.loadCommentAuthors(ids);
        assertThat(authors.get(1L).displayName()).isEqualTo("現役");
        for (Long id : Set.of(0L, 2L)) {
            assertThat(authors.get(id).userId()).isNull();
            assertThat(authors.get(id).displayName()).isEqualTo("名無しさん");
            assertThat(authors.get(id).avatarUrl()).isNull();
        }
    }
}
