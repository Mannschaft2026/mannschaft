package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.dto.ThreadResponse;
import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class BulletinThreadAuthorMaskerTest {
    @Mock private SharedAuthorWithdrawalLookup lookup;
    @Mock private WithdrawnAuthorLabel label;
    @InjectMocks private BulletinThreadAuthorMasker masker;

    @Test
    void pageHidesWithdrawnIdentityAndPreservesBodyAndSystemAuthor() {
        var old = ThreadResponse.builder().body("本文").author(new ThreadResponse.AuthorDto(7L, "旧名", "旧画像")).build();
        var system = ThreadResponse.builder().body("システム").author(new ThreadResponse.AuthorDto(null, null, null)).build();
        given(lookup.findWithdrawn(Set.of(7L))).willReturn(Set.of(7L));
        given(label.get()).willReturn("名無しさん");
        var result = masker.mask(List.of(old, old, system));
        verify(lookup).findWithdrawn(Set.of(7L));
        assertThat(result.get(0).getBody()).isEqualTo("本文");
        assertThat(result.get(0).getAuthor()).isEqualTo(new ThreadResponse.AuthorDto(null, "名無しさん", null));
        assertThat(result.get(2).getAuthor()).isEqualTo(system.getAuthor());
    }
}
