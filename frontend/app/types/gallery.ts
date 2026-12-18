import type { components } from '~/types/generated'

export type GalleryMediaType = 'PHOTO' | 'VIDEO'
export type GalleryProcessingStatus = 'PENDING' | 'PROCESSING' | 'READY' | 'FAILED'

/**
 * アルバム一覧・詳細の 1 件。BE の `AlbumResponse`（生成型）が正本。
 * 表紙は `coverPhotoId` しか持たず画像 URL は含まない。URL を解決できないときは代替アイコンを出す。
 */
export type GalleryAlbum = components['schemas']['AlbumResponse']

/** アルバム一覧の応答（`data` は省略されうる）。総件数は `meta.total`。 */
export type GalleryAlbumPage = components['schemas']['PagedResponseAlbumResponse']

export interface GalleryPhoto {
  id: number
  albumId: number
  r2Key: string
  thumbnailR2Key: string | null
  url: string
  thumbnailUrl: string | null
  originalFileName: string
  contentType: string
  fileSize: number
  width: number | null
  height: number | null
  mediaType: GalleryMediaType
  durationSeconds: number | null
  videoCodec: string | null
  processingStatus: GalleryProcessingStatus
  caption: string | null
  uploadedBy: { id: number; displayName: string } | null
  createdAt: string
}
