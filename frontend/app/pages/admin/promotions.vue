<script setup lang="ts">
import type { PromotionResponse } from '~/types/promotion'
import { parseApiError } from '~/utils/apiError'

definePageMeta({ middleware: 'auth' })
const route = useRoute()
const scopeStore = useScopeStore()
const { t, te } = useI18n()
const { getPromotions, createPromotion, publishPromotion, cancelPromotion, deletePromotion } = usePromotionApi()
const { success, error: showError } = useNotification()
const { formatDate } = useDatetime()
type ScopeType = 'team' | 'organization'
const storeType = scopeStore.current.type === 'organization' || scopeStore.current.type === 'team' ? scopeStore.current.type : null
function routeScope() {
  const type: ScopeType = route.query.scopeType === 'team' || route.query.scopeType === 'organization' ? route.query.scopeType : storeType || 'team'
  const invalidQuery = Array.isArray(route.query.scopeType) || ('scopeId' in route.query && typeof route.query.scopeId !== 'string')
  const id = invalidQuery ? '' : typeof route.query.scopeId === 'string' ? route.query.scopeId : storeType === type ? String(scopeStore.current.id || '') : ''
  return { type, id }
}
function validId(id: string) { return /^[1-9]\d*$/.test(id) && Number.isSafeInteger(Number(id)) }
const initial = routeScope()
const scopeType = ref<ScopeType>(initial.type)
const scopeIdInput = ref(initial.id)
const activeType = ref<ScopeType>(initial.type)
const activeId = ref(validId(initial.id) ? initial.id : '')
const scopeDirty = ref(false)
const scopeConfirmed = computed(() => !scopeDirty.value && scopeType.value === activeType.value && scopeIdInput.value === activeId.value && validId(activeId.value))
const { ready } = useAdminScopeGuard('DEPUTY_ADMIN', { scopeType: activeType, scopeId: activeId })
const promotions = ref<PromotionResponse[]>([])
const loading = ref(false)
const loadError = ref(false)
const page = ref(0)
const size = ref(20)
const total = ref(0)
const totalPages = ref(0)
const showCreateDialog = ref(false)
const createForm = ref({ title: '', body: '', expiresAt: '' })
const createSubmitting = ref(false)
const createUnknown = ref(false)
const actionSubmitting = ref(false)
let generation = 0
let request = 0
function clear() {
  generation++
  request++
  promotions.value = []
  total.value = 0
  totalPages.value = 0
  page.value = 0
  loading.value = false
  loadError.value = false
  showCreateDialog.value = false
}
watch([scopeType, scopeIdInput], () => {
  scopeDirty.value = true
  generation++; request++; promotions.value = []; loading.value = false; showCreateDialog.value = false
}, { flush: 'sync' })
function applyScope() {
  clear()
  if (!validId(scopeIdInput.value)) { activeId.value = ''; showError(t('promotions.invalidScope')); return }
  const same = activeType.value === scopeType.value && activeId.value === scopeIdInput.value
  activeType.value = scopeType.value
  activeId.value = scopeIdInput.value
  scopeDirty.value = false
  if (same && ready.value) void load()
}
watch(() => [route.query.scopeType, route.query.scopeId], () => {
  const next = routeScope()
  scopeType.value = next.type
  scopeIdInput.value = next.id
  applyScope()
})
async function load() {
  if (!ready.value || !scopeConfirmed.value) return
  const seq = ++request
  const epoch = generation
  const type = activeType.value
  const id = activeId.value
  loading.value = true
  loadError.value = false
  try {
    const result = await getPromotions(type, id, { page: page.value, size: size.value })
    if (seq !== request || epoch !== generation) return
    if (!result.meta || !Array.isArray(result.data)) throw new Error('Invalid page response')
    promotions.value = result.data
    total.value = result.meta.total ?? 0
    totalPages.value = result.meta.totalPages ?? 0
  } catch {
    if (seq === request && epoch === generation) { promotions.value = []; total.value = 0; totalPages.value = 0; loadError.value = true }
  } finally {
    if (seq === request && epoch === generation) loading.value = false
  }
}
whenAdminGuardReady(ready, load)
function safePromotionId(id: number | undefined): id is number { return typeof id === 'number' && Number.isSafeInteger(id) && id > 0 }
async function action(kind: 'publish' | 'cancel' | 'delete', id: number | undefined) {
  if (!ready.value || !scopeConfirmed.value || !safePromotionId(id) || actionSubmitting.value) return
  const epoch = generation
  const type = activeType.value
  const scope = activeId.value
  actionSubmitting.value = true
  try {
    if (kind === 'publish') await publishPromotion(type, scope, id)
    else if (kind === 'cancel') await cancelPromotion(type, scope, id)
    else await deletePromotion(type, scope, id)
    if (epoch !== generation) return
    success(t(kind === 'publish' ? 'promotions.publishAccepted' : 'promotions.actionSuccess'))
    if (kind === 'delete' && promotions.value.length === 1 && page.value > 0) page.value--
    await load()
  } catch {
    if (epoch === generation) showError(t('promotions.actionFailed'))
  } finally { actionSubmitting.value = false }
}
function openCreateDialog() { createForm.value = { title: '', body: '', expiresAt: '' }; createUnknown.value = false; showCreateDialog.value = true }
async function submitCreate() {
  const title = createForm.value.title.trim()
  if (!title || title.length > 200 || createSubmitting.value || createUnknown.value || !ready.value || !scopeConfirmed.value) return
  const epoch = generation
  const type = activeType.value
  const id = activeId.value
  createSubmitting.value = true
  try {
    await createPromotion(type, id, { title, ...(createForm.value.body ? { body: createForm.value.body } : {}), ...(createForm.value.expiresAt ? { expiresAt: createForm.value.expiresAt } : {}) })
    if (epoch !== generation) return
    success(t('promotions.created'))
    showCreateDialog.value = false
    page.value = 0
    await load()
  } catch (error) {
    const status = parseApiError(error).status
    if (epoch === generation) {
      if (status && status >= 400 && status < 500) showError(t('promotions.createRejected'))
      else createUnknown.value = true
    }
  } finally { createSubmitting.value = false }
}
function checkAfterUnknown() { showCreateDialog.value = false; createUnknown.value = false; page.value = 0; void load() }
function changePage(next: number) { if (next < 0 || next >= totalPages.value || loading.value) return; page.value = next; void load() }
function statusLabel(status: string | undefined) {
  if (!status) return '-'
  const key = `promotions.statuses.${status}`
  return te(key) ? t(key) : status
}
const scopeTypeOptions = computed(() => [{ label: t('promotions.team'), value: 'team' }, { label: t('promotions.organization'), value: 'organization' }])
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div v-if="ready" class="mb-4 flex flex-wrap items-center gap-3">
      <PageHeader :title="t('promotions.heading')" />
      <div class="ml-auto flex flex-wrap items-center gap-2">
        <Select v-model="scopeType" :options="scopeTypeOptions" option-label="label" option-value="value" :aria-label="t('promotions.scopeType')" :disabled="createSubmitting || actionSubmitting" class="w-36" />
        <InputText v-model="scopeIdInput" inputmode="numeric" :placeholder="t('promotions.scopeId')" :disabled="createSubmitting || actionSubmitting" class="w-32" />
        <Button :label="t('promotions.load')" data-testid="promotion-load" :disabled="createSubmitting || actionSubmitting" @click="applyScope" />
        <Button :label="t('promotions.create')" data-testid="promotion-create" :disabled="!ready || !scopeConfirmed" @click="openCreateDialog" />
      </div>
    </div>
    <p v-if="ready && !activeId">{{ t('promotions.invalidScope') }}</p>
    <template v-if="ready && scopeConfirmed">
      <PageLoading v-if="loading" size="40px" />
      <div v-else-if="loadError" role="alert">{{ t('promotions.loadFailed') }} <Button :label="t('promotions.retry')" @click="load" /></div>
      <DataTable v-else :value="promotions" data-key="id" striped-rows>
        <template #empty><DashboardEmptyState icon="pi pi-megaphone" :message="t('promotions.empty')" /></template>
        <Column field="title" :header="t('promotions.title')" />
        <Column :header="t('promotions.status')"><template #body="{ data }">{{ statusLabel(data.status) }}</template></Column>
        <Column :header="t('promotions.target')"><template #body="{ data }">{{ data.targetCount ?? '-' }}</template></Column>
        <Column :header="t('promotions.start')"><template #body="{ data }">{{ data.scheduledAt ? formatDate(data.scheduledAt) : '-' }}</template></Column>
        <Column :header="t('promotions.end')"><template #body="{ data }">{{ data.expiresAt ? formatDate(data.expiresAt) : '-' }}</template></Column>
        <Column :header="t('promotions.actions')"><template #body="{ data }">
          <Button v-if="data.status === 'APPROVED'" :label="t('promotions.publish')" :disabled="!safePromotionId(data.id) || actionSubmitting" @click="action('publish', data.id)" />
          <Button v-if="data.status === 'APPROVED' || data.status === 'SCHEDULED'" :label="t('promotions.cancel')" :disabled="!safePromotionId(data.id) || actionSubmitting" @click="action('cancel', data.id)" />
          <Button :label="t('promotions.delete')" :disabled="!safePromotionId(data.id) || actionSubmitting" @click="action('delete', data.id)" />
        </template></Column>
      </DataTable>
      <div v-if="!loadError" class="mt-4 flex flex-wrap items-center gap-2" data-testid="promotion-pagination">
        <Button :label="t('promotions.previous')" :disabled="page === 0 || loading" @click="changePage(page - 1)" />
        <span>{{ page + 1 }} / {{ Math.max(totalPages, 1) }} ({{ total }})</span>
        <Button :label="t('promotions.next')" :disabled="page + 1 >= totalPages || loading" @click="changePage(page + 1)" />
        <Select v-model="size" :options="[20, 50]" :aria-label="t('promotions.pageSize')" @change="page = 0; load()" />
      </div>
    </template>
    <Dialog v-model:visible="showCreateDialog" :header="t('promotions.create')" :style="{ width: 'min(520px, 95vw)' }" modal :draggable="false" :closable="!createUnknown && !createSubmitting" :close-on-escape="!createUnknown && !createSubmitting">
      <p v-if="createUnknown" role="alert">{{ t('promotions.createUnknown') }}</p>
      <div v-else class="flex flex-col gap-4">
        <label>{{ t('promotions.title') }} <InputText v-model="createForm.title" maxlength="200" class="w-full" /></label>
        <label>{{ t('promotions.body') }} <Textarea v-model="createForm.body" class="w-full" rows="4" /></label>
        <label>{{ t('promotions.end') }} <InputText v-model="createForm.expiresAt" type="datetime-local" class="w-full" /></label>
      </div>
      <template #footer><Button v-if="createUnknown" :label="t('promotions.checkList')" @click="checkAfterUnknown" /><template v-else><Button :label="t('promotions.cancel')" text :disabled="createSubmitting" @click="showCreateDialog = false" /><Button :label="t('promotions.create')" :loading="createSubmitting" :disabled="!createForm.title.trim() || createForm.title.trim().length > 200 || createSubmitting" @click="submitCreate" /></template></template>
    </Dialog>
  </div>
</template>
