<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import { parseApiError } from '~/utils/apiError'
import {
  ALLOCATION_AMOUNT_KEYS,
  classifyCorrectionError,
  createCorrectionCommandStore,
} from '~/utils/shiftBudgetCorrection'
import { UNCOUNTED_SHIFT_ADD_CONTENT } from '~/utils/shiftBudgetCorrectionContent'
import type {
  AllocationCreateRequest,
  AllocationResponse,
  AllocationUpdateRequest,
  UncountedShift,
} from '~/types/shiftBudget'

/**
 * F08.7 Phase 10-γ: 予算割当 CRUD 画面 (`/admin/shift-budget/allocations`)。
 *
 * <p>設計書 §7.1 に準拠。一覧 + 新規作成モーダル + 編集モーダル + 論理削除確認。</p>
 *
 * <p>権限:</p>
 * <ul>
 *   <li>BUDGET_VIEW: 一覧・詳細閲覧（誰でも閲覧可、Service 層で 403 を返却）</li>
 *   <li>BUDGET_ADMIN: 作成・編集・削除（バックエンドが権限不足時 403 を返す）</li>
 * </ul>
 *
 * <p>組織スコープが選択されていない場合は誘導メッセージを表示する。</p>
 */
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const route = useRoute()
const scopeStore = useScopeStore()
const notification = useNotification()
const api = useShiftBudgetApi()

// ストアの組織 ID は数値 ID（文字列）。BE のヘッダ X-Organization-Id は数値のみ受けるため number で扱う（CMP-261126-1100）
const organizationId = computed(() => {
  if (scopeStore.current.type !== 'organization') return null
  const id = Number(scopeStore.current.id)
  return Number.isSafeInteger(id) && id > 0 ? id : null
})

// 入口ガード（CMP-261121-2127）。BE の閲覧系 API と同じく「組織に在籍し BUDGET_VIEW を持つ」利用者だけを通す
// （組織の ADMIN / DEPUTY_ADMIN というロールでは判定しない）。判定が通るまで API を呼ばず本文も出さない。
// 組織スコープ以外は対象外で、ページ自身の「組織を選択」案内に任せる。
const budgetAccess = useShiftBudgetAdminAccess()
/**
 * 予算の管理操作（BUDGET_ADMIN）を出してよいかの判定。
 * BE は権限が無ければ 403 を返す（その防御は外していない）。ここでは弾かれる操作を
 * そもそも画面に出さないために使う。CMP-260913-1251。
 */
const { canManageBudget, canViewBudget } = budgetAccess
const { ready } = useShiftBudgetViewGuard(budgetAccess)


const allocations = ref<AllocationResponse[]>([])
const total = ref(0)
const page = ref(0)
const pageSize = ref(20)
const loading = ref(false)
/** 一覧取得の失敗。空配列のまま「割当が登録されていません」に化けさせないために保持する。 */
const loadError = ref<unknown>(null)
const loadFailed = ref(false)
let loadRequest = 0

const formVisible = ref(false)
const editingAllocation = ref<AllocationResponse | null>(null)
const saving = ref(false)
let saveRequest = 0

/** 保存 API が返した理由。ダイアログ内に出す（握りつぶさない）。 */
const formFieldErrors = ref<Record<string, string>>({})
const formError = ref('')

function clearFormErrors() {
  formFieldErrors.value = {}
  formError.value = ''
}

/** 保存失敗時、BE の理由を画面へ出す。理由が無いときだけ汎用文言に落とす。 */
function reportSaveError(error: unknown, fallbackKey: string) {
  const parsed = parseApiError(error)
  formFieldErrors.value = parsed.fieldErrors
  formError.value = parsed.message ?? ''
  notification.error(parsed.message || Object.values(parsed.fieldErrors)[0] || t(fallbackKey))
}

/**
 * 通知（閾値超過警告）の遷移先 `?allocationId={id}` で指された割当。一覧のその行を強調する。
 * クエリが無い・数値でない・一覧に無いときは何も強調せず、一覧は普通に表示する。
 */
const highlightedAllocationId = computed<number | null>(() => {
  const raw = route.query.allocationId
  const value = Array.isArray(raw) ? raw[0] : raw
  if (typeof value !== 'string' || !/^\d+$/.test(value)) return null
  return Number(value)
})

function allocationRowClass(row: AllocationResponse): string {
  if (highlightedAllocationId.value === null || row.id !== highlightedAllocationId.value) return ''
  return `allocation-row-highlight allocation-row-${row.id} bg-yellow-50 dark:bg-yellow-900/20`
}

/** 強調対象の行が描画されたら、画面内へスクロールする（無ければ何もしない）。 */
async function scrollToHighlighted() {
  if (highlightedAllocationId.value === null || typeof document === 'undefined') return
  await nextTick()
  document.querySelector(`.allocation-row-${highlightedAllocationId.value}`)
    ?.scrollIntoView?.({ block: 'center', behavior: 'smooth' })
}

const deleteConfirmVisible = ref(false)
const deleteTarget = ref<AllocationResponse | null>(null)
/** 削除 API が返した理由（確定済み消化の残存など）。汎用文言に丸めずダイアログ内へ出す。 */
const deleteError = ref('')

/** CMP-260910-1558: 確定済み消化の一覧・解除ダイアログ。 */
const confirmedVisible = ref(false)
const confirmedTarget = ref<AllocationResponse | null>(null)

/** 確定済み消化の件数（削除判定と同じ定義で BE が返す）。 */
function confirmedCount(allocation: AllocationResponse | null): number {
  return allocation?.confirmed_consumption_count ?? 0
}

