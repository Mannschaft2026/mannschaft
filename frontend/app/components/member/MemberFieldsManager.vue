<script setup lang="ts">
import type { MemberProfileField } from '~/types/member-profile'

const props = defineProps<{
  scopeType: 'TEAM' | 'ORGANIZATION'
  /** チーム/組織の URL スラッグ。BE の /api/v1/team/member-fields は数値IDを要求するため内部で解決する */
  scopeId: string
}>()

const memberProfileApi = useMemberProfileApi()
const teamApi = useTeamApi()
const orgApi = useOrganizationApi()
const notification = useNotification()
const { t } = useI18n()

const numericScopeId = ref<number | null>(null)

async function resolveScopeId() {
  if (!props.scopeId) {
    numericScopeId.value = null
    return
  }
  if (props.scopeType === 'TEAM') {
    const res = await teamApi.getTeam(props.scopeId)
    numericScopeId.value = res.data.numericId ?? null
  } else {
    const res = await orgApi.getOrganization(props.scopeId)
    numericScopeId.value = res.data.numericId ?? null
  }
}

const fields = ref<MemberProfileField[]>([])
const loading = ref(false)
const showDialog = ref(false)
const editingField = ref<MemberProfileField | null>(null)
const confirmDeleteId = ref<number | null>(null)
const showDeleteDialog = ref(false)

// バックエンドの FieldType enum は TEXT/NUMBER/DATE/SELECT の4種のみ（CHECKBOX/TEXTAREA は非対応）
const fieldTypeOptions = computed(() => [
  { label: t('activity.member_fields.field_type.TEXT'), value: 'TEXT' },
  { label: t('activity.member_fields.field_type.NUMBER'), value: 'NUMBER' },
  { label: t('activity.member_fields.field_type.DATE'), value: 'DATE' },
  { label: t('activity.member_fields.field_type.SELECT'), value: 'SELECT' },
])

const fieldTypeLabel = computed((): Record<string, string> => ({
  TEXT: t('activity.member_fields.field_type.TEXT'),
  NUMBER: t('activity.member_fields.field_type.NUMBER'),
  DATE: t('activity.member_fields.field_type.DATE'),
  SELECT: t('activity.member_fields.field_type.SELECT'),
}))

const form = ref({
  fieldName: '',
  fieldType: 'TEXT',
  isRequired: false,
  optionsText: '',
})

