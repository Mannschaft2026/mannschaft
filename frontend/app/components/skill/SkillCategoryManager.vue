<script setup lang="ts">
import type { SkillCategoryResponse } from '~/types/skill'

const props = defineProps<{
  teamId: string
}>()

const emit = defineEmits<{
  /** 作成・改名・削除が成功した後にだけ発火する（親が登録フォーム・一覧・マトリクスを再取得する） */
  changed: []
}>()

const {
  getSkillCategories,
  createSkillCategory,
  updateSkillCategory,
  deleteSkillCategory,
} = useSkillApi()
const notification = useNotification()
const { confirmAction } = useConfirmDialog()
const { t } = useI18n()

const categories = ref<SkillCategoryResponse[]>([])
const loading = ref(false)
const showDialog = ref(false)
const saving = ref(false)
const editingCategory = ref<SkillCategoryResponse | null>(null)

const form = ref({
  name: '',
  description: '',
  icon: '',
  sortOrder: 0,
  isActive: true,
})

async function loadCategories() {
  loading.value = true
  try {
    const res = await getSkillCategories(props.teamId)
    categories.value = res.data
  } catch {
    notification.error(t('teamBusiness.skill.category_form.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingCategory.value = null
  form.value = { name: '', description: '', icon: '', sortOrder: 0, isActive: true }
  showDialog.value = true
}

function openEdit(cat: SkillCategoryResponse) {
  editingCategory.value = cat
  form.value = {
    name: cat.name,
    description: cat.description || '',
    icon: cat.icon || '',
    sortOrder: cat.sortOrder,
    isActive: cat.isActive,
  }
  showDialog.value = true
}

async function submit() {
  if (!form.value.name.trim()) return
  saving.value = true
  try {
    if (editingCategory.value) {
      await updateSkillCategory(props.teamId, editingCategory.value.id, {
        name: form.value.name.trim(),
        description: form.value.description.trim() || undefined,
        icon: form.value.icon.trim() || undefined,
        sortOrder: form.value.sortOrder,
        isActive: form.value.isActive,
      })
      notification.success(t('teamBusiness.skill.category_form.updated'))
    } else {
      await createSkillCategory(props.teamId, {
        name: form.value.name.trim(),
        description: form.value.description.trim() || undefined,
        icon: form.value.icon.trim() || undefined,
        sortOrder: form.value.sortOrder,
      })
      notification.success(t('teamBusiness.skill.category_form.created'))
    }
    showDialog.value = false
    await loadCategories()
    emit('changed')
  } catch {
    notification.error(t('teamBusiness.skill.category_form.save_failed'))
  } finally {
    saving.value = false
  }
}

function handleDelete(cat: SkillCategoryResponse) {
  confirmAction({
    message: t('skill.category.deleteConfirm', { name: cat.name }),
    header: t('skill.category.deleteConfirmHeader'),
    onAccept: async () => {
      try {
        await deleteSkillCategory(props.teamId, cat.id)
      } catch {
        notification.error(t('teamBusiness.skill.category_form.delete_failed'))
        return
      }
      notification.success(t('teamBusiness.skill.category_form.deleted'))
      await loadCategories()
      emit('changed')
    },
  })
}

onMounted(loadCategories)
defineExpose({ refresh: loadCategories })
</script>

<template>
  <div>
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <h2 class="text-lg font-semibold">{{ t('teamBusiness.skill.category_title') }}</h2>
      <Button :label="t('teamBusiness.skill.category_form.add')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openCreate" />
    </div>

    <div v-if="loading" class="flex justify-center py-8">
      <LoadingBounce />
    </div>

    <div v-else-if="categories.length === 0" class="py-12 text-center">
      <i class="pi pi-tags mb-3 text-4xl text-surface-300" />
      <p class="text-surface-400">{{ t('teamBusiness.skill.category_form.empty') }}</p>
    </div>

    <div v-else class="space-y-2">
      <div
        v-for="cat in categories"
        :key="cat.id"
        class="flex items-center gap-3 rounded-xl border border-surface-300 bg-surface-0 p-4 dark:border-surface-600 dark:bg-surface-800"
      >
        <div class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-surface-100 dark:bg-surface-700">
          <i :class="cat.icon || 'pi pi-tag'" class="text-lg text-surface-400" />
        </div>
        <div class="min-w-0 flex-1">
          <div class="flex items-center gap-2">
            <h3 class="text-sm font-semibold">{{ cat.name }}</h3>
            <span
              v-if="!cat.isActive"
              class="rounded bg-surface-200 px-1.5 py-0.5 text-xs text-surface-500 dark:bg-surface-600"
            >
              {{ t('teamBusiness.skill.category_form.inactive') }}
            </span>
          </div>
          <p v-if="cat.description" class="text-xs text-surface-400">{{ cat.description }}</p>
          <p class="text-xs text-surface-400">{{ t('teamBusiness.skill.category_form.order_value', { order: cat.sortOrder }) }}</p>
        </div>
        <div class="flex shrink-0 gap-1">
          <Button
            :aria-label="t('skill.category.actions.edit')"
            icon="pi pi-pencil"
            size="small"
            text
            @click="openEdit(cat)"
          />
          <Button
            :aria-label="t('skill.category.actions.delete')"
            icon="pi pi-trash"
            size="small"
            text
            severity="danger"
            @click="handleDelete(cat)"
          />
        </div>
      </div>
    </div>

    <Dialog
      v-model:visible="showDialog"
      :header="editingCategory ? t('teamBusiness.skill.category_form.edit') : t('teamBusiness.skill.category_form.add')"
      modal
      :style="{ width: '450px' }"
      class="w-full max-w-md"
    >
      <div class="space-y-4">
        <div>
          <label class="mb-1 block text-sm font-medium">
            {{ t('teamBusiness.skill.category_form.name') }} <span class="text-red-500">*</span>
          </label>
          <InputText
            v-model="form.name"
            class="w-full"
            :placeholder="t('teamBusiness.skill.category_form.name_placeholder')"
            autofocus
          />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.common.description') }}</label>
          <InputText
            v-model="form.description"
            class="w-full"
            :placeholder="t('teamBusiness.skill.category_form.description_placeholder')"
          />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.category_form.icon') }}</label>
          <InputText
            v-model="form.icon"
            class="w-full"
            :placeholder="t('teamBusiness.skill.category_form.icon_placeholder')"
          />
          <p class="mt-1 text-xs text-surface-400">{{ t('teamBusiness.skill.category_form.icon_hint') }}</p>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.category_form.order') }}</label>
          <InputNumber v-model="form.sortOrder" class="w-full" :min="0" />
        </div>

        <div v-if="editingCategory" class="flex items-center gap-2">
          <ToggleSwitch v-model="form.isActive" />
          <label class="text-sm">{{ t('teamBusiness.skill.category_form.active') }}</label>
        </div>
      </div>

      <template #footer>
        <Button :label="t('button.cancel')" text @click="showDialog = false" />
        <Button
          :label="editingCategory ? t('button.update') : t('button.create')"
          icon="pi pi-check"
          :loading="saving"
          :disabled="!form.name.trim()"
          @click="submit"
        />
      </template>
    </Dialog>
  </div>
</template>
