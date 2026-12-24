<script setup lang="ts">
import type { MemberSkillResponse, SkillCategoryResponse } from '~/types/skill'

const visible = defineModel<boolean>('visible', { default: false })

const props = defineProps<{
  teamId: string
  skill?: MemberSkillResponse | null
  categories: SkillCategoryResponse[]
  /** カテゴリ管理（カテゴリ管理タブ）ができるか。有効カテゴリが0件のときの案内文を出し分ける。 */
  canManageCategories?: boolean
}>()

const { t } = useI18n()

const emit = defineEmits<{
  saved: []
}>()

const { registerSkill, updateSkill, getSkillUploadUrl } = useSkillApi()
const notification = useNotification()

const saving = ref(false)
const uploading = ref(false)
const certificateFile = ref<File | null>(null)
const certificateS3Key = ref<string | null>(null)

const form = ref({
  skillCategoryId: null as number | null,
  name: '',
  issuer: '',
  credentialNumber: '',
  acquiredOn: '',
  expiresAt: '',
})

const isEdit = computed(() => !!props.skill)
const dialogHeader = computed(() => (isEdit.value ? t('teamBusiness.skill.form.edit_title') : t('teamBusiness.skill.form.create_title')))

const activeCategoryOptions = computed(() =>
  props.categories.filter((c) => c.isActive).map((c) => ({ label: c.name, value: c.id })),
)

watch(visible, (v) => {
  if (!v) return
  if (props.skill) {
    form.value = {
      skillCategoryId: props.skill.skillCategoryId,
      name: props.skill.name,
      issuer: props.skill.issuer || '',
      credentialNumber: props.skill.credentialNumber || '',
      acquiredOn: props.skill.acquiredOn || '',
      expiresAt: props.skill.expiresAt || '',
    }
    certificateS3Key.value = null
  } else {
    form.value = {
      skillCategoryId: null,
      name: '',
      issuer: '',
      credentialNumber: '',
      acquiredOn: '',
      expiresAt: '',
    }
    certificateS3Key.value = null
  }
  certificateFile.value = null
})

async function uploadCertificate(): Promise<string | undefined> {
  if (!certificateFile.value) return undefined
  uploading.value = true
  try {
    const res = await getSkillUploadUrl(props.teamId)
    const { uploadUrl, s3Key } = res.data
    await $fetch(uploadUrl, {
      method: 'PUT',
      body: certificateFile.value,
      headers: { 'Content-Type': certificateFile.value.type },
    })
    return s3Key
  } catch {
    notification.error(t('teamBusiness.skill.form.upload_failed'))
    return undefined
  } finally {
    uploading.value = false
  }
}

function onFileSelect(event: Event) {
  const target = event.target as HTMLInputElement
  if (target.files && target.files.length > 0) {
    certificateFile.value = target.files[0] ?? null
  }
}

async function submit() {
  if (!form.value.skillCategoryId || !form.value.name.trim()) return
  saving.value = true
  try {
    let s3Key = certificateS3Key.value
    if (certificateFile.value) {
      const uploaded = await uploadCertificate()
      if (certificateFile.value && !uploaded) {
        saving.value = false
        return
      }
      s3Key = uploaded ?? null
    }

    if (isEdit.value && props.skill) {
      await updateSkill(props.teamId, props.skill.id, {
        name: form.value.name.trim(),
        issuer: form.value.issuer.trim() || undefined,
        credentialNumber: form.value.credentialNumber.trim() || undefined,
        acquiredOn: form.value.acquiredOn || undefined,
        expiresAt: form.value.expiresAt || undefined,
        certificateS3Key: s3Key || undefined,
        version: props.skill.version,
      })
      notification.success(t('teamBusiness.skill.form.updated'))
    } else {
      await registerSkill(props.teamId, {
        skillCategoryId: form.value.skillCategoryId,
        name: form.value.name.trim(),
        issuer: form.value.issuer.trim() || undefined,
        credentialNumber: form.value.credentialNumber.trim() || undefined,
        acquiredOn: form.value.acquiredOn || undefined,
        expiresAt: form.value.expiresAt || undefined,
        certificateS3Key: s3Key || undefined,
      })
      notification.success(t('teamBusiness.skill.form.created'))
    }
    visible.value = false
    emit('saved')
  } catch {
    notification.error(t('teamBusiness.skill.form.save_failed'))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="dialogHeader"
    modal
    :style="{ width: '520px' }"
    class="w-full max-w-lg"
  >
    <div class="space-y-4">
      <div>
        <label class="mb-1 block text-sm font-medium">
          {{ t('teamBusiness.skill.category') }} <span class="text-red-500">*</span>
        </label>
        <Select
          v-model="form.skillCategoryId"
          :options="activeCategoryOptions"
          option-label="label"
          option-value="value"
          :placeholder="t('teamBusiness.skill.form.category_placeholder')"
          class="w-full"
          :disabled="isEdit"
        />
        <!-- 有効カテゴリが0件だと BE（skillCategoryId は必須）へ登録できないため、次の一手を案内する -->
        <p
          v-if="activeCategoryOptions.length === 0"
          class="mt-1 text-xs text-amber-600 dark:text-amber-400"
          data-testid="skill-form-no-category"
        >
          {{ canManageCategories ? t('skill.form.noCategoryAdmin') : t('skill.form.noCategoryMember') }}
        </p>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">
          {{ t('teamBusiness.skill.form.name') }} <span class="text-red-500">*</span>
        </label>
        <InputText
          v-model="form.name"
          class="w-full"
          :placeholder="t('teamBusiness.skill.form.name_placeholder')"
        />
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.form.issuer') }}</label>
        <InputText
          v-model="form.issuer"
          class="w-full"
          :placeholder="t('teamBusiness.skill.form.issuer_placeholder')"
        />
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.form.number') }}</label>
        <InputText
          v-model="form.credentialNumber"
          class="w-full"
          :placeholder="t('teamBusiness.skill.form.number_placeholder')"
        />
      </div>

      <div class="grid grid-cols-2 gap-3">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.form.acquired_on') }}</label>
          <InputText
            v-model="form.acquiredOn"
            type="date"
            class="w-full"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.form.expires_at') }}</label>
          <InputText
            v-model="form.expiresAt"
            type="date"
            class="w-full"
          />
        </div>
      </div>

      <div>
        <label class="mb-1 block text-sm font-medium">{{ t('teamBusiness.skill.form.certificate') }}</label>
        <input
          type="file"
          accept="image/*,application/pdf"
          class="block w-full text-sm text-surface-500 file:mr-3 file:rounded file:border-0 file:bg-primary/10 file:px-3 file:py-1.5 file:text-sm file:font-medium file:text-primary hover:file:bg-primary/20"
          @change="onFileSelect"
        >
        <p v-if="certificateFile" class="mt-1 text-xs text-surface-400">
          {{ certificateFile.name }}
        </p>
        <p v-else-if="isEdit && skill?.hasCertificate" class="mt-1 text-xs text-green-600 dark:text-green-400">
          <i class="pi pi-check-circle mr-1" />{{ t('teamBusiness.skill.form.certificate_uploaded') }}
        </p>
      </div>
    </div>

    <template #footer>
      <Button :label="t('button.cancel')" text @click="visible = false" />
      <Button
        :label="isEdit ? t('button.update') : t('teamBusiness.common.register')"
        icon="pi pi-check"
        :loading="saving || uploading"
        :disabled="!form.skillCategoryId || !form.name.trim()"
        @click="submit"
      />
    </template>
  </Dialog>
</template>
