<script setup lang="ts">
import { formatNumericLocalDate } from '~/utils/localDate'
import type { PaymentRequestResponse, PaymentRequestStatus } from '~/types/paymentRequest'

definePageMeta({ middleware: 'auth', layout: 'default' })

const route = useRoute()
const router = useRouter()
const orgSlug = computed(() => String(route.params.slug))
const { t, locale } = useI18n()
const { isAdminOrDeputy, loadPermissions } = useRoleAccess('organization', orgSlug)
const paymentRequestApi = usePaymentRequestApi()
const notification = useNotification()
const { markIfDenied, markDenied } = useScopeNotFound()
const { handleApiError } = useErrorHandler()
const confirm = useConfirm()
const api = useApi()

const PAGE_SIZE = 20
const UNSETTLED_STATUSES: PaymentRequestStatus[] = ['SENT', 'VIEWED', 'PROCESSING', 'OVERDUE']
const orgId = ref<number | null>(null)
const requests = ref<PaymentRequestResponse[]>([])
const loading = ref(true)
const loadFailed = ref(false)
/** 管理権限が無い（共通の「見つかりません」に置き換わる）。 */
const denied = ref(false)
/** 権限の取得が成功したか（再取得のたびに取り直さない）。 */
const permissionsChecked = ref(false)
const actingId = ref<string | null>(null)
const statusFilter = ref<PaymentRequestStatus | null>(null)
const page = ref(0)
const totalRecords = ref(0)
const focusedRequestId = ref<string | null>(null)
let loadGeneration = 0

function queryValue(name: string): string | null {
  const value = route.query[name]
  return typeof value === 'string' && value.length > 0 ? value : null
}

function isUnsettledView(): boolean {
  return queryValue('status') === 'UNSETTLED'
}

function requestedPaymentId(): string | null {
  return queryValue('requestId')
}

function clearPageData(): void {
  requests.value = []
  totalRecords.value = 0
  focusedRequestId.value = null
  loadFailed.value = false
}

async function resolveOrganizationId(slug: string): Promise<number | null> {
  const numeric = Number(slug)
  if (Number.isInteger(numeric) && numeric > 0 && String(numeric) === slug) return numeric

  const response = await api<{ data: Array<{ id: number; slug: string }> }>('/api/v1/me/organizations')
  return response.data?.find((organization) => organization.slug === slug)?.id ?? null
}

function amountLabel(request: PaymentRequestResponse): string {
  return new Intl.NumberFormat(locale.value, {
    style: 'currency',
    currency: request.currency ?? 'JPY',
  }).format(request.faceAmount ?? 0)
}

function statusSeverity(status: PaymentRequestStatus | undefined) {
  if (status === 'PAID') return 'success'
  if (status === 'OVERDUE') return 'danger'
  if (status === 'PROCESSING' || status === 'VIEWED') return 'info'
  if (status === 'CANCELLED') return 'secondary'
  return 'warn'
}

function statusLabel(status: PaymentRequestStatus | undefined): string {
  const key = status === 'VIEWED' ? 'statusViewed'
    : status === 'PROCESSING' ? 'statusProcessing'
      : status === 'CANCELLED' ? 'statusCancelled'
        : status === 'PAID' ? 'statusPaid'
          : status === 'OVERDUE' ? 'statusOverdue'
            : status === 'SENT' ? 'statusSent' : 'statusDraft'
  return t(`payment.membership.paymentRequest.${key}`)
}

async function findRequestedPayment(
  id: number,
  requestId: string,
  isCurrent: () => boolean,
): Promise<{ requests: PaymentRequestResponse[]; page: number; total: number } | null> {
  let currentPage = 0
  for (;;) {
    const response = await paymentRequestApi.listOrganizationPaymentRequests(id, {
      page: currentPage,
      size: PAGE_SIZE,
    })
    if (!isCurrent()) return null
    const pageRequests = response.data ?? []
    const total = response.meta?.total ?? 0
    if (pageRequests.some((request) => request.id === requestId)) {
      return { requests: pageRequests, page: currentPage, total }
    }
    const totalPages = response.meta?.totalPages ?? 0
    if (currentPage + 1 >= totalPages || pageRequests.length === 0) return null
    currentPage++
  }
}

