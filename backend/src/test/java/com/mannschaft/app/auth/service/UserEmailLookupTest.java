package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class UserEmailLookupTest {
    @Test
    void bothSlotsUseOneDatabaseWeightAndRespectActiveSlot() {
        byte[] oldKey = new byte[32];
        byte[] nextKey = new byte[32];
        Arrays.fill(oldKey, (byte) 1);
        Arrays.fill(nextKey, (byte) 2);
        var keys = new UserEmailKeySet(new byte[32], "v1", oldKey, "v2", nextKey);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(byte[].class), eq("sample@example.test")))
                .thenReturn(new byte[]{1, 2, 3});
        var lookup = new UserEmailLookup(jdbc, keys);
        var a = lookup.dualValues("sample@example.test", UserEmailLookup.Slot.A);
        var b = lookup.dualValues("sample@example.test", UserEmailLookup.Slot.B);
        assertThat(a.a()).isNotEqualTo(a.b());
        assertThat(a.a()).isEqualTo(b.b()).isEqualTo(lookup.key("sample@example.test"));
        assertThat(a.b()).isEqualTo(b.a());
        verify(jdbc, times(3)).queryForObject(anyString(), eq(byte[].class), eq("sample@example.test"));
    }

    @Test
    void noNextKeyFailsWithoutWritingAndNullStaysNull() {
        var keys = new UserEmailKeySet(new byte[32], "v1", new byte[32], null, null);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(byte[].class), eq("sample@example.test")))
                .thenReturn(new byte[]{1});
        var lookup = new UserEmailLookup(jdbc, keys);
        assertThat(lookup.dualValues(null, UserEmailLookup.Slot.A))
                .isEqualTo(new UserEmailLookup.SlotValues(null, null));
        assertThatThrownBy(() -> lookup.dualValues("sample@example.test", UserEmailLookup.Slot.A))
                .isInstanceOf(IllegalStateException.class);
    }
}
