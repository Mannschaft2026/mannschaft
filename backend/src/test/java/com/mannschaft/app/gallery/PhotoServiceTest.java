package com.mannschaft.app.gallery;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAccessService;
import com.mannschaft.app.common.storage.acl.StorageAclDownloadRequest;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.storage.quota.StorageFeatureType;
import com.mannschaft.app.common.storage.quota.StorageQuotaService;
import com.mannschaft.app.common.storage.quota.StorageScopeType;
import com.mannschaft.app.gallery.dto.UploadPhotosRequest;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.VisibilityDecision;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.gallery.service.PhotoAlbumService;
import com.mannschaft.app.gallery.service.GalleryStorageAcl;
import com.mannschaft.app.gallery.service.PhotoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.verify;

/**
 * {@link PhotoService} の単体テスト。
 *
 * <p>F13 Phase 4-δ: uploadPhotos での recordUpload・deletePhoto での recordDeletion 呼び出し検証を追加。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PhotoService 単体テスト")
class PhotoServiceTest {

    @Mock private PhotoRepository photoRepository;
    @Mock private PhotoAlbumRepository albumRepository;
    @Mock private GalleryMapper galleryMapper;
    @Mock private R2StorageService r2StorageService;
    @Mock private DomainEventPublisher eventPublisher;
    @Mock private StorageQuotaService storageQuotaService;
    /** F00 Phase E-5: ContentVisibilityChecker モック追加。 */
    @Mock private ContentVisibilityChecker contentVisibilityChecker;
    /** 認可根治戦役 Wave3-B5: 書込CRUD/DL の scope 認可用モック。 */
    @Mock private AccessControlService accessControlService;
    /** CMP-261124-0159: チーム公開範囲の閲覧上限（共通の門）。 */
    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    /** CMP-028 Phase B: PhotoAlbumService の可視レベル解決に必要なモック。 */
    @Mock private com.mannschaft.app.common.visibility.MembershipBatchQueryService membershipBatchQueryService;

    @Mock private StorageAccessService storageAccessService;
    @Mock private StorageAclService storageAclService;

    private PhotoAlbumService albumService;
    private PhotoService service;

    @BeforeEach
    void setUp() {
        albumService = new PhotoAlbumService(albumRepository, galleryMapper, contentVisibilityChecker,
                accessControlService, membershipBatchQueryService, photoRepository);
        // 公開範囲の判定は通る前提（見られない場合は GalleryAlbumVisibilityContractIT が実 DB で確かめる）
        org.mockito.Mockito.lenient()
                .when(contentVisibilityChecker.decide(eq(ReferenceType.PHOTO_ALBUM), anyLong(), anyLong()))
                .thenAnswer(call -> VisibilityDecision.allow(ReferenceType.PHOTO_ALBUM, call.getArgument(1)));
        service = new PhotoService(photoRepository, albumRepository, albumService,
                galleryMapper, r2StorageService, eventPublisher, storageQuotaService, accessControlService,
                scopeContentAccessGate, new GalleryStorageAcl(storageAccessService, storageAclService),
                storageAclService, storageAccessService);
    }

    /** 保存先台帳に発行済みのキーがあり、実体も置かれている状態。 */
    private void givenIssuedAndStored(String key) {
        given(storageAclService.requireIssued(eq(key), eq(USER_ID), any(), any())).willReturn(
                new StorageAclService.IssuedKey(key, USER_ID, "image/jpeg"));
        given(r2StorageService.objectExists(key)).willReturn(true);
    }

    private static final Long ALBUM_ID = 1L;
    private static final Long PHOTO_ID = 10L;
    private static final Long USER_ID = 100L;

    @Nested
    @DisplayName("uploadPhotos")
    class UploadPhotos {

        @Test
        @DisplayName("異常系: バッチ上限超過でGALLERY_010例外")
        void アップロード_バッチ上限超過_例外() {
            List<UploadPhotosRequest.PhotoItem> items = new ArrayList<>();
            for (int i = 0; i < 21; i++) {
                items.add(new UploadPhotosRequest.PhotoItem(
                        "key" + i, "file" + i + ".jpg", 1000L, "image/jpeg", null, null, null));
            }
            UploadPhotosRequest request = new UploadPhotosRequest(items);

            assertThatThrownBy(() -> service.uploadPhotos(ALBUM_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GALLERY_010"));
        }

        @Test
        @DisplayName("異常系: ファイルサイズ超過でGALLERY_005例外")
        void アップロード_サイズ超過_例外() {
            PhotoAlbumEntity album = PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a")
                    .allowMemberUpload(true).build();
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(Optional.of(album));

            UploadPhotosRequest.PhotoItem item = new UploadPhotosRequest.PhotoItem(
                    "key1", "file.jpg", 101L * 1024 * 1024, "image/jpeg", null, null, null); // 101MB
            UploadPhotosRequest request = new UploadPhotosRequest(List.of(item));

            assertThatThrownBy(() -> service.uploadPhotos(ALBUM_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GALLERY_005"));
        }

        @Test
        @DisplayName("正常系: PHOTO タイプでエンティティ保存される")
        void アップロード_写真_正常() {
            PhotoAlbumEntity album = PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a").photoCount(0)
                    .allowMemberUpload(true).build();
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(Optional.of(album));
            given(albumRepository.sumPhotoCountByTeamId(1L)).willReturn(0);

            PhotoEntity savedEntity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/photo-uuid.jpg")
                    .originalFilename("test.jpg").mediaType(GalleryMediaType.PHOTO)
                    .processingStatus(GalleryProcessingStatus.READY).build();
            given(photoRepository.save(any(PhotoEntity.class))).willReturn(savedEntity);

            givenIssuedAndStored("gallery/TEAM/1/album-1/photo-uuid.jpg");
            UploadPhotosRequest.PhotoItem item = new UploadPhotosRequest.PhotoItem(
                    "gallery/TEAM/1/album-1/photo-uuid.jpg", "test.jpg", 1024L, "image/jpeg",
                    null, "PHOTO", null);
            UploadPhotosRequest request = new UploadPhotosRequest(List.of(item));

            var response = service.uploadPhotos(ALBUM_ID, USER_ID, request);

            assertThat(response.getUploadedCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("正常系: VIDEO タイプでストレージ確認後保存される")
        void アップロード_動画_正常() {
            PhotoAlbumEntity album = PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a").photoCount(0)
                    .allowMemberUpload(true).build();
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(Optional.of(album));
            given(albumRepository.sumPhotoCountByTeamId(1L)).willReturn(0);
            givenIssuedAndStored("gallery/TEAM/1/album-1/video-uuid.mp4");

            PhotoEntity savedEntity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/video-uuid.mp4")
                    .originalFilename("test.mp4").mediaType(GalleryMediaType.VIDEO)
                    .processingStatus(GalleryProcessingStatus.PENDING).build();
            given(photoRepository.save(any(PhotoEntity.class))).willReturn(savedEntity);

            UploadPhotosRequest.PhotoItem item = new UploadPhotosRequest.PhotoItem(
                    "gallery/TEAM/1/album-1/video-uuid.mp4", "test.mp4", 50 * 1024 * 1024L,
                    "video/mp4", null, "VIDEO", null);
            UploadPhotosRequest request = new UploadPhotosRequest(List.of(item));

            var response = service.uploadPhotos(ALBUM_ID, USER_ID, request);

            assertThat(response.getUploadedCount()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("deletePhoto")
    class DeletePhoto {
        @Test
        @DisplayName("正常系: 写真が削除されイベントが発行される")
        void 削除_正常_イベント発行() {
            PhotoEntity entity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/photo-uuid.jpg")
                    .originalFilename("test.jpg").build();
            given(photoRepository.findAlbumIdById(PHOTO_ID)).willReturn(Optional.of(ALBUM_ID));
            given(photoRepository.findByIdForUpdate(PHOTO_ID)).willReturn(Optional.of(entity));
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(
                    Optional.of(PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a").photoCount(1).build()));
            // 本体のキーが台帳と一致する写真
            given(storageAccessService.filterClaimedContentBoundRequests(any())).willAnswer(call ->
                    call.<List<StorageAclDownloadRequest>>getArgument(0).stream()
                            .filter(request -> request.fileKey() != null).toList());

            service.deletePhoto(PHOTO_ID, USER_ID);

            verify(photoRepository).delete(entity);
            verify(eventPublisher).publish(any(com.mannschaft.app.common.event.DomainEvent.class));
        }

        @Test
        @DisplayName("異常系: 写真不在でGALLERY_002例外")
        void 削除_不在_例外() {
            given(photoRepository.findAlbumIdById(PHOTO_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.deletePhoto(PHOTO_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GALLERY_002"));
        }
    }

    @Nested
    @DisplayName("getPhotoDownloadUrl")
    class GetPhotoDownloadUrl {
        @Test
        @DisplayName("異常系: ダウンロード不許可でGALLERY_004例外")
        void ダウンロード_不許可_例外() {
            PhotoEntity entity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/photo-uuid.jpg")
                    .originalFilename("t.jpg").build();
            given(photoRepository.findById(PHOTO_ID)).willReturn(Optional.of(entity));
            PhotoAlbumEntity album = PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a").allowDownload(false).build();
            given(albumRepository.findById(ALBUM_ID)).willReturn(Optional.of(album));

            assertThatThrownBy(() -> service.getPhotoDownloadUrl(PHOTO_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GALLERY_004"));
        }
    }

    // ==================== F13 Phase 4-δ クォータ統合テスト ====================

    @Nested
    @DisplayName("F13 Phase 4-δ: StorageQuotaService 統合テスト")
    class StorageQuotaIntegration {

        @Test
        @DisplayName("正常系: uploadPhotos でrecordUploadが呼ばれる（TEAMスコープ）")
        void uploadPhotos_recordUpload_呼び出し確認_TEAMスコープ() {
            PhotoAlbumEntity album = PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a").photoCount(0)
                    .allowMemberUpload(true).build();
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(Optional.of(album));
            given(albumRepository.sumPhotoCountByTeamId(1L)).willReturn(0);

            PhotoEntity savedEntity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/photo-uuid.jpg")
                    .originalFilename("test.jpg").fileSize(512L * 1024)
                    .mediaType(GalleryMediaType.PHOTO)
                    .processingStatus(GalleryProcessingStatus.READY).build();
            given(photoRepository.save(any(PhotoEntity.class))).willReturn(savedEntity);

            givenIssuedAndStored("gallery/TEAM/1/album-1/photo-uuid.jpg");
            UploadPhotosRequest.PhotoItem item = new UploadPhotosRequest.PhotoItem(
                    "gallery/TEAM/1/album-1/photo-uuid.jpg", "test.jpg", 512L * 1024,
                    "image/jpeg", null, "PHOTO", null);
            UploadPhotosRequest request = new UploadPhotosRequest(List.of(item));

            service.uploadPhotos(ALBUM_ID, USER_ID, request);

            then(storageQuotaService).should().recordUpload(
                    eq(StorageScopeType.TEAM), eq(1L), eq(512L * 1024),
                    eq(StorageFeatureType.GALLERY), anyString(), any(), eq(USER_ID));
        }

        @Test
        @DisplayName("正常系: deletePhoto でrecordDeletionが呼ばれる（TEAMスコープ）")
        void deletePhoto_recordDeletion_呼び出し確認_TEAMスコープ() {
            PhotoEntity entity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/photo-uuid.jpg")
                    .originalFilename("test.jpg").fileSize(1024L * 1024)
                    .uploadedBy(USER_ID).build();
            given(photoRepository.findAlbumIdById(PHOTO_ID)).willReturn(Optional.of(ALBUM_ID));
            given(photoRepository.findByIdForUpdate(PHOTO_ID)).willReturn(Optional.of(entity));
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(
                    Optional.of(PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a").photoCount(1).build()));

            service.deletePhoto(PHOTO_ID, USER_ID);

            then(storageQuotaService).should().recordDeletion(
                    eq(StorageScopeType.TEAM), eq(1L), eq(1024L * 1024),
                    eq(StorageFeatureType.GALLERY), anyString(), eq(PHOTO_ID), eq(USER_ID));
        }

        @Test
        @DisplayName("正常系: deletePhoto でrecordDeletionが呼ばれる（ORGANIZATIONスコープ）")
        void deletePhoto_recordDeletion_呼び出し確認_ORGANIZATIONスコープ() {
            PhotoEntity entity = PhotoEntity.builder()
                    .id(PHOTO_ID).albumId(ALBUM_ID).r2Key("gallery/ORGANIZATION/2/album-1/photo-uuid.jpg")
                    .originalFilename("test.jpg").fileSize(2048L * 1024)
                    .uploadedBy(USER_ID).build();
            given(photoRepository.findAlbumIdById(PHOTO_ID)).willReturn(Optional.of(ALBUM_ID));
            given(photoRepository.findByIdForUpdate(PHOTO_ID)).willReturn(Optional.of(entity));
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(
                    Optional.of(PhotoAlbumEntity.builder().id(ALBUM_ID).organizationId(2L).title("a").photoCount(1).build()));

            service.deletePhoto(PHOTO_ID, USER_ID);

            then(storageQuotaService).should().recordDeletion(
                    eq(StorageScopeType.ORGANIZATION), eq(2L), eq(2048L * 1024),
                    eq(StorageFeatureType.GALLERY), anyString(), eq(PHOTO_ID), eq(USER_ID));
        }
    }
    @Nested
    @DisplayName("親チーム上限（CMP-261124-0159 AC-0159-18: 写真一覧・画像URL発行）")
    class MembersOnlyCap {

        private void givenTeamAlbum() {
            PhotoAlbumEntity album = PhotoAlbumEntity.builder().id(ALBUM_ID).teamId(1L).title("a")
                    .allowDownload(true).allowMemberUpload(true).build();
            given(albumRepository.findById(ALBUM_ID)).willReturn(Optional.of(album));
        }

        private void givenReadDenied() {
            org.mockito.BDDMockito.willThrow(new BusinessException(
                            com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                    .given(scopeContentAccessGate).checkScopeContentAccess(USER_ID, 1L, "TEAM");
        }

        @Test
        @DisplayName("AC-0159-18: 写真一覧は上限を越える在籍者（門が拒否）に403(COMMON_002)で、写真を読まない")
        void 写真一覧_上限超過は門が拒否() {
            givenTeamAlbum();
            givenReadDenied();

            assertThatThrownBy(() -> service.listPhotos(ALBUM_ID, "sort_order",
                    org.springframework.data.domain.PageRequest.of(0, 30), USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(photoRepository, org.mockito.Mockito.never()).findByAlbumIdOrderBySortOrder(
                    any(), any(org.springframework.data.domain.Pageable.class));
            verify(accessControlService, org.mockito.Mockito.never()).checkMembership(any(), any(), any());
        }

        @Test
        @DisplayName("AC-0159-18: 個別写真のダウンロードURLは上限を越える在籍者（門が拒否）に発行しない")
        void 個別ダウンロードURL_上限超過は門が拒否() {
            givenTeamAlbum();
            givenReadDenied();
            given(photoRepository.findById(PHOTO_ID)).willReturn(Optional.of(PhotoEntity.builder()
                    .albumId(ALBUM_ID).r2Key("gallery/TEAM/1/album-1/photo-uuid.jpg").originalFilename("a.jpg").build()));

            assertThatThrownBy(() -> service.getPhotoDownloadUrl(PHOTO_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(r2StorageService, org.mockito.Mockito.never()).generateDownloadUrl(any(), any());
            verify(storageAccessService, org.mockito.Mockito.never()).generateDownloadUrlsForList(any(), any());
        }

        @Test
        @DisplayName("AC-0159-18: アルバム一括ダウンロードURLは上限を越える在籍者（門が拒否）に発行しない")
        void 一括ダウンロードURL_上限超過は門が拒否() {
            givenTeamAlbum();
            givenReadDenied();

            assertThatThrownBy(() -> service.getAlbumDownloadUrl(ALBUM_ID, USER_ID, null, 100))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("COMMON_002"));
            verify(photoRepository, org.mockito.Mockito.never()).findByAlbumIdOrderBySortOrder(any());
        }

        @Test
        @DisplayName("AC-0159-18: 書き込み（メディア登録）は書き込み用の別名で在籍を確認する")
        void アップロード_書き込み用の別名で在籍確認() {
            given(albumRepository.findByIdForUpdate(ALBUM_ID)).willReturn(Optional.of(PhotoAlbumEntity.builder()
                    .id(ALBUM_ID).teamId(1L).title("a").allowMemberUpload(true).build()));
            org.mockito.BDDMockito.willThrow(new BusinessException(
                            com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                    .given(scopeContentAccessGate).checkMembershipForWrite(USER_ID, 1L, "TEAM");
            UploadPhotosRequest request = new UploadPhotosRequest(List.of(new UploadPhotosRequest.PhotoItem(
                    "k", "a.jpg", 1024L, "image/jpeg", null, "PHOTO", null)));

            assertThatThrownBy(() -> service.uploadPhotos(ALBUM_ID, USER_ID, request))
                    .isInstanceOf(BusinessException.class);
            verify(photoRepository, org.mockito.Mockito.never()).save(any(PhotoEntity.class));
        }
    }

}
