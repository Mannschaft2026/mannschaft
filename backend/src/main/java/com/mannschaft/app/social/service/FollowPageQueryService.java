package com.mannschaft.app.social.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.social.SocialMapper;
import com.mannschaft.app.social.FollowerType;
import java.util.EnumSet;
import com.mannschaft.app.social.dto.FollowResponse;
import com.mannschaft.app.social.entity.FollowEntity;
import com.mannschaft.app.social.repository.FollowRepository;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import lombok.RequiredArgsConstructor;
import com.mannschaft.app.common.paging.PageRequests;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** social内だけで関係行を読む。公開表示の他ドメイン照会は取引外のReaderが行う。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FollowPageQueryService {
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_CURSOR_LENGTH = 512;
    private static final int MYSQL_MIN_YEAR = 1000;
    private static final int MYSQL_MAX_YEAR = 9999;
    private static final int NANOS_PER_MICROSECOND = 1000;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final FollowRepository followRepository;
    private final SocialMapper socialMapper;

    public CursorPagedResponse<FollowResponse> list(Long userId, boolean following, boolean usersOnly,
            int size, int maximum, String cursor) {
        int limit = size <= 0 ? DEFAULT_SIZE : Math.min(size, maximum);
        Position position = decode(cursor);
        // 公開上限+1を内部取得上限として明示し、共通既定100で再制限しない。
        var pageable = PageRequests.of(0, limit + 1, limit + 1);
        var allowedTypes = usersOnly ? EnumSet.of(FollowerType.USER) : EnumSet.allOf(FollowerType.class);
        List<FollowEntity> rows;
        if (position.createdAt() == null) {
            rows = following ? followRepository.findFollowingFirst(userId, allowedTypes, pageable)
                    : followRepository.findFollowersFirst(userId, allowedTypes, pageable);
        } else {
            // 列の束縛はサーバー基準ゾーンの壁時計（PrePersist が入れる値と同じ基準）へ戻す。
            var before = LocalDateTime.ofInstant(position.createdAt(), UserZoneLocalDateTimeParser.SERVER_ZONE);
            rows = following
                    ? followRepository.findFollowingBefore(userId, allowedTypes, before, position.id(), pageable)
                    : followRepository.findFollowersBefore(userId, allowedTypes, before, position.id(), pageable);
        }
        boolean hasNext = rows.size() > limit;
        List<FollowEntity> page = hasNext ? rows.subList(0, limit) : rows;
        String next = hasNext ? encode(page.getLast()) : null;
        return CursorPagedResponse.of(socialMapper.toFollowResponseList(page),
                new CursorPagedResponse.CursorMeta(next, hasNext, limit));
    }

    private Position decode(String cursor) {
        if (cursor == null) return new Position(null, null);
        try {
            if (cursor.isEmpty() || cursor.length() > MAX_CURSOR_LENGTH || !cursor.matches("[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException();
            }
            JsonNode node = MAPPER.readTree(Base64.getUrlDecoder().decode(cursor));
            if (node == null || !node.isObject() || node.size() != 2
                    || !node.has("createdAt") || !node.get("createdAt").isTextual()
                    || !node.has("id") || !node.get("id").isIntegralNumber()
                    || !node.get("id").canConvertToLong() || node.get("id").longValue() <= 0) {
                throw new IllegalArgumentException();
            }
            LocalDateTime at = LocalDateTime.parse(node.get("createdAt").textValue());
            if (at.getYear() < MYSQL_MIN_YEAR || at.getYear() > MYSQL_MAX_YEAR
                    || at.getNano() % NANOS_PER_MICROSECOND != 0) {
                throw new IllegalArgumentException();
            }
            return new Position(at.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant(),
                    node.get("id").longValue());
        } catch (RuntimeException | java.io.IOException ex) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    private String encode(FollowEntity row) {
        var node = MAPPER.createObjectNode();
        node.put("createdAt", row.getCreatedAt().toString());
        node.put("id", row.getId());
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MAPPER.writeValueAsBytes(node));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("フォロー一覧カーソルを生成できません", ex);
        }
    }

    private record Position(Instant createdAt, Long id) {}
}
