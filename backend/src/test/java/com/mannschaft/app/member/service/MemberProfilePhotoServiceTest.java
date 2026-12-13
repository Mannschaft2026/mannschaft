package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * チーム紹介写真の所有境界・実画像検証を固定する単体試験。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("MemberProfilePhotoService 単体テスト")
class MemberProfilePhotoServiceTest {

    private static final Long PROFILE_ID = 41L;
    private static final Long PAGE_ID = 31L;
    private static final Long TEAM_ID = 17L;
    private static final Long MEMBER_ID = 59L;

    /** ImageIO自身で生成した1x1 PNG。実デコーダを通す正当な最小入力。 */
    private static final byte[] PNG = createPng();

    @Mock private MemberProfilePhotoAccessPolicy accessPolicy;
    @Mock private MemberProfilePhotoWriter photoWriter;
    @Mock private StorageService storageService;

    private MemberProfilePhotoService service;
    private MemberProfileEntity profile;
    private TeamPageEntity teamPage;

    @BeforeEach
    void setUp() {
        service = new MemberProfilePhotoService(accessPolicy, photoWriter, storageService);
        profile = MemberProfileEntity.builder()
                .teamPageId(PAGE_ID)
                .userId(MEMBER_ID)
                .displayName("紹介対象")
                .build();
        teamPage = TeamPageEntity.builder()
                .teamId(TEAM_ID)
                .allowSelfEdit(true)
                .build();
        lenient().when(accessPolicy.requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID))
                .thenReturn(new MemberProfilePhotoAccessPolicy.AuthorizedProfile(profile, teamPage));
        lenient().when(accessPolicy.requireViewableTeamProfile(PROFILE_ID, MEMBER_ID))
                .thenReturn(new MemberProfilePhotoAccessPolicy.AuthorizedProfile(profile, teamPage));
    }

    @Nested
    @DisplayName("uploadPhoto")
    class UploadPhoto {

        @Test
        @DisplayName("本人かつ現所属で許可済みなら実画像を再エンコードしてチーム名前空間へ保存する")
        void 本人の正当画像を保存する() {
            MockMultipartFile file = new MockMultipartFile("file", "portrait.png", "image/png", PNG);

            var result = service.uploadPhoto(PROFILE_ID, MEMBER_ID, file);

            ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
            verify(storageService).upload(key.capture(), any(byte[].class), anyString());
            assertThat(key.getValue()).matches("teams/17/member-profiles/41/[0-9a-f-]{36}\\.jpg");
            verify(photoWriter).updatePhotoKey(PROFILE_ID, PAGE_ID, MEMBER_ID, key.getValue());
            assertThat(result.getSignedUrl()).isNull();
            verify(accessPolicy, times(2)).requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID);
        }

        @Test
        @DisplayName("本人以外はファイル検証や保存より前に拒否する")
        void 別人は拒否する() {
            MockMultipartFile file = new MockMultipartFile("file", "portrait.png", "image/png", PNG);

            given(accessPolicy.requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID + 1))
                    .willThrow(new BusinessException(com.mannschaft.app.member.MemberErrorCode.PROFILE_NOT_FOUND));

            assertThatThrownBy(() -> service.uploadPhoto(PROFILE_ID, MEMBER_ID + 1, file))
                    .isInstanceOf(BusinessException.class);

            verify(storageService, never()).upload(anyString(), any(byte[].class), anyString());
        }

        @Test
        @DisplayName("組織紹介には本人写真アップロード経路を提供しない")
        void 組織紹介を拒否する() {
            given(accessPolicy.requireSelfEditableTeamProfile(PROFILE_ID, MEMBER_ID)).willThrow(
                    new BusinessException(com.mannschaft.app.member.MemberErrorCode.PROFILE_NOT_FOUND));

            assertThatThrownBy(() -> service.uploadPhoto(
                    PROFILE_ID, MEMBER_ID, new MockMultipartFile("file", "portrait.png", "image/png", PNG)))
                    .isInstanceOf(BusinessException.class);

            verify(storageService, never()).upload(anyString(), any(byte[].class), anyString());
        }

        @Test
        @DisplayName("Content-Type偽装やSVGを実バイト検証で拒否する")
        void 偽装画像を拒否する() {
            MockMultipartFile spoofed = new MockMultipartFile(
                    "file", "portrait.jpg", "image/jpeg", "<svg><script/></svg>".getBytes());

            assertThatThrownBy(() -> service.uploadPhoto(PROFILE_ID, MEMBER_ID, spoofed))
                    .isInstanceOf(BusinessException.class);

            verify(storageService, never()).upload(anyString(), any(byte[].class), anyString());
        }

        @Test
        @DisplayName("小さく圧縮された過大ピクセル画像はデコード前に拒否する")
        void 過大ピクセル画像をデコード前に拒否する() {
            MockMultipartFile bomb = new MockMultipartFile(
                    "file", "large.png", "image/png", oversizedPngHeader());

            assertThatThrownBy(() -> service.uploadPhoto(PROFILE_ID, MEMBER_ID, bomb))
                    .isInstanceOf(BusinessException.class);

            verify(storageService, never()).upload(anyString(), any(byte[].class), anyString());
        }

        @Test
        @DisplayName("最終条件付き更新が競合で失敗したら今回生成したキーだけを回収する")
        void 条件付き更新失敗時は未参照キーを回収する() {
            doThrow(new BusinessException(com.mannschaft.app.member.MemberErrorCode.PROFILE_NOT_FOUND))
                    .when(photoWriter).updatePhotoKey(
                            org.mockito.ArgumentMatchers.eq(PROFILE_ID),
                            org.mockito.ArgumentMatchers.eq(PAGE_ID),
                            org.mockito.ArgumentMatchers.eq(MEMBER_ID), anyString());

            assertThatThrownBy(() -> service.uploadPhoto(
                    PROFILE_ID, MEMBER_ID, new MockMultipartFile("file", "portrait.png", "image/png", PNG)))
                    .isInstanceOf(BusinessException.class);

            verify(storageService).delete(anyString());
        }
    }

    @Nested
    @DisplayName("getPhoto")
    class GetPhoto {

        @Test
        @DisplayName("既存紹介の閲覧境界を通り同TEAMのコピー元プロフィールキーを署名する")
        void 同チームのコピー元キーだけ署名する() {
            profile.updatePhotoS3Key("teams/17/member-profiles/12/550e8400-e29b-41d4-a716-446655440000.jpg");
            given(storageService.generateDownloadUrl(anyString(), any())).willReturn("https://signed.example/photo");

            var result = service.getPhoto(PROFILE_ID, MEMBER_ID);

            assertThat(result.getSignedUrl()).isEqualTo("https://signed.example/photo");
            verify(accessPolicy).requireViewableTeamProfile(PROFILE_ID, MEMBER_ID);
            verify(storageService).generateDownloadUrl(
                    profile.getPhotoS3Key(), MemberProfilePhotoService.PHOTO_URL_TTL);
        }

        @Test
        @DisplayName("一般ユーザーや別チーム由来の未証明キーは署名しない")
        void 未証明キーを署名しない() {
            profile.updatePhotoS3Key("users/9/avatar/private.png");

            var result = service.getPhoto(PROFILE_ID, MEMBER_ID);

            assertThat(result.getSignedUrl()).isNull();
            verify(storageService, never()).generateDownloadUrl(anyString(), any());
        }
    }

    private static byte[] oversizedPngHeader() {
        return new byte[]{
                (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
                0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52,
                0, 0, 0x13, (byte) 0x88, 0, 0, 0x13, (byte) 0x88,
                8, 6, 0, 0, 0
        };
    }

    private static byte[] createPng() {
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("テスト画像を生成できません", e);
        }
    }
}
