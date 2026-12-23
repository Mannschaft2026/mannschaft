<script setup lang="ts">
import type { AffiliateConfigResponse, CreateAffiliateConfigRequest } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const systemAdminApi = useSystemAdminApi()
const { t } = useI18n()
const { success, error: showError } = useNotification()
const { formatDate, formatDateTime } = useDatetime()

const PROVIDERS = computed(() => [
  { label: 'Amazon', value: 'AMAZON' },
  { label: t('admin_ads.affiliate_settings.provider_rakuten'), value: 'RAKUTEN' },
  { label: t('admin_ads.affiliate_settings.provider_yahoo'), value: 'YAHOO' },
  { label: t('admin_ads.affiliate_settings.provider_other'), value: 'OTHER' },
])

// F09.19.4 §10.6: 実 AdPlacement enum 準拠の 5 値に是正（幽霊値 INLINE_CONTENT / BELOW_HEADER を除去）。
// 掲載面が未実装の 3 値はラベルに「（掲載面未実装）」を付けて選択可能のまま残す
// （affiliate-settings は SYSTEM_ADMIN 専用のため将来分の事前設定を許容する）。
const PLACEMENTS = computed(() => [
  { label: t('admin_ads.affiliate_settings.placement_dashboard_tile'), value: 'DASHBOARD_TILE' },
  { label: t('admin_ads.affiliate_settings.placement_in_feed'), value: 'IN_FEED' },
  { label: t('admin_ads.affiliate_settings.placement_sidebar_right'), value: 'SIDEBAR_RIGHT' },
  { label: t('admin_ads.affiliate_settings.placement_banner_footer'), value: 'BANNER_FOOTER' },
  { label: t('admin_ads.affiliate_settings.placement_banner_header'), value: 'BANNER_HEADER' },
])

const configs = ref<AffiliateConfigResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const editingItem = ref<AffiliateConfigResponse | null>(null)
const previewItem = ref<AffiliateConfigResponse | null>(null)
const showPreviewDialog = ref(false)

const defaultForm = (): CreateAffiliateConfigRequest => ({
  provider: 'AMAZON',
  tagId: '',
  placement: 'DASHBOARD_TILE',
  description: '',
  bannerImageUrl: '',
  bannerWidth: 300,
  bannerHeight: 250,
  altText: '',
  activeFrom: undefined,
  activeUntil: undefined,
  displayPriority: 0,
})
const form = ref<CreateAffiliateConfigRequest>(defaultForm())

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getAffiliateConfigs()
    configs.value = res.data
  } catch {
    showError(t('admin_ads.affiliate_settings.load_failed'))
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingItem.value = null
  form.value = defaultForm()
  showDialog.value = true
}

function openEdit(item: AffiliateConfigResponse) {
  editingItem.value = item
  form.value = {
    provider: item.provider,
    tagId: item.tagId,
    placement: item.placement,
    description: item.description,
    bannerImageUrl: item.bannerImageUrl,
    bannerWidth: item.bannerWidth,
    bannerHeight: item.bannerHeight,
    altText: item.altText,
    activeFrom: item.activeFrom ?? undefined,
    activeUntil: item.activeUntil ?? undefined,
    displayPriority: item.displayPriority,
  }
  showDialog.value = true
}

async function save() {
  try {
    if (editingItem.value) {
      await systemAdminApi.updateAffiliateConfig(editingItem.value.id, form.value)
      success(t('admin_ads.affiliate_settings.updated'))
    } else {
      await systemAdminApi.createAffiliateConfig(form.value)
      success(t('admin_ads.affiliate_settings.created'))
    }
    showDialog.value = false
    await load()
  } catch {
    showError(t('admin_ads.affiliate_settings.save_failed'))
  }
}

async function toggle(item: AffiliateConfigResponse) {
  try {
    await systemAdminApi.toggleAffiliateConfig(item.id)
    item.isActive = !item.isActive
    success(
      t(
        item.isActive
          ? 'admin_ads.affiliate_settings.enabled'
          : 'admin_ads.affiliate_settings.disabled',
        { tag: item.tagId },
      ),
    )
  } catch {
    showError(t('admin_ads.affiliate_settings.toggle_failed'))
  }
}

async function remove(id: number) {
  try {
    await systemAdminApi.deleteAffiliateConfig(id)
    success(t('admin_ads.affiliate_settings.deleted'))
    await load()
  } catch {
    showError(t('admin_ads.affiliate_settings.delete_failed'))
  }
}

function providerLabel(value: string) {
  return PROVIDERS.value.find((p) => p.value === value)?.label ?? value
}

