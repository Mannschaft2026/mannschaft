<script setup lang="ts">
import type { KbPageResponse, KbPageSummaryResponse, KbAccessLevel } from '~/types/knowledgeBase'
import type { KbScopeType } from '~/composables/useKnowledgeBaseApi'
import { buildKbTree, flattenKbTree } from '~/utils/kbTree'
import { getLoadErrorHttpStatus } from '~/utils/loadError'

const visible = defineModel<boolean>('visible', { default: false })

const props = defineProps<{
  scopeType: KbScopeType
  scopeId: string
  editPage?: KbPageResponse | null
}>()

const emit = defineEmits<{
  saved: []
  /** 版の不一致。開いているページを読み直してほしい（入力を残すためダイアログは閉じない）。 */
  stale: []
}>()

const { getPages, createPage, updatePage, movePage } = useKnowledgeBaseApi(props.scopeType)
const { t } = useI18n()
const { success: showSuccess, error: showError } = useNotification()

const title = ref('')
const body = ref('')
const icon = ref('')
const accessLevel = ref<KbAccessLevel>('ALL_MEMBERS')
const parentId = ref<number | null>(null)
const candidates = ref<KbPageSummaryResponse[]>([])
const submitting = ref(false)

const isEditing = computed(() => !!props.editPage)
const dialogTitle = computed(() => isEditing.value ? t('kb.form.edit_title') : t('kb.common.new_page'))

const accessLevelOptions = computed(() => [
  { label: t('kb.common.access_all_members'), value: 'ALL_MEMBERS' },
  { label: t('kb.common.access_admin_only'), value: 'ADMIN_ONLY' },
  { label: t('kb.common.access_custom'), value: 'CUSTOM' },
])

const parentOptions = computed(() => {
  const editing = props.editPage
  // 編集中のページ自身と子孫は親にできない
  const selectable = editing
    ? candidates.value.filter(p => p.id !== editing.id && !p.path.startsWith(`${editing.path}/`))
    : candidates.value
  const options: { label: string, value: number | null }[] = [{ label: t('kb.form.no_parent'), value: null }]
  for (const { page, level } of flattenKbTree(buildKbTree(selectable))) {
    const indent = '\u00A0\u00A0'.repeat(level)
    options.push({
      label: `${indent}${[page.icon, page.title].filter(Boolean).join(' ')}`,
      value: page.id,
    })
  }
  return options
})

let latestCandidatesRequest = 0

async function loadCandidates() {
  const request = ++latestCandidatesRequest
  candidates.value = []
  try {
    const res = await getPages(props.scopeId)
    if (request === latestCandidatesRequest) candidates.value = res.data
  } catch {
    if (request === latestCandidatesRequest) showError(t('kb.common.load_failed'))
  }
}

function resetForm() {
  title.value = ''
  body.value = ''
  icon.value = ''
  accessLevel.value = 'ALL_MEMBERS'
  parentId.value = null
}

function populateFromEditPage() {
  if (props.editPage) {
    title.value = props.editPage.title
    body.value = props.editPage.body || ''
    icon.value = props.editPage.icon || ''
    accessLevel.value = props.editPage.accessLevel
    parentId.value = props.editPage.parentId ?? null
  }
}

function close() {
  visible.value = false
  resetForm()
  emit('saved')
}

async function update(target: KbPageResponse) {
  const newParentId = parentId.value
  try {
    // 本文とアイコンは空文字も送る（省略すると元の値が残る）
    await updatePage(props.scopeId, target.id, {
      title: title.value.trim(),
      body: body.value,
      icon: icon.value,
      accessLevel: accessLevel.value,
      version: target.version,
    })
  } catch (e) {
    if (getLoadErrorHttpStatus(e) === 409) {
      showError(t('kb.form.version_conflict'))
      emit('stale')
    } else {
      showError(t('kb.form.update_failed'))
    }
    return
  }
  if (newParentId !== (target.parentId ?? null)) {
    try {
      await movePage(props.scopeId, target.id, { newParentId })
    } catch {
      // 内容は保存済み。成功扱いにはせず、閉じて最新を読み直させる
      showError(t('kb.form.move_failed'))
      close()
      return
    }
  }
  showSuccess(t('kb.form.updated'))
  close()
}

async function create() {
  try {
    await createPage(props.scopeId, {
      title: title.value.trim(),
      body: body.value || undefined,
      icon: icon.value || undefined,
      accessLevel: accessLevel.value,
      parentId: parentId.value ?? undefined,
    })
  } catch {
    showError(t('kb.form.create_failed'))
    return
  }
  showSuccess(t('kb.form.created'))
  close()
}

async function onSubmit() {
  if (!title.value.trim() || submitting.value) return
  submitting.value = true
  try {
    if (props.editPage) await update(props.editPage)
    else await create()
  } finally {
    submitting.value = false
  }
}

watch(visible, (v) => {
  if (v) {
    if (props.editPage) {
      populateFromEditPage()
    } else {
      resetForm()
    }
    void loadCandidates()
  }
})
</script>

<template>
  <Dialog v-model:visible="visible" :header="dialogTitle" modal class="w-full max-w-2xl">
    <div class="flex flex-col gap-4">
      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('kb.form.title') }} <span class="text-red-500">*</span></label>
        <InputText v-model="title" class="w-full" :placeholder="$t('kb.form.title_placeholder')" />
      </div>

      <div class="flex gap-4">
        <div class="w-24">
          <label class="mb-1 block text-sm font-medium">{{ $t('kb.form.icon') }}</label>
          <InputText v-model="icon" class="w-full" placeholder="📄" />
        </div>
        <div class="flex-1">
          <label class="mb-1 block text-sm font-medium">{{ $t('kb.form.access_level') }}</label>
          <Select
            v-model="accessLevel"
            :options="accessLevelOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
          <Message v-if="accessLevel === 'CUSTOM'" severity="info" class="mt-2">
            {{ $t('kb.form.custom_notice') }}
          </Message>
        </div>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('kb.form.parent') }}</label>
        <Select
          v-model="parentId"
          :options="parentOptions"
          option-label="label"
          option-value="value"
          :placeholder="$t('kb.form.no_parent')"
          class="w-full"
          overlay-class="w-min max-w-[calc(100vw-2rem)]"
        >
          <template #option="{ option }">
            <span class="min-w-0 whitespace-normal [overflow-wrap:anywhere]">{{ option.label }}</span>
          </template>
        </Select>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ $t('kb.form.body') }}</label>
        <Textarea v-model="body" auto-resize rows="12" class="w-full" :placeholder="$t('kb.form.body_placeholder')" />
      </div>
    </div>

    <template #footer>
      <Button :label="$t('button.cancel')" text @click="visible = false" />
      <Button
        :label="isEditing ? $t('button.update') : $t('button.create')"
        :loading="submitting"
        :disabled="!title.trim()"
        @click="onSubmit"
      />
    </template>
  </Dialog>
</template>
