<script setup lang="ts">
import type {
  EffortOwnerRecord,
  EffortSharePreview,
  EffortDefinitionToken,
} from '~/composables/useEffortShareApi'
import type { EffortSnapshotField } from '~/utils/effortFields'
import type { ActivityTemplate } from '~/types/activity'
import {
  buildDefaultMappingRows,
  canRetryEffortShare,
  canRevokeEffortShare,
  compatibleSourceFields,
  EFFORT_PENDING_RETRY_AFTER_MS,
  effortShareErrorKey,
  effortShareStatus,
  isStaleOwnerRecord,
  toMappingBody,
  type EffortMappingRow,
} from '~/utils/effortShare'
import { extractApiFieldErrors } from '~/utils/apiFieldErrors'
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { createLatestGuard } from '~/utils/latestRequest'

/**
 * F06.4.1 チーム共有ステップ（親設計 §2.1）。共有先チーム → テンプレート → 共有項目 → プレビュー → 明示共有を
 * 1 画面内で段階表示する。共有 API は preview 後の「この内容を共有」まで呼ばない。
 *
 * 原本の保存は呼び出し側（saveBeforePreview）の責務。保存済みなら保存せずに最新の原本を返す。
 */
interface MyTeam { id: number; slug: string; name?: string }

const props = defineProps<{
  /** 保存済みの原本（未保存なら null）。共有状態の表示・再試行・取消に使う。 */
  record: EffortOwnerRecord | null
  /** プレビュー前に原本を保存する。成功したら最新の原本、失敗したら null（失敗の表示は呼び出し側）。 */
  saveBeforePreview: () => Promise<EffortOwnerRecord | null>
  dirty?: boolean
  /**
   * フォームで選択している定義の項目。保存前（record が null）でも引き継ぎ候補に使う（親設計 §2.1。暗黙保存はしない）。
   * 保存済みの原本があれば、原本の定義を優先する。
   */
  formFields?: EffortSnapshotField[] | null
}>()

const emit = defineEmits<{ updated: [record: EffortOwnerRecord] }>()

const { t, te } = useI18n()
const api = useApi()
const shareApi = useEffortShareApi()
const recordApi = useEffortRecordApi()
const { getTemplates } = useActivityApi()
const { handleApiError } = useErrorHandler()
const { success } = useNotification()
const confirm = useConfirm()

function statusOf(e: unknown): number | undefined { return getLoadErrorHttpStatus(e) }

const teams = ref<MyTeam[]>([])
const teamsLoading = ref(true)
const teamsError = ref(false)
const templates = ref<ActivityTemplate[]>([])
const templatesLoading = ref(false)
/** テンプレート取得の失敗（空状態と区別して再試行を出す）。 */
const templatesError = ref<unknown>(null)
/** 定義スナップショットの取得失敗（再試行の表示に使う）。 */
const snapshotError = ref<unknown>(null)
const teamId = ref<number | null>(null)
const templateId = ref<number | null>(null)
const snapshot = ref<EffortDefinitionToken | null>(null)
const rows = ref<EffortMappingRow[]>([])
const selected = ref<string[]>([])
const preview = ref<EffortSharePreview | null>(null)
/**
 * 受理したプレビューの要求条件。確定 API はこの共有先・mappings・allowlist に固定し、現在の画面の選択からは組み立てない。
 * 見出しのチーム名もここから出す（遅延応答で表示と共有先が食い違わないように）。
 */
interface AcceptedPreview {
  teamId: number
  teamName: string
  mappings: ReturnType<typeof toMappingBody>
  selectedFieldKeys: string[]
}
const accepted = ref<AcceptedPreview | null>(null)
/** チーム・テンプレートの切替やプレビューの再要求で世代を進め、古い応答（テンプレート・snapshot・preview）を捨てる。 */
const configGuard = createLatestGuard()
const previewGuard = createLatestGuard()
let configLatest: () => boolean = configGuard.next()
const busy = ref(false)
const errorMsg = ref('')
/**
 * 共有設定を編集する入口。'reshare' = 取消後の再共有、'change' = 公開中の共有の項目・対応の変更
 * （API 契約 §4: 既存共有への項目追加・allowlist/mapping 変更は新しい preview → 共有 PUT。共有先チームは変えない）。
 */
