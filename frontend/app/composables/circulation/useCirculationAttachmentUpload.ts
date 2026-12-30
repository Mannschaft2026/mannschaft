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

export type DropOutcome = 'dropped' | 'failed' | 'changed'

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

/**
 * 同じ fileKey の先行の登録も必ず失敗すると言える拒否。BE の事前検査は、コピー中の先行の要求の完了は待たないので、
 * 後から条件が変わり得る拒否（容量・件数・合計の上限、権限、レート制限など）や知らないコードは入れない。
 */
const SETTLED_REFUSAL_CODES = new Set([
  'STORAGE_005', // 一時キーの台帳が無い（同じキーの台帳は作り直されない）
  'STORAGE_007', // 台帳が束縛済み・期限切れ（保留には戻らない）
  'CIRCULATION_005', // 下書きでない（下書きには戻らない）
  'CIRCULATION_025', // 1件の大きさ（要求の内容だけで決まる）
  'CIRCULATION_027', // 形式（要求の内容だけで決まる）
  'CIRCULATION_028', // 実体が無い・大きさや形式が申告と違う（一時キーへは送り直さない）
])

function isSettledRefusal(error: unknown): boolean {
  return !isUnknownOutcome(error) && SETTLED_REFUSAL_CODES.has(circulationErrorCode(error) ?? '')
}

/** 回覧が下書きでなくなった・見つからない。 */
function isStateConflict(error: unknown): boolean {
  const code = circulationErrorCode(error)
  return code === 'CIRCULATION_001' || code === 'CIRCULATION_005' || code === 'CIRCULATION_020'
}

/** 登録済みの確定キーが、この一時キーのものか（確定キー = 一時キーから tmp/ を除いたもの + `/` + 試行ごとの UUID）。 */
function isRegisteredKeyOf(uploadKey: string, registeredKey: string): boolean {
  return registeredKey.startsWith(`${uploadKey.replace(/^tmp\//, '')}/`)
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
  const { presignAttachmentUpload, createAttachment, deleteAttachment } = useCirculationApi()

  const items = ref<AttachmentUploadItem[]>([])
  const rejections = ref<AttachmentRejection[]>([])
  const uploading = ref(false)
  const unregistered = computed(() => items.value.filter((i) => i.status !== 'registered'))
  /** 送信に失敗した理由（重複なし）。送信中は、前の結果を出さない。 */
  const failureReasons = computed<AttachmentFailure[]>(() =>
    uploading.value
      ? []
      : [...new Set(items.value.flatMap((i) => (i.failure === null ? [] : [i.failure])))],
  )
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

  /**
   * 取り直した添付一覧に合わせて、登録済みのものを送り直しの対象から外す。
   * 応答が失われただけで登録できていた分も、確定キーで見分けて外す。断ったファイルの案内は残す。
   */
  function forgetRegistered(registeredKeys: string[]) {
    items.value = items.value.filter((item) => {
      if (item.status === 'registered') return false
      const uploadKey = item.registrationUnknown ? item.fileKey : null
      return uploadKey === null || !registeredKeys.some((key) => isRegisteredKeyOf(uploadKey, key))
    })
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

  function register(documentId: number, item: AttachmentUploadItem) {
    return createAttachment(documentId, {
      fileKey: item.fileKey!,
      originalFilename: item.file.name,
      fileSize: item.file.size,
      mimeType: item.contentType,
    })
  }

  /**
   * 未登録のファイルを1件外す。登録の結果が不明なら、同じ一時キーでもう一度登録して決着をつけ、
   * 登録できていればサーバーから消す（消した一時キーは二度と登録できないので、遅れて届く登録も通らない）。
   * @returns dropped=外せた / failed=決着か削除ができなかった（途中で reset された場合も） / changed=回覧の状態が変わっていた
   */
  async function drop(documentId: number, item: AttachmentUploadItem): Promise<DropOutcome> {
    const started = generation
    if (item.registrationUnknown && item.fileKey !== null) {
      try {
        let attachmentId: number | null = null
        try {
          attachmentId = (await register(documentId, item)).data.id
        } catch (error) {
          if (isStateConflict(error) || !isSettledRefusal(error)) throw error
        }
        if (attachmentId !== null) await deleteAttachment(documentId, attachmentId)
      } catch (error) {
        useErrorReport().captureQuiet(error, { context: 'circulation-attachment' })
        return isStateConflict(error) ? 'changed' : 'failed'
      }
      // 途中で reset された。今の表示には触らない。
      if (started !== generation) return 'failed'
    }
    remove(item.key)
    return 'dropped'
  }

  /** 未登録のファイルを順にすべて外す。外せないものがあれば、そこで止める。 */
  async function dropUnregistered(documentId: number): Promise<DropOutcome> {
    for (const item of [...unregistered.value]) {
      const outcome = await drop(documentId, item)
      if (outcome !== 'dropped') return outcome
    }
    return 'dropped'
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
        await register(documentId, item)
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
        item.registrationUnknown =
          stage === 'register' &&
          (isUnknownOutcome(error) || (item.registrationUnknown && !isSettledRefusal(error)))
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

  return {
    items,
    rejections,
    uploading,
    unregistered,
    failureReasons,
    addFiles,
    remove,
    forgetRegistered,
    reset,
    uploadAll,
    drop,
    dropUnregistered,
  }
}