async function loadFields() {
  loading.value = true
  try {
    await resolveScopeId()
    if (numericScopeId.value == null) {
      fields.value = []
      return
    }
    const teamId = props.scopeType === 'TEAM' ? numericScopeId.value : undefined
    const organizationId = props.scopeType === 'ORGANIZATION' ? numericScopeId.value : undefined
    fields.value = await memberProfileApi.listFields(teamId, organizationId)
  } catch {
    notification.error(t('memberProfileForm.fields.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingField.value = null
  form.value = { fieldName: '', fieldType: 'TEXT', isRequired: false, optionsText: '' }
  showDialog.value = true
}

/**
 * options は BE では SELECT 型選択肢の JSON 文字列（配列）。パース失敗を空配列へ
 * 握りつぶすと「選択肢が無い」という偽の0件表示になり、既存の選択肢を編集で
 * 消してしまう事故につながる。そのため失敗時は通知で表面化させ、呼び出し元に
 * 「失敗した」ことが分かる形（null）を返す。
 */
function parseOptions(options: string | null): string[] | null {
  if (!options) return []
  try {
    const parsed = JSON.parse(options)
    if (Array.isArray(parsed)) return parsed
    notification.error(t('memberProfile.members.optionsInvalidFormat'))
    return null
  } catch (e) {
    console.error('field.options JSON parse failed', options, e)
    notification.error(t('memberProfile.members.optionsLoadFailed'))
    return null
  }
}

/**
 * パースに失敗した場合は編集ダイアログを開かない。空のフォームを見せて保存させると、
 * 壊れていただけの既存の選択肢を利用者の保存操作で本当に消してしまう事故になるため
 * （壊れたデータの復旧は別の導線で行う）。
 */
function openEdit(field: MemberProfileField) {
  const parsedOptions = parseOptions(field.options)
  if (parsedOptions === null) return

  editingField.value = field
  form.value = {
    fieldName: field.fieldName,
    fieldType: field.fieldType,
    isRequired: field.isRequired,
    optionsText: parsedOptions.join('\n'),
  }
  showDialog.value = true
}

async function save() {
  if (!form.value.fieldName.trim() || numericScopeId.value == null) return
  try {
    const options =
      form.value.fieldType === 'SELECT'
        ? JSON.stringify(
            form.value.optionsText
              .split('\n')
              .map((s) => s.trim())
              .filter((s) => s.length > 0),
          )
        : undefined

    if (editingField.value) {
      await memberProfileApi.updateField(editingField.value.id, {
        fieldName: form.value.fieldName,
        fieldType: form.value.fieldType as 'TEXT' | 'NUMBER' | 'DATE' | 'SELECT',
        options,
        isRequired: form.value.isRequired,
      })
      notification.success(t('memberProfileForm.fields.updated'))
    } else {
      await memberProfileApi.createField({
        teamId: props.scopeType === 'TEAM' ? numericScopeId.value : undefined,
        organizationId: props.scopeType === 'ORGANIZATION' ? numericScopeId.value : undefined,
        fieldName: form.value.fieldName,
        fieldType: form.value.fieldType as 'TEXT' | 'NUMBER' | 'DATE' | 'SELECT',
        options,
        isRequired: form.value.isRequired,
      })
      notification.success(t('memberProfileForm.fields.created'))
    }

    showDialog.value = false
    await loadFields()
  } catch {
    notification.error(t('memberProfileForm.fields.save_failed'))
  }
}

function confirmDelete(id: number) {
  confirmDeleteId.value = id
  showDeleteDialog.value = true
}

async function executeDelete() {
  if (confirmDeleteId.value === null) return
  try {
    await memberProfileApi.deactivateField(confirmDeleteId.value)
    notification.success(t('memberProfileForm.fields.deactivated'))
    await loadFields()
  } catch {
    notification.error(t('memberProfileForm.fields.delete_failed'))
  } finally {
    showDeleteDialog.value = false
    confirmDeleteId.value = null
  }
}

onMounted(loadFields)
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <span class="text-sm text-gray-500">{{ $t('memberProfileForm.fields.count', { count: fields.length }) }}</span>
      <Button :label="$t('activity.member_fields.add_button')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <DataTable v-else :value="fields" class="w-full">
      <Column field="fieldName" :header="$t('activity.member_fields.table_name')" />
      <Column :header="$t('activity.member_fields.table_type')">
        <template #body="{ data }">
          {{ fieldTypeLabel[data.fieldType] ?? data.fieldType }}
        </template>
      </Column>
      <Column :header="$t('activity.member_fields.table_required')">
        <template #body="{ data }">
          <span v-if="data.isRequired" class="text-red-500 font-bold">{{ $t('memberProfileForm.fields.required') }}</span>
          <span v-else class="text-gray-400">{{ $t('memberProfileForm.fields.optional') }}</span>
        </template>
      </Column>
      <Column :header="$t('activity.member_fields.table_actions')">
        <template #body="{ data }">
          <div class="flex gap-2">
            <Button
              icon="pi pi-pencil"
              text
              rounded
              severity="secondary"
              @click="openEdit(data)"
            />
            <Button
              icon="pi pi-trash"
              text
              rounded
              severity="danger"
              @click="confirmDelete(data.id)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- フィールド作成・編集ダイアログ -->
    <Dialog
      v-model:visible="showDialog"
      :header="editingField ? $t('activity.member_fields.dialog_title_edit') : $t('activity.member_fields.dialog_title_create')"
      :modal="true"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('activity.member_fields.field_name_label') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.fieldName" class="w-full" :placeholder="$t('activity.member_fields.field_name_placeholder')" />
        </div>

        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('memberProfileForm.fields.type') }}</label>
          <Select
            v-model="form.fieldType"
            :options="fieldTypeOptions"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>

        <div class="flex items-center gap-2">
          <Checkbox v-model="form.isRequired" input-id="field-required" :binary="true" />
          <label for="field-required" class="text-sm font-medium">{{ $t('memberProfileForm.fields.required_check') }}</label>
        </div>

        <div v-if="form.fieldType === 'SELECT'" class="flex flex-col gap-1">
          <label class="text-sm font-medium">{{ $t('memberProfileForm.fields.options') }}</label>
          <Textarea
            v-model="form.optionsText"
            class="w-full"
            rows="4"
            :placeholder="$t('activity.member_fields.options_placeholder')"
          />
        </div>
      </div>

      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
        <Button
          :label="editingField ? $t('button.save') : $t('activity.member_fields.add_confirm_button')"
          icon="pi pi-check"
          :disabled="!form.fieldName.trim()"
          @click="save"
        />
      </template>
    </Dialog>

    <!-- 削除確認ダイアログ -->
    <Dialog
      v-model:visible="showDeleteDialog"
      :header="$t('activity.member_fields.delete_dialog_title')"
      :modal="true"
      class="w-full max-w-sm"
    >
      <p>{{ $t('memberProfileForm.fields.delete_confirm') }}</p>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" @click="showDeleteDialog = false" />
        <Button :label="$t('button.delete')" severity="danger" icon="pi pi-trash" @click="executeDelete" />
      </template>
    </Dialog>
  </div>
</template>
