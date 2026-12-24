package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.dto.ReplyResponse;
import com.mannschaft.app.common.NameResolverService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;

@ExtendWith(MockitoExtension.class)
class BulletinReplyWithdrawnAuthorTest {
    @Mock private NameResolverService names;
    @Mock private com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup lookup;
    @Mock private com.mannschaft.app.common.i18n.WithdrawnAuthorLabel label;
    @InjectMocks private BulletinReplyResponseEnricher enricher;

    @Test
    void missingAuthorDoesNotExposeIdentityAndKeepsBody() {
        given(names.resolveUserDisplayNames(any())).willReturn(Map.of());
        given(names.resolveUserAvatarUrls(any())).willReturn(Map.of(123L, "old-avatar"));
        given(lookup.findWithdrawn(any())).willReturn(java.util.Set.of(123L));
        given(label.get()).willReturn("名無しさん");
        var reply = ReplyResponse.builder().authorId(123L).body("本文").build();
        var result = enricher.enrich(reply);
        assertThat(result.getBody()).isEqualTo("本文");
        assertThat(result.getAuthorId()).isNull();
        assertThat(result.getAuthor().getId()).isNull();
        assertThat(result.getAuthor().getDisplayName()).isEqualTo("名無しさん");
        assertThat(result.getAuthor().getAvatarUrl()).isNull();
    }
}
