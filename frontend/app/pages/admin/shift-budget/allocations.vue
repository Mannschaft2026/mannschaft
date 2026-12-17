<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import { parseApiError } from '~/utils/apiError'
import type {
  AllocationCreateRequest,
  AllocationResponse,
  AllocationUpdateRequest,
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
const { canManageBudget } = budgetAccess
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

watch(organizationId, () => {
  ++loadRequest
  ++saveRequest
  saving.value = false
  formVisible.value = false
  editingAllocation.value = null
  clearFormErrors()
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
      <Column field="id" :header="t('shiftBudget.allocation.id')" style="width: 80px" />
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
              icon="pi pi-pencil"
              :aria-label="t('shiftBudget.allocation.edit')"
              :title="t('shiftBudget.allocation.edit')"
              size="small"
              severity="secondary"
              @click="openEdit(data)"
            />
            <Button
              v-if="confirmedCount(data) > 0"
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
      :allocation="confirmedTarget"
      @released="onConfirmedReleased"
    />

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
