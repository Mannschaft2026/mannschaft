<script setup lang="ts">
/**
 * 重要事項説明書（参考） ドラフト編集ページ（F09.14 Phase 2-β-5）。
 *
 * URL: /property-disclosure/[id]?organizationId=N
 *
 * - テンプレートの form_schema を取得し、DisclosureFormFieldRenderer で動的レンダリング
 * - 自動引用バナー（個人情報許諾 + 自動引用更新）
 * - PDF/Excel 出力ボタン
 * - 保存（PUT、楽観的ロック）
 * - 409 → 最新版を再取得して衝突解決
 * - status=EXPORTED は編集禁止表示（コピー機能は Phase 3）
 */
import { createLatestGuard } from '~/utils/latestRequest'
import type {
  DisclosureFormDraft,
  DisclosureFormTemplate,
} from '~/types/disclosure'

definePageMeta({ middleware: 'auth' })

const route = useRoute()
const { t } = useI18n()
const { success: showSuccess, error: showError } = useNotification()

const organizationId = computed<string>(() => {
  const raw = route.query.organizationId
  return raw ? String(Array.isArray(raw) ? raw[0] : raw) : ''
})
const draftId = computed<number>(() => Number(route.params.id))

// 管理者・副管理者と確定するまで、disclosure の API を呼ばない（CMP-261226-1810）
const { accessState, accessError, numericOrgId, loadAccess, captureAccess } = useDisclosureAccess(organizationId)
// 確定前は 0（load は allowed のときだけ API を呼び、操作の部品も allowed のときだけ出す）
const api = computed(() => useDisclosureApi(numericOrgId.value ?? 0))

const draft = ref<DisclosureFormDraft | null>(null)
const template = ref<DisclosureFormTemplate | null>(null)
const loading = ref(false)
const saving = ref(false)
const invalidDateFields = reactive(new Set<string>())

const loadGuard = createLatestGuard()

/** ドラフトを取得し、続けてその様式を取得する。 */
async function load() {
  if (accessState.value !== 'allowed' || !Number.isFinite(draftId.value)) return
  const isLatest = loadGuard.next()
  loading.value = true
  try {
    const fetched = await api.value.getDraft(draftId.value)
    if (!isLatest()) return
    invalidDateFields.clear()
    draft.value = fetched
    const fetchedTemplate = await api.value.getTemplate(fetched.templateId)
    if (isLatest()) template.value = fetchedTemplate
  } catch {
    if (isLatest()) showError(t('disclosure.errors.loadFailed'))
  } finally {
    if (isLatest()) loading.value = false
  }
}

// 権限を失った・組織や利用者が替わったら、読み込み済みの内容と応答待ちをその場で捨てる
watch(accessState, (state) => {
  loadGuard.next()
  invalidDateFields.clear()
  draft.value = null
  template.value = null
  loading.value = false
  saving.value = false
  if (state === 'allowed') void load()
}, { flush: 'sync' })

onMounted(loadAccess)

const isLocked = computed(() => draft.value?.status === 'EXPORTED')

/** form_schema フィールドの値を双方向バインド。 */
function getFieldValue(fieldId: string): unknown {
  if (!draft.value) return undefined
  return draft.value.formData?.[fieldId]
}

function setFieldValue(fieldId: string, value: unknown) {
  if (!draft.value) return
  // formData を不変更新（Vue の reactivity を確実に発火）
  draft.value = {
    ...draft.value,
    formData: { ...draft.value.formData, [fieldId]: value },
  }
}

function setDateInvalid(fieldId: string, invalid: boolean) {
  if (invalid) invalidDateFields.add(fieldId)
  else invalidDateFields.delete(fieldId)
}

async function save() {
  if (!draft.value || isLocked.value || invalidDateFields.size > 0) return
  const isCurrent = captureAccess()
  saving.value = true
  try {
    const updated = await api.value.updateDraft(draftId.value, {
      templateId: draft.value.templateId,
      title: draft.value.title,
      targetDwellingUnitId: draft.value.targetDwellingUnitId,
      formData: draft.value.formData,
      version: draft.value.version,
    })
    if (!isCurrent()) return
    draft.value = updated
    showSuccess(t('disclosure.saved'))
  } catch (err) {
    if (!isCurrent()) return
    const status = (err as { response?: { status?: number } })?.response?.status
    if (status === 409) {
      showError(t('disclosure.errors.versionConflict'))
      // 最新版を再取得
      await load()
    } else {
      showError(t('disclosure.errors.saveFailed'))
    }
  } finally {
    if (isCurrent()) saving.value = false
  }
}

