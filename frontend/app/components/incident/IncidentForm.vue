<script setup lang="ts">
import type { IncidentCategoryResponse, IncidentPriority } from '~/types/incident'
import { parseApiError } from '~/utils/apiError'

const visible = defineModel<boolean>('visible', { default: false })

const props = defineProps<{
  scopeType: string
  scopeId: string
  editId?: number
}>()

const emit = defineEmits<{
  saved: []
}>()

const { t } = useI18n()
const { reportIncident, getIncident, updateIncident, listCategories } = useIncidentApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { success: showSuccess, error: showError } = useNotification()

const title = ref('')
const description = ref('')
const categoryId = ref<number | undefined>(undefined)
const priority = ref<IncidentPriority>('MEDIUM')
const categories = ref<IncidentCategoryResponse[]>([])
const submitting = ref(false)
const isEdit = computed(() => !!props.editId)
/** 編集対象を読み込めるまでは保存させない（空の値で上書きしないため）。 */
const loaded = ref(false)

const { priorityOptions } = useIncidentLabels()

async function loadCategories() {
  try {
    const res = await listCategories(props.scopeType, await resolveScopeNumericId(props.scopeType, props.scopeId))
    categories.value = res.data.filter((c: IncidentCategoryResponse) => c.isActive)
  } catch { /* silent */ }
}

/** フォームを初期化するたびに進め、それより前に出した読込の応答を捨てる。 */
let loadSequence = 0

async function loadExisting() {
  if (!props.editId) return
  const sequence = loadSequence
  try {
    const res = await getIncident(props.editId)
    if (sequence !== loadSequence) return
    title.value = res.data.title
    description.value = res.data.description || ''
    categoryId.value = res.data.categoryId ?? undefined
    priority.value = res.data.priority
    loaded.value = true
  } catch {
    if (sequence !== loadSequence) return
    showError(t('incident.page.load_failed'))
  }
}

async function onSubmit() {
  // 閉じる途中のダイアログにもボタンは残るので、閉じ始めた後は送らない
  if (!visible.value || !title.value.trim() || submitting.value || (isEdit.value && !loaded.value)) return
  submitting.value = true
  try {
    if (isEdit.value && props.editId) {
      await updateIncident(props.editId, {
        title: title.value.trim(),
        // 空文字は「空にする」（未指定は変更なし）
        description: description.value.trim(),
        priority: priority.value,
      })
      showSuccess(t('incident.form.updated'))
    } else {
      await reportIncident({
        scopeType: props.scopeType,
        scopeId: props.scopeId,
        categoryId: categoryId.value,
        title: title.value.trim(),
        description: description.value.trim() || undefined,
        priority: priority.value,
      })
      showSuccess(t('incident.form.reported'))
    }
    visible.value = false
    resetForm()
    emit('saved')
  } catch (error) {
    if (!isEdit.value && parseApiError(error).code === 'INCIDENT_001') onCategoryUnavailable()
    else showError(isEdit.value ? t('incident.page.update_failed') : t('incident.form.report_failed'))
  } finally {
    submitting.value = false
  }
}

/** 開いている間にカテゴリが削除・無効化された。選択だけを外して候補を取り直し、入力済みの件名・本文は残す。 */
function onCategoryUnavailable() {
  showError(t('incident.form.category_unavailable'))
  categories.value = categories.value.filter((c) => c.id !== categoryId.value)
  categoryId.value = undefined
  void loadCategories()
}

function resetForm() {
  loadSequence++
  title.value = ''
  description.value = ''
  categoryId.value = undefined
  priority.value = 'MEDIUM'
  loaded.value = false
}

watch(visible, (v) => {
  if (v) {
    loadCategories()
    resetForm()
    if (props.editId) loadExisting()
  }
})
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="isEdit ? $t('incident.form.edit_title') : $t('incident.form.report_title')"
    modal
    class="w-full max-w-2xl"
  >
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('incident.form.title') }}</label>
        <InputText v-model="title" class="w-full" :placeholder="$t('incident.form.title_placeholder')" />
      </div>
      <div class="flex flex-col gap-4 sm:flex-row">
        <div class="min-w-0 flex-1">
          <label class="mb-1 block text-sm font-medium">{{ $t('incident.form.category') }}</label>
          <Select
            v-model="categoryId"
            :options="categories"
            option-label="name"
            option-value="id"
            :placeholder="$t('incident.form.uncategorized')"
            class="w-full"
            :disabled="isEdit"
          />
        </div>
        <div class="min-w-0 flex-1">
          <label class="mb-1 block text-sm font-medium">{{ $t('incident.form.priority') }}</label>
          <Select
            v-model="priority"
            :options="priorityOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
      </div>
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('incident.page.description') }}</label>
        <Textarea
          v-model="description"
          auto-resize
          rows="6"
          class="w-full"
          :placeholder="$t('incident.form.description_placeholder')"
        />
      </div>
    </div>
    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button
        :label="isEdit ? $t('button.update') : $t('incident.list.report')"
        :loading="submitting"
        :disabled="!title.trim() || (isEdit && !loaded)"
        @click="onSubmit"
      />
    </template>
  </Dialog>
</template>
