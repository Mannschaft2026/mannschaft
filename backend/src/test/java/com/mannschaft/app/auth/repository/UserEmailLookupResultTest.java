package com.mannschaft.app.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.entity.UserEntity;
import java.util.List;
import org.junit.jupiter.api.Test;

class UserEmailLookupResultTest {
    @Test
    void acceptsEmptyAndSameUserButRejectsDifferentUsers() {
        UserEntity first = UserEntity.builder().id(1L).build();
        UserEntity same = UserEntity.builder().id(1L).build();
        UserEntity other = UserEntity.builder().id(2L).build();
        assertThat(UserEmailLookupResult.resolve(List.of())).isEmpty();
        assertThat(UserEmailLookupResult.resolve(List.of(first, same))).contains(first);
        assertThatThrownBy(() -> UserEmailLookupResult.resolve(List.of(first, other)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> UserEmailLookupResult.resolve(List.of(UserEntity.builder().build())))
                .isInstanceOf(IllegalStateException.class);
    }
}
