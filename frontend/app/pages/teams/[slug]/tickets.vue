<script setup lang="ts">
import type { TicketProductResponse, TicketBookResponse } from '~/types/ticket'

definePageMeta({ layout: 'team', middleware: 'auth' })
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)

const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { t } = useI18n()
const { handleApiError } = useErrorHandler()
const { getProducts, getBooks, createProduct } = useTicketApi()

const products = ref<TicketProductResponse[]>([])
const books = ref<TicketBookResponse[]>([])
const loading = ref(false)
const tab = ref<'products' | 'books'>('products')

const showCreateDialog = ref(false)
const saving = ref(false)
const form = ref({
  name: '',
  description: '',
  totalTickets: 10,
  price: 0,
  taxRate: 0.10,
  validityDays: 90,
  isOnlinePurchaseEnabled: false,
})

async function load() {
  loading.value = true
  try {
    const [pRes, bRes] = await Promise.all([getProducts(teamSlug), getBooks(teamSlug)])
    products.value = pRes.data
    books.value = bRes.data
  } catch (error) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(error)) return
    handleApiError(error)
  } finally {
    loading.value = false
  }
}

function getBookStatusClass(s: string): string {
  switch (s) {
    case 'ACTIVE':
      return 'bg-green-100 text-green-700'
    case 'EXHAUSTED':
      return 'bg-surface-100 text-surface-500'
    case 'EXPIRED':
      return 'bg-red-100 text-red-600'
    default:
      return 'bg-surface-100'
  }
}

/** 既知の状態だけを訳し、未知のコードはそのまま出す */
const BOOK_STATUSES = ['PENDING', 'ACTIVE', 'EXPIRED', 'EXHAUSTED', 'CANCELLED']
function bookStatusLabel(status: string): string {
  return BOOK_STATUSES.includes(status) ? t(`teamBusiness.ticket.status.${status}`) : status
}

function openCreateDialog() {
  form.value = { name: '', description: '', totalTickets: 10, price: 0, taxRate: 0.10, validityDays: 90, isOnlinePurchaseEnabled: false }
  showCreateDialog.value = true
}

async function handleCreate() {
  if (!form.value.name.trim() || form.value.price < 0) return
  saving.value = true
  try {
    await createProduct(teamSlug, {
      name: form.value.name,
      description: form.value.description || undefined,
      totalTickets: form.value.totalTickets,
      price: form.value.price,
      taxRate: form.value.taxRate,
      validityDays: form.value.validityDays,
      isOnlinePurchaseEnabled: form.value.isOnlinePurchaseEnabled,
    })
    notification.success(t('payment.ticket.create_success'))
    showCreateDialog.value = false
    await load()
  } catch (error) {
    handleApiError(error)
  } finally {
    saving.value = false
  }
}

onGateOk(() => load())
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
          <PageHeader :title="$t('teamBusiness.ticket.title')" />
          <Button :label="$t('teamBusiness.ticket.add')" icon="pi pi-plus" size="small" class="shrink-0 whitespace-nowrap" @click="openCreateDialog" />
        </div>
        <SelectButton
          v-model="tab"
          :options="[
            { label: $t('teamBusiness.ticket.tab_products'), value: 'products' },
            { label: $t('teamBusiness.ticket.tab_books'), value: 'books' },
          ]"
          option-label="label"
          option-value="value"
          class="mb-4"
        />
        <PageLoading v-if="loading" size="40px" />
        <div v-else-if="tab === 'products'" class="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
          <SectionCard
            v-for="p in products"
            :key="p.id"
            :title="p.meta.name"
          >
            <p class="mt-1 text-xs text-surface-400">{{ p.meta.description }}</p>
            <div class="mt-3 flex items-end justify-between">
              <div>
                <span class="text-lg font-bold">¥{{ p.pricing.price.toLocaleString() }}</span
                ><span class="text-xs text-surface-400"> / {{ $t('teamBusiness.ticket.per_tickets', { count: p.meta.totalTickets }) }}</span>
              </div>
              <span class="text-xs text-surface-400">{{ $t('teamBusiness.ticket.valid_days', { count: p.pricing.validityDays }) }}</span>
            </div>
          </SectionCard>
        </div>
        <div v-else class="flex flex-col gap-2">
          <SectionCard
            v-for="b in books"
            :key="b.id"
            class="flex items-center gap-4"
          >
            <div class="flex-1">
              <p class="text-sm font-medium">{{ b.userName }}</p>
              <p class="text-xs text-surface-400">{{ b.productName }}</p>
            </div>
            <div class="text-right">
              <span
                :class="getBookStatusClass(b.status.status)"
                class="rounded px-2 py-0.5 text-xs font-medium"
                >{{ bookStatusLabel(b.status.status) }}</span
              >
              <p class="mt-1 text-sm font-bold">{{ $t('teamBusiness.ticket.remaining', { remaining: b.quantity.remainingTickets, total: b.quantity.totalTickets }) }}</p>
            </div>
          </SectionCard>
        </div>

        <Dialog v-model:visible="showCreateDialog" modal :header="$t('teamBusiness.ticket.form.title')" :style="{ width: '28rem' }">
          <div class="flex flex-col gap-4 py-2">
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('teamBusiness.ticket.form.name') }} <span class="text-red-500">*</span></label>
              <InputText v-model="form.name" :placeholder="$t('teamBusiness.ticket.form.name_placeholder')" class="w-full" />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('teamBusiness.common.description') }}</label>
              <Textarea v-model="form.description" rows="2" class="w-full" />
            </div>
            <div class="grid grid-cols-2 gap-3">
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.ticket.form.total') }} <span class="text-red-500">*</span></label>
                <InputNumber v-model="form.totalTickets" :min="1" class="w-full" />
              </div>
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.ticket.form.validity_days') }} <span class="text-red-500">*</span></label>
                <InputNumber v-model="form.validityDays" :min="1" class="w-full" />
              </div>
            </div>
            <div class="grid grid-cols-2 gap-3">
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.ticket.form.price') }}<span class="text-red-500">*</span></label>
                <InputNumber v-model="form.price" :min="0" mode="currency" currency="JPY" locale="ja-JP" class="w-full" />
              </div>
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('teamBusiness.ticket.form.tax_rate') }}</label>
                <Select
                  v-model="form.taxRate"
                  :options="[{ label: '10%', value: 0.10 }, { label: '8%', value: 0.08 }, { label: '0%', value: 0 }]"
                  option-label="label"
                  option-value="value"
                  class="w-full"
                />
              </div>
            </div>
            <div class="flex items-center gap-2">
              <Checkbox v-model="form.isOnlinePurchaseEnabled" :binary="true" input-id="online" />
              <label for="online" class="text-sm">{{ $t('teamBusiness.ticket.form.online_purchase') }}</label>
            </div>
          </div>
          <template #footer>
            <Button :label="$t('button.cancel')" text :disabled="saving" @click="showCreateDialog = false" />
            <Button :label="$t('teamBusiness.common.add')" icon="pi pi-check" :loading="saving" @click="handleCreate" />
          </template>
        </Dialog>
      </div>
    </template>
  </div>
</template>
