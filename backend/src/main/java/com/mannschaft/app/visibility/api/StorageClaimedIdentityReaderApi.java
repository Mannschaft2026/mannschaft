package com.mannschaft.app.visibility.api;

import com.mannschaft.app.visibility.service.StorageClaimedIdentityReader;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 既存claim後の同じトランザクションで永続アップロード識別子を照会する窓口。 */
@Service
public final class StorageClaimedIdentityReaderApi {
    private final StorageClaimedIdentityReader reader;

    public StorageClaimedIdentityReaderApi(JdbcTemplate jdbc) {
        this.reader = new StorageClaimedIdentityReader(jdbc);
    }

    /** 既存claimの照会条件が一致した場合に限り、永続識別子を返す。 */
    public Optional<UUID> currentClaimedIdentity(String fileKey, Long owner, ClaimBinding binding) {
        return reader.currentClaimedIdentity(fileKey, owner, binding);
    }

    /** 正規化済みの所有スコープと、親コンテンツ・添付束縛の照会条件。 */
    public record ClaimBinding(String scopeType, String scopeKey, String parentType, String parentKey,
            String attachmentType, String attachmentKey) {
        private static final int MAX_REFERENCE_LENGTH = 64;

        public ClaimBinding {
            if (!isCanonicalScope(scopeType, scopeKey)
                    || !isReferenceValue(parentType) || !isReferenceValue(parentKey)
                    || !isReferenceValue(attachmentType) || !isReferenceValue(attachmentKey)) {
                throw new IllegalArgumentException("Invalid claim binding");
            }
        }

        private static boolean isCanonicalScope(String type, String key) {
            if (type == null || key == null) {
                return false;
            }
            try {
                return switch (type) {
                    case "TEAM", "ORGANIZATION", "TOURNAMENT", "TOURNAMENT_DIVISION", "PERSONAL", "PUBLIC" -> {
                        long id = Long.parseLong(key);
                        yield id > 0 && Long.toString(id).equals(key);
                    }
                    case "VILLAGE" -> UUID.fromString(key).toString().equals(key);
                    default -> false;
                };
            } catch (IllegalArgumentException invalid) {
                return false;
            }
        }

        private static boolean isReferenceValue(String value) {
            return value != null && !value.isBlank() && value.length() <= MAX_REFERENCE_LENGTH
                    && value.chars().allMatch(character -> character >= 0x20 && character <= 0x7e);
        }
    }
}
