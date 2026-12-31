<script setup lang="ts">
import { canAccessScopeTodos } from '~/utils/todoScopeAccess'

const visible = defineModel<boolean>('visible', { required: true })

const todoApi = useTodoApi()
const teamStore = useTeamStore()
const orgStore = useOrganizationStore()
const notification = useNotification()
const { showUndoToast } = useUndoToast()
const router = useRouter()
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

interface ScopeOption {
  label: string
  scopeType: string
  /** 選んだ作成先の番号（下書きにも残る）。個人は null */
  scopeId: string | null
  /** API の URL に使う。番号ではチームの API が 404 になる */
  slug: string
}

// 作成先（個人 + TODO を作れる所属チーム・所属組織）
const scopeOptions = computed<ScopeOption[]>(() => [
  { label: t('todo.create.scope_personal'), scopeType: 'PERSONAL', scopeId: null, slug: '' },
  ...teamStore.myTeams.filter((team) => canAccessScopeTodos(team.role)).map((team) => ({
    label: team.nickname1 || team.name,
    scopeType: 'TEAM',
    scopeId: String(team.id),
    slug: team.slug,
  })),
  ...orgStore.myOrganizations.filter((org) => canAccessScopeTodos(org.role)).map((org) => ({
    label: org.nickname1 || org.name,
    scopeType: 'ORGANIZATION',
    scopeId: String(org.id),
    slug: org.slug,
  })),
])

/** 選んでいる作成先。復元した下書きの作成先が選択肢に無ければ null（個人に見せかけず、選び直してもらう） */
const selectedScopeOption = computed<ScopeOption | null>({
  get: () =>
    scopeOptions.value.find(
      (o) => o.scopeType === createForm.value.scopeType && o.scopeId === createForm.value.scopeId,
    ) ?? null,
  set: (val) => {
    if (!val) return
    createForm.value.scopeType = val.scopeType
    createForm.value.scopeId = val.scopeId
  },
})
/** 作成先を選び直す必要があるか。所属の一覧を取得している間は、まだ判断しない */
const needsScopeReselect = computed(
  () => selectedScopeOption.value === null && !teamStore.loading && !orgStore.loading,
)
// 作成先の欄は折りたたみの中にあるので、選び直しが要るときは開く
watch([needsScopeReselect, detailsSection], ([needed, section]) => {
  if (needed && section) section.open = true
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
  const scope = selectedScopeOption.value
  if (creating.value || !createForm.value.title.trim() || !scope) return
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
    if (scope.scopeType === 'PERSONAL') {
      await todoApi.createPersonalTodo(body)
    } else {
      await todoApi.createTodo(scope.scopeType === 'TEAM' ? 'team' : 'organization', scope.slug, body)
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
    if (scope.scopeType === 'PERSONAL') {
      notification.success(t('todo.create.create_success'))
    } else {
      // 担当者なしで作るのでマイTODO には出ない。作成先と、そこへの行き方を伝える
      showUndoToast({
        severity: 'success',
        summary: t('todo.create.create_success_in', { name: scope.label }),
        undoLabel: t('todo.create.open_scope_list'),
        undoIcon: 'pi pi-arrow-right',
        onUndo: async () => {
          await router.push(`/${scope.scopeType === 'TEAM' ? 'teams' : 'organizations'}/${scope.slug}/todos`)
        },
      })
    }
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
                data-testid="todo-create-scope"
                :invalid="needsScopeReselect"
              />
              <small
                v-if="needsScopeReselect"
                class="mt-1 block text-sm text-red-600"
                role="alert"
                data-testid="todo-create-scope-reselect"
              >
                {{ t('todo.create.scope_reselect') }}
              </small>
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
        :disabled="!createForm.title.trim() || !selectedScopeOption"
        @click="submitCreate"
      />
    </template>
  </Dialog>
</template>
