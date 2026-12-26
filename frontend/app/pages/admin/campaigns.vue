<script setup lang="ts">
import type { CampaignDraft, CampaignUsage, DiscountCampaignResponse } from '~/types/campaign'

definePageMeta({ middleware: ['auth', 'system-admin'] })
const { t, locale } = useI18n()
const percentFormat = computed(() => new Intl.NumberFormat(locale.value, {
  style: 'percent',
  maximumFractionDigits: 2,
}))
const dateTimeFormat = computed(() => new Intl.DateTimeFormat(locale.value, {
  dateStyle: 'short',
  timeStyle: 'short',
  timeZone: 'Asia/Tokyo',
}))
const api = useCampaignApi()
const { success, error: showError } = useNotification()
const campaigns = ref<DiscountCampaignResponse[]>([])
const cursor = ref<string | null>(null)
const loading = ref(false)
const failed = ref(false)
const visible = ref(false)
const submitting = ref(false)
type Pending = { kind: 'create'; key: string; body: CampaignDraft } | { kind: 'update'; id: string; body: CampaignDraft & { expectedVersion: number } }
const pending = ref<Pending | null>(null)
const saveUnknown = computed(() => pending.value !== null)
const refreshed = ref<DiscountCampaignResponse | null>(null)
const selected = ref<DiscountCampaignResponse | null>(null)
const conditions = ref<DiscountCampaignResponse | null>(null)
const lifecycle = ref<{ kind: 'publish' | 'stop'; id: string; version: number; key: string } | null>(null)
const publication = ref<{ code: string | null; maskedCode: string } | null>(null)
const usageCampaign = ref<string | null>(null)
const usageRows = ref<CampaignUsage[]>([])
const usageCursor = ref<string | null>(null)
const usageFailed = ref(false)
const usageLoading = ref(false)
async function runLifecycle() {
  if (!lifecycle.value || submitting.value) return
  const op = lifecycle.value
  submitting.value = true
  try {
    if (op.kind === 'publish') {
      const result = await api.publish(op.id, op.version, op.key)
      publication.value = result.data
    } else await api.stop(op.id, op.version, op.key)
    lifecycle.value = null
    await load()
  } catch { showError(t('campaigns.lifecycleFailed')) }
  finally { submitting.value = false }
}
async function refreshLifecycle() {
  if (!lifecycle.value || submitting.value) return
  const op = lifecycle.value
  submitting.value = true
  try {
    const result = await api.getCampaign(op.id)
    refreshed.value = result.data
    if (op.kind === 'publish' && result.data.status === 'PUBLISHED') publication.value = { code: null, maskedCode: '—' }
    lifecycle.value = null
    await load()
  } catch { showError(t('campaigns.loadFailed')) }
  finally { submitting.value = false }
}
function startLifecycle(kind: 'publish' | 'stop', item: DiscountCampaignResponse) {
  if (lifecycle.value || pending.value || submitting.value) return
  if (!window.confirm(t(kind === 'publish' ? 'campaigns.publishConfirm' : 'campaigns.stopConfirm'))) return
  lifecycle.value = { kind, id: item.id, version: item.version, key: crypto.randomUUID() }
  void runLifecycle()
}
async function loadUsages(id: string, next?: string) {
  if (usageLoading.value) return
  if (!next) { usageCampaign.value = id; usageRows.value = []; usageCursor.value = null }
  usageLoading.value = true; usageFailed.value = false
  try {
    const result = await api.usages(id, next)
    usageRows.value = next ? [...usageRows.value, ...result.data] : result.data
    usageCursor.value = result.meta.hasNext ? result.meta.nextCursor : null
  } catch { usageFailed.value = true }
  finally { usageLoading.value = false }
}
const form = ref({ name: '', products: [{ productKind: 'PLAN' as 'PLAN' | 'ADDON', productKey: '' }], scopeKinds: ['ORG'] as ('USER' | 'TEAM' | 'ORG')[], startsAt: '', endsAt: '', discountBps: 1000, duration: 'FIRST_INVOICE' as 'FIRST_INVOICE' | 'MONTHS', months: 1, usageLimit: '' })