function back() {
  navigateTo({
    path: '/property-disclosure',
    query: { organizationId: String(organizationId.value) },
  })
}

function onAutoFillRefreshed(refreshed: DisclosureFormDraft) {
  draft.value = refreshed
}
</script>

<template>
  <div class="space-y-4 p-4 md:p-6">
    <header class="flex flex-wrap items-center justify-between gap-3">
      <Button
        v-if="accessState !== 'denied'"
        icon="pi pi-arrow-left"
        :label="t('disclosure.back')"
        severity="secondary"
        text
        @click="back"
      />
      <div v-if="draft" class="flex flex-wrap items-center gap-2">
        <DisclosureExportButton
          :organization-id="numericOrgId ?? 0"
          :draft-id="draft.id"
          :disabled="saving"
          :capture-access="captureAccess"
          @exported="load"
        />
        <Button
          icon="pi pi-save"
          :label="t('disclosure.actions.save')"
          severity="primary"
          :loading="saving"
          :disabled="isLocked"
          data-testid="disclosure-save-btn"
          @click="save"
        />
      </div>
    </header>

    <PageLoading
      v-if="accessState === 'loading'"
      size="40px"
      data-testid="disclosure-access-loading"
    />
    <DashboardErrorState
      v-else-if="accessState === 'error'"
      :error="accessError ?? undefined"
      testid="disclosure-access-error"
      @retry="loadAccess"
    />
    <DashboardErrorState
      v-else-if="accessState === 'denied'"
      kind="forbidden"
      testid="disclosure-access-denied"
    />

    <div
      v-else-if="loading"
      class="rounded-md border border-surface-200 p-8 text-center text-sm text-surface-500 dark:border-surface-700"
    >
      {{ t('disclosure.loading') }}
    </div>

    <article v-else-if="draft && template" class="space-y-4">
      <!-- ヘッダーカード（タイトル / 様式 / ステータス） -->
      <Card>
        <template #title>
          <div class="flex flex-wrap items-center gap-2">
            <Tag :value="t(`disclosure.draftStatus.${draft.status}`)" />
            <span class="text-sm text-surface-500">
              {{ template.name }} · v{{ draft.templateVersionSnapshot }}
            </span>
          </div>
        </template>
        <template #content>
          <div>
            <label class="mb-1 block text-sm font-medium">
              {{ t('disclosure.fields.title') }}
            </label>
            <InputText
              v-model="draft.title"
              class="w-full"
              :disabled="isLocked"
              data-testid="disclosure-edit-title"
            />
          </div>
        </template>
      </Card>

      <!-- 編集禁止表示 -->
      <div
        v-if="isLocked"
        class="rounded-md border border-amber-300 bg-amber-50 p-3 text-sm text-amber-700 dark:border-amber-800 dark:bg-amber-950 dark:text-amber-200"
        data-testid="disclosure-locked-banner"
      >
        <strong class="block">{{ t('disclosure.exported.lockedTitle') }}</strong>
        <p>{{ t('disclosure.exported.lockedMessage') }}</p>
      </div>

      <!-- 自動引用バナー -->
      <DisclosureAutoFillBanner
        v-if="!isLocked"
        :organization-id="numericOrgId ?? 0"
        :draft-id="draft.id"
        :disabled="saving"
        @refreshed="onAutoFillRefreshed"
      />

      <!-- セクション別の動的フォーム -->
      <Card
        v-for="section in template.formSchema.sections"
        :key="section.id"
        :data-testid="`disclosure-section-${section.id}`"
      >
        <template #title>{{ section.title }}</template>
        <template #content>
          <div class="space-y-4">
            <DisclosureFormFieldRenderer
              v-for="field in section.fields"
              :key="field.id"
              :field="field"
              :model-value="getFieldValue(field.id)"
              :disabled="isLocked"
              @update:model-value="(v) => setFieldValue(field.id, v)"
              @date-invalid="(invalid) => setDateInvalid(field.id, invalid)"
            />
          </div>
        </template>
      </Card>
    </article>

    <div
      v-else
      class="rounded-md border border-dashed p-8 text-center text-sm text-surface-500"
    >
      {{ t('disclosure.errors.loadFailed') }}
    </div>
  </div>
</template>