function placementLabel(value: string) {
  return PLACEMENTS.value.find((p) => p.value === value)?.label ?? value
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_ads.affiliate_settings.title')" />
      <Button :label="$t('admin_ads.affiliate_settings.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <div v-else-if="configs.length === 0" class="py-8 text-center text-surface-500">
      {{ $t('admin_ads.affiliate_settings.empty') }}
    </div>

    <div v-else class="grid grid-cols-1 gap-4 md:grid-cols-2 xl:grid-cols-3">
      <div
        v-for="cfg in configs"
        :key="cfg.id"
        class="relative rounded-lg border border-surface-200 bg-white p-4 shadow-sm dark:border-surface-700 dark:bg-surface-800"
      >
        <div class="mb-3 flex items-center justify-between">
          <Tag
            :value="providerLabel(cfg.provider)"
            :severity="cfg.provider === 'AMAZON' ? 'warning' : cfg.provider === 'RAKUTEN' ? 'danger' : 'info'"
          />
          <ToggleSwitch :model-value="cfg.isActive" @update:model-value="() => toggle(cfg)" />
        </div>

        <Message v-if="cfg.placeholderTagId" severity="warn" :closable="false" class="mb-2 text-xs">
          {{ t('advertising.admin_affiliate_settings.placeholder_tag_warning') }}
        </Message>

        <dl class="mb-2 space-y-1 text-sm [&_dd]:inline [&_dt]:inline [&_dt]:font-medium [&_dt]:text-surface-500">
          <div><dt>{{ $t('admin_ads.affiliate_settings.card_tag_id') }}</dt> <dd class="font-mono">{{ cfg.tagId }}</dd></div>
          <div><dt>{{ $t('admin_ads.affiliate_settings.card_placement') }}</dt> <dd>{{ placementLabel(cfg.placement) }}</dd></div>
          <div v-if="cfg.description"><dt>{{ $t('admin_ads.affiliate_settings.card_description') }}</dt> <dd class="truncate">{{ cfg.description }}</dd></div>
          <div><dt>{{ $t('admin_ads.affiliate_settings.card_priority') }}</dt> <dd>{{ cfg.displayPriority }}</dd></div>
          <div v-if="cfg.activeFrom || cfg.activeUntil">
            <dt>{{ $t('admin_ads.affiliate_settings.card_period') }}</dt>
            <dd class="text-xs">{{ $t('admin_ads.affiliate_settings.period_range', { from: cfg.activeFrom ? formatDate(cfg.activeFrom) : '---', until: cfg.activeUntil ? formatDate(cfg.activeUntil) : '---' }) }}</dd>
          </div>
        </dl>

        <div class="flex items-center gap-1 border-t border-surface-100 pt-3 dark:border-surface-700">
          <Button
            icon="pi pi-eye"
            size="small"
            severity="secondary"
            text
            @click="previewItem = cfg; showPreviewDialog = true"
          />
          <Button
            icon="pi pi-pencil"
            size="small"
            severity="secondary"
            text
            @click="openEdit(cfg)"
          />
          <Button
            icon="pi pi-trash"
            size="small"
            severity="danger"
            text
            @click="remove(cfg.id)"
          />
          <span class="ml-auto text-xs text-surface-400">
            {{ formatDateTime(cfg.updatedAt) }}
          </span>
        </div>
      </div>
    </div>

    <!-- Create / Edit Dialog -->
    <Dialog
      v-model:visible="showDialog"
      :header="editingItem ? $t('admin_ads.affiliate_settings.dialog_edit_title') : $t('admin_ads.affiliate_settings.dialog_create_title')"
      :style="{ width: '640px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div class="grid grid-cols-2 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_provider') }}</label>
            <Select
              v-model="form.provider"
              :options="PROVIDERS"
              option-label="label"
              option-value="value"
              class="w-full"
            />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_placement') }}</label>
            <Select
              v-model="form.placement"
              :options="PLACEMENTS"
              option-label="label"
              option-value="value"
              class="w-full"
            />
          </div>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_tag_id') }}</label>
          <InputText v-model="form.tagId" class="w-full" :placeholder="$t('admin_ads.affiliate_settings.tag_id_placeholder')" />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_description') }}</label>
          <InputText v-model="form.description" class="w-full" />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_banner_url') }}</label>
          <InputText v-model="form.bannerImageUrl" class="w-full" placeholder="https://..." />
        </div>

        <div class="grid grid-cols-3 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_width') }}</label>
            <InputNumber v-model="form.bannerWidth" class="w-full" :min="0" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_height') }}</label>
            <InputNumber v-model="form.bannerHeight" class="w-full" :min="0" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_priority') }}</label>
            <InputNumber v-model="form.displayPriority" class="w-full" :min="0" />
          </div>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_alt_text') }}</label>
          <InputText v-model="form.altText" class="w-full" />
        </div>

        <div class="grid grid-cols-2 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_start_date') }}</label>
            <InputText v-model="form.activeFrom" type="date" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_ads.affiliate_settings.field_end_date') }}</label>
            <InputText v-model="form.activeUntil" type="date" class="w-full" />
          </div>
        </div>
      </div>

      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
          <Button :label="editingItem ? $t('button.update') : $t('button.create')" @click="save" />
        </div>
      </template>
    </Dialog>

    <!-- Preview Dialog -->
    <Dialog v-model:visible="showPreviewDialog" :header="$t('admin_ads.affiliate_settings.preview_title')" :style="{ width: '520px' }" modal>
      <template v-if="previewItem">
        <p class="mb-3 text-sm text-surface-500">{{ providerLabel(previewItem.provider) }} / {{ placementLabel(previewItem.placement) }}</p>
        <div
          class="flex items-center justify-center rounded border border-dashed border-surface-300 bg-surface-50 p-4 dark:border-surface-600 dark:bg-surface-900"
          :style="{ minHeight: `${previewItem.bannerHeight}px`, maxWidth: `${previewItem.bannerWidth}px` }"
        >
          <img v-if="previewItem.bannerImageUrl" :src="previewItem.bannerImageUrl" :alt="previewItem.altText" :width="previewItem.bannerWidth" :height="previewItem.bannerHeight" class="max-w-full object-contain" >
          <div v-else class="text-center text-surface-400">
            <i class="pi pi-image mb-2 text-3xl" />
            <p class="text-sm">{{ previewItem.bannerWidth }} x {{ previewItem.bannerHeight }}</p>
            <p class="text-xs">{{ $t('admin_ads.affiliate_settings.no_image') }}</p>
          </div>
        </div>
        <p class="mt-3 text-xs text-surface-400">{{ $t('admin_ads.affiliate_settings.card_tag_id') }} <span class="font-mono">{{ previewItem.tagId }}</span></p>
      </template>
    </Dialog>
  </div>
</template>