// 入力は JST の暦時刻。表示環境のタイムゾーンに依存せず UTC に変換する。
function asUtc(value: string): string { return new Date(`${value}:00+09:00`).toISOString() }
function asJst(value: string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  return new Date(date.getTime() + 9 * 60 * 60 * 1000).toISOString().slice(0, 16)
}
async function load(next?: string) {
  if (loading.value) return
  loading.value = true
  failed.value = false
  try {
    const result = await api.getCampaigns(next)
    campaigns.value = next ? [...campaigns.value, ...result.data] : result.data
    cursor.value = result.meta.hasNext ? result.meta.nextCursor : null
  } catch {
    failed.value = true
    if (!next) campaigns.value = []
  } finally { loading.value = false }
}
function open(item?: DiscountCampaignResponse) {
  selected.value = item ?? null
  form.value = item ? {
    name: item.name, products: item.products.map(product => ({ ...product })), scopeKinds: [...item.scopeKinds], startsAt: asJst(item.startsAt), endsAt: asJst(item.endsAt),
    discountBps: item.discountBps, duration: item.duration, months: item.months ?? 1, usageLimit: item.usageLimit?.toString() ?? '',
  } : { name: '', products: [{ productKind: 'PLAN', productKey: '' }], scopeKinds: ['ORG'], startsAt: '', endsAt: '', discountBps: 1000, duration: 'FIRST_INVOICE', months: 1, usageLimit: '' }
  visible.value = true
}
async function submit() {
  if (submitting.value || saveUnknown.value) return
  const f = form.value
  const limit = f.usageLimit ? Number(f.usageLimit) : null
  if (!f.name.trim() || (!f.products.length || f.products.some(p => !p.productKey.trim()) || !f.scopeKinds.length) || !f.startsAt || !f.endsAt || !Number.isInteger(f.discountBps) || f.discountBps < 1 || f.discountBps > 10000 || (f.duration === 'MONTHS' && (!Number.isInteger(f.months) || f.months < 1)) || (limit !== null && (!Number.isSafeInteger(limit) || limit < 1))) { showError(t('campaigns.invalid')); return }
  let startsAt: string
  let endsAt: string
  try {
    startsAt = selected.value && f.startsAt === asJst(selected.value.startsAt) ? selected.value.startsAt : asUtc(f.startsAt)
    endsAt = selected.value && f.endsAt === asJst(selected.value.endsAt) ? selected.value.endsAt : asUtc(f.endsAt)
  } catch { showError(t('campaigns.invalid')); return }
  if (new Date(startsAt).getTime() >= new Date(endsAt).getTime()) { showError(t('campaigns.invalid')); return }
  const body: CampaignDraft = { name: f.name.trim(), products: f.products.map(p => ({ productKind: p.productKind, productKey: p.productKey.trim() })), scopeKinds: [...f.scopeKinds], startsAt, endsAt, discountBps: f.discountBps, duration: f.duration, months: f.duration === 'MONTHS' ? f.months : null, usageLimit: limit }
  pending.value = selected.value
    ? { kind: 'update', id: selected.value.id, body: { ...body, expectedVersion: selected.value.version } }
    : { kind: 'create', key: crypto.randomUUID(), body }
  await retryPending()
}
async function retryPending() {
  if (submitting.value || !pending.value) return
  const operation = pending.value
  submitting.value = true
  try {
    const result = operation.kind === 'create'
      ? await api.createCampaign(operation.body, operation.key)
      : await api.updateCampaign(operation.id, operation.body)
    pending.value = null
    refreshed.value = result.data
    visible.value = false
    success(t('campaigns.saved'))
    await load()
  } catch {
    visible.value = false
    showError(t('campaigns.saveFailed'))
  } finally { submitting.value = false }
}
async function refreshPendingUpdate() {
  if (submitting.value || pending.value?.kind !== 'update') return
  const operation = pending.value
  submitting.value = true
  try {
    const result = await api.getCampaign(operation.id)
    refreshed.value = result.data
    pending.value = null
    visible.value = false
    await load()
  } catch { showError(t('campaigns.loadFailed')) }
  finally { submitting.value = false }
}
onMounted(() => load())
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <PageHeader :title="t('campaigns.title')" />
    <p class="mb-4">{{ t('campaigns.lifecycleNotice') }}</p>
    <div v-if="lifecycle" role="alert">{{ t('campaigns.lifecycleFailed') }} <Button :label="t('campaigns.retrySame')" :disabled="submitting" @click="runLifecycle" /><Button :label="t('campaigns.refreshExact')" :disabled="submitting" @click="refreshLifecycle" /></div>
    <div v-if="publication" role="status"><p>{{ t('campaigns.codeOnce') }}</p><code>{{ publication.code ?? publication.maskedCode }}</code><p v-if="!publication.code">{{ t('campaigns.codeUnavailable') }}</p><Button :label="t('campaigns.close')" @click="publication = null" /></div>
    <div v-if="saveUnknown" role="alert">{{ t('campaigns.retryHelp') }}
      <Button :label="t('campaigns.retrySame')" :disabled="submitting" @click="retryPending" />
      <Button v-if="pending?.kind === 'update'" :label="t('campaigns.refreshExact')" :disabled="submitting" @click="refreshPendingUpdate" />
    </div>
    <p v-if="refreshed" role="status">{{ t('campaigns.latest') }}: {{ refreshed.name }} · {{ refreshed.id }} · v{{ refreshed.version }} · {{ refreshed.status }}</p>
    <Button :label="t('campaigns.create')" :disabled="saveUnknown || !!lifecycle" @click="open()" />
    <PageLoading v-if="loading" />
    <div v-else-if="failed" role="alert">{{ t('campaigns.loadFailed') }} <Button :label="t('campaigns.retry')" @click="load()" /></div>
    <DataTable v-else :value="campaigns" data-key="id">
      <template #empty>{{ t('campaigns.empty') }}</template>
      <Column field="name" :header="t('campaigns.name')" />
      <Column field="status" :header="t('campaigns.status')">
        <template #body="{ data }">{{ t(`campaigns.campaignStatus.${data.status}`) }}</template>
      </Column>
      <Column field="discountBps" :header="t('campaigns.bps')">
        <template #body="{ data }">{{ data.discountBps }} ({{ percentFormat.format(data.discountBps / 10000) }})</template>
      </Column>
      <Column :header="t('campaigns.actions')"><template #body="{ data }">
        <Button :label="t('campaigns.viewConditions')" outlined @click="conditions = data" />
        <Button v-if="data.status === 'DRAFT'" :label="t('campaigns.edit')" :disabled="saveUnknown || !!lifecycle" @click="open(data)" />
        <Button v-if="data.status === 'DRAFT'" :label="t('campaigns.publish')" :disabled="saveUnknown || !!lifecycle" @click="startLifecycle('publish', data)" />
        <Button v-if="data.status === 'PUBLISHED'" :label="t('campaigns.stop')" :disabled="saveUnknown || !!lifecycle" @click="startLifecycle('stop', data)" />
        <Button :label="t('campaigns.usages')" @click="loadUsages(data.id)" />
      </template></Column>
    </DataTable>
    <Button v-if="cursor && !failed" :label="t('campaigns.more')" :disabled="loading" @click="load(cursor)" />
    <section v-if="usageCampaign" class="mt-4">
      <h2>{{ t('campaigns.usages') }}: {{ usageCampaign }}</h2>
      <div v-if="usageFailed" role="alert">{{ t('campaigns.loadFailed') }} <Button :label="t('campaigns.retry')" @click="loadUsages(usageCampaign)" /></div>
      <DataTable v-else :value="usageRows" data-key="id"><template #empty>{{ t('campaigns.emptyUsages') }}</template><Column field="scopeKind" :header="t('campaigns.scope')" /><Column field="scopeId" :header="t('campaigns.scopeId')" /><Column field="productKey" :header="t('campaigns.productKey')" /><Column field="status" :header="t('campaigns.status')" /><Column field="expectedAmount" :header="t('campaigns.amount')" /><Column field="currency" :header="t('campaigns.currency')" /><Column field="createdAt" :header="t('campaigns.createdAt')" /></DataTable>
      <Button v-if="usageCursor && !usageFailed" :label="t('campaigns.more')" :disabled="usageLoading" @click="loadUsages(usageCampaign, usageCursor)" />
    </section>
    <Dialog
      :visible="conditions !== null"
      :header="t('campaigns.viewConditions')"
      modal
      :draggable="false"
      :style="{ width: 'min(560px, 95vw)' }"
      @update:visible="conditions = $event ? conditions : null"
    >
      <dl v-if="conditions" class="grid grid-cols-[auto_1fr] gap-x-4 gap-y-2">
        <dt>{{ t('campaigns.name') }}</dt>
        <dd>{{ conditions.name }}</dd>
        <dt>{{ t('campaigns.productKey') }}</dt>
        <dd>
          <ul>
            <li v-for="product in conditions.products" :key="`${product.productKind}:${product.productKey}`">
              {{ product.productKind }} / {{ product.productKey }}
            </li>
          </ul>
        </dd>
        <dt>{{ t('campaigns.scope') }}</dt>
        <dd>{{ conditions.scopeKinds.join(', ') }}</dd>
        <dt>{{ t('campaigns.startsAt') }}</dt>
        <dd>{{ dateTimeFormat.format(new Date(conditions.startsAt)) }}</dd>
        <dt>{{ t('campaigns.endsAt') }}</dt>
        <dd>{{ dateTimeFormat.format(new Date(conditions.endsAt)) }}</dd>
        <dt>{{ t('campaigns.bps') }}</dt>
        <dd>{{ conditions.discountBps }} ({{ percentFormat.format(conditions.discountBps / 10000) }})</dd>
        <dt>{{ t('campaigns.duration') }}</dt>
        <dd>{{ conditions.duration === 'FIRST_INVOICE' ? t('campaigns.firstInvoice') : `${t('campaigns.months')}: ${conditions.months}` }}</dd>
      </dl>
    </Dialog>
    <Dialog v-model:visible="visible" :header="t('campaigns.draft')" modal :draggable="false" :style="{ width: 'min(560px, 95vw)' }">
      <div class="flex flex-col gap-3">
        <label>{{ t('campaigns.name') }} <InputText v-model="form.name" class="w-full" /></label>
        <div v-for="(product, index) in form.products" :key="index" class="flex flex-wrap gap-2">
          <label>{{ t('campaigns.productKind') }} <select v-model="product.productKind"><option value="PLAN">PLAN</option><option value="ADDON">ADDON</option></select></label>
          <label>{{ t('campaigns.productKey') }} <InputText v-model="product.productKey" /></label>
          <Button :label="t('campaigns.remove')" :disabled="form.products.length === 1" @click="form.products.splice(index, 1)" />
        </div>
        <Button :label="t('campaigns.addProduct')" @click="form.products.push({ productKind: 'PLAN', productKey: '' })" />
        <fieldset><legend>{{ t('campaigns.scope') }}</legend><label v-for="kind in (['USER', 'TEAM', 'ORG'] as const)" :key="kind" class="mr-3"><input v-model="form.scopeKinds" type="checkbox" :value="kind"> {{ kind }}</label></fieldset>
        <label>{{ t('campaigns.startsAt') }} <InputText v-model="form.startsAt" type="datetime-local" /></label>
        <label>{{ t('campaigns.endsAt') }} <InputText v-model="form.endsAt" type="datetime-local" /></label>
        <label>{{ t('campaigns.bps') }} <input v-model.number="form.discountBps" type="number" min="1" max="10000"></label>
        <label>{{ t('campaigns.duration') }} <select v-model="form.duration"><option value="FIRST_INVOICE">{{ t('campaigns.firstInvoice') }}</option><option value="MONTHS">{{ t('campaigns.months') }}</option></select></label>
        <label v-if="form.duration === 'MONTHS'">{{ t('campaigns.months') }} <input v-model.number="form.months" type="number" min="1"></label>
        <label>{{ t('campaigns.limit') }} <input v-model="form.usageLimit" type="number" min="1"></label>
      </div>
      <template #footer><Button :label="t('campaigns.cancel')" :disabled="submitting" @click="visible = false" /><Button :label="t('campaigns.save')" :loading="submitting" :disabled="submitting" @click="submit" /></template>
    </Dialog>
  </div>
</template>
