package com.mannschaft.app.common.storage.acl;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.visibility.api.StorageClaimedIdentityReaderApi;
import com.mannschaft.app.visibility.api.StorageClaimedIdentityReaderApi.ClaimBinding;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 既存の永続アップロード識別子の照会を維持する互換窓口。 */
@Service
@TransitionalBridge(reason = "visibility所有claimed identityへの互換入口", removalLane = "L5")
public class StorageClaimedIdentityReader {
    private final StorageClaimedIdentityReaderApi api;

    public StorageClaimedIdentityReader(JdbcTemplate jdbc) {
        this(new StorageClaimedIdentityReaderApi(jdbc));
    }

    @Autowired
    private StorageClaimedIdentityReader(StorageClaimedIdentityReaderApi api) {
        this.api = api;
    }

    /** 既存の検証済み ACL 値を所有側の照会条件へ変換する。 */
    public Optional<UUID> currentClaimedIdentity(String fileKey, Long owner, StorageAclScope scope,
            StorageAclContentReference parent, StorageAclAttachmentBinding binding) {
        ClaimBinding claim = scope == null || parent == null || binding == null ? null
                : new ClaimBinding(scope.type().name(), scope.scopeKey(), parent.type(), parent.key(),
                        binding.type(), binding.key());
        return api.currentClaimedIdentity(fileKey, owner, claim);
    }
}
