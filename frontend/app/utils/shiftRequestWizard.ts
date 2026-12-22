import type {
  AvailabilityDefaultResponse,
  ShiftPreference,
  ShiftRequestResponse,
  ShiftSlotResponse,
} from '~/types/shift'

/**
 * シフト希望提出ウィザード（/my/shift-request）の履歴と下書き（CMP-260905-1631）。
 *
 * <p>履歴（URL のクエリ）には段階と遷移に必要な対象 ID だけを持たせる。
 * 未送信の希望・メモ・入力済み扱いの枠は、同じページを開いている間だけメモリーに持つ
 * （再読み込み後・別タブ・別端末での復元は対象外）。</p>
 */

/** 段階と対象。invalid は不明な段階・ID の欠落・不正な ID（確認・送信へ進ませない） */
export type ShiftRequestWizardTarget =
  | { step: 'team-select' }
  | { step: 'schedule-select', teamId: number }
  | { step: 'slot-fill' | 'preview', teamId: number, scheduleId: number }

export type ParsedShiftRequestWizardTarget = ShiftRequestWizardTarget | { step: 'invalid' }

/** クエリ上の段階名。希望入力は通知リンク（teamId + scheduleId のみ）と同じ形にするため step を持たない */
const STEP_SCHEDULE = 'schedule'
const STEP_PREVIEW = 'preview'

function positiveId(value: unknown): number | null {
  if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return null
  const id = Number(value)
  return Number.isSafeInteger(id) ? id : null
}

/** URL のクエリから段階と対象を解決する。ここで解決できても、本人の提出対象かは呼び出し側が確かめる */
export function parseShiftRequestWizardQuery(query: Record<string, unknown>): ParsedShiftRequestWizardTarget {
  const { step, teamId: rawTeamId, scheduleId: rawScheduleId } = query
  const hasTeam = rawTeamId !== undefined
  const hasSchedule = rawScheduleId !== undefined
  const teamId = positiveId(rawTeamId)
  const scheduleId = positiveId(rawScheduleId)

  if (step === undefined) {
    if (!hasTeam && !hasSchedule) return { step: 'team-select' }
    if (teamId !== null && scheduleId !== null) return { step: 'slot-fill', teamId, scheduleId }
    return { step: 'invalid' }
  }
  if (step === STEP_SCHEDULE && teamId !== null && !hasSchedule) {
    return { step: 'schedule-select', teamId }
  }
  if (step === STEP_PREVIEW && teamId !== null && scheduleId !== null) {
    return { step: 'preview', teamId, scheduleId }
  }
  return { step: 'invalid' }
}

/** 段階と対象からクエリを作る（入力本文は含めない） */
export function shiftRequestWizardQuery(target: ShiftRequestWizardTarget): Record<string, string> {
  switch (target.step) {
    case 'team-select':
      return {}
    case 'schedule-select':
      return { step: STEP_SCHEDULE, teamId: String(target.teamId) }
    case 'slot-fill':
      return { teamId: String(target.teamId), scheduleId: String(target.scheduleId) }
    case 'preview':
      return { step: STEP_PREVIEW, teamId: String(target.teamId), scheduleId: String(target.scheduleId) }
  }
}

/** 下書きのキー。利用者・チーム・シフト表のどれかが違えば別の下書きになる */
export function shiftRequestDraftKey(userId: number, teamId: number, scheduleId: number): string {
  return `${userId}:${teamId}:${scheduleId}`
}

/** 画面で編集する入力の状態 */
export interface ShiftRequestDraftState {
  preferences: Map<number, ShiftPreference>
  notes: Map<number, string>
  /** 利用者がこの画面で操作した、または提出済みの枠。値が既定値と同じでも「入力済み」と数える */
  touched: Set<number>
  /** 曜日ごとの既定プロファイル由来で初期値が入った枠 */
  defaultApplied: Set<number>
}

/**
 * 初期値: 提出済み > 曜日ごとの既定 > untouchedPreference（CMP-260908-2118）。
 * 枠単位で決める（同じ日に枠が2つあっても、それぞれ別の値を持つ。CMP-260909-1143）。
 */
export function buildInitialDraftState(
  slots: ShiftSlotResponse[],
  existingRequests: ShiftRequestResponse[],
  defaultProfiles: AvailabilityDefaultResponse[],
  untouchedPreference: ShiftPreference,
): ShiftRequestDraftState {
  const preferences = new Map<number, ShiftPreference>()
  const notes = new Map<number, string>()
  const touched = new Set<number>()
  const defaultApplied = new Set<number>()
  for (const slot of slots) {
    const existing = existingRequests.find((r) => r.slotId === slot.id)
    if (existing) {
      preferences.set(slot.id, existing.preference)
      if (existing.note) notes.set(slot.id, existing.note)
      touched.add(slot.id)
      continue
    }
    // 0=日曜
    const dow = new Date(slot.time.slotDate).getDay()
    const defaultPref = defaultProfiles.find((d) => d.dayOfWeek === dow)
    if (defaultPref) {
      preferences.set(slot.id, defaultPref.preference)
      defaultApplied.add(slot.id)
    } else {
      preferences.set(slot.id, untouchedPreference)
    }
  }
  return { preferences, notes, touched, defaultApplied }
}

/**
 * 変更判定用の直列化。枠 ID 順に [枠ID, 希望, メモ, 入力済みか] を並べる。
 * Map の挿入順やメモの未設定/空文字の違いでは変化しない。
 */
export function serializeShiftRequestDraftState(
  slots: ShiftSlotResponse[],
  state: Pick<ShiftRequestDraftState, 'preferences' | 'notes' | 'touched'>,
): string {
  const rows = [...slots]
    .map((slot) => slot.id)
    .sort((a, b) => a - b)
    .map((id) => [id, state.preferences.get(id) ?? null, state.notes.get(id) ?? '', state.touched.has(id)])
  return JSON.stringify(rows)
}

/** 基準（読み込み時・提出済みの状態）から変わっていれば true（未送信の変更がある） */
export function isShiftRequestDraftDirty(
  draft: Pick<ShiftRequestDraftState, 'preferences' | 'notes' | 'touched'> & {
    slots: ShiftSlotResponse[]
    baseline: string
  },
): boolean {
  return serializeShiftRequestDraftState(draft.slots, draft) !== draft.baseline
}