const configMode = ref<'reshare' | 'change' | null>(null)
/** テンプレート選択欄の表示値（破棄確認を拒否したときに元へ戻す）。 */
const templateSelection = ref<number | null>(null)
/** チーム選択欄の表示値。破棄確認を拒否したときに元のチームへ戻すため、確定済みの teamId と分けて持つ。 */
const teamSelection = ref<number | null>(null)
/** 初期の対応（テンプレート選択直後）の署名。利用者が対応・上書き値を変えたかの判定に使う。 */
let defaultRowsSignature = '[]'
/**
 * 状態確認（ポーリング・手動確認）の世代。取消・再試行・共有の開始と終了、記録の切替で進め、
 * それより前に始まった確認の遅延応答（例: 取消前に読んだ PENDING）で表示を巻き戻さない。
 */
const statusGuard = createLatestGuard()
/**
 * 表示している記録（props.record）の世代。記録を切り替えるたびに進め、前の記録に対して始めた操作の応答は
 * 一覧への反映（ID で振り分け）だけにして、今の記録の設定・プレビュー・確認には触れない。
 */
const recordGuard = createLatestGuard()
let recordLatest: () => boolean = recordGuard.next()
/** プレビュー前の原本保存中か（この間の record の null → 保存済みへの変化は記録の切替ではない）。 */
let savingForPreview = false
/** 再試行の可否（PENDING が 60 秒を超えたか）の判定に使う現在時刻。期限に達した時点で更新して再描画する。 */
const now = ref(Date.now())
let retryTimer: ReturnType<typeof setTimeout> | null = null
let shareKey: { key: string; signature: string } | null = null
let actionKey: { name: string; key: string } | null = null

const share = computed(() => props.record?.share ?? null)
const status = computed(() => effortShareStatus(share.value))
/** 公開中（または反映失敗）の共有は、取り消さずに項目・対応を変更できる。反映中・管理者非表示・取消済みは対象外。 */
const canChange = computed(() => share.value?.state === 'VISIBLE' || share.value?.state === 'FAILED')
/**
 * 共有設定を編集できるのは、共有が無い・取消後に「共有し直す」を押した・公開中に「共有内容を変更」を押したとき。
 * 開始済みの共有変更は、原本の訂正（保存）に伴う一時的な PENDING でも続ける（保存後のプレビュー・確定へ進めるように）。
 */
const showConfig = computed(() => !share.value
  || (share.value.state === 'REVOKED' && configMode.value === 'reshare')
  || (configMode.value === 'change' && (canChange.value || share.value.state === 'PENDING')))
const canRetry = computed(() => canRetryEffortShare(share.value, now.value))
const targetFields = computed<EffortSnapshotField[]>(() => snapshot.value?.definition?.fields ?? [])
const sourceFields = computed<EffortSnapshotField[]>(() => props.record?.definition?.fields ?? props.formFields ?? [])
function teamNameOf(id: number | null): string {
  const tm = teams.value.find((x) => x.id === id)
  return tm?.name ?? tm?.slug ?? ''
}

function fieldLabel(f: EffortSnapshotField): string {
  if (f.labelKey && te(f.labelKey)) return t(f.labelKey)
  return f.label ?? f.fieldKey ?? ''
}

function rowOf(key: string | undefined): EffortMappingRow | undefined {
  return rows.value.find((r) => r.targetFieldKey === key)
}

function sourceOptions(target: EffortSnapshotField) {
  return [
    { value: null as string | null, label: t('effort.share.sourceNone') },
    ...compatibleSourceFields(target, sourceFields.value).map((s) => ({ value: s.fieldKey ?? null, label: fieldLabel(s) })),
  ]
}

/** 共有の入力（共有項目・対応・上書き値・プレビュー）が初期状態から変わっているか。チーム切替の破棄確認に使う。 */
function hasSharedState(): boolean {
  return selected.value.length > 0 || preview.value !== null || JSON.stringify(rows.value) !== defaultRowsSignature
}

function overrideOptions(target: EffortSnapshotField) {
  return [
    { value: '', label: t('effort.share.overrideNone') },
    ...(target.options ?? []).map((o) => ({
      value: o.key ?? '',
      label: o.labelKey && te(o.labelKey) ? t(o.labelKey) : (o.label ?? o.key ?? ''),
    })),
  ]
}

function resetFromTeam() {
  templates.value = []
  templatesError.value = null
  templateId.value = null
  templateSelection.value = null
  resetFromTemplate()
}

function resetFromTemplate() {
  // 前の共有先・テンプレートに対する要求の応答は、以後すべて捨てる。
  configLatest = configGuard.next()
  previewGuard.next()
  busy.value = false
  accepted.value = null
  snapshot.value = null
  snapshotError.value = null
  rows.value = []
  defaultRowsSignature = '[]'
  selected.value = []
  preview.value = null
  errorMsg.value = ''
  shareKey = null
}

