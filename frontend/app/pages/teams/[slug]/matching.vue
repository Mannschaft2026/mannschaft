<script setup lang="ts">
import type { MatchActivityType, MatchCategory, MatchLevel, MatchVisibility } from '~/types/matching'

const { t } = useI18n()
definePageMeta({ layout: 'team', middleware: 'auth' })
const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)
const { createRequest } = useMatchingApi()
const notification = useNotification()

const showCreateDialog = ref(false)
const saving = ref(false)
const listRef = ref<{ refresh: () => void } | null>(null)

const form = ref({
  title: '',
  activity_type: 'COMPETITION' as MatchActivityType,
  category: 'ANY' as MatchCategory,
  level: 'ANY' as MatchLevel,
  visibility: 'PLATFORM' as MatchVisibility,
  prefecture_code: '',
  description: '',
  preferred_date_from: '',
  preferred_date_to: '',
})

// 選択肢は表示中の言語切替に追従させる
const categoryOptions = computed(() =>
  (['ANY', 'ELEMENTARY', 'JUNIOR_HIGH', 'HIGH_SCHOOL', 'UNIVERSITY', 'ADULT', 'SENIOR'] as MatchCategory[]).map(value => ({ label: t(`matching.category.${value}`), value })),
)
const activityTypeOptions = computed(() =>
  (['COMPETITION', 'PRACTICE', 'EXCHANGE', 'RECRUIT', 'OTHER'] as MatchActivityType[]).map(value => ({ label: t(`matching.activity_type.${value}`), value })),
)
const levelOptions = computed(() =>
  (['ANY', 'BEGINNER', 'INTERMEDIATE', 'ADVANCED'] as MatchLevel[]).map(value => ({ label: t(`matching.level.${value}`), value })),
)
const visibilityOptions = computed(() =>
  (['PLATFORM', 'ORGANIZATION'] as MatchVisibility[]).map(value => ({ label: t(`matching.visibility.${value}`), value })),
)

function openCreateDialog() {
  form.value = {
    title: '',
    activity_type: 'COMPETITION',
    category: 'ANY',
    level: 'ANY',
    visibility: 'PLATFORM',
    prefecture_code: '',
    description: '',
    preferred_date_from: '',
    preferred_date_to: '',
  }
  showCreateDialog.value = true
}

async function handleCreate() {
  if (!form.value.title.trim()) return
  saving.value = true
  try {
    await createRequest(teamSlug, {
      title: form.value.title,
      activity_type: form.value.activity_type,
      category: form.value.category,
      level: form.value.level,
      visibility: form.value.visibility,
      prefecture_code: form.value.prefecture_code || '00',
      description: form.value.description || undefined,
      preferred_date_from: form.value.preferred_date_from || undefined,
      preferred_date_to: form.value.preferred_date_to || undefined,
    })
    notification.success(t('matching.form.created'))
    showCreateDialog.value = false
    listRef.value?.refresh()
  } catch {
    notification.error(t('matching.form.create_failed'))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div>
        <PageHeader :title="t('matching.teamPageTitle')" />
        <MatchRequestList
          ref="listRef"
          :team-id="teamSlug"
          scope-not-found-on-denied
          @create="openCreateDialog"
        />

        <Dialog v-model:visible="showCreateDialog" modal :header="$t('matching.create.button')" :style="{ width: '30rem' }">
          <div class="flex flex-col gap-4 py-2">
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('matching.form.title') }} <span class="text-red-500">*</span></label>
              <InputText v-model="form.title" :placeholder="$t('matching.form.title_placeholder')" class="w-full" />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('matching.form.category') }} <span class="text-red-500">*</span></label>
              <Select
                v-model="form.category"
                :options="categoryOptions"
                option-label="label"
                option-value="value"
                class="w-full"
              />
            </div>
            <div class="grid grid-cols-2 gap-3">
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('matching.form.activity_type') }} <span class="text-red-500">*</span></label>
                <Select
                  v-model="form.activity_type"
                  :options="activityTypeOptions"
                  option-label="label"
                  option-value="value"
                  class="w-full"
                />
              </div>
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('matching.form.level') }}</label>
                <Select
                  v-model="form.level"
                  :options="levelOptions"
                  option-label="label"
                  option-value="value"
                  class="w-full"
                />
              </div>
            </div>
            <div class="grid grid-cols-2 gap-3">
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('matching.form.date_from') }}</label>
                <InputText v-model="form.preferred_date_from" type="date" class="w-full" />
              </div>
              <div class="flex flex-col gap-1">
                <label class="text-sm font-medium">{{ $t('matching.form.date_to') }}</label>
                <InputText v-model="form.preferred_date_to" type="date" class="w-full" />
              </div>
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('matching.form.visibility') }}</label>
              <Select
                v-model="form.visibility"
                :options="visibilityOptions"
                option-label="label"
                option-value="value"
                class="w-full"
              />
            </div>
            <div class="flex flex-col gap-1">
              <label class="text-sm font-medium">{{ $t('matching.form.description') }}</label>
              <Textarea v-model="form.description" rows="3" class="w-full" />
            </div>
          </div>
          <template #footer>
            <Button :label="$t('button.cancel')" text :disabled="saving" @click="showCreateDialog = false" />
            <Button :label="$t('button.create')" icon="pi pi-check" :loading="saving" @click="handleCreate" />
          </template>
        </Dialog>
      </div>
    </template>
  </div>
</template>
