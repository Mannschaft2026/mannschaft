<script setup lang="ts">
/**
 * F08.4 領収書一覧（運営・管理者向け）。
 *
 * BE `ReceiptAdminController` は admin 系エンドポイントで scopeType/scopeId を必須要求するため、
 * 現在スコープが確定するまで API を叩かない（空の scopeId を Long へ送ると 400 になる。
 * 発行者設定画面 `receipt-settings.vue` と同じ作法）。
 */
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import type { MemberResponse } from '~/types/member'
import type { ReceiptSummary } from '~/types/receipt'
import type { ReceiptListParams, ReceiptPreviewResponse, ReceiptScopeType } from '~/composables/useReceiptApi'
import { downloadBlob } from '~/utils/downloadBlob'
import { parseApiError } from '~/utils/apiError'
import { formatLocalDateOnly } from '~/utils/localDate'
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

// スコープ種別＋ID の組ごとにページを作り直す（旧団体の表示・入力のまま新団体へ保存させない。AC-7 Codex3 P1-b）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const { t, locale } = useI18n()
const {
  getReceipts,
  issueReceipt,
  getRecipientDefaults,
  issueManualReceipt,
  approveReceipt,
  voidReceipt,
  reissueReceipt,
  downloadPdf,
  sendReceiptEmail,
} = useReceiptApi()
const { success, warn } = useNotification()
const { handleApiError } = useErrorHandler()
const { formatDate } = useDatetime()

const scopeStore = useScopeStore()
const authStore = useAuthStore()
// 領収書 API はクエリ scopeId に数値 ID のみ受ける（slug は 400）。ストアの識別子を数値へ解決して渡す（CMP-261126-1100）
const { resolveScopeNumericId } = useScopeNumericId()
const scopeId = computed(() => scopeStore.current.id ?? '')
const scopeType = computed(
  (): ReceiptScopeType => (scopeStore.current.type === 'organization' ? 'ORGANIZATION' : 'TEAM'),
)
// 領収書はチーム／組織スコープのみが対象（F08.4 §2）。個人スコープでは案内を出して終える。
const isPersonalScope = computed(() => scopeStore.current.type === 'personal')
// 直リンク防御（CMP-260917-1351 課題B）。MEMBER 以下はダッシュボードへ戻す。
// 所属一覧の取得失敗は下の権限確認（useReceiptManageAccess）が画面内にエラーを出すので、ガードのトーストは重ねない。
useAdminScopeGuard('DEPUTY_ADMIN', undefined, { silentLoadError: true })
// CMP-261208-1107: 領収書の管理は ADMIN と RECEIPT_MANAGE を委譲された DEPUTY_ADMIN だけ（BE の ReceiptManageAccessGuard と同じ判定）。
// 委譲なしの DEPUTY_ADMIN には一覧 API を呼ばず「権限がありません」だけを出す（案内先は置かない。マスター裁定 2026-12-11）。
// 無効化はさらに所属スコープ ADMIN に限る（下の canVoid。CMP-260902-1017）。
const manageAccess = useReceiptManageAccess(computed(() => scopeStore.current.type), scopeId)
const manageState = manageAccess.state
const canManage = computed(() => manageState.value === 'allowed')
const scopeReady = computed(() =>
  ['team', 'organization'].includes(scopeStore.current.type) && !!scopeId.value,
)
const scopeKey = computed(() => scopeReady.value ? `${scopeType.value}:${scopeId.value}` : null)

const receipts = ref<ReceiptSummary[]>([])
const loading = ref(false)
const totalRecords = ref(0)
const page = ref(0)
const rows = ref(20)
const emptyFilters = () => ({ recipient_name: '', issued_from: '', issued_to: '', amount_min: '', amount_max: '', is_voided: '' })
const filterForm = ref(emptyFilters())
const appliedFilters = ref<ReceiptListParams>({})
const candidateLimitExceeded = ref(false)

function applyFilters() {
  const form = filterForm.value
  appliedFilters.value = {
    ...(form.recipient_name.trim() && { recipient_name: form.recipient_name.trim() }),
    ...(form.issued_from && { issued_from: form.issued_from }),
    ...(form.issued_to && { issued_to: form.issued_to }),
    ...(form.amount_min !== '' && { amount_min: Number(form.amount_min) }),
    ...(form.amount_max !== '' && { amount_max: Number(form.amount_max) }),
    ...(form.is_voided !== '' && { is_voided: form.is_voided === 'true' }),
  }
  page.value = 0
  void load()
}