async function loadTeams() {
  teamsLoading.value = true
  teamsError.value = false
  try {
    teams.value = (await api<{ data: MyTeam[] }>('/api/v1/me/teams')).data ?? []
    if (teams.value.length === 1 && teamId.value === null && showConfig.value) {
      teamId.value = teams.value[0]!.id
      teamSelection.value = teamId.value
      await loadTemplates()
    }
  } catch {
    teamsError.value = true
  } finally {
    teamsLoading.value = false
  }
}

async function loadTemplates() {
  const id = teamId.value
  if (id === null) return
  const isLatest = configLatest
  templatesLoading.value = true
  templatesError.value = null
  try {
    const list = (await getTemplates('TEAM', id)).data ?? []
    if (isLatest()) templates.value = list
  } catch (e) {
    // 空状態（テンプレートなし）と区別し、同じチームの取得を再試行できるようにする。
    if (isLatest()) templatesError.value = e
  } finally {
    if (isLatest()) templatesLoading.value = false
  }
}

/** 共有先チームを確定し、テンプレートと共有項目をクリアして候補を取り直す。 */
function selectTeam(next: number | null) {
  teamId.value = next
  teamSelection.value = next
  resetFromTeam()
  if (next !== null) void loadTemplates()
}

/** チーム切替でテンプレートと共有項目をクリアする。入力済みなら破棄してよいか ConfirmDialog で確認し、拒否なら選択欄も元へ戻す。 */
function onTeamChange(next: number | null) {
  teamSelection.value = next
  if (next === teamId.value) return
  if (!hasSharedState()) { selectTeam(next); return }
  const restore = () => { teamSelection.value = teamId.value }
  confirm.require({
    header: t('effort.discard.header'),
    message: t('effort.discard.message'),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('effort.discard.accept'),
    rejectLabel: t('effort.discard.reject'),
    accept: () => selectTeam(next),
    reject: restore,
    onHide: restore,
  })
}

/**
 * テンプレートの切替。共有の入力（共有項目・対応・上書き値・プレビュー）があれば、チーム切替と同じく破棄を確認し、
 * 拒否なら入力と選択欄を元のテンプレートのまま保つ（親設計 §2）。
 */
function onTemplateChange(next: number | null) {
  templateSelection.value = next
  if (next === templateId.value) return
  if (!hasSharedState()) { void selectTemplate(next); return }
  const restore = () => { templateSelection.value = templateId.value }
  confirm.require({
    header: t('effort.discard.header'),
    message: t('effort.discard.message'),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('effort.discard.accept'),
    rejectLabel: t('effort.discard.reject'),
    accept: () => { void selectTemplate(next) },
    reject: restore,
    onHide: restore,
  })
}

/** 定義トークンを取得した時刻（応答に expiresAt が無いときの期限の起点。API 契約: 10 分有効）。 */
let tokenFetchedAt = 0
const TOKEN_TTL_MS = 10 * 60_000
/** 期限の直前で送らないための余裕。 */
const TOKEN_MARGIN_MS = 30_000

async function selectTemplate(next: number | null) {
  templateId.value = next
  templateSelection.value = next
  resetFromTemplate()
  if (next === null || teamId.value === null) return
  const isLatest = configLatest
  busy.value = true
  try {
    const snap = (await shareApi.createDefinitionSnapshot(teamId.value, next)).data
    if (!isLatest()) return
    snapshot.value = snap
    tokenFetchedAt = Date.now()
    rows.value = buildDefaultMappingRows(snap.definition?.fields ?? [], sourceFields.value)
    defaultRowsSignature = JSON.stringify(rows.value)
    // 公開中の共有の変更では、現在の共有項目のうち新しい定義にあるものを初期選択にする（追加は本人が選ぶ）。
    if (configMode.value === 'change') {
      const keys = new Set((snap.definition?.fields ?? []).map((f) => f.fieldKey))
      selected.value = (share.value?.selectedFieldKeys ?? []).filter((k) => keys.has(k))
    }
  } catch (e) {
    // 業務上の拒否（廃止テンプレート等）は理由を示す。通信断・5xx 等の取得失敗は空の項目一覧と区別し、
    // 同じチーム・テンプレートの取得を再試行できるようにする（FE 規約 §取得失敗）。
    if (!isLatest()) return
    if (effortShareErrorKey(e)) showError(e)
    else snapshotError.value = e
  } finally {
    if (isLatest()) busy.value = false
  }
}

/** 定義スナップショットの取得失敗からの再試行。選択中のチーム・テンプレートのまま同じ取得をやり直す。 */
function retrySnapshot() {
  void selectTemplate(templateId.value)
}