/** 開いている確定済み消化ダイアログには、取り直した一覧の行を渡す（金額が変わればダイアログも取り直す）。 */
const confirmedRow = computed(() =>
  allocations.value.find(a => a.id === confirmedTarget.value?.id) ?? confirmedTarget.value)

/**
 * 確定済み消化ダイアログが取り直した割当詳細が一覧の行と違えば、一覧を取り直す。詳細の取得は一覧の取得と順序の保証が
 * 無く、受け取った値は一覧より古いことがあるので、行を置き換えない（新旧は load の世代で決まる）。
 */
function onAllocationRefreshed(detail: AllocationResponse) {
  const row = allocations.value.find(a => a.id === detail.id)
  if (row && ALLOCATION_AMOUNT_KEYS.some(key => row[key] !== detail[key])) void load()
}

function openConfirmed(allocation: AllocationResponse) {
  deleteConfirmVisible.value = false
  confirmedTarget.value = allocation
  confirmedVisible.value = true
}

/** 削除確認から、残っている確定済み消化の一覧へ移る。 */
function openConfirmedFromDelete() {
  if (deleteTarget.value) openConfirmed(deleteTarget.value)
}

async function onConfirmedReleased() {
  confirmedTarget.value = null
  await load()
}

async function load() {
  // 入口ガードの判定が通るまで API を呼ばない。
  if (!ready.value) return
  const request = ++loadRequest
  const loadOrganizationId = organizationId.value
  if (!loadOrganizationId) {
    allocations.value = []
    total.value = 0
    return
  }
  loading.value = true
  loadFailed.value = false
  loadError.value = null
  try {
    const res = await api.listAllocations(loadOrganizationId, page.value, pageSize.value)
    if (request !== loadRequest || organizationId.value !== loadOrganizationId) return
    // 削除などで今のページが範囲外になったら、残っている最後のページを読み直す（ページ送りが消えて戻れなくなるため）
    if (res.items.length === 0 && page.value > 0 && page.value * pageSize.value >= res.total) {
      page.value = Math.max(Math.ceil(res.total / pageSize.value) - 1, 0)
      return await load()
    }
    allocations.value = res.items
    total.value = res.total
    await scrollToHighlighted()
  }
  catch (error) {
    if (request !== loadRequest || organizationId.value !== loadOrganizationId) return
    allocations.value = []
    total.value = 0
    loadError.value = error
    loadFailed.value = true
    notification.error(t('shiftBudget.allocation.loadError'))
  }
  finally {
    if (request === loadRequest) loading.value = false
  }
}

function openCreate() {
  clearFormErrors()
  editingAllocation.value = null
  formVisible.value = true
}

function openEdit(allocation: AllocationResponse) {
  clearFormErrors()
  editingAllocation.value = allocation
  formVisible.value = true
}

async function handleCreate(payload: AllocationCreateRequest) {
  if (saving.value) return
  if (!organizationId.value) return
  const request = ++saveRequest
  const saveOrganizationId = organizationId.value
  saving.value = true
  clearFormErrors()
  try {
    await api.createAllocation(saveOrganizationId, payload)
    if (request !== saveRequest || organizationId.value !== saveOrganizationId) return
    notification.success(t('shiftBudget.allocation.createSuccess'))
    formVisible.value = false
    await load()
  }
  catch (error) {
    if (request !== saveRequest || organizationId.value !== saveOrganizationId) return
    reportSaveError(error, 'shiftBudget.allocation.createError')
  }
  finally { if (request === saveRequest) saving.value = false }
}

async function handleUpdate(args: { id: number; request: AllocationUpdateRequest }) {
  if (saving.value) return
  if (!organizationId.value) return
  const request = ++saveRequest
  const saveOrganizationId = organizationId.value
  saving.value = true
  clearFormErrors()
  try {
    await api.updateAllocation(saveOrganizationId, args.id, args.request)
    if (request !== saveRequest || organizationId.value !== saveOrganizationId) return
    notification.success(t('shiftBudget.allocation.updateSuccess'))
    formVisible.value = false
    await load()
  }
  catch (error) {
    if (request !== saveRequest || organizationId.value !== saveOrganizationId) return
    reportSaveError(error, 'shiftBudget.allocation.updateError')
  }
  finally { if (request === saveRequest) saving.value = false }
}

function openDelete(allocation: AllocationResponse) {
  deleteError.value = ''
  deleteTarget.value = allocation
  deleteConfirmVisible.value = true
}

async function confirmDelete() {
  if (!deleteTarget.value || !organizationId.value) return
  try {
    await api.deleteAllocation(organizationId.value, deleteTarget.value.id)
    notification.success(t('shiftBudget.allocation.deleteSuccess'))
    deleteConfirmVisible.value = false
    deleteTarget.value = null
    await load()
  }
  catch (error) {
    // 拒否の理由（確定済み消化・予定消化の残存など）を握りつぶさず示す。
    deleteError.value = parseApiError(error).message || t('shiftBudget.allocation.deleteError')
    notification.error(deleteError.value)
  }
}

// ===== 締め後に未計上の勤務（CMP-260909-2152 / ワンクリック追加） =====

/**
 * 月次締め済みの月で、割当の勤務なのに確定明細にも追加明細にも入っていない勤務（再公開でスキップされた分を含む）。
 * 行ごとの「締め後追加」から、slot・人・勤務日・時間・その日に有効な時給を初期値にした確認ダイアログを開き、
 * 理由を入れて1操作で追加できる。時給はリクエストに明示して送る（サーバは再計算しない）。
 */
