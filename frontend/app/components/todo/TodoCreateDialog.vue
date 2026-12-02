<script setup lang="ts">
const visible = defineModel<boolean>('visible', { required: true })

const todoApi = useTodoApi()
const teamStore = useTeamStore()
const orgStore = useOrganizationStore()
const notification = useNotification()
const auth = useAuthStore()
const { t } = useI18n()

// ドラフトキー: ユーザーIDが取れる場合はユーザー固有、取れない場合は汎用キー
const draftKey = computed<string>(() => {
  const uid = auth.user?.id
  return uid != null ? `todo-create-draft-${uid}` : 'todo-create-draft-anon'
})

type CreateForm = {
  title: string
  description: string
  priority: string
  startDate: Date | null
  dueDate: Date | null
  scopeType: string
  scopeId: string | null
}

const createForm = ref<CreateForm>({
  title: '',
  description: '',
  priority: 'MEDIUM',
  startDate: null,
  dueDate: null,
  scopeType: 'PERSONAL',
  scopeId: null,
})
const creating = ref(false)
const startDateValidation = useDatePickerManualValidation('yy/mm/dd')
const dueDateValidation = useDatePickerManualValidation('yy/mm/dd')
const hasInvalidDateInput = computed(() => startDateValidation.invalid.value || dueDateValidation.invalid.value)
const detailsSection = useTemplateRef<HTMLDetailsElement>('detailsSection')
let clearDraftOnHide = false
// 下書き復元フラッシュの表示フラグ
const draftRestoredFlash = ref(false)

// useFormDraft: createForm を source として監視し自動保存
const { save, clear, cancelPendingSave, restore, savedFlash } = useFormDraft<CreateForm>(
  draftKey.value,
  {
    source: createForm as unknown as import('vue').WatchSource<CreateForm>,
    canSave: () => !hasInvalidDateInput.value,
    debounceMs: 1000,
    flashMs: 1500,
    autoRestore: false, // ダイアログ open 時に手動で restore する
  },
)

const scopeOptions = computed(() => {
  const opts: Array<{ label: string; scopeType: string; scopeId: string | null }> = [
    { label: t('todo.create.scope_personal'), scopeType: 'PERSONAL', scopeId: null },
  ]
  teamStore.myTeams.forEach((t) =>
    opts.push({ label: t.nickname1 || t.name, scopeType: 'TEAM', scopeId: String(t.id) }),
  )
  orgStore.myOrganizations.forEach((o) =>
    opts.push({ label: o.nickname1 || o.name, scopeType: 'ORGANIZATION', scopeId: String(o.id) }),
  )
  return opts
})

const selectedScopeOption = computed({
  get: () =>
    scopeOptions.value.find(
      (o) => o.scopeType === createForm.value.scopeType && o.scopeId === createForm.value.scopeId,
    ) ?? scopeOptions.value[0]!,
  set: (val) => {
    createForm.value.scopeType = val.scopeType
    createForm.value.scopeId = val.scopeId
  },
})

const priorityOptions = [
  { label: t('todo.priorityValue.HIGH'), value: 'HIGH' },
  { label: t('todo.priorityValue.MEDIUM'), value: 'MEDIUM' },
  { label: t('todo.priorityValue.LOW'), value: 'LOW' },
]

function resetForm() {
  startDateValidation.reset()
  dueDateValidation.reset()
  createForm.value = {
    title: '',
    description: '',
    priority: 'MEDIUM',
    startDate: null,
    dueDate: null,
    scopeType: 'PERSONAL',
    scopeId: null,
  }
  draftRestoredFlash.value = false
}

function handleHide() {
  if (clearDraftOnHide) {
    clearDraftOnHide = false
  } else {
    save(createForm.value)
  }
  resetForm()
  // resetForm は監視対象を書き換えるため、その内部リセットだけは保存しない。
  cancelPendingSave()
}

// ダイアログが開いたとき: 下書き復元を試みる
watch(visible, (isOpen) => {
  if (!isOpen) return
  const saved = restore()
  if (saved !== null) {
    createForm.value = {
      title: saved.title ?? '',
      description: saved.description ?? '',
      priority: saved.priority ?? 'MEDIUM',
      startDate: saved.startDate ? new Date(saved.startDate) : null,
      dueDate: saved.dueDate ? new Date(saved.dueDate) : null,
      scopeType: saved.scopeType ?? 'PERSONAL',
      scopeId: saved.scopeId ?? null,
    }
    // 復元フラッシュを表示
    draftRestoredFlash.value = true
    setTimeout(() => {
      draftRestoredFlash.value = false
    }, 2000)
  }
})

const emit = defineEmits<{ created: [] }>()