function tokenExpiresAt(): number {
  const exp = snapshot.value?.expiresAt ? Date.parse(snapshot.value.expiresAt) : Number.NaN
  return Number.isFinite(exp) ? exp : tokenFetchedAt + TOKEN_TTL_MS
}

/** 定義の同一性（同じ定義・同じ revision）。変わっていなければ入力（対応・上書き値・共有項目）を保ったままトークンだけ取り替える。 */
function sameDefinition(a: EffortDefinitionToken | null, b: EffortDefinitionToken | null): boolean {
  return !!a?.definition && !!b?.definition
    && a.definition.definitionUuid === b.definition.definitionUuid
    && a.definition.revision === b.definition.revision
}

/**
 * 定義トークン（10 分有効）の期限が近ければ、同じチーム・テンプレートで取り直す（API 契約 §4）。
 * 定義が変わっていなければ入力を保ち、変わっていれば対応を作り直して選び直しを求める（false）。
 */
async function ensureFreshToken(): Promise<boolean> {
  if (Date.now() < tokenExpiresAt() - TOKEN_MARGIN_MS) return true
  const tid = teamId.value
  const tpl = templateId.value
  if (tid === null || tpl === null) return false
  const isLatest = configLatest
  const fresh = (await shareApi.createDefinitionSnapshot(tid, tpl)).data
  if (!isLatest()) return false
  const before = snapshot.value
  snapshot.value = fresh
  tokenFetchedAt = Date.now()
  if (sameDefinition(before, fresh)) return true
  rows.value = buildDefaultMappingRows(fresh.definition?.fields ?? [], sourceFields.value)
  defaultRowsSignature = JSON.stringify(rows.value)
  selected.value = []
  errorMsg.value = t('effort.share.definitionChanged')
  return false
}

function showError(e: unknown) {
  const key = effortShareErrorKey(e)
  if (key) {
    errorMsg.value = t(key)
    return
  }
  if (statusOf(e) === 400) {
    const errs = extractApiFieldErrors(e)
    if (errs.length > 0) {
      errorMsg.value = errs.map((x) => x.message).join(' / ')
      return
    }
  }
  handleApiError(e)
}

function validateSelection(): boolean {
  if (selected.value.length === 0) {
    errorMsg.value = t('effort.share.needFields')
    return false
  }
  return true
}

/** 要求時の入力（共有先・テンプレート・mappings・allowlist）の署名。応答時に現在の入力と一致するかを照合する。 */
function inputSignature(): string {
  return JSON.stringify([teamId.value, templateId.value, snapshot.value?.definitionToken ?? null, toMappingBody(rows.value), [...selected.value]])
}

async function runPreview() {
  errorMsg.value = ''
  const tid = teamId.value
  if (tid === null || !snapshot.value?.definitionToken) return
  if (!validateSelection()) return
  const isConfigLatest = configLatest
  const isPreviewLatest = previewGuard.next()
  busy.value = true
  let signature = ''
  // 要求中に共有先・テンプレート・入力が変わった、またはより新しいプレビュー要求が始まったら、その応答は捨てる
  // （表示中のチームと実際の共有先の食い違いを防ぐ）。
  // 原本フォームに未保存の変更が入った後の応答も捨てる（プレビューは保存済みの原本に対するものだけ）。
  const stillCurrent = () => isConfigLatest() && isPreviewLatest() && inputSignature() === signature && !props.dirty
  try {
    // 定義トークンの期限切れで送らない（入力を保ったまま取り直す）。
    const fresh = await ensureFreshToken()
    if (!fresh || !isConfigLatest() || !isPreviewLatest()) return
    const token = snapshot.value?.definitionToken
    if (!token) return
    const mappings = toMappingBody(rows.value)
    const selectedFieldKeys = [...selected.value]
    signature = inputSignature()
    // 新規記録の初回保存で record が null → 保存済みへ変わるのは同じ記録（記録の切替として扱わない）。
    savingForPreview = true
    let saved: EffortOwnerRecord | null
    try {
      saved = await props.saveBeforePreview()
    } finally {
      savingForPreview = false
    }
    if (!saved?.id || !stillCurrent()) return
    const res = (await shareApi.preview(saved.id, {
      version: saved.version ?? 0,
      teamId: tid,
      definitionToken: token,
      mappings,
      selectedFieldKeys,
    })).data
    if (!stillCurrent()) return
    preview.value = res
    accepted.value = { teamId: tid, teamName: teamNameOf(tid), mappings, selectedFieldKeys }
  } catch (e) {
    // トークンの取り直し（signature 確定前）の失敗も、要求が最新なら表示する。
    if (!isConfigLatest() || !isPreviewLatest() || (signature !== '' && inputSignature() !== signature)) return
    preview.value = null
    accepted.value = null
    showError(e)
  } finally {
    if (isPreviewLatest()) busy.value = false
  }
}