async function scrollToFocusedRequest(requestId: string, isCurrent: () => boolean): Promise<void> {
  await nextTick()
  if (!isCurrent() || !import.meta.client) return
  const card = Array.from(document.querySelectorAll<HTMLElement>('[data-payment-request-id]'))
    .find((element) => element.dataset.paymentRequestId === requestId)
  card?.scrollIntoView?.({ behavior: 'smooth', block: 'center' })
}

async function load(): Promise<void> {
  const generation = ++loadGeneration
  const slug = orgSlug.value
  const requestedId = requestedPaymentId()
  const isCurrent = () => generation === loadGeneration && slug === orgSlug.value && requestedId === requestedPaymentId()
  clearPageData()
  orgId.value = null
  loading.value = true
  try {
    // 非シェルルートなので親シェルは権限を読まない。自分で取得し、取得が済んでから判定する
    if (!permissionsChecked.value) {
      const permissions = await loadPermissions()
      if (!permissions.ok) {
        if (markIfDenied(permissions.error)) return
        handleApiError(permissions.error, 'payment-request.organization.permissions')
        return
      }
      permissionsChecked.value = true
    }
    if (!isAdminOrDeputy.value) {
      // 権限の有無を示唆せず共通の「見つかりません」へ（CMP-261125-1108）
      denied.value = true
      markDenied()
      return
    }
    const resolvedOrgId = await resolveOrganizationId(slug)
    if (!isCurrent()) return
    if (resolvedOrgId === null) {
      loadFailed.value = true
      return
    }
    orgId.value = resolvedOrgId

    if (requestedId) {
      const found = await findRequestedPayment(resolvedOrgId, requestedId, isCurrent)
      if (!isCurrent()) return
      if (found) {
        requests.value = found.requests
        page.value = found.page
        totalRecords.value = found.total
        focusedRequestId.value = requestedId
        void scrollToFocusedRequest(requestedId, isCurrent)
      }
      return
    }

    const response = await paymentRequestApi.listOrganizationPaymentRequests(resolvedOrgId, {
      status: isUnsettledView() ? UNSETTLED_STATUSES : statusFilter.value ?? undefined,
      page: page.value,
      size: PAGE_SIZE,
    })
    if (!isCurrent()) return
    requests.value = response.data ?? []
    totalRecords.value = response.meta?.total ?? 0
  } catch (error: unknown) {
    if (!isCurrent()) return
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(error)) return
    loadFailed.value = true
    handleApiError(error, 'payment-request.organization.list')
  } finally {
    if (isCurrent()) loading.value = false
  }
}

async function changeStatusFilter(): Promise<void> {
  page.value = 0
  if (isUnsettledView() || requestedPaymentId()) {
    const query = { ...route.query }
    delete query.status
    delete query.requestId
    await router.replace({ query })
    return
  }
  await load()
}

function changePage(event: { page: number }): void {
  page.value = event.page
  void load()
}

async function runAction(request: PaymentRequestResponse, action: 'send' | 'cancel'): Promise<void> {
  if (!orgId.value || !request.id || actingId.value) return
  actingId.value = request.id
  try {
    if (action === 'send') {
      await paymentRequestApi.sendPaymentRequest(orgId.value, request.id)
      notification.success(t('payment.membership.paymentRequest.sent'))
    } else {
      await paymentRequestApi.cancelPaymentRequest(orgId.value, request.id)
      notification.success(t('payment.membership.paymentRequest.cancelled'))
    }
    await load()
  } catch (error: unknown) {
    handleApiError(error, `payment-request.organization.${action}`)
  } finally {
    actingId.value = null
  }
}

function confirmAction(request: PaymentRequestResponse, action: 'send' | 'cancel'): void {
  confirm.require({
    message: t('payment.membership.paymentRequest.confirm'),
    header: t(`payment.membership.paymentRequest.${action}`),
    acceptLabel: t('button.confirm'),
    rejectLabel: t('button.cancel'),
    accept: () => void runAction(request, action),
  })
}

watch(() => route.fullPath, () => {
  page.value = 0
  permissionsChecked.value = false
  denied.value = false
  void load()
}, { flush: 'sync' })

