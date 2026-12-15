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
import type { ReceiptResponse } from '~/types/receipt'
import type { ReceiptPreviewResponse, ReceiptScopeType } from '~/composables/useReceiptApi'
import { downloadBlob } from '~/utils/downloadBlob'
import { formatLocalDateOnly } from '~/utils/localDate'

definePageMeta({ middleware: 'auth' })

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
const { success } = useNotification()
const { handleApiError } = useErrorHandler()
const { formatDate } = useDatetime()

const scopeStore = useScopeStore()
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
const manageAccess = useReceiptManageAccess(computed(() => scopeStore.current.type), scopeId)
const manageState = manageAccess.state
const canManage = computed(() => manageState.value === 'allowed')
const scopeReady = computed(() => !isPersonalScope.value && !!scopeId.value)

const receipts = ref<ReceiptResponse[]>([])
const loading = ref(false)
const totalRecords = ref(0)
const page = ref(0)
const rows = ref(20)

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
  if (!scopeReady.value || !canManage.value) return
  loading.value = true
  try {
    // BE は 0 起点の `page` と `size` を受ける（1 起点の page / per_page ではない）。
    const res = await getReceipts(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), {
      page: page.value,
      size: rows.value,
    })
    receipts.value = res.data
    totalRecords.value = res.meta?.total ?? res.data.length
  } catch (err) {
    // 握りつぶさない: 原因はコンソールへ、利用者にはサーバーが返した理由・エラーコードを見せる。
    console.error('[receipts] 領収書一覧の取得に失敗しました', err)
    handleApiError(err, 'receipts.load')
  } finally {
    loading.value = false
  }
}

// スコープが確定してから初回発火する（空の scopeId を Long へ送ると 400 になるため）。
watch(
  [scopeId, scopeType, isPersonalScope],
  () => {
    // スコープ切替後に前スコープの遅いプレビューを表示しない。
    reissueRequestSerial += 1
    reissueLoadingId.value = null
    reissuePreview.value = null
    showReissuePreview.value = false
    page.value = 0
    receipts.value = []
    totalRecords.value = 0
    void refresh()
  },
  { immediate: true },
)

/** 管理権限を確かめてから一覧を読む。権限がなければ API を呼ばない。 */
async function refresh() {
  let access
  try {
    access = await manageAccess.check()
  } catch (err) {
    // 握りつぶさない: 取得失敗は権限なしに倒さず、理由を利用者に見せる。
    console.error('[receipts] 権限の取得に失敗しました', err)
    handleApiError(err, 'receipts.permission')
    return
  }
  if (access === 'allowed') await load()
}

function onPage(event: { page: number; rows: number }) {
  page.value = event.page
  rows.value = event.rows
  load()
}

async function handleApprove(id: number) {
  try {
    await approveReceipt(scopeType.value, await resolveScopeNumericId(scopeType.value, scopeId.value), id)
    success(t('receipt.list.toast.approved'))
    load()
  } catch (err) {
    console.error('[receipts] 承認に失敗しました', err)
    handleApiError(err, 'receipts.approve')
  }
}

function openVoidDialog(id: number) {
  voidTargetId.value = id
  voidReason.value = ''
  voidReasonError.value = null
  showVoidDialog.value = true
}

async function submitVoid() {
  const id = voidTargetId.value
  const reason = voidReason.value.trim()
  if (id === null) return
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

function statusSeverity(status: string): string {
  switch (status) {
    case 'DRAFT':
      return 'warning'
    case 'ISSUED':
      return 'success'
    default:
      return 'secondary'
  }
}

function statusLabel(status: string): string {
  switch (status) {
    case 'DRAFT':
      return t('receipt.list.status.DRAFT')
    case 'ISSUED':
      return t('receipt.list.status.ISSUED')
    default:
      return status
  }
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

    <div
      v-else-if="manageState === 'error'"
      data-testid="receipt-permission-error"
      class="rounded-lg border border-surface-200 bg-surface-50 p-4 text-sm text-surface-600 dark:border-surface-700 dark:bg-surface-900 dark:text-surface-300"
    >
      <i class="pi pi-exclamation-triangle mr-1" />
      {{ t('receipt.list.notice.permissionLoadFailed') }}
    </div>

    <div
      v-else-if="manageState !== 'allowed'"
      class="rounded-lg border border-surface-200 bg-surface-50 p-4 text-sm text-surface-600 dark:border-surface-700 dark:bg-surface-900 dark:text-surface-300"
    >
      <i class="pi pi-spin pi-spinner mr-1" />
      {{ t('receipt.list.notice.checkingPermission') }}
    </div>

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
        <DashboardEmptyState icon="pi pi-file" :message="t('receipt.list.empty')" />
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
        <template #body="{ data }: { data: ReceiptResponse }">
          <span class="font-medium">{{
            t('receipt.list.amountWithUnit', { amount: data.amount.toLocaleString('ja-JP') })
          }}</span>
        </template>
      </Column>

      <Column :header="t('receipt.list.column.status')" style="width: 100px">
        <template #body="{ data }">
          <Tag :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>

      <Column :header="t('receipt.list.column.action')" style="width: 340px">
        <template #body="{ data }">
          <div class="flex flex-wrap gap-1">
            <Button
              v-if="data.status === 'DRAFT'"
              :label="t('receipt.list.action.approve')"
              size="small"
              severity="success"
              @click="handleApprove(data.id)"
            />
            <Button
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
          :disabled="!voidReason.trim()"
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