function backToInput() {
  previewGuard.next()
  preview.value = null
  accepted.value = null
  errorMsg.value = ''
}

async function confirmShare() {
  const p = preview.value
  const a = accepted.value
  const rec = props.record
  if (!p?.previewToken || !a || !rec?.id) return
  // 原本に未保存の変更があるなら確定しない（保存と再確認を求める）。
  if (props.dirty) { invalidatePreviewForEdit(); return }
  // 確定先は受理済みプレビューに固定する（previewToken 内の共有先と、送る mappings・allowlist を一致させる）。
  const body = {
    version: p.recordVersion ?? rec.version ?? 0,
    previewToken: p.previewToken,
    mappings: a.mappings,
    selectedFieldKeys: a.selectedFieldKeys,
  }
  const signature = JSON.stringify(body)
  if (!shareKey || shareKey.signature !== signature) shareKey = { key: crypto.randomUUID(), signature }
  const isSameRecord = beginShareOperation()
  try {
    const res = await shareApi.share(rec.id, body, shareKey.key)
    // 一覧への反映は呼び出し側が ID で振り分ける。画面の設定・確認の再開は、操作した記録を表示しているときだけ。
    emit('updated', res.data)
    if (!isSameRecord()) return
    shareKey = null
    preview.value = null
    accepted.value = null
    configMode.value = null
    success(t('effort.share.done'))
    startPolling()
  } catch (e) {
    if (isSameRecord()) showError(e)
  } finally {
    endShareOperation(isSameRecord)
  }
}

function keyFor(name: string): string {
  if (!actionKey || actionKey.name !== name) actionKey = { name, key: crypto.randomUUID() }
  return actionKey.key
}

async function retryShare() {
  const rec = props.record
  const sh = share.value
  if (!rec?.id || !sh) return
  const isSameRecord = beginShareOperation()
  try {
    const res = await shareApi.retry(rec.id, rec.version ?? 0, sh.version ?? 0, keyFor(`retry:${sh.version}`))
    emit('updated', res.data)
    if (!isSameRecord()) return
    actionKey = null
    startPolling()
  } catch (e) {
    if (isSameRecord()) showError(e)
  } finally {
    endShareOperation(isSameRecord)
  }
}

/**
 * 取り消しの確認は、開いた時点の原本 ID と共有の版に固定する。確認中に表示中の原本が切り替わったり、
 * 共有が更新されたりしたら、その確認では取り消さない（別の原本・別の状態を取り消さないため）。
 */
function askRevoke() {
  const rec = props.record
  const sh = share.value
  if (!rec?.id || !sh) return
  const target = { recordId: rec.id, shareVersion: sh.version ?? 0 }
  confirm.require({
    header: t('effort.share.revokeConfirm.header'),
    message: t('effort.share.revokeConfirm.message'),
    icon: 'pi pi-exclamation-triangle',
    acceptLabel: t('effort.share.revokeConfirm.accept'),
    rejectLabel: t('effort.share.revokeConfirm.reject'),
    acceptClass: 'p-button-danger',
    accept: () => revokeShare(target),
  })
}

async function revokeShare(target: { recordId: string, shareVersion: number }) {
  const rec = props.record
  const sh = share.value
  if (!rec?.id || !sh || rec.id !== target.recordId || (sh.version ?? 0) !== target.shareVersion) return
  const isSameRecord = beginShareOperation()
  try {
    const res = await shareApi.revoke(rec.id, rec.version ?? 0, sh.version ?? 0, keyFor(`revoke:${sh.version}`))
    emit('updated', res.data)
    if (!isSameRecord()) return
    actionKey = null
    configMode.value = null
    success(t('effort.share.revoked'))
  } catch (e) {
    if (isSameRecord()) showError(e)
  } finally {
    endShareOperation(isSameRecord)
  }
}

// ---- 状態の確認（共有 202 後は最大 5 秒間隔・画面が見えている間だけ・30 秒で自動取得を止める。API 契約 §4.1）
const polling = ref(false)
let timer: ReturnType<typeof setTimeout> | null = null
let pollStarted = 0

/**
 * 共有・再試行・取消の開始と終了。どちらでも状態確認の世代を進め、操作の前後に始まった確認の遅延応答を捨てる
 * （操作の応答が最新の状態。続きの確認は操作の後に startPolling で始め直す）。
 */