function clearFilters() {
  filterForm.value = emptyFilters()
  appliedFilters.value = {}
  page.value = 0
  void load()
}
const loadedScopeKey = ref<string | null>(null)
// 一覧取得の失敗。空一覧（該当なし）と区別して DashboardErrorState（再試行付き）を出す（FRONTEND_CODING_CONVENTION
// 「取得失敗を空状態へフォールバックさせてはならない」）。旧ページの行は出さないので、その行の操作もできない。
const loadFailure = ref<{ error: unknown } | null>(null)
// 権限情報（所属一覧・/me/permissions）の取得失敗。「権限がない（forbidden）」とは区別し、再試行付きで出す。
// 一覧エラーの再試行中に権限取得も失敗したとき、再試行の手段を失わせない（PR #3605 4回目検分 P2）。
const permissionFailure = ref<{ error: unknown } | null>(null)
let loadRequestSequence = 0
// 権限確認からやり直す refresh() の通し番号。スコープ切替で前スコープの確認が後から終わっても、
// その結果でエラーを記録したり（切替先の）一覧を取り直したりしない（PR #3605 5回目検分 P2）。
let refreshSequence = 0
// 承認の送信中の行 ID。応答前の連打で同じ下書きへ承認を二重送信しない（BE も行ロックで採番を 1 回に限る）。
const approvingIds = ref<ReadonlySet<number>>(new Set())

// 同じスコープの一覧取得が成功して表示中のときだけ true（取得中・失敗・別スコープの一覧では操作を出さない）。
// プラットフォームのシステム管理者かどうかは FE で見ない（docs/security/03 §3.6。SYSTEM_ADMIN はテナントのアカウントではない）。
// 操作の可否は BE の /me/permissions（canManage・scopeAdmin）だけで決まる。SYSTEM_ADMIN 資格だけなら BE が false を返し、
// 同スコープの ADMIN を併有すれば BE は無効化も許可する（F08.4 §2）ので、その結果どおりに出す。
const listReady = computed(() =>
  !!authStore.user && !loading.value
  && !!scopeKey.value && loadedScopeKey.value === scopeKey.value,
)

// 無効化は管理権限（CMP-261208-1107）に加えてスコープ ADMIN 限定（CMP-260902-1017。
// BE voidReceipt / bulkVoidReceipts の isAdmin 判定と同じ。RECEIPT_MANAGE を委譲された DEPUTY_ADMIN にも出さない）。
// 判定は一覧の閲覧を許可したのと同じ /me/permissions の応答（scopeAdmin）で行う。所属一覧にキャッシュされたロールは
// 別セッションでの降格を反映せず、古い ADMIN で無効化ボタンを出して 403 になるため使わない。
const canVoid = computed(() => canManage.value && manageAccess.scopeAdmin.value && listReady.value)
// 承認は BE approveReceipt の ReceiptManageAccessGuard（ADMIN、または RECEIPT_MANAGE 付き DEPUTY_ADMIN）と同じ。
// 管理権限（allowed）がその判定そのものなので、一覧が表示中なら下書きの行にだけ出す。
const canApprove = computed(() => canManage.value && listReady.value)

// 新規発行ダイアログ
const showIssueDialog = ref(false)
// BE `CreateReceiptRequest` は金額を `amount` で受ける（`totalAmount` ではない）。
// フォームのキーも BE に揃えて、送信時の写し違いが起きないようにする（CMP-260907-0915）。
const issueForm = ref({
  recipientName: '',
  recipientPostalCode: '',
  recipientAddress: '',
  amount: '',
  description: '',
})
const issueSubmitting = ref(false)
const members = ref<MemberResponse[]>([])
const memberError = ref(false)
const memberRetryAppend = ref(false)
const membersLoaded = ref(false)
const membersLoading = ref(false)
const membersPage = ref(0)
const membersTotalPages = ref(0)
const selectedMember = ref<number | null>(null)
const defaultsError = ref(false)
const defaultsLoading = ref(false)
let defaultsSerial = 0
let membersSerial = 0
let issueDialogSerial = 0
let requestId: string | null = null
let requestBody = ''
const { findMyAffiliation } = useMyAffiliationLookup()
const { getAllMembers: getTeamMembers } = useTeamMembers()
const { getMembers: getOrgMembers } = useOrganizationApi()

async function loadMembers(append = false) {
  memberError.value = false
  memberRetryAppend.value = append
  if (!append) { membersLoaded.value = false; membersPage.value = 0 }
  membersLoading.value = true
  const serial = ++membersSerial
  const key = currentScopeKey()
  const type = scopeType.value
  const scope = scopeId.value
  try {
    const slug = /^\d+$/.test(scope)
      ? (await findMyAffiliation(type === 'TEAM' ? 'team' : 'organization', scope))?.slug
      : scope
    if (serial !== membersSerial || key !== currentScopeKey() || !showIssueDialog.value) return
    if (!slug) throw new Error('所属が見つかりません')
    if (type === 'TEAM') {
      const result = await getTeamMembers(slug)
      if (serial === membersSerial && key === currentScopeKey() && showIssueDialog.value) { members.value = result.data; membersLoaded.value = true }
    } else {
      const page = append ? membersPage.value + 1 : 0
      const result = await getOrgMembers(slug, { page, size: 100 })
      if (serial === membersSerial && key === currentScopeKey() && showIssueDialog.value) {
        members.value = append ? [...members.value, ...result.data] : result.data
        membersPage.value = page
        membersTotalPages.value = result.meta.totalPages
        membersLoaded.value = true
      }
    }
  } catch {
    if (serial === membersSerial && key === currentScopeKey() && showIssueDialog.value) memberError.value = true
  } finally {
    if (serial === membersSerial) membersLoading.value = false
  }
}

