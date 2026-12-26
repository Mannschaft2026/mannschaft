import type {
  CreateWallpaperRequest,
  WallpaperResponse,
  WallpaperTemplateOption,
  WallpaperUploadUrlResponse,
} from '~/types/system-admin'

const BASE = '/api/v1/system-admin/template-wallpapers'

/**
 * テンプレート壁紙の管理 API（SYSTEM_ADMIN）。
 *
 * API は先行リリースの範囲外なので、範囲内の画面も使う {@link useSystemAdminApi} には含めない。
 */
export function useTemplateWallpaperApi() {
  const api = useApi()

  async function getTemplateWallpapers() {
    return api<{ data: WallpaperResponse[] }>(BASE)
  }

  /**
   * 署名付き URL を発行して R2 に直接 PUT し、採番されたキーを返す
   * （プロフィール画像 {@link useProfileMediaApi} と同じ方式）。
   */
  async function uploadTemplateWallpaperImage(file: File) {
    const { data } = await api<{ data: WallpaperUploadUrlResponse }>(`${BASE}/upload-url`, {
      method: 'POST',
      body: { contentType: file.type, fileSize: file.size },
    })
    const res = await fetch(data.uploadUrl, {
      method: 'PUT',
      body: file,
      headers: { 'Content-Type': file.type },
    })
    if (!res.ok) {
      throw new Error(`R2 アップロード失敗: ${res.status} ${res.statusText}`)
    }
    return data.r2Key
  }

  async function createTemplateWallpaper(body: CreateWallpaperRequest) {
    return api<{ data: WallpaperResponse }>(BASE, { method: 'POST', body })
  }

  async function updateTemplateWallpaperStatus(id: number, isActive: boolean) {
    return api<{ data: WallpaperResponse }>(`${BASE}/${id}`, {
      method: 'PATCH',
      body: { isActive },
    })
  }

  async function deleteTemplateWallpaper(id: number) {
    return api(`${BASE}/${id}`, { method: 'DELETE' })
  }

  /** slug の選択肢に使うテンプレート一覧。 */
  async function getWallpaperTemplateOptions() {
    return api<{ data: WallpaperTemplateOption[] }>('/api/v1/templates')
  }

  return {
    getTemplateWallpapers,
    uploadTemplateWallpaperImage,
    createTemplateWallpaper,
    updateTemplateWallpaperStatus,
    deleteTemplateWallpaper,
    getWallpaperTemplateOptions,
  }
}