function beginShareOperation(): () => boolean {
  statusGuard.next()
  stopPolling()
  busy.value = true
  errorMsg.value = ''
  return recordLatest
}

function endShareOperation(isSameRecord: () => boolean) {
  // 別の記録へ切り替わった後は、その記録の状態確認・操作中表示に触れない（切替時に初期化済み）。
  if (!isSameRecord()) return
  statusGuard.next()
  busy.value = false
}

async function refreshStatus() {
  const rec = props.record
  if (!rec?.id) return
  const isLatest = statusGuard.next()
  try {
    const res = await recordApi.get(rec.id)
    if (!isLatest()) return
    // 確認中に原本を保存した等で、手元の原本より古い応答は表示にも終了判定にも使わない。
    if (isStaleOwnerRecord(res.data, props.record)) return
    emit('updated', res.data)
    if (res.data.share?.state !== 'PENDING') stopPolling()
  } catch (e) {
    if (!isLatest()) return
    stopPolling()
    showError(e)
  }
}

/** ポーリングの実行の世代。止める・始め直すたびに進め、前の実行の予約・応答後の次回予約を無効にする。 */
let pollRun = 0

function stopPolling() {
  if (timer) clearTimeout(timer)
  timer = null
  polling.value = false
  pollRun += 1
}

/**
 * 状態確認は一度に1件だけ。応答（または失敗）を受けてから次の確認を 5 秒後に予約する
 * （応答が 5 秒を超える環境で、次の要求が前の要求を失効させ続けないように）。
 */
function scheduleNextPoll(run: number) {
  timer = setTimeout(async () => {
    timer = null
    if (run !== pollRun) return
    if (Date.now() - pollStarted > 30_000) { stopPolling(); return }
    if (typeof document === 'undefined' || document.visibilityState !== 'hidden') await refreshStatus()
    if (run === pollRun && polling.value) scheduleNextPoll(run)
  }, 5000)
}

function startPolling() {
  stopPolling()
  pollStarted = Date.now()
  polling.value = true
  scheduleNextPoll(pollRun)
}

/**
 * 原本の未保存の変更は、表示中のプレビューを無効にする（保存済みの版と値で作ったプレビューなので、
 * そのまま確定すると訂正前の値を公開する。親設計 §2.1: preview 後の原本変更は再確認を求める）。
 */
function invalidatePreviewForEdit() {
  if (!preview.value) return
  previewGuard.next()
  preview.value = null
  accepted.value = null
  errorMsg.value = t('effort.share.previewInvalidated')
}

function startReshare() {
  configMode.value = 'reshare'
  selectTeam(teams.value.length === 1 ? teams.value[0]!.id : null)
}

/** 公開中の共有の項目・対応を変更する。共有先チームは変えない（変えるときは先に取消。親設計 §2）。 */
function startChange() {
  configMode.value = 'change'
  selectTeam(share.value?.teamId ?? null)
}

function cancelConfig() {
  configMode.value = null
  selectTeam(null)
}

/** PENDING のまま 60 秒を超えた時点で再試行ボタンを出すため、期限に達したら現在時刻を進める。 */
function scheduleRetryTick() {
  if (retryTimer) clearTimeout(retryTimer)
  retryTimer = null
  now.value = Date.now()
  const sh = share.value
  if (sh?.state !== 'PENDING' || !sh.updatedAt) return
  const remaining = Date.parse(sh.updatedAt) + EFFORT_PENDING_RETRY_AFTER_MS - now.value
  if (Number.isFinite(remaining) && remaining >= 0) retryTimer = setTimeout(scheduleRetryTick, remaining + 1)
}

watch(() => [share.value?.state, share.value?.updatedAt], scheduleRetryTick, { immediate: true })
watch(() => props.dirty, (d) => { if (d) invalidatePreviewForEdit() })
// 原本の保存（訂正）で共有が PENDING へ移ったら、反映の確認を始める（操作ボタン経由でなくても結果を見られるように）。
watch(() => share.value?.state, (state, prev) => {
  if (state === 'PENDING' && prev !== undefined && prev !== 'PENDING') startPolling()
})
watch(() => props.record?.id, (_id, prev) => {
  if (prev == null && savingForPreview) return
  recordLatest = recordGuard.next()
  configMode.value = null
  statusGuard.next()
  stopPolling()
  busy.value = false
  errorMsg.value = ''
  shareKey = null
  actionKey = null
  // 前の記録のテンプレート・共有項目・プレビューを持ち越さない（共有先チームの選択は残す）。
  templateId.value = null
  templateSelection.value = null
  resetFromTemplate()
})
onMounted(loadTeams)
onBeforeUnmount(() => {
  stopPolling()
  if (retryTimer) clearTimeout(retryTimer)
})
</script>