const uncountedVisible = ref(false)
const uncountedTarget = ref<AllocationResponse | null>(null)
const uncountedItems = ref<UncountedShift[]>([])
const uncountedRevision = ref(0)
const uncountedLoading = ref(false)
/**
 * 未計上の勤務の取得失敗（Codex r2 P2）。0件（empty）と区別する: 未締め（409 BUDGET_024）は未締めの案内、
 * それ以外（通信断・権限・サーバー障害）は再試行できるエラー表示（FE 規約: 取得失敗を空状態へフォールバックさせない）。
 */
const uncountedError = ref<unknown>(null)
const uncountedNotClosed = ref(false)

const addVisible = ref(false)
const addTarget = ref<UncountedShift | null>(null)
const addRate = ref('')
const addReason = ref('')
const addSubmitting = ref(false)
/** 確定を押した後、送信の直前に未計上の一覧を取り直している。 */
const addVerifying = ref(false)
/** 訂正番号の競合（別の管理者が同じ締め期間を訂正した）後に、一覧と訂正番号を取り直せて再操作を待っている。 */
const addConflict = ref(false)
/** 競合で取り直し中。取り直しに成功してから「読み直した」と案内する。 */
let addConflictPending = false
/** 一覧の取り直しで対象の中身が変わった。最新の値を確認するまで送れない。 */
const addChanged = ref(false)
/**
 * 直前に送った追加が、登録された後に取り消されているかもしれない（結果不明のまま訂正番号が進んだ・閉じた後に成功が届いた）。
 * 確認するまで送れない。
 */
const addLost = ref(false)
/** 利用者が時給の欄を触った。触っていなければ、取り直した最新の時給に合わせる。 */
const addRateTouched = ref(false)
/** 利用者が時給を触った後に勤務日の時給の初期値が変わった（新しい初期値。無ければ null）。 */
const addRateChangedTo = ref<number | null>(null)
/**
 * 締め後追加の操作の世代。ダイアログを開く・閉じる・組織を切り替えるたびに進める。送信時の世代と組織を応答の時点で照合し、
 * 古い応答（勤務Aの送信後に閉じて勤務Bを開いた等）が今のダイアログを閉じたり、別の対象で競合の回復をしたりしないようにする
 * （CMP-260909-2152 Codex r8 P2）。
 */
let addOperation = 0
/** 追加できたか分からない失敗の後の再送に使う要求（訂正画面と同じ規則）。組織が変わったら捨てる。 */
const addCommands = createCorrectionCommandStore(() => crypto.randomUUID())
/** 追加ダイアログ内に出す失敗の理由。 */
const addError = ref('')
/** BUDGET_025 / 033: この締め期間の追加を止める理由。 */
const addBlocked = ref('')
/** 開いている追加ダイアログの送信結果が分からない（閉じたら一覧を取り直す）。 */
let addResultUnknown = false

/**
 * 割当と重なる締め期間の期間キー（YYYY-MM）。締め日が末日でない組織では締め期間は暦月と一致しない
 * （20日締めなら 5月 = 4/21〜5/20）ため、暦月を数えずに BE の締め期間一覧（GET /allocations/{id}/close-periods）を使う。
 */
const uncountedPeriods = ref<string[]>([])
/** 選択中の締め期間キー（既定は割当の開始日を含む締め期間）。 */
const uncountedMonth = ref('')
const uncountedMonthOptions = computed(() => uncountedPeriods.value.map(m => ({ label: m, value: m })))
/** 未計上の勤務の取得の世代。後から始めた取得の応答だけが一覧・revision・loading を更新する（後着した古い応答を捨てる）。 */
let uncountedRequest = 0

async function onUncountedMonthChange(month: string) {
  uncountedMonth.value = month
  addBlocked.value = ''
  await loadUncounted()
}

function failUncounted(error: unknown) {
  uncountedItems.value = []
  const stop = classifyCorrectionError(error)
  if (stop.action === 'block') addBlocked.value = stop.message ?? t('shiftBudget.uncounted.addError')
  const info = parseApiError(error)
  if (info.status === 409 && info.code === 'BUDGET_024') {
    uncountedNotClosed.value = true
    if (addVisible.value) {
      addVisible.value = false
      addTarget.value = null
      notification.warn(t('shiftBudget.uncounted.notClosed'))
    }
    return
  }
  uncountedError.value = error
  notification.error(t('shiftBudget.uncounted.loadError'))
}

async function loadUncounted() {
  if (!organizationId.value || !uncountedTarget.value || !uncountedMonth.value) return
  const commandPrefix = `${uncountedTarget.value.id}:${uncountedMonth.value}:`
  const request = ++uncountedRequest
  uncountedLoading.value = true
  uncountedError.value = null
  uncountedNotClosed.value = false
  try {
    const res = await api.listUncountedShifts(organizationId.value, uncountedTarget.value.id, uncountedMonth.value)
    if (request !== uncountedRequest) return
    uncountedItems.value = res.items
    uncountedRevision.value = res.revision ?? 0
    addCommands.discardStale(uncountedRevision.value, commandPrefix)
    // 後から始めた取得に追い越された応答はここへ来ないので、照合と操作の再開は最新の一覧を採用したときだけ起きる
    uncountedLoading.value = false
    syncAddTarget()
  }
  catch (error) {
    if (request !== uncountedRequest) return
    failUncounted(error)
  }
  finally {
    if (request === uncountedRequest) uncountedLoading.value = false
  }
}

/**
 * ダイアログの取得（締め期間一覧が未取得なら先に取り、続けて選択中の期間の一覧を取る）。初回表示と再試行で同じ処理を通す
 * （FE 規約: 再試行は初回と同じ取得処理。期間一覧の取得に失敗した後の再試行でも一覧まで取り直す）。
 */
