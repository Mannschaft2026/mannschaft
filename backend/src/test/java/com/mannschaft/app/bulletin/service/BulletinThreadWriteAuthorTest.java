package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.common.i18n.SharedAuthorWithdrawalLookup;
import com.mannschaft.app.common.i18n.WithdrawnAuthorLabel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BulletinThreadWriteAuthorTest {
    @Mock private SharedAuthorWithdrawalLookup lookup;
    @Mock private WithdrawnAuthorLabel label;
    @InjectMocks private BulletinThreadWriteAuthor author;

    @Test
    void deniedPrecheckDoesNotLookup() {
        var denied = new IllegalStateException("denied");
        assertThatThrownBy(() -> author.prepare(() -> { throw denied; })).isSameAs(denied);
        verifyNoInteractions(lookup, label);
    }

    @Test
    void lookupFailurePreventsWrite() {
        var failure = new IllegalStateException("lookup failed");
        when(lookup.findWithdrawn(Set.of(7L))).thenThrow(failure);
        Runnable write = mock(Runnable.class);
        assertThatThrownBy(() -> { author.prepare(() -> 7L); write.run(); }).isSameAs(failure);
        verifyNoInteractions(write);
    }
}
