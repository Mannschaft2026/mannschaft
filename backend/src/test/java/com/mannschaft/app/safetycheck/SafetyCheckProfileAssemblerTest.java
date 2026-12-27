package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultItemResponse;
import com.mannschaft.app.safetycheck.dto.SafetyCheckResultsResponse;
import com.mannschaft.app.safetycheck.dto.SafetyResponseResponse;
import com.mannschaft.app.safetycheck.dto.UnrespondedUserResponse;
import com.mannschaft.app.safetycheck.service.SafetyCheckProfileAssembler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.BDDMockito.given;

/**
 * {@link SafetyCheckProfileAssembler} の単体テスト（CMP-261226-0027）。
 *
 * <p>アバターの表示用 URL は署名に認証情報が要り、無い環境（CI）では null に縮退する。
 * 正しい人に正しい URL が付くことは、環境に依らないここで確かめる。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("SafetyCheckProfileAssembler 単体テスト")
class SafetyCheckProfileAssemblerTest {

    private static final List<Long> USER_IDS = List.of(30L, 10L, 20L);

    @Mock
    private NameResolverService nameResolverService;

    @InjectMocks
    private SafetyCheckProfileAssembler assembler;

    /** 30=氏名とアバターあり、10=アバター未設定、20=利用者が既に存在しない。 */
    @BeforeEach
    void setUp() {
        given(nameResolverService.resolveUserDisplayNames(USER_IDS)).willReturn(Map.of(30L, "三郎", 10L, "一郎"));
        given(nameResolverService.resolveUserAvatarUrls(USER_IDS)).willReturn(Map.of(30L, "https://signed.example/30"));
    }

    @Test
    @DisplayName("回答ごとに本人の氏名とアバターが付き、件数と並び順は変わらない")
    void 結果に回答者の情報が付く() {
        List<SafetyCheckResultItemResponse> items = USER_IDS.stream().map(userId -> new SafetyCheckResultItemResponse(
                new SafetyResponseResponse(userId + 100, 1L, userId, "SAFE", null, null, false, null, null, null),
                null, null)).toList();

        SafetyCheckResultsResponse actual = assembler.withRespondentProfiles(
                new SafetyCheckResultsResponse(1L, 5, 3L, 3L, 0L, 0L, 2L, items));

        assertThat(actual.getResponses())
                .extracting(SafetyCheckResultItemResponse::getUserId, SafetyCheckResultItemResponse::getDisplayName,
                        SafetyCheckResultItemResponse::getAvatarUrl)
                .containsExactly(tuple(30L, "三郎", "https://signed.example/30"), tuple(10L, "一郎", null),
                        tuple(20L, "", null));
        assertThat(actual.getRespondedCount()).isEqualTo(3L);
        assertThat(actual.getUnrespondedCount()).isEqualTo(2L);
    }

    @Test
    @DisplayName("未回答者にも本人の氏名とアバターが付き、並び順は変わらない")
    void 未回答者の情報が付く() {
        assertThat(assembler.toUnrespondedUsers(USER_IDS))
                .extracting(UnrespondedUserResponse::getUserId, UnrespondedUserResponse::getDisplayName,
                        UnrespondedUserResponse::getAvatarUrl)
                .containsExactly(tuple(30L, "三郎", "https://signed.example/30"), tuple(10L, "一郎", null),
                        tuple(20L, "", null));
    }
}
