<script setup lang="ts">
interface Hold {
  contractId: string
  productKind: string
  productKey: string
  scopeKind: string
  scopeId: string | number
  reason: string | null
  checkedAt: string | null
  expectedUnitAmount: string | null
  observedUnitAmount: string | null
  currency: string | null
  observedCurrency?: string | null
}
type Result = Hold & { status: 'HELD' | 'RECOVERED' | 'UNVERIFIED' }
interface Page { items: Hold[]; page: number; size: number; total: number }

const { t } = useI18n()
const route = useRoute()
const api = useApi()
const base = '/api/v1/system-admin/billing/price-reconcile'
const items = ref<Hold[]>([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const error = ref(false)
const detailLoading = ref(false)
const detailError = ref(false)
const notFound = ref(false)
const visible = ref(false)
const selected = ref<Hold | null>(null)
const result = ref<Result['status'] | null>(null)
const submitting = ref(false)
let detailRequest = 0

async function load(pageNumber = 0) {
  loading.value = true
  error.value = false
  try {
    const response = await api<{ data: Page }>(`${base}/holds`, { query: { page: pageNumber, size: 20 } })
    items.value = response.data.items
    total.value = response.data.total
    page.value = response.data.page
  }
  catch {
    error.value = true
  }
  finally {
    loading.value = false
  }
}

function open(item: Hold) {
  detailRequest++
  submitting.value = false
  selected.value = item
  result.value = null
  detailError.value = false
  notFound.value = false
  detailLoading.value = false
  visible.value = true
}

async function openById(contractId: string) {
  const request = ++detailRequest
  submitting.value = false
  selected.value = null
  result.value = null
  detailError.value = false
  notFound.value = false
  detailLoading.value = true
  visible.value = true
  try {
    const response = await api<{ data: Page }>(`${base}/holds`, { query: { page: 0, size: 20, contractId } })
    if (request !== detailRequest) return
    selected.value = response.data.items.find(item => item.contractId === contractId) ?? null
    notFound.value = !selected.value
  }
  catch (err) {
    if (request !== detailRequest) return
    if ((err as { statusCode?: number; response?: { status?: number } }).statusCode === 404 || (err as { response?: { status?: number } }).response?.status === 404) notFound.value = true
    else detailError.value = true
  }
  finally {
    if (request === detailRequest) detailLoading.value = false
  }
}

async function reconcile() {
  if (!selected.value || submitting.value) return
  const request = detailRequest
  const contractId = selected.value.contractId
  submitting.value = true
  detailError.value = false
  result.value = null
  try {
    const response = await api<{ data: Result }>(`${base}/${encodeURIComponent(contractId)}/reconcile`, { method: 'POST' })
    if (request === detailRequest) {
      selected.value = response.data
      result.value = response.data.status
    }
    await load(page.value)
  }
  catch {
    if (request === detailRequest) detailError.value = true
  }
  finally {
    if (request === detailRequest) submitting.value = false
  }
}

function reasonText(reason: string | null) {
  const keys: Record<string, string> = { ITEM_NOT_FOUND: 'reasonItemNotFound', ITEM_AMBIGUOUS: 'reasonItemAmbiguous', ITEM_MISMATCH: 'reasonItemMismatch' }
  return t(`billing.admin.priceReconcile.${(reason && Object.hasOwn(keys, reason) ? keys[reason] : null) ?? 'reasonUnknown'}`)
}

function amount(value: string | null, currency: string | null | undefined) {
  return value == null ? t('billing.admin.priceReconcile.unverified') : `${value} ${currency ?? t('billing.admin.priceReconcile.unverified')}`
}

watch(() => [route.query.tab, route.query.contractId], ([tab, contractId]) => {
  if (tab === 'price-reconcile' && typeof contractId === 'string' && contractId) void openById(contractId)
}, { immediate: true })
onMounted(() => load())
</script>

<template>
  <div>
    <Message v-if="error" severity="error" :closable="false">{{ t('billing.admin.priceReconcile.loadError') }} <Button :label="t('billing.admin.priceReconcile.retry')" text @click="load(page)" /></Message>
    <DataTable v-if="!error" :value="items" :loading="loading" data-key="contractId" striped-rows>
      <template #empty>{{ t('billing.admin.priceReconcile.empty') }}</template>
      <Column field="contractId" :header="t('billing.admin.priceReconcile.contractId')" />
      <Column field="productKey" :header="t('billing.admin.priceReconcile.product')" />
      <Column field="checkedAt" :header="t('billing.admin.priceReconcile.checkedAt')">
        <template #body="{ data }">{{ data.checkedAt ?? t('billing.admin.priceReconcile.unverified') }}</template>
      </Column>
      <Column><template #body="{ data }"><Button :label="t('billing.admin.priceReconcile.details')" size="small" @click="open(data)" /></template></Column>
    </DataTable>
    <Paginator v-if="!error && total > 20" :rows="20" :total-records="total" :first="page * 20" @page="load($event.page)" />

    <Dialog v-model:visible="visible" :header="t('billing.admin.priceReconcile.title')" :style="{ width: '620px', maxWidth: '95vw' }" modal :draggable="false">
      <p v-if="detailLoading">{{ t('billing.admin.priceReconcile.loading') }}</p>
      <Message v-if="notFound" severity="warn" :closable="false">{{ t('billing.admin.priceReconcile.notFound') }}</Message>
      <Message v-if="detailError" severity="error" :closable="false">{{ t('billing.admin.priceReconcile.detailError') }}</Message>
      <template v-if="selected">
        <p v-if="result !== 'RECOVERED'" class="mb-3">{{ t('billing.admin.priceReconcile.explanation') }}</p>
        <dl class="mb-4 grid grid-cols-2 gap-2 text-sm">
          <dt>{{ t('billing.admin.priceReconcile.contractId') }}</dt><dd>{{ selected.contractId }}</dd>
          <dt>{{ t('billing.admin.priceReconcile.product') }}</dt><dd>{{ selected.productKind }} / {{ selected.productKey }}</dd>
          <dt>{{ t('billing.admin.priceReconcile.scope') }}</dt><dd>{{ selected.scopeKind }} / {{ selected.scopeId }}</dd>
          <dt>{{ t('billing.admin.priceReconcile.expected') }}</dt><dd>{{ amount(selected.expectedUnitAmount, selected.currency) }}</dd>
          <dt>{{ t('billing.admin.priceReconcile.observed') }}</dt><dd>{{ amount(selected.observedUnitAmount, selected.observedCurrency) }}</dd>
          <dt v-if="result !== 'RECOVERED'">{{ t('billing.admin.priceReconcile.reason') }}</dt><dd v-if="result !== 'RECOVERED'">{{ reasonText(selected.reason) }}</dd>
          <dt>{{ t('billing.admin.priceReconcile.checkedAt') }}</dt><dd>{{ selected.checkedAt ?? t('billing.admin.priceReconcile.unverified') }}</dd>
        </dl>
        <p v-if="result !== 'RECOVERED'" class="mb-3">{{ t('billing.admin.priceReconcile.stopped') }}</p>
        <p v-if="result !== 'RECOVERED'" class="mb-4">{{ t('billing.admin.priceReconcile.instructions') }}</p>
        <Message v-if="result" :severity="result === 'RECOVERED' ? 'success' : 'warn'" :closable="false">{{ t(`billing.admin.priceReconcile.result${result}`) }}</Message>
        <Button :label="t('billing.admin.priceReconcile.reconcile')" :loading="submitting" :disabled="result === 'RECOVERED'" @click="reconcile" />
      </template>
    </Dialog>
  </div>
</template>