async function loadUncountedDialog() {
  if (!organizationId.value || !uncountedTarget.value) return
  if (uncountedPeriods.value.length === 0) {
    const request = ++uncountedRequest
    uncountedLoading.value = true
    uncountedError.value = null
    uncountedNotClosed.value = false
    try {
      const res = await api.listAllocationClosePeriods(organizationId.value, uncountedTarget.value.id)
      if (request !== uncountedRequest) return
      uncountedPeriods.value = res.items.map(p => p.period_key)
      uncountedMonth.value = uncountedPeriods.value[0] ?? ''
    }
    catch (error) {
      if (request !== uncountedRequest) return
      uncountedLoading.value = false
      failUncounted(error)
      return
    }
    if (!uncountedMonth.value) {
      uncountedLoading.value = false
      return
    }
  }
  await loadUncounted()
}

async function openUncounted(allocation: AllocationResponse) {
  if (!organizationId.value) return
  ++uncountedRequest
  uncountedTarget.value = allocation
  uncountedPeriods.value = []
  uncountedMonth.value = ''
  uncountedItems.value = []
  uncountedRevision.value = 0
  uncountedError.value = null
  uncountedNotClosed.value = false
  addBlocked.value = ''
  uncountedVisible.value = true
  await loadUncountedDialog()
}

/** 追加の要求を保留する単位（割当・締め期間・勤務枠×人）。 */
function addCommandKey(item: UncountedShift) {
  return `${uncountedTarget.value?.id}:${uncountedMonth.value}:${item.slot_id}:${item.user_id}`
}

/** 開いている対象の確認待ちを置き場から読み直す。確認待ちでは「同じ内容でもう一度登録できます」を残さない。 */
function syncAddLost(item: UncountedShift) {
  addLost.value = addCommands.isLost(addCommandKey(item))
  if (addLost.value) addError.value = ''
}

function openAdd(item: UncountedShift) {
  ++addOperation
  addSubmitting.value = false
  addVerifying.value = false
  addTarget.value = item
  addRate.value = item.hourly_rate == null ? '' : String(item.hourly_rate)
  addRateTouched.value = false
  addChanged.value = false
  addRateChangedTo.value = null
  addReason.value = ''
  addConflict.value = false
  addConflictPending = false
  addError.value = ''
  syncAddLost(item)
  addResultUnknown = false
  addVisible.value = true
}

/**
 * 開いている追加ダイアログの対象を、採用した最新の一覧と照合する（照合はここだけ）。取得の理由（競合の回復・別の送信の成功・
 * 再読込）は問わない。送信中は応答が出てから、取得中・取得失敗の間は次に採用した一覧で照合する。
 * 候補が消えた・追加できなくなった場合は理由を示して閉じる。中身が変わった場合は対象を差し替え、最新の値を確認するまで
 * 送らせない（利用者が触っていない時給は最新値に合わせる）。
 */
function syncAddTarget() {
  const target = addTarget.value
  if (!addVisible.value || !target || addSubmitting.value) return
  if (uncountedLoading.value || uncountedError.value || uncountedNotClosed.value) return
  const fresh = uncountedItems.value.find(i => i.slot_id === target.slot_id && i.user_id === target.user_id)
  if (!fresh?.add_available) {
    // 一覧は取り直したばかりなので、閉じるときの取り直しは要らない
    addResultUnknown = false
    addVisible.value = false
    addTarget.value = null
    const goneKey = addCommands.mayBeRegistered(addCommandKey(target))
      ? 'shiftBudget.uncounted.maybeRegistered'
      : 'shiftBudget.uncounted.conflictGone'
    notification.warn(fresh
      ? t(`shiftBudget.uncounted.reason.${fresh.unavailable_reason ?? 'UNKNOWN'}`)
      : t(goneKey))
    // 別の操作や結果不明の送信で計上されていれば、割当の金額も変わっている
    void load()
    return
  }
  if (addConflictPending) {
    addConflictPending = false
    addConflict.value = true
  }
  syncAddLost(fresh)
  const changed = fresh.shift_id !== target.shift_id || fresh.work_date !== target.work_date
    || fresh.hours !== target.hours || fresh.hourly_rate !== target.hourly_rate
  if (!changed) return
  addTarget.value = fresh
  addChanged.value = true
  // 勤務枠が時給改定日をまたいで移動していれば、勤務日に有効な時給の初期値も変わる（Codex r9 P2）
  if (!addRateTouched.value) addRate.value = fresh.hourly_rate == null ? '' : String(fresh.hourly_rate)
  else if (fresh.hourly_rate !== target.hourly_rate) addRateChangedTo.value = fresh.hourly_rate ?? null
}

function confirmAddLatest() {
  if (addTarget.value) addCommands.acknowledge(addCommandKey(addTarget.value))
  addLost.value = false
  addChanged.value = false
  addRateChangedTo.value = null
}

function inputAddRate(value: string | undefined) {
  addRate.value = value ?? ''
  addRateTouched.value = true
}

const addRateValue = computed(() => Number(addRate.value))
const addReady = computed(() =>
  addTarget.value?.hours != null
  // 一覧が最新と分からない（取得中・取得失敗）間と、変わった内容を未確認の間は送らない
  && !uncountedLoading.value
  && !uncountedError.value
  && !addChanged.value
  && !addLost.value
  && addReason.value.trim().length > 0
  && Number.isFinite(addRateValue.value)
  && addRateValue.value > 0)

// ダイアログを閉じたら（キャンセル・×・外側のクリック）操作の世代を進め、送信中の応答が後から今のダイアログを変えないようにする
watch(addVisible, (visible) => {
  if (!visible) {
    ++addOperation
    addSubmitting.value = false
    addVerifying.value = false
    // 結果不明のまま閉じたら、登録されていた場合に備えて未計上の一覧と割当の金額を取り直す
    if (addResultUnknown) {
      addResultUnknown = false
      void loadUncounted()
      void load()
    }
  }
})