async function loadDefaults() {
  const id = selectedMember.value
  if (!id) return
  const serial = ++defaultsSerial
  const key = currentScopeKey()
  defaultsError.value = false
  defaultsLoading.value = true
  try {
    const result = await getRecipientDefaults(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id)
    if (serial !== defaultsSerial || key !== currentScopeKey() || !showIssueDialog.value) return
    issueForm.value.recipientName = result.data.recipientName
    issueForm.value.recipientPostalCode = result.data.recipientPostalCode ?? ''
    issueForm.value.recipientAddress = result.data.recipientAddress ?? ''
  } catch {
    if (serial === defaultsSerial && key === currentScopeKey() && showIssueDialog.value) defaultsError.value = true
  } finally {
    if (serial === defaultsSerial) defaultsLoading.value = false
  }
}
function selectRecipient() {
  requestId = null
  requestBody = ''
  defaultsSerial++
  defaultsLoading.value = false
  defaultsError.value = false
  const member = members.value.find(m => m.userId === selectedMember.value)
  issueForm.value.recipientName = member?.displayName ?? ''
  issueForm.value.recipientPostalCode = ''
  issueForm.value.recipientAddress = ''
  if (member) void loadDefaults()
}
function editRecipient() {
  requestId = null
  requestBody = ''
  defaultsSerial++
  defaultsLoading.value = false
}
watch(() => [issueForm.value.amount, issueForm.value.description], () => { requestId = null; requestBody = '' }, { flush: 'sync' })
watch(showIssueDialog, (open) => { if (!open) { defaultsSerial++; membersSerial++; issueDialogSerial++; defaultsLoading.value = false } }, { flush: 'sync' })
watch([scopeId, scopeType], () => { showIssueDialog.value = false; defaultsSerial++ }, { flush: 'sync' })


// 無効化ダイアログ（BE `VoidReceiptRequest.reason` は @NotBlank なので理由を必ず取る）
const showVoidDialog = ref(false)
const voidTargetId = ref<number | null>(null)
const voidScopeKey = ref<string | null>(null)
const voidReason = ref('')
const voidReasonError = ref<string | null>(null)
const voidSubmitting = ref(false)

const showReissuePreview = ref(false)
const reissuePreview = ref<ReceiptPreviewResponse | null>(null)
const reissueLoadingId = ref<number | null>(null)
let reissueRequestSerial = 0

function currentScopeKey() {
  return `${scopeType.value}:${scopeId.value}`
}

async function load() {
  const requestSequence = ++loadRequestSequence
  const requestScopeKey = scopeKey.value
  loadedScopeKey.value = null
  loadFailure.value = null
  candidateLimitExceeded.value = false
  receipts.value = []
  totalRecords.value = 0
  if (!requestScopeKey || !canManage.value) {
    loading.value = false
    return
  }
  loading.value = true
  const params = { page: page.value, size: rows.value, ...appliedFilters.value }
  try {
    // BE は 0 起点の `page` と `size` を受ける（1 起点の page / per_page ではない）。
    const res = await getReceipts(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), params)
    if (requestSequence !== loadRequestSequence || requestScopeKey !== scopeKey.value) return
    receipts.value = res.data
    totalRecords.value = res.meta?.total ?? res.data.length
    loadedScopeKey.value = requestScopeKey
  } catch (err) {
    if (requestSequence !== loadRequestSequence || requestScopeKey !== scopeKey.value) return
    if (parseApiError(err).code === 'RECEIPT_035') {
      candidateLimitExceeded.value = true
      return
    }
    // 握りつぶさない: 原因はコンソールへ、利用者にはサーバーが返した理由・エラーコードを見せる。
    console.error('[receipts] 領収書一覧の取得に失敗しました', err)
    handleApiError(err, 'receipts.load')
    loadFailure.value = { error: err }
  } finally {
    if (requestSequence === loadRequestSequence) loading.value = false
  }
}

// スコープが確定してから初回発火する（空の scopeId を Long へ送ると 400 になるため）。
watch(
  [() => scopeStore.current.type, scopeId],
  () => {
    // スコープ切替後に前スコープの遅いプレビューを表示しない。
    reissueRequestSerial += 1
    reissueLoadingId.value = null
    reissuePreview.value = null
    showReissuePreview.value = false
    page.value = 0
    filterForm.value = emptyFilters()
    appliedFilters.value = {}
    candidateLimitExceeded.value = false
    showVoidDialog.value = false
    voidTargetId.value = null
    voidScopeKey.value = null
    // 権限確認の間に前スコープの一覧を残さない（前スコープの行で無効化ボタンを出さない）。
    loadRequestSequence += 1
    loadedScopeKey.value = null
    loadFailure.value = null
    receipts.value = []
    totalRecords.value = 0
    loading.value = false
    void refresh()
  },
  { immediate: true },
)

