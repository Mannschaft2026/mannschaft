<script setup lang="ts">
interface Hold {
  contractId: string
  productKind: string
  productKey: string
  reason: string | null
  checkedAt: string | null
  expectedUnitAmount: string | null
  observedUnitAmount: string | null
  currency: string | null
  observedCurrency: string | null
  observedAt: string | null
  status: 'HELD' | 'RECOVERED' | 'UNVERIFIED' | null
}
interface Page { items: Hold[]; page: number; size: number; total: number }

const props = defineProps<{ scopeKind: 'TEAM' | 'ORG'; scopeId: string }>()
const emit = defineEmits<{ authorized: [value: boolean] }>()
const { t } = useI18n()
const api = useApi()
const route = useRoute()
const auth = useAuthStore()
const { resolveScopeNumericId } = useScopeNumericId()
const numericScopeId = ref<number | null>(null)
const items = ref<Hold[]>([])
const total = ref(0)
const page = ref(0)
const loading = ref(false)
const error = ref(false)
const allowed = ref(false)
const visible = ref(false)
const selected = ref<Hold | null>(null)
const resultStatus = ref<Hold['status']>(null)
const detailLoading = ref(false)
const detailError = ref(false)
const notFound = ref(false)
const submitting = ref(false)
let generation = 0
let listGeneration = 0
const base = computed(() => `/api/v1/me/billing/scopes/${props.scopeKind}/${numericScopeId.value}/price-reconcile`)

function statusCode(err: unknown): number | undefined {
  const value = err as { statusCode?: number; response?: { status?: number } }
  return value?.statusCode ?? value?.response?.status
}
function invalidateDetail() {
  generation++
  selected.value = null
  resultStatus.value = null
  visible.value = false
  submitting.value = false
  detailError.value = false
  detailLoading.value = false
  notFound.value = false
}
async function load(pageNumber = 0) {
  const request = ++listGeneration
  invalidateDetail()
  allowed.value = false
  emit('authorized', false)
  error.value = false
  loading.value = true
  try {
    const resolved = await resolveScopeNumericId(props.scopeKind === 'TEAM' ? 'TEAM' : 'ORGANIZATION', props.scopeId)
    if (request !== listGeneration) return
    numericScopeId.value = resolved
    const response = await api<{ data: Page }>(`${base.value}/holds`, { query: { page: pageNumber, size: 20 } })
    if (request !== listGeneration) return
    items.value = response.data.items
    total.value = response.data.total
    page.value = response.data.page
    allowed.value = true
    emit('authorized', true)
    const target = route.query.priceReconcileContractId
    if (typeof target === 'string' && target) void open(target)
  }
  catch (err) {
    if (request !== listGeneration) return
    items.value = []
    if (statusCode(err) !== 403 && statusCode(err) !== 404) error.value = true
  }
  finally {
    if (request === listGeneration) loading.value = false
  }
}
async function open(contractId: string) {
  if (!allowed.value) return
  const request = ++generation
  selected.value = null
  resultStatus.value = null
  submitting.value = false
  detailLoading.value = true
  detailError.value = false
  notFound.value = false
  visible.value = true
  try {
    const response = await api<{ data: Hold }>(`${base.value}/${encodeURIComponent(contractId)}`)
    if (request === generation) {
      selected.value = response.data
      if (response.data.status === 'UNVERIFIED') resultStatus.value = 'UNVERIFIED'
    }
  }
  catch (err) {
    if (request !== generation) return
    if (statusCode(err) === 403) {
      allowed.value = false
      emit('authorized', false)
      items.value = []
      invalidateDetail()
    }
    else if (statusCode(err) === 404) notFound.value = true
    else detailError.value = true
  }
  finally {
    if (request === generation) detailLoading.value = false
  }
}
async function reconcile() {
  if (!selected.value || submitting.value) return
  const contractId = selected.value.contractId
  const request = generation
  const listRequest = listGeneration
  submitting.value = true
  detailError.value = false
  resultStatus.value = null
  try {
    const response = await api<{ data: Hold }>(`${base.value}/${encodeURIComponent(contractId)}/reconcile`, { method: 'POST' })
    if (listRequest === listGeneration && response.data.status === 'RECOVERED' && items.value.some(item => item.contractId === contractId)) {
      items.value = items.value.filter(item => item.contractId !== contractId)
      total.value = Math.max(0, total.value - 1)
    }
    if (request !== generation) return
    selected.value = response.data
    resultStatus.value = response.data.status
  }
  catch (err) {
    if (request !== generation) return
    if (statusCode(err) === 403) {
      allowed.value = false
      emit('authorized', false)
      items.value = []
      invalidateDetail()
    }
    else detailError.value = true
  }
  finally {
    if (request === generation) submitting.value = false
  }
}
function amount(value: string | null, currency: string | null) {
  return value == null ? t('billing.scopePriceReconcile.unverified') : `${value} ${currency ?? t('billing.scopePriceReconcile.unverified')}`
}
watch(() => [props.scopeKind, props.scopeId], () => { void load() }, { flush: 'sync' })
watch(() => auth.user?.id, userId => {
  if (userId) void load()
  else {
    listGeneration++
    invalidateDetail()
    allowed.value = false
    emit('authorized', false)
    items.value = []
    total.value = 0
    loading.value = false
    error.value = false
  }
}, { flush: 'sync' })
watch(() => route.query.priceReconcileContractId, target => {
  if (allowed.value && typeof target === 'string' && target) void open(target)
})
onMounted(() => load())
onBeforeUnmount(() => { generation++; listGeneration++; emit('authorized', false) })
</script>