async function confirmAdd() {
  if (addVerifying.value || addSubmitting.value || addBlocked.value) return
  if (!organizationId.value || !uncountedTarget.value || !uncountedMonth.value || !addTarget.value || !addReady.value) return
  // 送信時の操作の世代・組織（応答の時点で照合する）
  const operation = addOperation
  const orgAtSend = organizationId.value
  const allocationAtSend = uncountedTarget.value.id
  const monthAtSend = uncountedMonth.value
  // 送る時給と理由は確定を押した時点の値（結果が出るまで入力欄も編集させない）
  const rateAtSend = addRateValue.value
  const reasonAtSend = addReason.value.trim()
  // 勤務枠の時間は訂正番号を変えずに変わるため、送信の直前に一覧を取り直して照合する（照合は syncAddTarget）
  addVerifying.value = true
  addConflict.value = false
  await loadUncounted()
  if (operation !== addOperation) return
  addVerifying.value = false
  if (organizationId.value !== orgAtSend || uncountedTarget.value?.id !== allocationAtSend
    || uncountedMonth.value !== monthAtSend) return
  // 照合で閉じた・中身が変わった・取得に失敗した・後の取得がまだ終わっていない場合は送らない
  const target = addTarget.value
  if (!addVisible.value || !target || addBlocked.value || !addReady.value) return
  const commandKey = addCommandKey(target)
  const command = addCommands.begin(commandKey)
  addSubmitting.value = true
  addError.value = ''
  try {
    await api.createMonthlyCloseCorrection(
      orgAtSend,
      allocationAtSend,
      monthAtSend,
      command.prepare({
        kind: 'ADD' as const,
        user_id: target.user_id,
        work_date: target.work_date,
        slot_id: target.slot_id,
        shift_id: target.shift_id,
        hours: target.hours ?? null,
        hourly_rate: rateAtSend,
        // 摘要は画面の言語の文言ではなく言語に依存しないコードで保存する（表示側で訳す）
        content: UNCOUNTED_SHIFT_ADD_CONTENT,
        reason: reasonAtSend,
      }, uncountedRevision.value),
    )
    command.settle('success')
    if (operation === addOperation) addResultUnknown = false
    if (operation !== addOperation) {
      // 送信元のダイアログはもう無い。今のダイアログは変えず、同じ組織なら追加の成功だけ伝えて一覧と金額を取り直す
      if (orgAtSend === organizationId.value) {
        notification.success(t('shiftBudget.uncounted.addSuccess'))
        // 取り直した一覧に同じ勤務が残っていれば、登録の後に取り消されている。取り直しを待たずに確認待ちにする
        addCommands.requireConfirmation(commandKey)
        if (addTarget.value) syncAddLost(addTarget.value)
        await Promise.all([loadUncounted(), load()])
      }
      return
    }
    notification.success(t('shiftBudget.uncounted.addSuccess'))
    addVisible.value = false
    addTarget.value = null
    addConflict.value = false
    // 追加した勤務は一覧から消え、割当の金額（訂正後）も更新される
    await Promise.all([loadUncounted(), load()])
  }
  catch (error) {
    const info = classifyCorrectionError(error)
    command.settle(info.action === 'unknown' ? 'unknown' : 'rejected')
    // 送信元のダイアログがもう無いなら、競合の回復（今のダイアログの対象を差し替える）も失敗の表示もしない
    if (operation !== addOperation) return
    // 訂正番号の競合（BUDGET_026）に加え、別の締め期間で同じ勤務枠×人が復活した（BUDGET_030）・再公開で予定が作られた
    // （BUDGET_031）場合も一覧を取り直す。後者2つは表示中の期間の訂正番号が変わらないため、古い候補のまま再操作しても
    // 成功しない。計上済みなら閉じ、まだ未計上なら同じダイアログで再操作させる（Codex r10 P2）
    if (info.action === 'refetch') {
      // 前回の「読み直しました」は消し、今回の取り直しに成功してから出し直す
      addConflict.value = false
      addConflictPending = true
      await loadUncounted()
      return
    }
    if (info.action === 'unknown') {
      addResultUnknown = true
      addError.value = t('shiftBudget.corrections.unknownResult')
    }
    else if (info.action === 'block') {
      addBlocked.value = info.message ?? t('shiftBudget.uncounted.addError')
    }
    else if (info.action === 'notClosed') {
      uncountedItems.value = []
      uncountedNotClosed.value = true
      addVisible.value = false
      addTarget.value = null
    }
    else {
      addError.value = info.message ?? t('shiftBudget.uncounted.addError')
    }
  }
  finally {
    if (operation === addOperation) {
      addSubmitting.value = false
      // 送信中に採用した一覧は、応答が出たここで照合する
      syncAddTarget()
    }
  }
}

/** 締めと訂正の履歴（CMP-260909-2152）。 */
function openCorrections(allocation: AllocationResponse) {
  navigateTo(`/admin/shift-budget/close-corrections?allocationId=${allocation.id}`)
}

function consumptionRate(allocation: AllocationResponse): number {
  const allocated = allocation.allocated_amount ?? 0
  const consumed = allocation.consumed_amount ?? 0
  if (allocated === 0) return 0
  return consumed / allocated
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  pageSize.value = event.rows
  load()
}

/**
 * 未計上の勤務の一覧・締め後追加のダイアログと対象を破棄する（組織の切替時）。取得の世代を進めて、旧組織の応答が後から
 * 届いても新組織の画面へ旧組織の勤務者・時給を出さない（CMP-260909-2152 Codex r6 P2）。
 */