/** 管理権限を確かめてから一覧を読む。権限がなければ API を呼ばない。初回表示と一覧取得失敗の再試行の両方がこれを通す。 */
async function refresh() {
  const sequence = ++refreshSequence
  let access
  permissionFailure.value = null
  try {
    access = await manageAccess.check()
  } catch (err) {
    // 後発の refresh が始まっていれば、古い確認の失敗で切替先の表示（一覧・権限エラー）を上書きしない。
    if (sequence !== refreshSequence) return
    // 握りつぶさない: 取得失敗は権限なしに倒さず、理由と再試行（同じ refresh）を利用者に見せる。
    console.error('[receipts] 権限の取得に失敗しました', err)
    handleApiError(err, 'receipts.permission')
    permissionFailure.value = { error: err }
    return
  }
  // 古い check() は切替先の状態（allowed）を返し得るので、最新の呼び出しだけが一覧を読む。
  if (sequence !== refreshSequence) return
  if (access === 'allowed') await load()
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  load()
}

async function handleApprove(id: number) {
  if (!canApprove.value || approvingIds.value.has(id) || !receipts.value.some(receipt => receipt.id === id)) return
  approvingIds.value = new Set([...approvingIds.value, id])
  try {
    await approveReceipt(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id)
    success(t('receipt.list.toast.approved'))
    load()
  } catch (err) {
    console.error('[receipts] 承認に失敗しました', err)
    handleApiError(err, 'receipts.approve')
  } finally {
    const next = new Set(approvingIds.value)
    next.delete(id)
    approvingIds.value = next
  }
}

// 無効化ダイアログの対象行が、表示中の同スコープ一覧にまだあるか。送信ボタンの活性と submitVoid() は
// この同じ判定を使う（PR #3605 6回目検分 P3）。別の行の承認などで一覧を取り直し、対象行が別ページへ
// 押し出されると false になる（承認で発行日時が更新され、一覧は発行日時の降順のため）。
const voidTargetAvailable = computed(() => {
  const id = voidTargetId.value
  return id !== null && canVoid.value && voidScopeKey.value === scopeKey.value
    && receipts.value.some(receipt => receipt.id === id)
})
// 同じスコープの一覧の取得が終わって表示中なのに、開いているダイアログの対象行がその一覧に無い状態。
// 取得中・取得失敗・権限の喪失では立てない（その間は送信ボタンを無効にするだけで、ダイアログは残す）。
const voidTargetGone = computed(() => {
  const id = voidTargetId.value
  return showVoidDialog.value && id !== null && canVoid.value && voidScopeKey.value === scopeKey.value
    && !receipts.value.some(receipt => receipt.id === id)
})

/** 対象行が一覧から外れた無効化ダイアログを閉じ、黙って押せないボタンを残さず理由を伝える。 */
function dismissVoidDialogForGoneTarget() {
  showVoidDialog.value = false
  voidTargetId.value = null
  voidScopeKey.value = null
  voidReasonError.value = null
  warn(t('receipt.list.toast.voidTargetGone'))
}

watch(voidTargetGone, (gone) => {
  if (gone && !voidSubmitting.value) dismissVoidDialogForGoneTarget()
})

function openVoidDialog(id: number) {
  if (!canVoid.value || !receipts.value.some(receipt => receipt.id === id)) return
  voidTargetId.value = id
  voidScopeKey.value = scopeKey.value
  voidReason.value = ''
  voidReasonError.value = null
  showVoidDialog.value = true
}

async function submitVoid() {
  const id = voidTargetId.value
  const reason = voidReason.value.trim()
  if (voidSubmitting.value) return
  if (id === null || !voidTargetAvailable.value) {
    if (voidTargetGone.value) dismissVoidDialogForGoneTarget()
    return
  }
  if (!reason) {
    voidReasonError.value = t('receipt.list.validation.voidReasonRequired')
    return
  }
  voidSubmitting.value = true
  try {
    await voidReceipt(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id, { reason })
    success(t('receipt.list.toast.voided'))
    showVoidDialog.value = false
    load()
  } catch (err) {
    console.error('[receipts] 無効化に失敗しました', err)
    handleApiError(err, 'receipts.void')
  } finally {
    voidSubmitting.value = false
  }
}

async function handleReissue(id: number) {
  if (reissueLoadingId.value !== null || !scopeReady.value) return
  const requestSerial = ++reissueRequestSerial
  const requestScopeKey = currentScopeKey()
  reissueLoadingId.value = id
  try {
    const response = await reissueReceipt(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id)
    if (requestSerial !== reissueRequestSerial || requestScopeKey !== currentScopeKey()) return
    if (!isValidReissuePreview(response?.data, id)) {
      throw new Error('再発行プレビューの応答が不正です')
    }
    reissuePreview.value = response.data
    showReissuePreview.value = true
  } catch (err) {
    if (requestSerial !== reissueRequestSerial || requestScopeKey !== currentScopeKey()) return
    console.error('[receipts] 再発行に失敗しました', err)
    handleApiError(err, 'receipts.reissue')
  } finally {
    if (requestSerial === reissueRequestSerial) reissueLoadingId.value = null
  }
}