onMounted(load)
</script>

<template>
  <div class="space-y-4 p-4 md:p-6">
    <PageHeader
      :title="t('payment.membership.paymentRequest.adminTitle')"
      :description="t('payment.membership.paymentRequest.adminDescription')"
    />

    <PageLoading v-if="loading" />
    <DashboardErrorState v-else-if="loadFailed && !denied" :message="t('payment.membership.paymentRequest.loadError')" @retry="load" />
    <template v-else-if="!denied">
      <div class="flex flex-wrap justify-between gap-2">
        <Select
          v-model="statusFilter"
          :options="[
            { label: t('payment.membership.paymentRequest.statusDraft'), value: 'DRAFT' },
            { label: t('payment.membership.paymentRequest.statusSent'), value: 'SENT' },
            { label: t('payment.membership.paymentRequest.statusViewed'), value: 'VIEWED' },
            { label: t('payment.membership.paymentRequest.statusProcessing'), value: 'PROCESSING' },
            { label: t('payment.membership.paymentRequest.statusPaid'), value: 'PAID' },
            { label: t('payment.membership.paymentRequest.statusOverdue'), value: 'OVERDUE' },
            { label: t('payment.membership.paymentRequest.statusCancelled'), value: 'CANCELLED' },
          ]"
          option-label="label"
          option-value="value"
          show-clear
          class="w-full sm:w-56"
          @change="changeStatusFilter"
        />
        <Button
          :label="t('payment.membership.paymentRequest.create')"
          icon="pi pi-plus"
          as="router-link"
          :to="`/organizations/${orgSlug}/payment-requests/new`"
        />
      </div>
      <DashboardEmptyState
        v-if="requests.length === 0"
        icon="pi pi-file"
        :message="t('payment.membership.paymentRequest.empty')"
      />
      <div v-else class="grid gap-3">
        <SectionCard
          v-for="request in requests"
          :key="request.id"
          :title="request.title || '-'"
          :data-payment-request-id="request.id"
          :class="{ 'ring-2 ring-primary-500': focusedRequestId === request.id }"
        >
          <div class="flex min-w-0 flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
            <dl class="grid min-w-0 grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm">
              <dt class="text-surface-500">{{ t('payment.membership.paymentRequest.amount') }}</dt>
              <dd class="font-semibold">{{ amountLabel(request) }}</dd>
              <dt class="text-surface-500">{{ t('payment.membership.paymentRequest.due') }}</dt>
              <dd>{{ formatNumericLocalDate(request.dueDate, locale) || '-' }}</dd>
              <dt class="text-surface-500">{{ t('payment.membership.paymentRequest.team') }}</dt>
              <dd>{{ request.payerScopeId || '-' }}</dd>
            </dl>
            <Tag
              data-testid="payment-request-status"
              :data-status="request.status"
              :value="statusLabel(request.status)"
              :severity="statusSeverity(request.status)"
            />
          </div>
          <p v-if="request.description" class="mt-3 break-words text-sm text-surface-600 dark:text-surface-300">
            {{ request.description }}
          </p>
          <div v-if="request.status === 'DRAFT' || request.status === 'SENT'" class="mt-4 flex flex-wrap gap-2">
            <Button
              v-if="request.status === 'DRAFT'"
              :data-testid="`send-payment-request-${request.id}`"
              :label="t('payment.membership.paymentRequest.send')"
              icon="pi pi-send"
              :loading="actingId === request.id"
              @click="confirmAction(request, 'send')"
            />
            <Button
              :label="t('payment.membership.paymentRequest.cancel')"
              icon="pi pi-times"
              severity="danger"
              outlined
              :loading="actingId === request.id"
              @click="confirmAction(request, 'cancel')"
            />
          </div>
        </SectionCard>
      </div>
      <Paginator
        v-if="totalRecords > PAGE_SIZE"
        :first="page * PAGE_SIZE"
        :rows="PAGE_SIZE"
        :total-records="totalRecords"
        template="PrevPageLink PageLinks NextPageLink"
        @page="changePage"
      />
    </template>
  </div>
</template>
