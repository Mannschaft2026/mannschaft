<script setup lang="ts">
import type { ShiftPreference, ShiftRequestResponse } from '~/types/shift'
import type { ShiftRequestMatrixColumn } from '~/utils/shiftRequestMatrix'
import { isAdminInputRequest } from '~/utils/shiftRequestMatrix'
import ShiftPreferenceRadioCard from './ShiftPreferenceRadioCard.vue'

/**
 * シフト管理者がメンバーの希望を入力・変更・削除するダイアログ（CMP-261204-2259）。
 *
 * - 希望が無いセル: `POST /shifts/requests/admin-input` で新規入力する
 * - 希望があるセル: `PATCH` / `DELETE /shifts/requests/{id}` を管理者として呼ぶ（BE が「管理者入力」として扱う）
 *
 * 状態ガード（受付中・調整中だけ）と権限は BE が正本。画面は開く前に絞るだけ。
 */
const props = defineProps<{
  visible: boolean
  scheduleId: number
  userId: number | null
  memberName: string
  column: ShiftRequestMatrixColumn | null
  columnLabel: string
  request: ShiftRequestResponse | null
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  changed: []
}>()

const { t } = useI18n()
const { submitAdminInput, updateRequest, deleteRequest } = useShiftRequestApi()
const { handleApiError } = useErrorHandler()
const notification = useNotification()
const { formatDateTime } = useDatetime()

const NOTE_MAX = 200
const preference = ref<ShiftPreference>('AVAILABLE')
const note = ref('')
const saving = ref(false)
// 削除確認はダイアログ内のインライン表示（モーダル on モーダルを避ける）
const confirmingDelete = ref(false)

watch(
  () => [props.visible, props.request] as const,
  ([visible]) => {
    confirmingDelete.value = false
    if (!visible) return
    preference.value = props.request?.preference ?? 'AVAILABLE'
    note.value = props.request?.note ?? ''
  },
  { immediate: true },
)

const isEdit = computed(() => props.request !== null)
const header = computed(() => t(isEdit.value
  ? 'shift.requests.editDialog.titleEdit'
  : 'shift.requests.editDialog.titleCreate'))
const lastAdminInputAt = computed(() => (isAdminInputRequest(props.request) && props.request?.adminInputAt
  ? formatDateTime(props.request.adminInputAt)
  : null))
const noteTooLong = computed(() => note.value.length > NOTE_MAX)

function close() {
  emit('update:visible', false)
}

async function save() {
  if (saving.value || !props.column || props.userId === null || noteTooLong.value) return
  saving.value = true
  try {
    const trimmed = note.value.trim()
    if (props.request) {
      await updateRequest(props.request.id, { preference: preference.value, note: trimmed || undefined })
    } else {
      await submitAdminInput({
        scheduleId: props.scheduleId,
        userId: props.userId,
        slotId: props.column.kind === 'slot' ? props.column.slotId : undefined,
        slotDate: props.column.slotDate,
        preference: preference.value,
        note: trimmed || undefined,
      })
    }
    notification.success(t('shift.requests.editDialog.saved'))
    emit('changed')
    close()
  } catch (error) {
    handleApiError(error)
  } finally {
    saving.value = false
  }
}

function askDelete() {
  if (!props.request || saving.value) return
  confirmingDelete.value = true
}

async function executeDelete() {
  const target = props.request
  if (!target || saving.value) return
  saving.value = true
  try {
    await deleteRequest(target.id)
    notification.success(t('shift.requests.editDialog.deleted'))
    emit('changed')
    close()
  } catch (error) {
    handleApiError(error)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Dialog
    :visible="visible"
    :header="header"
    :style="{ width: '460px' }"
    :breakpoints="{ '575px': '95vw' }"
    modal
    data-testid="shift-admin-request-dialog"
    @update:visible="close"
  >
    <div
      v-if="confirmingDelete"
      class="flex flex-col gap-2"
      role="alert"
      data-testid="shift-admin-request-delete-confirm"
    >
      <p class="text-sm font-medium">{{ t('shift.requests.editDialog.deleteConfirmTitle') }}</p>
      <p class="text-sm text-surface-600 dark:text-surface-300">
        {{ t('shift.requests.editDialog.deleteConfirmMessage', { member: memberName, column: columnLabel }) }}
      </p>
    </div>
    <div v-else class="flex flex-col gap-4">
      <dl class="grid grid-cols-[auto_1fr] gap-x-3 gap-y-1 text-sm">
        <dt class="text-surface-500">{{ t('shift.requests.editDialog.member') }}</dt>
        <dd class="font-medium" data-testid="shift-admin-request-member">{{ memberName }}</dd>
        <dt class="text-surface-500">{{ t('shift.requests.editDialog.column') }}</dt>
        <dd class="font-medium" data-testid="shift-admin-request-column">{{ columnLabel }}</dd>
      </dl>
      <p
        v-if="lastAdminInputAt"
        class="inline-flex items-center gap-1 text-xs text-surface-500"
        data-testid="shift-admin-request-last-admin-input"
      >
        <i class="pi pi-user-edit text-xs" />
        {{ t('shift.requests.editDialog.lastAdminInput', { at: lastAdminInputAt }) }}
      </p>
      <div>
        <span class="mb-2 block text-sm font-medium">{{ t('shift.field.preference') }}</span>
        <ShiftPreferenceRadioCard v-model="preference" />
      </div>
      <div>
        <label for="shift-admin-request-note" class="mb-1 block text-sm font-medium">
          {{ t('shift.requests.editDialog.note') }}
        </label>
        <InputText
          id="shift-admin-request-note"
          v-model="note"
          class="min-h-11 w-full text-base"
          :placeholder="t('shift.requests.editDialog.notePlaceholder')"
          :invalid="noteTooLong"
          data-testid="shift-admin-request-note"
        />
      </div>
    </div>
    <template #footer>
      <div v-if="confirmingDelete" class="flex w-full flex-wrap items-center justify-end gap-2">
        <Button
          :label="t('shift.requests.editDialog.deleteBack')"
          text
          class="min-h-11"
          :disabled="saving"
          data-testid="shift-admin-request-delete-back"
          @click="confirmingDelete = false"
        />
        <Button
          :label="t('shift.requests.editDialog.delete')"
          icon="pi pi-trash"
          severity="danger"
          class="min-h-11"
          :loading="saving"
          data-testid="shift-admin-request-delete-accept"
          @click="executeDelete"
        />
      </div>
      <div v-else class="flex w-full flex-wrap items-center justify-between gap-2">
        <Button
          v-if="isEdit"
          :label="t('shift.requests.editDialog.delete')"
          icon="pi pi-trash"
          severity="danger"
          text
          class="min-h-11"
          :disabled="saving"
          data-testid="shift-admin-request-delete"
          @click="askDelete"
        />
        <span v-else />
        <div class="flex gap-2">
          <Button
            :label="t('shift.requests.editDialog.cancel')"
            text
            class="min-h-11"
            data-testid="shift-admin-request-cancel"
            @click="close"
          />
          <Button
            :label="t('shift.requests.editDialog.save')"
            icon="pi pi-check"
            class="min-h-11"
            :loading="saving"
            :disabled="noteTooLong"
            data-testid="shift-admin-request-save"
            @click="save"
          />
        </div>
      </div>
    </template>
  </Dialog>
</template>