<template>
  <section v-if="loading || error || (allowed && (items.length || total > 0 || visible))" class="mb-4" data-testid="billing-price-reconcile">
    <p v-if="loading">{{ t('billing.scopePriceReconcile.loading') }}</p>
    <Message v-if="error" severity="error" :closable="false">{{ t('billing.scopePriceReconcile.loadError') }} <Button :label="t('billing.scopePriceReconcile.retry')" text @click="load(page)" /></Message>
    <template v-if="allowed && total > 0">
      <Message severity="warn" :closable="false">{{ t('billing.scopePriceReconcile.notice') }}</Message>
      <ul class="mt-3 space-y-2">
        <li v-for="item in items" :key="item.contractId" class="flex items-center justify-between gap-2">
          <span>{{ item.productKind }} / {{ item.productKey }}</span>
          <Button :label="t('billing.scopePriceReconcile.details')" size="small" @click="open(item.contractId)" />
        </li>
      </ul>
      <Paginator v-if="total > 20 || page > 0" :rows="20" :total-records="total" :first="page * 20" @page="load($event.page)" />
    </template>
    <Dialog v-model:visible="visible" :header="t('billing.scopePriceReconcile.title')" :style="{ width: '620px', maxWidth: '95vw' }" modal :draggable="false">
      <p v-if="detailLoading">{{ t('billing.scopePriceReconcile.loading') }}</p>
      <Message v-if="notFound" severity="warn" :closable="false">{{ t('billing.scopePriceReconcile.notFound') }}</Message>
      <Message v-if="detailError" severity="error" :closable="false">{{ t('billing.scopePriceReconcile.detailError') }}</Message>
      <template v-if="selected">
        <p class="mb-3">{{ selected.productKind }} / {{ selected.productKey }}</p>
        <dl class="mb-4 grid grid-cols-2 gap-2 text-sm">
          <dt>{{ t('billing.scopePriceReconcile.appAmount') }}</dt><dd>{{ amount(selected.expectedUnitAmount, selected.currency) }}</dd>
          <dt>{{ t('billing.scopePriceReconcile.stripeAmount') }}</dt><dd>{{ amount(selected.observedUnitAmount, selected.observedCurrency) }}</dd>
          <dt>{{ t('billing.scopePriceReconcile.observedAt') }}</dt><dd>{{ selected.observedAt ?? t('billing.scopePriceReconcile.unverified') }}</dd>
          <dt>{{ t('billing.scopePriceReconcile.checkedAt') }}</dt><dd>{{ selected.checkedAt ?? t('billing.scopePriceReconcile.unverified') }}</dd>
        </dl>
        <template v-if="selected.status !== 'RECOVERED'">
          <p class="mb-3">{{ t('billing.scopePriceReconcile.stopped') }}</p>
          <ol class="mb-4 list-decimal space-y-2 pl-5">
            <li>{{ t('billing.scopePriceReconcile.step1') }}</li>
            <li>{{ t('billing.scopePriceReconcile.step2') }}</li>
            <li>{{ t('billing.scopePriceReconcile.step3') }}</li>
            <li>{{ t('billing.scopePriceReconcile.step4') }}</li>
          </ol>
        </template>
        <Message v-if="resultStatus" :severity="resultStatus === 'RECOVERED' ? 'success' : 'warn'" :closable="false">{{ t(`billing.scopePriceReconcile.result${resultStatus}`) }}</Message>
        <p v-if="selected.status === 'RECOVERED'" class="mb-4">{{ t('billing.scopePriceReconcile.step4') }}</p>
        <Button :label="t('billing.scopePriceReconcile.reconcile')" :loading="submitting" :disabled="selected.status === 'RECOVERED'" @click="reconcile" />
      </template>
    </Dialog>
  </section>
</template>