<template>
  <SectionCard :title="t('effort.shareSave')" data-testid="effort-share-panel">
    <p class="mb-3 text-sm text-surface-500">{{ t('effort.share.saveFirst') }}</p>

    <!-- 共有状態（保存と共有は別結果として表示する） -->
    <div v-if="status" class="mb-3 flex flex-col gap-2" data-testid="effort-share-status">
      <div class="flex flex-wrap items-center gap-2">
        <span class="rounded-full bg-surface-100 px-3 py-1 text-sm font-medium dark:bg-surface-700" role="status" :data-testid="`effort-share-state-${share?.state}`">
          {{ t(status.key) }}
        </span>
        <span v-if="status.noteKey" class="text-sm text-surface-500" data-testid="effort-share-status-note">{{ t(status.noteKey) }}</span>
      </div>
      <p v-if="share?.state === 'PENDING'" class="text-sm text-surface-500">{{ t('effort.share.pendingHint') }}</p>
      <p v-if="share?.state === 'FAILED'" class="text-sm text-red-600" role="alert">{{ t('effort.error.shareFailed') }}</p>
      <div class="flex flex-wrap gap-2">
        <Button v-if="canRetry" :label="t('effort.share.retry')" icon="pi pi-refresh" class="min-h-11" :loading="busy" data-testid="effort-share-retry" @click="retryShare" />
        <Button v-if="share?.state === 'PENDING' && !polling" :label="t('effort.share.checking')" severity="secondary" outlined class="min-h-11" data-testid="effort-share-check" @click="refreshStatus" />
        <Button v-if="canRevokeEffortShare(share)" :label="t('effort.share.revoke')" severity="danger" outlined class="min-h-11" :loading="busy" data-testid="effort-share-revoke" @click="askRevoke" />
        <Button v-if="share?.state === 'REVOKED' && configMode !== 'reshare'" :label="t('effort.shareAgain')" class="min-h-11" data-testid="effort-share-again" @click="startReshare" />
        <Button v-if="canChange && configMode !== 'change'" :label="t('effort.share.change')" severity="secondary" outlined class="min-h-11" data-testid="effort-share-change" @click="startChange" />
      </div>
    </div>

    <template v-if="showConfig">
      <PageLoading v-if="teamsLoading" size="32px" />
      <div v-else-if="teamsError" class="flex flex-col items-start gap-2" role="alert" data-testid="effort-share-teams-error">
        <p class="text-sm text-red-600">{{ t('effort.share.loadError') }}</p>
        <Button :label="t('effort.templateSettings.retry')" icon="pi pi-refresh" outlined class="min-h-11" @click="loadTeams" />
      </div>
      <p v-else-if="teams.length === 0" class="text-sm text-surface-500" data-testid="effort-share-no-team">{{ t('effort.share.noTeam') }}</p>

      <div v-else class="flex flex-col gap-4">
        <div>
          <label for="effort-share-team" class="mb-1 inline-flex min-h-11 items-center text-sm font-medium">{{ t('effort.team') }}</label>
          <Select
            :model-value="teamSelection"
            input-id="effort-share-team"
            :disabled="configMode === 'change'"
            :options="teams.map((x) => ({ value: x.id, label: x.name ?? x.slug }))"
            option-label="label"
            option-value="value"
            class="min-h-11 w-full"
            data-testid="effort-share-team"
            @update:model-value="onTeamChange"
          />
          <p v-if="configMode === 'change'" class="mt-1 text-xs text-surface-500" data-testid="effort-share-change-hint">{{ t('effort.share.changeHint') }}</p>
        </div>
        <div v-if="configMode === 'change'">
          <Button :label="t('effort.share.changeCancel')" severity="secondary" outlined class="min-h-11" data-testid="effort-share-change-cancel" @click="cancelConfig" />
        </div>

        <div v-if="teamId !== null">
          <label for="effort-share-template" class="mb-1 inline-flex min-h-11 items-center text-sm font-medium">{{ t('effort.share.template') }}</label>
          <PageLoading v-if="templatesLoading" size="24px" />
          <DashboardErrorState
            v-else-if="templatesError"
            :error="templatesError"
            :message="t('effort.share.templatesLoadError')"
            testid="effort-share-templates-error"
            @retry="loadTemplates"
          />
          <p v-else-if="templates.length === 0" class="text-sm text-surface-500" data-testid="effort-share-no-template">{{ t('effort.share.noTemplate') }}</p>
          <Select
            v-else
            :model-value="templateSelection"
            input-id="effort-share-template"
            :options="templates.map((x) => ({ value: x.id, label: x.name }))"
            option-label="label"
            option-value="value"
            class="min-h-11 w-full"
            data-testid="effort-share-template"
            @update:model-value="onTemplateChange"
          />
          <DashboardErrorState
            v-if="snapshotError && !snapshot"
            class="mt-2"
            :error="snapshotError"
            :message="t('effort.share.snapshotLoadError')"
            testid="effort-share-snapshot-error"
            @retry="retrySnapshot"
          />
        </div>

        <fieldset v-if="snapshot && !preview" class="flex flex-col gap-3" data-testid="effort-share-fields">
          <legend class="mb-1 text-sm font-medium">{{ t('effort.sharedFields') }}</legend>
          <div
            v-for="f in targetFields"
            :key="f.fieldKey"
            class="flex flex-col gap-2 rounded-lg border border-surface-200 p-3 dark:border-surface-700"
          >
            <label class="flex min-h-11 items-center gap-2 text-sm font-medium">
              <Checkbox v-model="selected" :value="f.fieldKey" :input-id="`effort-share-sel-${f.fieldKey}`" :data-testid="`effort-share-select-${f.fieldKey}`" />
              <span class="break-words">{{ fieldLabel(f) }}</span>
            </label>
            <div v-if="rowOf(f.fieldKey)" class="grid grid-cols-1 gap-2 sm:grid-cols-2">
              <label class="flex min-w-0 flex-col gap-1 text-xs text-surface-500">
                {{ t('effort.share.source') }}
                <Select
                  v-model="rowOf(f.fieldKey)!.sourceFieldKey"
                  :options="sourceOptions(f)"
                  option-label="label"
                  option-value="value"
                  class="min-h-11 w-full text-base"
                  :data-testid="`effort-share-source-${f.fieldKey}`"
                />
              </label>
              <label v-if="rowOf(f.fieldKey)!.sourceFieldKey === null" class="flex min-w-0 flex-col gap-1 text-xs text-surface-500">
                {{ t('effort.share.override') }}
                <!-- 選択肢の項目は定義の選択肢から選び、キーを送る（BE は選択肢キーだけを受理する） -->
                <Select
                  v-if="f.type === 'SELECT'"
                  v-model="rowOf(f.fieldKey)!.valueOverride"
                  :options="overrideOptions(f)"
                  option-label="label"
                  option-value="value"
                  class="min-h-11 w-full text-base"
                  :data-testid="`effort-share-override-${f.fieldKey}`"
                />
                <InputText v-else v-model="rowOf(f.fieldKey)!.valueOverride" class="min-h-11 w-full text-base" :data-testid="`effort-share-override-${f.fieldKey}`" />
              </label>
            </div>
          </div>
        </fieldset>

        <!-- プレビュー（私的メモは含まない） -->
        <div v-if="preview" class="flex flex-col gap-3" data-testid="effort-share-preview">
          <h3 class="text-sm font-semibold">{{ t('effort.shareTarget', { team: accepted?.teamName ?? '' }) }}</h3>
          <dl class="grid grid-cols-1 gap-2 rounded-lg border border-surface-200 p-3 dark:border-surface-700 sm:grid-cols-2">
            <template v-for="f in preview.projection?.fields ?? []" :key="f.fieldKey">
              <dt class="text-xs text-surface-500">{{ f.label }}</dt>
              <dd class="break-words text-sm">{{ f.displayValue ?? f.value ?? '' }}</dd>
            </template>
          </dl>
          <p class="text-xs text-surface-500">{{ t('effort.share.previewNote') }}</p>
        </div>

        <p v-if="errorMsg" class="text-sm text-red-600" role="alert" data-testid="effort-share-error">{{ errorMsg }}</p>

        <div v-if="snapshot" class="flex flex-wrap gap-2">
          <template v-if="!preview">
            <Button
              :label="dirty || !record ? t('effort.sharePreviewSave') : t('effort.preview')"
              :loading="busy"
              class="min-h-11"
              data-testid="effort-share-preview-btn"
              @click="runPreview"
            />
          </template>
          <template v-else>
            <Button :label="t('effort.backToInput')" severity="secondary" outlined class="min-h-11" data-testid="effort-share-back" @click="backToInput" />
            <Button :label="t('effort.shareConfirm')" :loading="busy" class="min-h-11" data-testid="effort-share-confirm" @click="confirmShare" />
          </template>
        </div>
      </div>
    </template>
    <p v-else-if="errorMsg" class="text-sm text-red-600" role="alert" data-testid="effort-share-error">{{ errorMsg }}</p>
  </SectionCard>
</template>