async function handleDownloadPdf(id: number) {
  try {
    const pdf = await downloadPdf(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id)
    if (!(pdf instanceof Blob) || pdf.size === 0 || pdf.type.toLowerCase() !== 'application/pdf') {
      throw new Error('領収書PDFとして扱えない応答です')
    }
    downloadBlob(pdf, `receipt_${id}.pdf`)
    success(t('receipt.list.toast.pdfDownloaded'))
  } catch (err) {
    console.error('[receipts] PDF 取得に失敗しました', err)
    handleApiError(err, 'receipts.pdf')
  }
}

function formatAmount(value: number | null | undefined) {
  return value == null ? '-' : value.toLocaleString(locale.value)
}

function formatPreviewDate(value: string | null | undefined) {
  // paymentDate は BE の LocalDate。瞬間に変換するとプロフィールTZによって前日になり得る。
  return value ? formatLocalDateOnly(value, locale.value) : '-'
}

function isValidReissuePreview(
  preview: ReceiptPreviewResponse | null | undefined,
  sourceReceiptId: number,
): preview is ReceiptPreviewResponse {
  // DRAFT を無効化した領収書では元番号が null になり得るため、元番号は検証対象にしない。
  return (
    typeof preview?.receiptNumber === 'string' &&
    preview.receiptNumber.trim().length > 0 &&
    typeof preview.reissueSourceId === 'number' &&
    preview.reissueSourceId === sourceReceiptId
  )
}

async function handleSendEmail(id: number) {
  try {
    await sendReceiptEmail(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id)
    success(t('receipt.list.toast.emailSent'))
  } catch (err) {
    console.error('[receipts] メール送信に失敗しました', err)
    handleApiError(err, 'receipts.sendEmail')
  }
}

function openIssueDialog() {
  issueForm.value = { recipientName: '', recipientPostalCode: '', recipientAddress: '', amount: '', description: '' }
  selectedMember.value = null
  members.value = []
  defaultsError.value = false
  requestId = null
  requestBody = ''
  showIssueDialog.value = true
  void loadMembers()
}

async function submitIssue() {
  const amount = Number(issueForm.value.amount)
  if ((!selectedMember.value && !issueForm.value.recipientName.trim()) || !amount || !scopeReady.value || defaultsLoading.value || defaultsError.value) return
  issueSubmitting.value = true
  const key = currentScopeKey()
  const serial = issueDialogSerial
  const type = scopeType.value
  const scope = scopeId.value
  try {
    const numericId = await resolveScopeNumericId(type, scope)
    if (key !== currentScopeKey() || serial !== issueDialogSerial || !showIssueDialog.value) return
    if (selectedMember.value) {
      const payload = { recipientUserId: selectedMember.value, recipientName: issueForm.value.recipientName, recipientPostalCode: issueForm.value.recipientPostalCode, recipientAddress: issueForm.value.recipientAddress, amount, description: issueForm.value.description }
      const fingerprint = JSON.stringify([scopeType.value, numericId, payload])
      if (requestBody !== fingerprint) { requestId = crypto.randomUUID(); requestBody = fingerprint }
      await issueManualReceipt(type, numericId, { ...payload, requestId: requestId! })
    } else {
      await issueReceipt(type, numericId, { recipientName: issueForm.value.recipientName, amount, description: issueForm.value.description })
    }
    if (serial !== issueDialogSerial || key !== currentScopeKey()) return
    success(t('receipt.list.toast.issued'))
    showIssueDialog.value = false
    load()
  } catch (err) {
    console.error('[receipts] 発行に失敗しました', err)
    handleApiError(err, 'receipts.issue')
  } finally {
    issueSubmitting.value = false
  }
}
// 一覧 API は status を返さない。領収書番号は承認時にだけ採番される（DRAFT は null）ため、
// 無効化済み → VOIDED、番号あり → ISSUED、番号なし → DRAFT と、実在フィールドから導く。
type ReceiptRowState = 'VOIDED' | 'ISSUED' | 'DRAFT'

function rowState(row: ReceiptSummary): ReceiptRowState {
  if (row.isVoided) return 'VOIDED'
  return row.receiptNumber ? 'ISSUED' : 'DRAFT'
}

function isDraft(row: ReceiptSummary): boolean {
  return rowState(row) === 'DRAFT'
}

function statusSeverity(row: ReceiptSummary): string {
  switch (rowState(row)) {
    case 'DRAFT':
      return 'warning'
    case 'ISSUED':
      return 'success'
    default:
      return 'danger'
  }
}

