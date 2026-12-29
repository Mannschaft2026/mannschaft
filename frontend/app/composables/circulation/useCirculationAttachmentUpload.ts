import { ofetch } from 'ofetch'
import type { CirculationAttachmentPresignResponse } from '~/types/circulation'

/**
 * F05.2 回覧の添付ファイル送信（CMP-261227-0758）。作成モーダル・詳細モーダルで共用する。
 *
 * <p>1ファイルは presign → 保存先へ PUT（Cookie なし）→ 登録の順。登録の応答が不明（通信断・5xx）のときだけ、
 * 同じ fileKey で登録を送り直す（BE は同じ fileKey の再送に冪等）。それ以外は presign からやり直す。
 * 登録済みのファイルは再送しない。上限は BE（10件・1件20MB・合計50MB・許可形式）に合わせる。</p>
 */
export const CIRCULATION_ATTACHMENT_MAX_COUNT = 10
export const CIRCULATION_ATTACHMENT_MAX_SIZE = 20 * 1024 * 1024
export const CIRCULATION_ATTACHMENT_MAX_TOTAL_SIZE = 50 * 1024 * 1024
export const CIRCULATION_ATTACHMENT_MAX_NAME = 255

/** 拡張子 → MIME。BE の FileTypeValidator の画像＋文書と同じ範囲。 */
const EXTENSION_TYPES: Record<string, string> = {
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  png: 'image/png',
  webp: 'image/webp',
  gif: 'image/gif',
  heic: 'image/heic',
  avif: 'image/avif',
  pdf: 'application/pdf',
  txt: 'text/plain',
  csv: 'text/csv',
  doc: 'application/msword',
  docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  xls: 'application/vnd.ms-excel',
  xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  ppt: 'application/vnd.ms-powerpoint',
  pptx: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
}
const ALLOWED_TYPES = new Set(Object.values(EXTENSION_TYPES))

/** ファイル選択ダイアログの絞り込み。 */
export const CIRCULATION_ATTACHMENT_ACCEPT = [
  ...Object.keys(EXTENSION_TYPES).map((ext) => `.${ext}`),
  ...ALLOWED_TYPES,
].join(',')

export type AttachmentRejectReason =
  | 'count'
  | 'size'
  | 'total'
  | 'empty'
  | 'type'
  | 'duplicate'
  | 'nameTooLong'

export type AttachmentFailure =
  | 'network'
  | 'storage'
  | 'quota'
  | 'restart'
  | 'state'
  | 'count'
  | 'size'
  | 'total'
  | 'type'
  | 'notFound'
  | 'rejected'

export interface AttachmentUploadItem {
  key: number
  file: File
  contentType: string
  status: 'pending' | 'uploading' | 'registered' | 'failed'
  failure: AttachmentFailure | null
  /** PUT が済んだキー。 */
  fileKey: string | null
  /** 登録の応答が不明。サーバー側では登録できているかもしれない。 */
  registrationUnknown: boolean
}

export interface AttachmentRejection {
  name: string
  reason: AttachmentRejectReason
}

/** File.type が空・汎用のときは拡張子から補う。許可外は null。 */
export function resolveAttachmentType(file: File): string | null {
  const declared = file.type
  if (declared && declared !== 'application/octet-stream') {
    return ALLOWED_TYPES.has(declared) ? declared : null
  }
  const extension = file.name.split('.').pop()?.toLowerCase() ?? ''
  return EXTENSION_TYPES[extension] ?? null
}

function httpStatus(error: unknown): number | undefined {
  const e = error as { statusCode?: number; status?: number; response?: { status?: number } } | null
  return e?.statusCode ?? e?.status ?? e?.response?.status
}

export function circulationErrorCode(error: unknown): string | undefined {
  return (error as { data?: { error?: { code?: string } } } | null)?.data?.error?.code
}

/** 応答が返らない・5xx は、サーバーで処理されたかどうか分からない。 */
export function isUnknownOutcome(error: unknown): boolean {
  const status = httpStatus(error)
  return status === undefined || status >= 500
}

function classify(error: unknown): AttachmentFailure {
  if (isUnknownOutcome(error)) return 'network'
  switch (circulationErrorCode(error)) {
    case 'CIRCULATION_005':
      return 'state'
    case 'CIRCULATION_001':
      return 'notFound'
    case 'CIRCULATION_024':
      return 'count'
    case 'CIRCULATION_025':
      return 'size'
    case 'CIRCULATION_026':
      return 'total'
    case 'CIRCULATION_027':
      return 'type'
    case 'CIRCULATION_028':
    case 'STORAGE_005':
    case 'STORAGE_006':
    case 'STORAGE_007':
    case 'STORAGE_008':
      return 'restart'
    case 'STORAGE_QUOTA_001':
      return 'quota'
    default:
      return 'rejected'
  }
}

