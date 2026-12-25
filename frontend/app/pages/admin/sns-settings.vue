<script setup lang="ts">
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

// スコープ種別＋ID の組ごとにページを作り直す（旧団体の表示・入力のまま新団体へ保存させない。AC-7 Codex3 P1-b）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const scopeStore = useScopeStore()
// 画面を開いたときのスコープに固定する。スコープが変わればページごと作り直される（key）ので追随は要らず、
// 追随すると、退場アニメーション中の古い画面から新しいスコープへ保存・削除できてしまう。
const scopeType = scopeStore.current.type as 'team' | 'organization'
const scopeId = scopeStore.current.id ?? ''
// 個人スコープは対象外。scopeId が確定せず load() が走らないため、案内を出してスピナー固着を防ぐ（CMP-260903-1358）。
const isPersonalScope = scopeStore.current.type === 'personal'
// checkAdminOrAbove（DEPUTY_ADMIN 以上）要求。直リンク防御（CMP-260917-1351 課題B）。
useAdminScopeGuard('DEPUTY_ADMIN')
const { t } = useI18n()
const { success, error: showError } = useNotification()
const { listFeeds, createFeed, updateFeed, deleteFeed, previewFeed } = useSnsFeedApi()

interface SnsFeed {
  id: number
  provider: string
  accountUsername: string
  displayCount: number
  isActive: boolean
}