async function submitCreate() {
  if (creating.value || !createForm.value.title.trim()) return
  if (hasInvalidDateInput.value) {
    if (detailsSection.value) detailsSection.value.open = true
    return
  }
  creating.value = true
  let success = false
  try {
    const body = {
      title: createForm.value.title.trim(),
      description: createForm.value.description.trim() || undefined,
      priority: createForm.value.priority,
      startDate: createForm.value.startDate
        ? toLocalDateString(createForm.value.startDate)
        : undefined,
      dueDate: createForm.value.dueDate ? toLocalDateString(createForm.value.dueDate) : undefined,
    }
    if (createForm.value.scopeType === 'PERSONAL') {
      await todoApi.createPersonalTodo(body)
    } else {
      const type =
        createForm.value.scopeType === 'TEAM' ? ('team' as const) : ('organization' as const)
      await todoApi.createTodo(type, createForm.value.scopeId!, body)
    }
    success = true
  } catch {
    notification.error(t('todo.create.create_failed'))
  } finally {
    creating.value = false
  }

  if (success) {
    clearDraftOnHide = true
    clear()
    visible.value = false
    notification.success(t('todo.create.create_success'))
    await nextTick()
    emit('created')
  }
}
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="t('todo.create.dialog_title')"
    modal
    class="w-full max-w-lg"
    @hide="handleHide"
  >
    <div class="space-y-4">
      <!-- 下書き復元フラッシュ -->
      <p v-if="draftRestoredFlash" class="text-xs text-emerald-500">
        {{ t('todo.create.draft_restored') }}
      </p>

      <!-- タイトル（必須・常時表示） -->
      <div>
        <label class="mb-1 block text-sm font-medium">
          {{ t('todo.create.title_label') }} <span class="text-red-500">*</span>
        </label>
        <InputText
          v-model="createForm.title"
          data-testid="todo-create-title"
          class="w-full"
          :placeholder="t('todo.create.title_placeholder')"
          autofocus
          @keydown.enter="submitCreate"
        />
      </div>

      <!-- 下書き自動保存フラッシュ -->
      <p v-if="savedFlash" class="text-xs text-emerald-500">
        {{ t('action_memo.input.draft_saved') }}
      </p>

      <!-- 詳細セクション（折りたたみ） -->
      <details ref="detailsSection" class="group">
        <summary
          class="flex cursor-pointer select-none list-none items-center gap-1 text-sm text-surface-500 hover:text-surface-700 dark:hover:text-surface-300"
        >
          <!-- 展開/折りたたみアイコン -->
          <i class="pi pi-chevron-right text-xs transition-transform group-open:rotate-90" />
          {{ t('todo.create.details_toggle') }}
        </summary>

        <div class="mt-3 space-y-4">
          <!-- 説明 -->
          <div>
            <label class="mb-1 block text-sm font-medium">
              {{ t('todo.create.description_label') }}
            </label>
            <Textarea
              v-model="createForm.description"
              class="w-full"
              rows="2"
              :placeholder="t('todo.create.description_placeholder')"
              auto-resize
            />
          </div>

          <!-- 共有先・優先度 -->
          <div class="grid grid-cols-2 gap-3">
            <div>
              <label class="mb-1 block text-sm font-medium">
                {{ t('todo.create.scope_label') }}
              </label>
              <Select
                v-model="selectedScopeOption"
                :options="scopeOptions"
                option-label="label"
                class="w-full"
              />
            </div>
            <div>
              <label class="mb-1 block text-sm font-medium">
                {{ t('todo.create.priority_label') }}
              </label>
              <Select
                v-model="createForm.priority"
                :options="priorityOptions"
                option-label="label"
                option-value="value"
                class="w-full"
              />
            </div>
          </div>

          <!-- 開始日・期限 -->
          <div class="grid grid-cols-2 gap-3">
            <div>
              <label class="mb-1 block text-sm font-medium">
                {{ t('todo.create.start_date_label') }}
              </label>
              <DatePicker
                v-model="createForm.startDate"
                class="w-full"
                date-format="yy/mm/dd"
                show-icon
                :invalid="startDateValidation.invalid.value"
                v-on="startDateValidation.listeners"
              />
              <small v-if="startDateValidation.invalid.value" class="mt-1 block text-sm text-red-600" role="alert">
                {{ t('common.dateInputInvalid') }}
              </small>
            </div>
            <div>
              <label class="mb-1 block text-sm font-medium">
                {{ t('todo.create.due_date_label') }}
              </label>
              <DatePicker
                v-model="createForm.dueDate"
                class="w-full"
                date-format="yy/mm/dd"
                show-icon
                :invalid="dueDateValidation.invalid.value"
                v-on="dueDateValidation.listeners"
              />
              <small v-if="dueDateValidation.invalid.value" class="mt-1 block text-sm text-red-600" role="alert">
                {{ t('common.dateInputInvalid') }}
              </small>
            </div>
          </div>
        </div>
      </details>
    </div>

    <template #footer>
      <Button
        :label="t('todo.create.cancel_button')"
        text
        severity="secondary"
        @click="visible = false"
      />
      <Button
        :label="t('todo.create.submit_button')"
        icon="pi pi-check"
        :loading="creating"
        :disabled="!createForm.title.trim()"
        @click="submitCreate"
      />
    </template>
  </Dialog>
</template>
