package com.mannschaft.app.circulation;

import com.mannschaft.app.circulation.entity.CirculationAttachmentEntity;
import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.repository.CirculationAttachmentRepository;
import com.mannschaft.app.circulation.repository.CirculationDocumentRepository;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclEntity;
import com.mannschaft.app.common.storage.acl.StorageAclMode;
import com.mannschaft.app.common.storage.acl.StorageAclRepository;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclStatus;
import com.mannschaft.app.config.DataSourceContextHolder;
import com.mannschaft.app.config.DataSourceType;
import com.mannschaft.app.config.ReplicaRoutingAspect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CMP-261225-1536: 添付ダウンロードの参照先が PRIMARY のままであること。
 *
 * <p>一覧はプライマリを読むため、ダウンロードだけがレプリカを読むと、登録直後の添付が一覧に出るのに 404 になる。
 * 実 {@link ReplicaRoutingAspect} を通したプロキシで、照会時点のルーティング指定を観測する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261225-1536 回覧添付のダウンロードはレプリカへ振り分けない")
class CirculationAttachmentDownloadReadRoutingTest {

    @Mock private CirculationDocumentRepository documentRepository;
    @Mock private CirculationAttachmentRepository attachmentRepository;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private StorageAccessService storageAccessService;
    @Mock private R2StorageService r2StorageService;
    @InjectMocks private CirculationService circulationService;

    /** 照会のたびに記録するルーティング指定。 */
    private final List<DataSourceType> observed = new ArrayList<>();

    @BeforeEach
    void ログイン中の利用者を置く() {
        SecurityContextHolder.getContext()
                .setAuthentication(new UsernamePasswordAuthenticationToken("9", null, List.of()));
    }

    @AfterEach
    void 後始末() {
        SecurityContextHolder.clearContext();
        DataSourceContextHolder.clear();
    }

    @Test
    @DisplayName("generateAttachmentDownloadUrl の照会は REPLICA へ向かない")
    void 回覧サービスの照会はプライマリ() {
        CirculationDocumentEntity document = mock(CirculationDocumentEntity.class);
        when(document.getScopeType()).thenReturn("TEAM");
        when(document.getScopeId()).thenReturn(5L);
        CirculationAttachmentEntity attachment = mock(CirculationAttachmentEntity.class);
        when(attachment.getFileKey()).thenReturn("circulation/55/a");
        when(attachment.getOriginalFilename()).thenReturn("a.pdf");
        when(scopeContentAccessGate.isScopeAdminOrAbove(9L, 5L, "TEAM")).thenReturn(true);
        when(documentRepository.findById(55L)).thenAnswer(inv -> record(Optional.of(document)));
        when(attachmentRepository.findByIdAndDocumentId(1L, 55L))
                .thenAnswer(inv -> record(Optional.of(attachment)));
        when(storageAccessService.generateDownloadUrl(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> record("https://storage.invalid/a"));

        routed(circulationService).generateAttachmentDownloadUrl(55L, 1L);

        assertThat(observed).hasSize(3).containsOnly(DataSourceType.PRIMARY);
    }

    @Test
    @DisplayName("保存名つき generateDownloadUrl の照会は REPLICA へ向かない")
    void 保存名つきダウンロードの照会はプライマリ() {
        StorageAclRepository repository = mock(StorageAclRepository.class);
        StorageService storageService = mock(StorageService.class);
        StorageAclScope scope = StorageAclScope.team(5L);
        StorageAclContentReference parent = new StorageAclContentReference("CIRCULATION_DOCUMENT", "55");
        StorageAclAttachmentBinding binding = new StorageAclAttachmentBinding("CIRCULATION_ATTACHMENT", "1");
        StorageAclEntity acl = mock(StorageAclEntity.class);
        when(acl.getStatus()).thenReturn(StorageAclStatus.CLAIMED);
        when(acl.getAclMode()).thenReturn(StorageAclMode.CONTENT_BOUND);
        when(acl.getScopeType()).thenReturn(scope.type());
        when(acl.getScopeKey()).thenReturn(scope.scopeKey());
        when(acl.getParentContentReferenceType()).thenReturn(parent.type());
        when(acl.getParentContentReferenceKey()).thenReturn(parent.key());
        when(acl.getAttachmentBindingType()).thenReturn(binding.type());
        when(acl.getAttachmentBindingKey()).thenReturn(binding.key());
        when(repository.findByFileKey("circulation/55/a")).thenAnswer(inv -> record(Optional.of(acl)));

        routed(new StorageAccessService(repository, storageService)).generateDownloadUrl(
                "circulation/55/a", scope, parent, binding, Duration.ofMinutes(5), "a.pdf",
                key -> record(true));

        assertThat(observed).hasSize(2).containsOnly(DataSourceType.PRIMARY);
    }

    private <T> T record(T value) {
        observed.add(DataSourceContextHolder.getDataSourceType());
        return value;
    }

    private static <T> T routed(T target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAspect(new ReplicaRoutingAspect());
        return factory.getProxy();
    }
}