const feeds = ref<SnsFeed[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<SnsFeed | null>(null)
const form = ref({ provider: 'INSTAGRAM', accountUsername: '', isActive: true })
const saving = ref(false)
const deleting = ref(false)
const busy = computed(() => saving.value || deleting.value)
const previewing = ref<number | null>(null)

// BE（SnsProvider）が受け付けるのは Instagram だけ
const providers = [{ label: 'Instagram', value: 'INSTAGRAM' }]

function providerLabel(p: string) {
  return providers.find((pr) => pr.value === p)?.label ?? p
}

function providerIcon(p: string) {
  return p === 'INSTAGRAM' ? 'pi pi-instagram' : 'pi pi-share-alt'
}

async function load() {
  loading.value = true
  try {
    const res = await listFeeds(scopeType, scopeId)
    feeds.value = res.data as unknown as SnsFeed[]
  } catch {
    showError(t('admin_scope.sns_settings.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = { provider: 'INSTAGRAM', accountUsername: '', isActive: true }
  showDialog.value = true
}

function openEdit(item: SnsFeed) {
  editingItem.value = item
  form.value = { provider: item.provider, accountUsername: item.accountUsername, isActive: item.isActive }
  showDialog.value = true
}

async function save() {
  if (!showDialog.value || busy.value || !form.value.accountUsername) return
  saving.value = true
  try {
    const body = {
      provider: form.value.provider,
      accountUsername: form.value.accountUsername,
    }
    if (editingItem.value) {
      await updateFeed(scopeType, scopeId, editingItem.value.id, { ...body, isActive: form.value.isActive })
      success(t('admin_scope.sns_settings.updated'))
    } else {
      await createFeed(scopeType, scopeId, body)
      success(t('admin_scope.sns_settings.created'))
    }
    showDialog.value = false
  } catch {
    showError(t('admin_scope.sns_settings.save_failed'))
    return
  } finally {
    saving.value = false
  }
  await load()
}

async function preview(id: number) {
  previewing.value = id
  try {
    await previewFeed(scopeType, scopeId, id)
    success(t('admin_scope.sns_settings.previewed'))
    await load()
  } catch {
    showError(t('admin_scope.sns_settings.preview_failed'))
  } finally {
    previewing.value = null
  }
}

async function remove(item: SnsFeed) {
  if (busy.value) return
  if (!confirm(t('admin_scope.sns_settings.delete_confirm', { username: item.accountUsername }))) return
  deleting.value = true
  try {
    await deleteFeed(scopeType, scopeId, item.id)
    success(t('admin_scope.sns_settings.deleted'))
    // 読み直しに失敗しても、消えたものをもう一度削除させない
    feeds.value = feeds.value.filter((i) => i.id !== item.id)
  } catch {
    showError(t('admin_scope.sns_settings.delete_failed'))
    return
  } finally {
    deleting.value = false
  }
  await load()
}

onMounted(() => { if (scopeId) load() })
</script>

<template>
  <div class="mx-auto max-w-4xl">
    <PageHeader class="md:-mt-1.5" :title="$t('orgSidebar.snsSettings')" :subtitle="$t('integrationSettings.snsSubtitle')">
      <template #actions>
        <Button v-if="!isPersonalScope" :label="$t('admin_scope.sns_settings.add')" icon="pi pi-plus" @click="openCreate" />
      </template>
    </PageHeader>

    <PersonalScopeUnsupportedNotice v-if="isPersonalScope" />

    <PageLoading v-else-if="loading" />

    <DataTable v-else :value="feeds" striped-rows data-key="id">
      <template #empty>
        <DashboardEmptyState icon="pi pi-share-alt" :message="$t('admin_scope.sns_settings.empty')" />
      </template>
      <Column :header="$t('admin_scope.sns_settings.column_provider')" style="width: 140px">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <i :class="[providerIcon(data.provider), 'text-lg']" />
            <span class="text-sm">{{ providerLabel(data.provider) }}</span>
          </div>
        </template>
      </Column>
      <Column :header="$t('admin_scope.sns_settings.column_account')">
        <template #body="{ data }">
          <span class="font-medium">@{{ data.accountUsername }}</span>
        </template>
      </Column>
      <Column :header="$t('admin_scope.sns_settings.column_status')" style="width: 80px">
        <template #body="{ data }">
          <Tag :value="data.isActive ? $t('admin_scope.sns_settings.active') : $t('admin_scope.sns_settings.inactive')" :severity="data.isActive ? 'success' : 'secondary'" />
        </template>
      </Column>
      <Column :header="$t('admin_scope.sns_settings.column_display_count')" style="width: 90px">
        <template #body="{ data }">
          <span class="text-sm">{{ $t('admin_scope.sns_settings.display_count', { count: data.displayCount }) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 140px">
        <template #body="{ data }">
          <div class="flex gap-1">
            <Button
              v-tooltip="$t('admin_scope.sns_settings.refresh_preview')"
              icon="pi pi-refresh"
              size="small"
              text
              severity="info"
              :loading="previewing === data.id"
              @click="preview(data.id)"
            />
            <Button icon="pi pi-pencil" size="small" text severity="secondary" :disabled="busy" @click="openEdit(data)" />
            <Button icon="pi pi-trash" size="small" text severity="danger" :disabled="busy" @click="remove(data)" />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? $t('admin_scope.sns_settings.dialog_edit_title') : $t('admin_scope.sns_settings.dialog_add_title')"
      :style="{ width: '420px' }"
      :closable="!saving"
      :close-on-escape="!saving"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_scope.sns_settings.platform') }}</label>
          <Select
            v-model="form.provider"
            :options="providers"
            option-label="label"
            option-value="value"
            class="w-full"
          />
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_scope.sns_settings.account_name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="form.accountUsername" class="w-full" :placeholder="$t('admin_scope.sns_settings.account_placeholder')" />
        </div>
        <div class="flex items-center gap-2">
          <ToggleSwitch v-model="form.isActive" input-id="isActive" />
          <label for="isActive" class="text-sm">{{ $t('admin_scope.sns_settings.active') }}</label>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.cancel')" severity="secondary" text :disabled="saving" @click="showDialog = false" />
        <Button :label="$t('button.save')" :loading="saving" :disabled="deleting || !form.accountUsername" @click="save" />
      </template>
    </Dialog>
  </div>
</template>