export function useCirculationAttachmentUpload() {
  const { presignAttachmentUpload, createAttachment } = useCirculationApi()

  const items = ref<AttachmentUploadItem[]>([])
  const rejections = ref<AttachmentRejection[]>([])
  const uploading = ref(false)
  const unregistered = computed(() => items.value.filter((i) => i.status !== 'registered'))
  let nextKey = 0
  // reset のたびに進める。前の表示で始めた送信は、次の手順に進まない。
  let generation = 0

  /** 送信前の検査をして、通ったものだけを追加する。existing は登録済みの添付。 */
  function addFiles(files: File[], existing: Array<{ name: string; size: number }> = []) {
    const rejected: AttachmentRejection[] = []
    const taken = [
      ...existing,
      ...items.value.map((i) => ({ name: i.file.name, size: i.file.size })),
    ]
    for (const file of files) {
      const contentType = resolveAttachmentType(file)
      let reason: AttachmentRejectReason | null = null
      if (file.name.length > CIRCULATION_ATTACHMENT_MAX_NAME) reason = 'nameTooLong'
      else if (contentType === null) reason = 'type'
      else if (file.size === 0) reason = 'empty'
      else if (file.size > CIRCULATION_ATTACHMENT_MAX_SIZE) reason = 'size'
      else if (taken.some((t) => t.name === file.name)) reason = 'duplicate'
      else if (taken.length >= CIRCULATION_ATTACHMENT_MAX_COUNT) reason = 'count'
      else if (
        taken.reduce((sum, t) => sum + t.size, 0) + file.size >
        CIRCULATION_ATTACHMENT_MAX_TOTAL_SIZE
      )
        reason = 'total'
      if (reason !== null || contentType === null) {
        rejected.push({ name: file.name, reason: reason ?? 'type' })
        continue
      }
      taken.push({ name: file.name, size: file.size })
      items.value.push({
        key: ++nextKey,
        file,
        contentType,
        status: 'pending',
        failure: null,
        fileKey: null,
        registrationUnknown: false,
      })
    }
    rejections.value = rejected
  }

  function remove(key: number) {
    items.value = items.value.filter((i) => i.key !== key)
    rejections.value = []
  }

  function reset() {
    generation++
    items.value = []
    rejections.value = []
    uploading.value = false
  }

  async function put(upload: CirculationAttachmentPresignResponse, item: AttachmentUploadItem) {
    await ofetch(upload.uploadUrl, {
      method: 'PUT',
      body: item.file,
      headers: { 'Content-Type': item.contentType },
      credentials: 'omit',
    })
  }

  /**
   * 未登録のファイルを順に送る。
   * @returns stale=true は、途中で reset されたので呼び出し側も何もしないこと。
   */
  async function uploadAll(documentId: number) {
    const started = generation
    const stale = () => started !== generation
    uploading.value = true
    for (const item of items.value) {
      if (stale()) break
      if (item.status === 'registered') continue
      item.status = 'uploading'
      item.failure = null
      let stage: 'presign' | 'put' | 'register' = 'presign'
      try {
        if (!item.registrationUnknown || item.fileKey === null) {
          item.fileKey = null
          const presigned = await presignAttachmentUpload(documentId, {
            fileName: item.file.name,
            contentType: item.contentType,
            fileSize: item.file.size,
          })
          if (stale()) break
          stage = 'put'
          await put(presigned.data, item)
          item.fileKey = presigned.data.fileKey
          if (stale()) break
        }
        stage = 'register'
        await createAttachment(documentId, {
          fileKey: item.fileKey!,
          originalFilename: item.file.name,
          fileSize: item.file.size,
          mimeType: item.contentType,
        })
        item.status = 'registered'
        item.registrationUnknown = false
      } catch (error) {
        const failure = stage === 'put' ? 'storage' : classify(error)
        if (stage === 'put') {
          // 失敗の内容には署名付き URL が含まれ得るので、状態コードだけを残す。
          useErrorReport().captureQuiet(
            new Error(`circulation attachment PUT failed (HTTP ${httpStatus(error) ?? 0})`),
            { context: 'circulation-attachment' },
          )
        } else {
          useErrorReport().captureQuiet(error, { context: 'circulation-attachment' })
        }
        item.status = 'failed'
        item.failure = failure
        item.registrationUnknown = stage === 'register' && isUnknownOutcome(error)
        if (!item.registrationUnknown) item.fileKey = null
        // 回覧そのものに足せなくなった場合は、残りを送らない。
        if (failure === 'state' || failure === 'notFound') break
      }
    }
    if (stale()) return { stale: true, stateConflict: false }
    uploading.value = false
    return {
      stale: false,
      stateConflict: items.value.some((i) => i.failure === 'state' || i.failure === 'notFound'),
    }
  }

  return { items, rejections, uploading, unregistered, addFiles, remove, reset, uploadAll }
}
