import type {
  DigestConfigRequest,
  DigestConfigResponse,
  DigestScopeType,
} from '~/types/timeline-digest'

/** 設定応答のうち、画面に入力欄を持たず PUT へそのまま往復させる項目。 */
type DigestConfigPassthrough = Pick<
  DigestConfigRequest,
  | 'autoPublish'
  | 'stylePresets'
  | 'includeReactions'
  | 'includePolls'
  | 'includeDiffFromPrevious'
  | 'minPostsThreshold'
  | 'maxPostsPerDigest'
  | 'contentMaxChars'
  | 'language'
  | 'customPromptSuffix'
  | 'autoTagIds'
>

export interface DigestConfigFormState {
  isEnabled: boolean
  /** 読み込んだ値。手動のみ（MANUAL）ではトグルを操作できないため、この値を送る。 */
  loadedIsEnabled: boolean
  scheduleType: string
  scheduleDayOfWeek: number | null
  /** 時刻欄の値（HH:mm。未入力は空文字）。 */
  time: string
  timeEdited: boolean
  /** 読み込んだ時刻（秒を含む）。時刻欄を編集していなければこのまま送る。 */
  loadedScheduleTime: string | null
  timezone: string
  loadedTimezone: string
  digestStyle: string
  autoTagsInvalid: boolean
  passthrough: DigestConfigPassthrough
}

/** 未設定のスコープで表示する既定値。 */
export function defaultDigestConfigForm(): DigestConfigFormState {
  return {
    isEnabled: false,
    loadedIsEnabled: false,
    scheduleType: 'WEEKLY',
    scheduleDayOfWeek: 1,
    time: '09:00',
    timeEdited: false,
    loadedScheduleTime: null,
    timezone: 'Asia/Tokyo',
    loadedTimezone: 'Asia/Tokyo',
    digestStyle: 'SUMMARY',
    autoTagsInvalid: false,
    passthrough: {},
  }
}

/**
 * 応答の autoTagIds（"[1, 2]" 形式の文字列）を配列へ戻す。
 * 安全な整数の配列として読めない値は undefined（黙って落とすと保存で値が壊れる）。
 */
function parseAutoTagIds(raw: string | null): number[] | null | undefined {
  if (raw === null) return null
  let parsed: unknown
  try {
    parsed = JSON.parse(raw)
  } catch (error) {
    if (error instanceof SyntaxError) return undefined
    throw error
  }
  return Array.isArray(parsed) && parsed.every((v) => Number.isSafeInteger(v))
    ? (parsed as number[])
    : undefined
}

export function digestConfigFormFromResponse(data: DigestConfigResponse): DigestConfigFormState {
  const autoTagIds = parseAutoTagIds(data.autoTagIds)
  return {
    isEnabled: data.isEnabled,
    loadedIsEnabled: data.isEnabled,
    scheduleType: data.scheduleType,
    scheduleDayOfWeek: data.scheduleDayOfWeek,
    time: data.scheduleTime?.slice(0, 5) ?? '',
    timeEdited: false,
    loadedScheduleTime: data.scheduleTime,
    timezone: data.timezone,
    loadedTimezone: data.timezone,
    digestStyle: data.digestStyle,
    autoTagsInvalid: autoTagIds === undefined,
    passthrough: {
      autoPublish: data.autoPublish,
      stylePresets: data.stylePresets,
      includeReactions: data.includeReactions,
      includePolls: data.includePolls,
      includeDiffFromPrevious: data.includeDiffFromPrevious,
      minPostsThreshold: data.minPostsThreshold,
      maxPostsPerDigest: data.maxPostsPerDigest,
      contentMaxChars: data.contentMaxChars,
      language: data.language,
      customPromptSuffix: data.customPromptSuffix,
      autoTagIds,
    },
  }
}

export function validateDigestConfigForm(form: DigestConfigFormState) {
  return {
    time: form.scheduleType !== 'MANUAL' && form.time === '',
    day: form.scheduleType === 'WEEKLY' && form.scheduleDayOfWeek === null,
  }
}

export function buildDigestConfigRequest(
  scopeType: DigestScopeType,
  scopeId: number,
  form: DigestConfigFormState,
): DigestConfigRequest {
  const manual = form.scheduleType === 'MANUAL'
  const keepLoadedTime = manual || (!form.timeEdited && form.loadedScheduleTime !== null)
  return {
    ...form.passthrough,
    scopeType,
    scopeId,
    scheduleType: form.scheduleType,
    ...(form.scheduleType === 'WEEKLY' && form.scheduleDayOfWeek !== null
      ? { scheduleDayOfWeek: form.scheduleDayOfWeek }
      : {}),
    scheduleTime: keepLoadedTime ? form.loadedScheduleTime : form.time,
    timezone: form.timezone,
    digestStyle: form.digestStyle,
    isEnabled: manual ? form.loadedIsEnabled : form.isEnabled,
  }
}
