<script setup lang="ts">
import type { OnboardingTemplate, OnboardingPreset, CreateTemplateRequest } from '~/types/onboarding'

definePageMeta({
  layout: 'team',
  middleware: 'auth',
})

const { t } = useI18n()
const route = useRoute()
const teamSlug = computed(() => String(route.params.slug))
const { state: gateState, error: gateError, load: reloadGate, onOk: onGateOk } = useTeamAccessGate(teamSlug)
const onboardingApi = useOnboardingApi()
const notification = useNotification()
const { markIfDenied } = useScopeNotFound()
const { isAdmin, loadPermissions } = useRoleAccess('team', teamSlug)

const templates = ref<OnboardingTemplate[]>([])
const {
  progresses, total: progressTotal, page: progressPage, status: progressStatus, loading: progressLoading,
  load: loadProgresses, changePage, changeStatus,
} = useOnboardingProgressList('team', teamSlug)
const presets = ref<OnboardingPreset[]>([])
const loading = ref(true)
const activeTab = ref('0')
const showTemplateDialog = ref(false)
const editingTemplate = ref<OnboardingTemplate | undefined>()
/** 開くたびに編集フォームを作り直し、前の対象の値を残さない */
const dialogSession = ref(0)
const saving = ref(false)

async function loadData() {
  loading.value = true
  try {
    await loadPermissions()
    const [tmpl] = await Promise.all([
      onboardingApi.listTemplates('team', teamSlug.value),
      loadProgresses(),
    ])
    templates.value = tmpl
    if (isAdmin.value) {
      presets.value = await onboardingApi.listPresets()
    }
  } catch (e) {
    // 非所属・権限なし（403/404）は共通の「見つかりません」へ。トーストは出さない（CMP-261125-1108）
    if (markIfDenied(e)) return
    notification.error(t('onboarding.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingTemplate.value = undefined
  dialogSession.value++
  showTemplateDialog.value = true
}

function openEdit(template: OnboardingTemplate) {
  editingTemplate.value = template
  dialogSession.value++
  showTemplateDialog.value = true
}

async function handleSave(data: CreateTemplateRequest) {
  if (saving.value) return
  saving.value = true
  try {
    if (editingTemplate.value) {
      await onboardingApi.updateTemplate(editingTemplate.value.id, data)
      notification.success(t('onboarding.template.updated'))
    } else {
      await onboardingApi.createTemplate('team', teamSlug.value, data)
      notification.success(t('onboarding.template.created'))
    }
    showTemplateDialog.value = false
    await loadData()
  } catch {
    notification.error(t('onboarding.template.save_failed'))
  } finally {
    saving.value = false
  }
}

async function activateTemplate(id: number) {
  try {
    await onboardingApi.activateTemplate(id)
    notification.success(t('onboarding.template.activated'))
    await loadData()
  } catch {
    notification.error(t('onboarding.template.activate_failed'))
  }
}

async function archiveTemplate(id: number) {
  try {
    await onboardingApi.archiveTemplate(id)
    notification.success(t('onboarding.template.archived'))
    await loadData()
  } catch {
    notification.error(t('onboarding.template.archive_failed'))
  }
}

async function handleRemind() {
  try {
    await onboardingApi.sendReminder('team', teamSlug.value)
    notification.success(t('onboarding.progress.reminded'))
  } catch {
    notification.error(t('onboarding.progress.remind_failed'))
  }
}

const statusLabel = (s: string) =>
  ({ DRAFT: t('onboarding.template.status.DRAFT'), ACTIVE: t('onboarding.template.status.ACTIVE'), ARCHIVED: t('onboarding.template.status.ARCHIVED') })[s] ?? s
const statusSeverity = (s: string) =>
  ({ DRAFT: 'warn', ACTIVE: 'success', ARCHIVED: 'secondary' })[s] ?? 'info'

onGateOk(loadData)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-6xl">
        <PageHeader :title="$t('onboarding.manage_title')" class="mb-6" />

        <PageLoading v-if="loading" />

        <template v-else>
          <Tabs v-model:value="activeTab">
            <TabList>
              <Tab value="0">{{ $t('onboarding.tab_templates') }}</Tab>
              <Tab value="1">{{ $t('onboarding.tab_progress') }}</Tab>
            </TabList>
            <TabPanels>
              <TabPanel value="0">
                <div class="mb-4 flex justify-end">
                  <Button
                    v-if="isAdmin"
                    :label="$t('onboarding.template.create')"
                    icon="pi pi-plus"
                    @click="openCreate"
                  />
                </div>
                <DataTable :value="templates" data-key="id" striped-rows table-style="min-width: 40rem">
                  <template #empty>
                    <div class="py-8 text-center text-surface-500">{{ $t('onboarding.template.empty') }}</div>
                  </template>
                  <Column field="name" :header="$t('onboarding.template.name')" />
                  <Column :header="$t('onboarding.status_label')" header-class="whitespace-nowrap">
                    <template #body="{ data }">
                      <Badge
                        class="shrink-0 whitespace-nowrap"
                        :value="statusLabel(data.status)"
                        :severity="statusSeverity(data.status)"
                      />
                    </template>
                  </Column>
                  <Column :header="$t('onboarding.template.step_count')" header-class="whitespace-nowrap">
                    <template #body="{ data }">{{ data.steps?.length ?? 0 }}</template>
                  </Column>
                  <Column v-if="isAdmin" :header="$t('onboarding.template.actions')" style="width: 200px">
                    <template #body="{ data }">
                      <div class="flex gap-1">
                        <Button
                          v-if="data.status === 'DRAFT'"
                          icon="pi pi-pencil"
                          :aria-label="$t('onboarding.template.edit')"
                          size="small"
                          text
                          @click="openEdit(data)"
                        />
                        <Button
                          v-if="data.status === 'DRAFT'"
                          icon="pi pi-check"
                          :aria-label="$t('onboarding.template.activate')"
                          size="small"
                          text
                          severity="success"
                          @click="activateTemplate(data.id)"
                        />
                        <Button
                          v-if="data.status === 'ACTIVE'"
                          icon="pi pi-inbox"
                          :aria-label="$t('onboarding.template.archive')"
                          size="small"
                          text
                          severity="warn"
                          @click="archiveTemplate(data.id)"
                        />
                      </div>
                    </template>
                  </Column>
                </DataTable>
              </TabPanel>
              <TabPanel value="1">
                <OnboardingProgressList
                  :progresses="progresses"
                  :loading="progressLoading"
                  :total="progressTotal"
                  :page="progressPage"
                  :status="progressStatus"
                  @page="changePage"
                  @update:status="changeStatus"
                  @remind="handleRemind"
                />
              </TabPanel>
            </TabPanels>
          </Tabs>

          <Dialog
            v-model:visible="showTemplateDialog"
            :header="editingTemplate ? $t('onboarding.template.edit') : $t('onboarding.template.create')"
            :modal="true"
            class="w-full max-w-2xl"
          >
            <OnboardingTemplateBuilder
              :key="dialogSession"
              :saving="saving"
              :template="editingTemplate"
              :presets="presets"
              @save="handleSave"
              @cancel="showTemplateDialog = false"
            />
          </Dialog>
        </template>
      </div>
    </template>
  </div>
</template>