function statusLabel(row: ReceiptSummary): string {
  return t(`receipt.list.status.${rowState(row)}`)
}
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div
      class="mb-4 flex flex-col items-stretch gap-3 md:flex-row md:items-center md:justify-between md:gap-0"
    >
      <PageHeader :title="t('receipt.list.title')" />
      <div class="flex flex-wrap gap-2 md:flex-nowrap">
        <NuxtLink to="/admin/receipt-settings">
          <Button
            :label="t('receipt.list.settingsButton')"
            icon="pi pi-cog"
            severity="secondary"
            outlined
          />
        </NuxtLink>
        <Button
          v-if="canManage"
          data-testid="receipt-issue-button"
          :label="t('receipt.list.issueButton')"
          icon="pi pi-plus"
          :disabled="!scopeReady"
          @click="openIssueDialog"
        />
      </div>
    </div>

    <div
      v-if="isPersonalScope"
      class="rounded-lg border border-surface-200 bg-surface-50 p-4 text-sm text-surface-600 dark:border-surface-700 dark:bg-surface-900 dark:text-surface-300"
    >
      <i class="pi pi-info-circle mr-1" />
      {{ t('receipt.list.notice.personalScopeUnsupported') }}
      <ScopeSwitchHint class="mt-3" />
    </div>

    <div
      v-else-if="!scopeReady"
      class="rounded-lg border border-surface-200 bg-surface-50 p-4 text-sm text-surface-600 dark:border-surface-700 dark:bg-surface-900 dark:text-surface-300"
    >
      <i class="pi pi-info-circle mr-1" />
      {{ t('receipt.list.notice.scopeNotReady') }}
    </div>

    <div
      v-else-if="manageState === 'forbidden'"
      data-testid="receipt-forbidden"
      class="rounded-lg border border-surface-200 bg-surface-50 p-4 text-sm text-surface-600 dark:border-surface-700 dark:bg-surface-900 dark:text-surface-300"
    >
      <p data-testid="receipt-forbidden-title" class="font-semibold text-surface-800 dark:text-surface-100">
        <i class="pi pi-lock mr-1" />{{ t('receipt.list.forbidden.title') }}
      </p>
    </div>

    <!-- 権限情報を取得できなかった（権限なしとは別）。初回表示・一覧の再試行と同じ refresh で取り直せるようにする。 -->
    <DashboardErrorState
      v-else-if="manageState === 'error'"
      :error="permissionFailure?.error"
      :message="t('receipt.list.notice.permissionLoadFailed')"
      :show-retry="true"
      testid="receipt-permission-error"
      @retry="refresh"
    />

    <div
      v-else-if="manageState !== 'allowed'"
      class="rounded-lg border border-surface-200 bg-surface-50 p-4 text-sm text-surface-600 dark:border-surface-700 dark:bg-surface-900 dark:text-surface-300"
    >
      <i class="pi pi-spin pi-spinner mr-1" />
      {{ t('receipt.list.notice.checkingPermission') }}
    </div>

    <template v-else>
      <form class="mb-4 grid gap-3 sm:grid-cols-2 lg:grid-cols-3" data-testid="receipt-search" @submit.prevent="applyFilters">
        <label v-for="field in (['recipient_name', 'issued_from', 'issued_to', 'amount_min', 'amount_max'] as const)" :key="field" class="flex flex-col gap-1">
          <span>{{ t(`receipt.list.search.${field}`) }}</span>
          <input v-model="filterForm[field]" :name="field" :type="field.startsWith('issued_') ? 'date' : field.startsWith('amount_') ? 'number' : 'text'" :min="field.startsWith('amount_') ? 0 : undefined" :step="field.startsWith('amount_') ? 1 : undefined" class="rounded border border-surface-300 p-2 dark:border-surface-600 dark:bg-surface-900">
        </label>
        <label class="flex flex-col gap-1">
          <span>{{ t('receipt.list.search.is_voided') }}</span>
          <select v-model="filterForm.is_voided" name="is_voided" class="rounded border border-surface-300 p-2 dark:border-surface-600 dark:bg-surface-900">
            <option value="">{{ t('receipt.list.search.all') }}</option>
            <option value="false">{{ t('receipt.list.search.active') }}</option>
            <option value="true">{{ t('receipt.list.search.voided') }}</option>
          </select>
        </label>
        <div class="flex gap-2 sm:col-span-2 lg:col-span-3">
          <Button type="submit" :label="t('receipt.list.search.submit')" />
          <Button type="button" :label="t('receipt.list.search.clear')" severity="secondary" @click="clearFilters" />
        </div>
      </form>
      <p v-if="candidateLimitExceeded" role="alert" class="mb-4 text-red-600" data-testid="receipt-search-limit">{{ t('receipt.list.search.limit') }}</p>
    <DashboardErrorState
      v-else-if="loadFailure"
      :error="loadFailure.error"
      :show-retry="true"
      testid="receipt-list-error"
      @retry="refresh"
    />

    <DataTable
      v-else
      :value="receipts"
      :loading="loading"
      :lazy="true"
      :paginator="true"
      :rows="rows"
      :total-records="totalRecords"
      :first="page * rows"
      data-key="id"
      striped-rows
      responsive-layout="scroll"
      @page="onPage"
    >
      <template #empty>
        <DashboardEmptyState icon="pi pi-file" :message="t(Object.keys(appliedFilters).length ? 'receipt.list.search.empty' : 'receipt.list.empty')" />
      </template>

      <Column :header="t('receipt.list.column.issuedAt')" style="width: 140px">
        <template #body="{ data }">
          <span class="text-sm">
            {{ data.issuedAt ? formatDate(data.issuedAt) : '-' }}
          </span>
        </template>
      </Column>

      <Column
        field="receiptNumber"
        :header="t('receipt.list.column.receiptNumber')"
        style="width: 160px"
      />

      <Column field="recipientName" :header="t('receipt.list.column.recipientName')" />

      <Column :header="t('receipt.list.column.amount')" style="width: 120px">
        <template #body="{ data }: { data: ReceiptSummary }">
          <span class="font-medium">{{
            t('receipt.list.amountWithUnit', { amount: data.amount.toLocaleString('ja-JP') })
          }}</span>
        </template>
      </Column>

      <Column :header="t('receipt.list.column.status')" style="width: 100px">
        <template #body="{ data }: { data: ReceiptSummary }">
          <!-- 一覧 API (ReceiptSummaryResponse) は status を返さない。isVoided と receiptNumber（承認時に採番）から導く。 -->
          <Tag :value="statusLabel(data)" :severity="statusSeverity(data)" />
        </template>
      </Column>

      <Column :header="t('receipt.list.column.action')" style="width: 340px">
        <template #body="{ data }">
          <div class="flex flex-wrap gap-1">
            <Button
              v-if="canApprove && isDraft(data)"
              :label="t('receipt.list.action.approve')"
              size="small"
              severity="success"
              :loading="approvingIds.has(data.id)"
              :disabled="approvingIds.has(data.id)"
              @click="handleApprove(data.id)"
            />
            <Button
              v-if="canVoid && !data.isVoided"
              :label="t('receipt.list.action.void')"
              size="small"
              severity="danger"
              outlined
              @click="openVoidDialog(data.id)"
            />
            <Button
              v-if="data.isVoided"
              :label="t('receipt.list.action.reissue')"
              size="small"
              severity="info"
              outlined
              :loading="reissueLoadingId === data.id"
              :disabled="reissueLoadingId !== null"
              @click="handleReissue(data.id)"
            />
            <Button
              v-tooltip="t('receipt.list.action.pdf')"
              icon="pi pi-file-pdf"
              size="small"
              severity="secondary"
              text
              @click="handleDownloadPdf(data.id)"
            />
            <Button
              v-tooltip="t('receipt.list.action.sendEmail')"
              icon="pi pi-envelope"
              size="small"
              severity="secondary"
              text
              @click="handleSendEmail(data.id)"
            />
          </div>
        </template>
      </Column>
    </DataTable>
    </template>

    <!-- 新規発行ダイアログ -->
    <Dialog
      v-model:visible="showIssueDialog"
      :header="t('receipt.list.dialog.issueTitle')"
      :style="{ width: '480px' }"
      modal
      :draggable="false"
    >
      <fieldset :disabled="issueSubmitting" class="flex flex-col gap-4">
        <div>
          <label for="recipient-select">{{ t('receipt.list.dialog.recipientSelect') }}</label>
          <select id="recipient-select" v-model.number="selectedMember" data-testid="recipient-select" class="w-full" @change="selectRecipient">
            <option :value="null">{{ t('receipt.list.dialog.externalRecipient') }}</option>
            <option v-for="member in members" :key="member.userId" :value="member.userId">{{ member.displayName }}</option>
          </select>
          <Button v-if="scopeType === 'ORGANIZATION' && membersLoaded && membersPage + 1 < membersTotalPages" :label="t('receipt.list.dialog.moreMembers')" :loading="membersLoading" @click="loadMembers(true)" />
          <div v-if="membersLoaded && members.length === 0">{{ t('receipt.list.dialog.noMembers') }}</div>
          <div v-if="memberError">{{ t('receipt.list.dialog.memberError') }} <Button :label="t('receipt.list.dialog.retry')" @click="loadMembers(memberRetryAppend)" /></div>
          <div v-if="defaultsError">{{ t('receipt.list.dialog.defaultsError') }} <Button :label="t('receipt.list.dialog.retry')" @click="loadDefaults" /></div>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium"
            >{{ t('receipt.list.dialog.recipientName') }} <span v-if="!selectedMember" class="text-red-500">*</span></label
          >
          <InputText
            v-model="issueForm.recipientName"
            data-testid="recipient-name"
            maxlength="200"
            class="w-full"
            :placeholder="t('receipt.list.dialog.recipientNamePlaceholder')"
            @input="editRecipient"
          />
        </div>
        <div v-if="selectedMember">
          <label for="recipient-postal-code">{{ t('receipt.list.dialog.postalCode') }}</label>
          <InputText id="recipient-postal-code" v-model="issueForm.recipientPostalCode" data-testid="recipient-postal-code" maxlength="10" class="w-full" @input="editRecipient" />
          <label for="recipient-address">{{ t('receipt.list.dialog.address') }}</label>
          <InputText id="recipient-address" v-model="issueForm.recipientAddress" data-testid="recipient-address" maxlength="500" class="w-full" @input="editRecipient" />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium"
            >{{ t('receipt.list.dialog.amount') }} <span class="text-red-500">*</span></label
          >
          <InputText
            v-model="issueForm.amount"
            type="number"
            class="w-full"
            :placeholder="t('receipt.list.dialog.amountPlaceholder')"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{
            t('receipt.list.dialog.description')
          }}</label>
          <InputText
            v-model="issueForm.description"
            class="w-full"
            :placeholder="t('receipt.list.dialog.descriptionPlaceholder')"
          />
        </div>
      </fieldset>
      <template #footer>
        <Button
          :label="t('receipt.list.dialog.cancel')"
          severity="secondary"
          text
          @click="showIssueDialog = false"
        />
        <Button
          :label="t('receipt.list.dialog.submit')"
          icon="pi pi-check"
          :loading="issueSubmitting"
          data-testid="issue-submit"
          :disabled="(!selectedMember && !issueForm.recipientName.trim()) || !Number(issueForm.amount) || defaultsLoading || defaultsError"
          @click="submitIssue"
        />
      </template>
    </Dialog>

    <!-- 無効化ダイアログ（BE は reason 必須） -->
    <Dialog
      v-model:visible="showVoidDialog"
      :header="t('receipt.list.dialog.voidTitle')"
      :style="{ width: '440px' }"
      modal
      :draggable="false"
    >
      <div>
        <label class="mb-1 block text-sm font-medium">
          {{ t('receipt.list.dialog.voidReason') }} <span class="text-red-500">*</span>
        </label>
        <Textarea
          v-model="voidReason"
          class="w-full"
          rows="3"
          :maxlength="500"
          :placeholder="t('receipt.list.dialog.voidReasonPlaceholder')"
          :invalid="!!voidReasonError"
        />
        <p v-if="voidReasonError" class="mt-1 text-xs text-red-500">{{ voidReasonError }}</p>
      </div>
      <template #footer>
        <Button
          :label="t('receipt.list.dialog.cancel')"
          severity="secondary"
          text
          @click="showVoidDialog = false"
        />
        <Button
          :label="t('receipt.list.dialog.voidSubmit')"
          icon="pi pi-ban"
          severity="danger"
          :loading="voidSubmitting"
          :disabled="!voidTargetAvailable || !voidReason.trim()"
          @click="submitVoid"
        />
      </template>
    </Dialog>

    <!-- 再発行 API はプレビューのみ。ここから発行・送信・採番は行わない。 -->
    <Dialog
      v-model:visible="showReissuePreview"
      :header="t('receipt.list.dialog.reissuePreviewTitle')"
      :style="{ width: '560px' }"
      modal
      :draggable="false"
    >
      <dl v-if="reissuePreview" class="grid grid-cols-[auto_1fr] gap-x-4 gap-y-3 text-sm">
        <dt class="font-medium">{{ t('receipt.list.preview.sourceReceiptNumber') }}</dt>
        <dd>{{ reissuePreview.reissueSourceReceiptNumber ?? '-' }}</dd>
        <dt class="font-medium">{{ t('receipt.list.preview.receiptNumber') }}</dt>
        <dd>{{ reissuePreview.receiptNumber ?? '-' }}</dd>
        <dt class="font-medium">{{ t('receipt.list.preview.recipient') }}</dt>
        <dd>{{ reissuePreview.recipientName ?? '-' }}</dd>
        <dt class="font-medium">{{ t('receipt.list.preview.issuer') }}</dt>
        <dd>{{ reissuePreview.issuerName ?? '-' }}</dd>
        <dt class="font-medium">{{ t('receipt.list.preview.paymentDate') }}</dt>
        <dd>{{ formatPreviewDate(reissuePreview.paymentDate) }}</dd>
        <dt class="font-medium">{{ t('receipt.list.preview.description') }}</dt>
        <dd>{{ reissuePreview.description ?? '-' }}</dd>
        <dt class="font-medium">{{ t('receipt.list.preview.amount') }}</dt>
        <dd>
          {{ t('receipt.list.amountWithUnit', { amount: formatAmount(reissuePreview.amount) }) }}
        </dd>
        <dt class="font-medium">{{ t('receipt.list.preview.taxRate') }}</dt>
        <dd>
          {{ reissuePreview.taxRate == null ? '-' : `${formatAmount(reissuePreview.taxRate)}%` }}
        </dd>
        <dt class="font-medium">{{ t('receipt.list.preview.taxAmount') }}</dt>
        <dd>
          {{ t('receipt.list.amountWithUnit', { amount: formatAmount(reissuePreview.taxAmount) }) }}
        </dd>
        <dt class="font-medium">{{ t('receipt.list.preview.amountExclTax') }}</dt>
        <dd>
          {{
            t('receipt.list.amountWithUnit', { amount: formatAmount(reissuePreview.amountExclTax) })
          }}
        </dd>
      </dl>
      <p class="mt-5 text-sm text-surface-600 dark:text-surface-300">
        {{ t('receipt.list.preview.notice') }}
      </p>
      <template #footer>
        <Button :label="t('receipt.list.dialog.close')" @click="showReissuePreview = false" />
      </template>
    </Dialog>
  </div>
</template>