function resetUncounted() {
  ++uncountedRequest
  ++addOperation
  addCommands.clear()
  addResultUnknown = false
  addError.value = ''
  addBlocked.value = ''
  addSubmitting.value = false
  addVerifying.value = false
  uncountedVisible.value = false
  uncountedTarget.value = null
  uncountedPeriods.value = []
  uncountedMonth.value = ''
  uncountedItems.value = []
  uncountedRevision.value = 0
  uncountedLoading.value = false
  uncountedError.value = null
  uncountedNotClosed.value = false
  addVisible.value = false
  addTarget.value = null
  addRate.value = ''
  addRateTouched.value = false
  addChanged.value = false
  addRateChangedTo.value = null
  addReason.value = ''
  addConflict.value = false
  addConflictPending = false
}

watch(organizationId, () => {
  ++loadRequest
  ++saveRequest
  saving.value = false
  formVisible.value = false
  editingAllocation.value = null
  clearFormErrors()
  resetUncounted()
  // 前の組織のページ番号を持ち越さない
  page.value = 0
  load()
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready" class="mx-auto max-w-7xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="t('shiftBudget.allocation.list')" />
      <Button
        v-if="organizationId && canManageBudget"
        :label="t('shiftBudget.allocation.create')"
        icon="pi pi-plus"
        @click="openCreate"
      />
    </div>

    <Message v-if="!organizationId" severity="warn" :closable="false" class="mb-4">
      {{ t('shiftBudget.scope.selectOrganization') }}
    </Message>

    <PageLoading v-else-if="loading" />

    <DashboardErrorState
      v-else-if="loadFailed"
      :error="loadError"
      testid="shift-budget-allocations-error-state"
      @retry="load"
    />

    <DataTable
      v-else
      :value="allocations"
      striped-rows
      data-key="id"
      size="small"
      :paginator="total > pageSize"
      :rows="pageSize"
      :total-records="total"
      :first="page * pageSize"
      lazy
      :row-class="allocationRowClass"
      @page="onPage"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ t('shiftBudget.allocation.empty') }}</div>
      </template>
      <Column field="id" :header="t('shiftBudget.allocation.id')">
        <template #body="{ data }: { data: AllocationResponse }">
          <!-- 375px でも横スクロールせずに押せるよう、締めに関する入口は先頭の列に文言つきで置く -->
          <!-- 列が潰れて文言が1文字ずつ折り返らないように、ボタンを並べる幅を確保する -->
          <div class="flex min-w-48 flex-col items-start gap-1">
            <span>{{ data.id }}</span>
            <!-- 未計上の勤務の一覧は BUDGET_VIEW で読める（時給・時間の初期値と追加は BUDGET_ADMIN のみ） -->
            <Button
              v-if="canManageBudget || canViewBudget"
              :data-testid="`uncounted-shifts-open-${data.id}`"
              :label="t('shiftBudget.uncounted.open')"
              icon="pi pi-clock"
              size="small"
              severity="secondary"
              outlined
              class="min-h-11 text-left"
              @click="openUncounted(data)"
            />
            <Button
              v-if="canViewBudget"
              :data-testid="`close-corrections-open-${data.id}`"
              :label="t('shiftBudget.corrections.open')"
              icon="pi pi-history"
              size="small"
              severity="secondary"
              outlined
              class="min-h-11 text-left"
              @click="openCorrections(data)"
            />
          </div>
        </template>
      </Column>
      <Column field="team_id" :header="t('shiftBudget.allocation.team')" style="width: 100px">
        <template #body="{ data }: { data: AllocationResponse }">
          <span>{{ data.team_id ?? '-' }}</span>
        </template>
      </Column>
      <Column field="project_id" :header="t('shiftBudget.allocation.project')" style="width: 100px">
        <template #body="{ data }: { data: AllocationResponse }">
          <span>{{ data.project_id ?? '-' }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.allocation.period')" style="width: 200px">
        <template #body="{ data }: { data: AllocationResponse }">
          <span class="text-sm">{{ data.period_start }} 〜 {{ data.period_end }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.allocation.amount')" style="width: 140px">
        <template #body="{ data }: { data: AllocationResponse }">
          <span class="font-medium">
            {{ data.allocated_amount?.toLocaleString() ?? '-' }} {{ data.currency }}
          </span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.allocation.consumed')" style="width: 140px">
        <template #body="{ data }: { data: AllocationResponse }">
          <span>{{ data.consumed_amount?.toLocaleString() ?? '0' }} {{ data.currency }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.confirmedConsumption.column')" style="width: 180px">
        <template #body="{ data }: { data: AllocationResponse }">
          <span :data-testid="`allocation-confirmed-${data.id}`">
            {{ t('shiftBudget.confirmedConsumption.countAmount', {
              count: confirmedCount(data),
              amount: (data.confirmed_amount ?? 0).toLocaleString(),
            }) }}
          </span>
          <p
            v-if="data.correction_delta_total"
            :data-testid="`allocation-correction-mark-${data.id}`"
            class="text-xs text-orange-600"
          >
            {{ t('shiftBudget.allocation.correctionMark', { amount: data.correction_delta_total.toLocaleString() }) }}
          </p>
        </template>
      </Column>
      <Column :header="t('shiftBudget.allocation.rate')" style="width: 180px">
        <template #body="{ data }: { data: AllocationResponse }">
          <ConsumptionRateBadge :rate="consumptionRate(data)" />
        </template>
      </Column>
      <Column v-if="canManageBudget" :header="t('shiftBudget.allocation.actions')" style="width: 220px">
        <template #body="{ data }: { data: AllocationResponse }">
          <div class="flex gap-1">
            <Button
              v-if="canManageBudget"
              icon="pi pi-pencil"
              :aria-label="t('shiftBudget.allocation.edit')"
              :title="t('shiftBudget.allocation.edit')"
              size="small"
              severity="secondary"
              @click="openEdit(data)"
            />
            <Button
              v-if="canManageBudget && confirmedCount(data) > 0"
              icon="pi pi-list-check"
              :aria-label="t('shiftBudget.confirmedConsumption.open')"
              :title="t('shiftBudget.confirmedConsumption.open')"
              size="small"
              severity="warn"
              outlined
              :data-testid="`allocation-open-confirmed-${data.id}`"
              @click="openConfirmed(data)"
            />
            <Button
              v-if="canManageBudget"
              icon="pi pi-trash"
              :aria-label="t('shiftBudget.allocation.delete')"
              :title="t('shiftBudget.allocation.delete')"
              size="small"
              severity="danger"
              outlined
              @click="openDelete(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <AllocationFormModal
      v-model:visible="formVisible"
      :allocation="editingAllocation"
      :organization-id="organizationId"
      :saving="saving"
      :field-errors="formFieldErrors"
      :form-error="formError"
      @submit-create="handleCreate"
      @submit-update="handleUpdate"
    />

    <ConfirmedConsumptionsDialog
      v-model:visible="confirmedVisible"
      :organization-id="organizationId"
      :allocation="confirmedRow"
      @released="onConfirmedReleased"
      @refreshed="onAllocationRefreshed"
    />

    <!-- 締め後に未計上の勤務の一覧（CMP-260909-2152） -->
    <Dialog
      v-model:visible="uncountedVisible"
      :header="t('shiftBudget.uncounted.title')"
      :style="{ width: '760px', maxWidth: '95vw' }"
      modal
    >
      <p class="mb-3 text-sm text-surface-600 dark:text-surface-300" data-testid="uncounted-shifts-description">
        {{ canManageBudget ? t('shiftBudget.uncounted.description') : t('shiftBudget.uncounted.descriptionViewOnly') }}
      </p>
      <label v-if="uncountedMonthOptions.length > 1" class="mb-3 flex flex-col gap-1 text-sm">
        <span>{{ t('shiftBudget.uncounted.monthLabel') }}</span>
        <Select
          :model-value="uncountedMonth"
          data-testid="uncounted-month"
          :options="uncountedMonthOptions"
          option-label="label"
          option-value="value"
          class="min-h-11 w-48 items-center"
          @update:model-value="onUncountedMonthChange"
        />
        <span class="text-xs text-surface-500 dark:text-surface-400">{{ t('shiftBudget.uncounted.monthHint') }}</span>
      </label>
      <Message v-if="addBlocked" severity="error" :closable="false" class="mb-3" data-testid="uncounted-blocked">
        {{ addBlocked }}
      </Message>
      <PageLoading v-if="uncountedLoading" />
      <Message v-else-if="uncountedNotClosed" severity="info" :closable="false" data-testid="uncounted-not-closed">
        {{ t('shiftBudget.uncounted.notClosed') }}
      </Message>
      <DashboardErrorState
        v-else-if="uncountedError"
        :error="uncountedError"
        testid="uncounted-load-error"
        @retry="loadUncountedDialog"
      />
      <p v-else-if="uncountedItems.length === 0" class="py-6 text-center text-surface-500 dark:text-surface-400">
        {{ t('shiftBudget.uncounted.empty') }}
      </p>
      <table v-else class="w-full text-sm">
        <thead class="max-md:hidden">
          <tr class="text-left text-surface-500 dark:text-surface-400">
            <th class="py-1 pr-2">{{ t('shiftBudget.uncounted.user') }}</th>
            <th class="py-1 pr-2">{{ t('shiftBudget.uncounted.workDate') }}</th>
            <template v-if="canManageBudget">
              <th class="py-1 pr-2 text-right">{{ t('shiftBudget.uncounted.hours') }}</th>
              <th class="py-1 pr-2 text-right">{{ t('shiftBudget.uncounted.rate') }}</th>
              <th class="py-1" />
            </template>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="item in uncountedItems"
            :key="`${item.slot_id}-${item.user_id}`"
            :data-testid="`uncounted-shift-row-${item.slot_id}-${item.user_id}`"
            class="border-t border-surface-200 max-md:flex max-md:flex-wrap max-md:items-center max-md:gap-x-3"
          >
            <td class="py-2 pr-2">{{ t('shiftBudget.uncounted.userLabel', { id: item.user_id }) }}</td>
            <td class="py-2 pr-2">{{ item.work_date }}</td>
            <template v-if="canManageBudget">
              <td class="py-2 pr-2 text-right">
                <span class="text-surface-500 dark:text-surface-400 md:hidden">{{ t('shiftBudget.uncounted.hours') }} </span>{{ item.hours ?? '-' }}
              </td>
              <td class="py-2 pr-2 text-right">
                <span class="text-surface-500 dark:text-surface-400 md:hidden">{{ t('shiftBudget.uncounted.rate') }} </span>{{ item.hourly_rate == null ? '-' : item.hourly_rate.toLocaleString() }}
              </td>
              <td class="py-2 text-right">
                <Button
                  :data-testid="`uncounted-shift-add-${item.slot_id}-${item.user_id}`"
                  :label="t('shiftBudget.uncounted.add')"
                  size="small"
                  :disabled="!item.add_available || !!addBlocked"
                  @click="openAdd(item)"
                />
                <p
                  v-if="!item.add_available"
                  :data-testid="`uncounted-shift-unavailable-${item.slot_id}-${item.user_id}`"
                  class="mt-1 text-xs text-orange-600"
                >
                  {{ t(`shiftBudget.uncounted.reason.${item.unavailable_reason ?? 'UNKNOWN'}`) }}
                </p>
              </td>
            </template>
          </tr>
        </tbody>
      </table>
      <template #footer>
        <Button
          :label="t('shiftBudget.uncounted.close')"
          severity="secondary"
          @click="uncountedVisible = false"
        />
      </template>
    </Dialog>

    <!-- 追加の確認（初期値を埋めて、理由を入れて1操作） -->
    <Dialog
      v-model:visible="addVisible"
      :header="t('shiftBudget.uncounted.addTitle')"
      :style="{ width: '440px' }"
      modal
    >
      <div v-if="addTarget" class="flex flex-col gap-3">
        <Message v-if="addConflict" severity="warn" :closable="false" data-testid="uncounted-add-conflict">
          {{ t('shiftBudget.uncounted.conflictRetry') }}
        </Message>
        <Message v-if="addChanged || addLost" severity="warn" :closable="false" data-testid="uncounted-add-latest">
          <div class="flex flex-col items-start gap-2">
            <span v-if="addLost" data-testid="uncounted-add-lost">{{ t('shiftBudget.uncounted.lostResult') }}</span>
            <span v-if="addChanged">{{ t('shiftBudget.uncounted.latestChanged') }}</span>
            <span v-if="addChanged">{{ t('shiftBudget.uncounted.latestValues', {
              date: addTarget.work_date, hours: addTarget.hours ?? '-', rate: addTarget.hourly_rate ?? '-',
            }) }}</span>
            <span v-if="addRateChangedTo != null" data-testid="uncounted-add-rate-changed">
              {{ t('shiftBudget.uncounted.rateChanged', { rate: addRateChangedTo }) }}
            </span>
            <Button
              data-testid="uncounted-add-confirm-latest"
              :label="t('shiftBudget.corrections.confirmLatest')"
              :disabled="uncountedLoading || !!uncountedError"
              size="small"
              class="min-h-11"
              @click="confirmAddLatest"
            />
          </div>
        </Message>
        <p class="text-sm text-surface-600 dark:text-surface-300">
          {{ t('shiftBudget.uncounted.addSummary', {
            id: addTarget.user_id, date: addTarget.work_date, hours: addTarget.hours,
          }) }}
        </p>
        <label class="flex flex-col gap-1 text-sm">
          <span>{{ t('shiftBudget.uncounted.rateLabel') }}</span>
          <InputText
            :model-value="addRate"
            data-testid="uncounted-shift-add-rate"
            type="number"
            min="1"
            step="1"
            :disabled="addVerifying || addSubmitting"
            @update:model-value="inputAddRate"
          />
        </label>
        <label class="flex flex-col gap-1 text-sm">
          <span>{{ t('shiftBudget.uncounted.reasonLabel') }}</span>
          <InputText
            v-model="addReason"
            data-testid="uncounted-shift-add-reason"
            :disabled="addVerifying || addSubmitting"
            maxlength="500"
            :placeholder="t('shiftBudget.uncounted.reasonPlaceholder')"
          />
        </label>
        <p class="text-xs text-surface-500 dark:text-surface-400" data-testid="uncounted-add-visibility-note">{{ t('shiftBudget.corrections.visibilityNote') }}</p>
        <p class="text-xs text-surface-500 dark:text-surface-400">{{ t('shiftBudget.uncounted.addNote') }}</p>
        <Message v-if="addError" severity="error" :closable="false" data-testid="uncounted-add-error">
          {{ addError }}
        </Message>
        <Message v-if="uncountedError" severity="error" :closable="false" data-testid="uncounted-add-reload-failed">
          <div class="flex flex-wrap items-center gap-3">
            <span>{{ t('shiftBudget.corrections.reloadFailed') }}</span>
            <Button
              data-testid="uncounted-add-reload"
              :label="t('shiftBudget.corrections.reload')"
              size="small"
              class="min-h-11"
              @click="loadUncounted"
            />
          </div>
        </Message>
        <Message v-if="addBlocked" severity="error" :closable="false" data-testid="uncounted-add-blocked">
          {{ addBlocked }}
        </Message>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            data-testid="uncounted-shift-add-cancel"
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            @click="addVisible = false"
          />
          <Button
            data-testid="uncounted-shift-add-confirm"
            :label="t('shiftBudget.uncounted.addConfirm')"
            :loading="addVerifying || addSubmitting"
            :disabled="!addReady || addVerifying || addSubmitting || !!addBlocked"
            @click="confirmAdd"
          />
        </div>
      </template>
    </Dialog>

    <Dialog
      v-model:visible="deleteConfirmVisible"
      :header="t('shiftBudget.allocation.delete')"
      :style="{ width: '400px' }"
      modal
    >
      <p v-if="deleteTarget" class="py-2">
        {{ t('shiftBudget.allocation.deleteConfirm', { id: deleteTarget.id }) }}
      </p>
      <Message
        v-if="confirmedCount(deleteTarget) > 0"
        severity="warn"
        :closable="false"
        data-testid="allocation-delete-blocked"
      >
        {{ t('shiftBudget.confirmedConsumption.deleteBlocked', { count: confirmedCount(deleteTarget) }) }}
      </Message>
      <Message v-if="deleteError" severity="error" :closable="false" data-testid="allocation-delete-error">
        {{ deleteError }}
      </Message>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            @click="deleteConfirmVisible = false"
          />
          <Button
            v-if="deleteTarget && confirmedCount(deleteTarget) > 0"
            :label="t('shiftBudget.confirmedConsumption.open')"
            severity="warn"
            data-testid="allocation-delete-open-confirmed"
            @click="openConfirmedFromDelete"
          />
          <Button
            :label="t('shiftBudget.allocation.delete')"
            severity="danger"
            @click="confirmDelete"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
