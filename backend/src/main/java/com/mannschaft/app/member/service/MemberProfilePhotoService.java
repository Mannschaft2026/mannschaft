package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.ImageConverter;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.dto.MemberProfilePhotoResponse;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * チーム紹介プロフィール写真のアップロード・署名URL発行を担当するサービス。
 *
 * <p>写真はプロフィールに帰属するチームのサーバー採番名前空間だけを使う。利用者指定の
 * ストレージキー、一般ユーザーのアバター、他チームのキーは受け取らず署名もしない。退会後の
 * プロフィール行や既存キーは削除せず、閲覧時には既存の紹介ページ境界をそのまま適用する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberProfilePhotoService {

    private static final long MAX_PHOTO_SIZE_BYTES = 5L * 1024 * 1024;
    /** 入力画像の最大辺。一般的なスマートフォン写真を許容しつつ異常な展開を防ぐ。 */
    private static final int MAX_INPUT_PHOTO_SIZE_PX = 8192;
    /** 保存する再エンコード後JPEGの最大辺。 */
    private static final int MAX_OUTPUT_PHOTO_SIZE_PX = 2000;
    private static final long MAX_PHOTO_PIXELS = 16_000_000L;
    static final Duration PHOTO_URL_TTL = Duration.ofMinutes(5);
    private static final Set<String> ALLOWED_CONTENT_TYPES = Set.of(
            "image/jpeg", "image/png", "image/webp");

    private final MemberProfilePhotoAccessPolicy accessPolicy;
    private final MemberProfilePhotoWriter photoWriter;
    private final StorageService storageService;

    /**
     * 本人がチーム紹介写真を差し替える。
     *
     * <p>認可をバイト読込より前に完了し、現在の所属・本人一致・ページのセルフ編集許可を満たす
     * ときだけ、実データを検証・再エンコードして保存する。古いオブジェクトは共有・履歴参照の
     * 可能性を否定できないため、この経路では削除しない。</p>
     *
     * @param profileId 紹介プロフィールID
     * @param actorUserId 認証利用者ID
     * @param file 写真ファイル
     * @return 生キーを含まない署名URL
     */
    public MemberProfilePhotoResponse uploadPhoto(Long profileId, Long actorUserId, MultipartFile file) {
        MemberProfilePhotoAccessPolicy.AuthorizedProfile authorized =
                accessPolicy.requireSelfEditableTeamProfile(profileId, actorUserId);
        byte[] source = readAndValidate(file);
        byte[] sanitized = sanitizeToJpeg(source);
        String key = buildPhotoKey(authorized.page().getTeamId(), profileId);

        // R2書込み直前にも再確認する。認可後に退会・非表示化されたプロフィールへは保存しない。
        authorized = accessPolicy.requireSelfEditableTeamProfile(profileId, actorUserId);
        try {
            storageService.upload(key, sanitized, "image/jpeg");
            photoWriter.updatePhotoKey(profileId, authorized.profile().getTeamPageId(), actorUserId, key);
        } catch (BusinessException e) {
            // 保存条件が書込み直後に変わった場合、この呼出しだけで生成した未参照キーは安全に回収する。
            try {
                storageService.delete(key);
            } catch (RuntimeException cleanupFailure) {
                log.warn("紹介写真の未参照キー削除に失敗: profileId={}, reason={}",
                        profileId, cleanupFailure.getClass().getSimpleName());
            }
            throw e;
        }

        log.info("紹介写真を更新: profileId={}, teamId={}", profileId, authorized.page().getTeamId());
        return new MemberProfilePhotoResponse(storageService.generateDownloadUrl(key, PHOTO_URL_TTL));
    }

    /**
     * 既存の紹介ページ閲覧境界を通した写真の短期署名URLを取得する。
     *
     * <p>歴代カードの写真は元利用者が退会していてもプロフィール帰属で残す。一方、DBにある任意の
     * 旧キーを安全と推定せず、現在のチーム・プロフィール名前空間を満たすサーバー生成キーだけを
     * 署名する。</p>
     *
     * @param profileId 紹介プロフィールID
     * @param actorUserId 認証利用者ID
     * @return 生キーを含まない署名URL（未設定・未証明キーでは null）
     */
    public MemberProfilePhotoResponse getPhoto(Long profileId, Long actorUserId) {
        MemberProfilePhotoAccessPolicy.AuthorizedProfile authorized =
                accessPolicy.requireViewableTeamProfile(profileId, actorUserId);

        String key = authorized.profile().getPhotoS3Key();
        if (!isOwnedPhotoKey(key, authorized.page().getTeamId())) {
            return new MemberProfilePhotoResponse(null);
        }
        return new MemberProfilePhotoResponse(storageService.generateDownloadUrl(key, PHOTO_URL_TTL));
    }

    private byte[] readAndValidate(MultipartFile file) {
        if (file == null || file.isEmpty() || file.getSize() > MAX_PHOTO_SIZE_BYTES
                || !ALLOWED_CONTENT_TYPES.contains(normalizeContentType(file.getContentType()))) {
            throw new BusinessException(file != null && file.getSize() > MAX_PHOTO_SIZE_BYTES
                    ? MemberErrorCode.PROFILE_PHOTO_SIZE_EXCEEDED : MemberErrorCode.INVALID_PROFILE_PHOTO);
        }
        try {
            byte[] bytes = file.getBytes();
            if (bytes.length == 0 || bytes.length > MAX_PHOTO_SIZE_BYTES
                    || !normalizeContentType(file.getContentType()).equals(detectContentType(bytes))) {
                throw new BusinessException(bytes.length > MAX_PHOTO_SIZE_BYTES
                        ? MemberErrorCode.PROFILE_PHOTO_SIZE_EXCEEDED : MemberErrorCode.INVALID_PROFILE_PHOTO);
            }
            validateDimensionsBeforeDecode(bytes);
            return bytes;
        } catch (IOException e) {
            log.warn("紹介写真の読込に失敗: reason={}", e.getClass().getSimpleName());
            throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
        }
    }

    private byte[] sanitizeToJpeg(byte[] source) {
        try {
            BufferedImage original = ImageIO.read(new ByteArrayInputStream(source));
            if (original == null || original.getWidth() <= 0 || original.getHeight() <= 0) {
                throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
            }
            BufferedImage sanitized = ImageConverter.resizeOnWhiteBackground(original, MAX_OUTPUT_PHOTO_SIZE_PX);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!ImageIO.write(sanitized, "jpeg", output)) {
                throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
            }
            return output.toByteArray();
        } catch (IOException e) {
            log.warn("紹介写真の再エンコードに失敗: reason={}", e.getClass().getSimpleName());
            throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
        }
    }

    /** デコード前にImageReaderのヘッダ情報で圧縮画像のピクセル数を制限する。 */
    private void validateDimensionsBeforeDecode(byte[] source) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(source))) {
            if (input == null) {
                throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_INPUT_PHOTO_SIZE_PX || height > MAX_INPUT_PHOTO_SIZE_PX
                        || (long) width * height > MAX_PHOTO_PIXELS) {
                    throw new BusinessException(MemberErrorCode.PROFILE_PHOTO_SIZE_EXCEEDED);
                }
            } finally {
                reader.dispose();
            }
        } catch (BusinessException e) {
            throw e;
        } catch (IOException e) {
            throw new BusinessException(MemberErrorCode.INVALID_PROFILE_PHOTO);
        }
    }

    private static String buildPhotoKey(Long teamId, Long profileId) {
        return "teams/" + teamId + "/member-profiles/" + profileId + "/" + UUID.randomUUID() + ".jpg";
    }

    private static boolean isOwnedPhotoKey(String key, Long teamId) {
        if (key == null || teamId == null) {
            return false;
        }
        // 年度コピーは元プロフィールの写真キーを同TEAM内の新プロフィールへ引き継ぐ。現在の
        // profileId への完全一致にすると、元カードが削除・退会済みになった時点で歴代カードの
        // 写真まで消えるため、TEAM一致とサーバー採番済みの正のプロフィールID・UUID形式を証跡とする。
        String expected = "^teams/" + Pattern.quote(teamId.toString()) + "/member-profiles/[1-9][0-9]*/"
                + "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\\.jpg$";
        return key.matches(expected);
    }

    private static String normalizeContentType(String contentType) {
        if (contentType == null) {
            return "";
        }
        return contentType.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    }

    private static String detectContentType(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8
                && (bytes[2] & 0xff) == 0xff) {
            return "image/jpeg";
        }
        if (bytes.length >= 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4e
                && bytes[3] == 0x47 && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a
                && bytes[7] == 0x0a) {
            return "image/png";
        }
        if (bytes.length >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return "";
    }

}
