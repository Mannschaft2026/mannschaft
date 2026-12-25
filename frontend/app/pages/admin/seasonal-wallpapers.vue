<script setup lang="ts">
import type { WallpaperResponse, CreateWallpaperRequest } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

const { t } = useI18n()
const systemAdminApi = useSystemAdminApi()
const { success, error: showError } = useNotification()

const items = ref<WallpaperResponse[]>([])
const loading = ref(true)
const showDialog = ref(false)
const previewItem = ref<WallpaperResponse | null>(null)
const showPreview = ref(false)
const saving = ref(false)

const form = ref<CreateWallpaperRequest & { startDate?: Date; endDate?: Date }>({
  name: '',
  imageUrl: '',
  thumbnailUrl: '',
  templateSlug: '',
  category: 'SEASONAL',
  sortOrder: 0,
})

const categoryOptions = computed(() => [
  { label: t('admin_catalog.seasonal_wallpapers.category_seasonal'), value: 'SEASONAL' },
  { label: t('admin_catalog.seasonal_wallpapers.category_event'), value: 'EVENT' },
  { label: t('admin_catalog.seasonal_wallpapers.category_limited'), value: 'LIMITED' },
])

async function load() {
  loading.value = true
  try {
    const res = await systemAdminApi.getTemplateWallpapers()
    items.value = res.data
  } catch {
    showError(t('admin_catalog.seasonal_wallpapers.load_failed'))
  } finally {
    loading.value = false
  }
}

function statusLabel(item: WallpaperResponse): string {
  return item.active ? t('admin_catalog.seasonal_wallpapers.published') : t('admin_catalog.seasonal_wallpapers.unpublished')
}

function statusSeverity(item: WallpaperResponse): 'success' | 'secondary' {
  return item.active ? 'success' : 'secondary'
}

function openCreate() {
  form.value = {
    name: '',
    imageUrl: '',
    thumbnailUrl: '',
    templateSlug: '',
    category: 'SEASONAL',
    sortOrder: 0,
  }
  showDialog.value = true
}

function openPreview(item: WallpaperResponse) {
  previewItem.value = item
  showPreview.value = true
}

function onFileSelect(event: Event) {
  const target = event.target as HTMLInputElement
  const file = target.files?.[0]
  if (!file) return

  const reader = new FileReader()
  reader.onload = (e) => {
    const dataUrl = e.target?.result as string
    form.value.imageUrl = dataUrl
    form.value.thumbnailUrl = dataUrl
  }
  reader.readAsDataURL(file)
}

async function save() {
  if (!form.value.name || !form.value.imageUrl) {
    showError(t('admin_catalog.seasonal_wallpapers.required'))
    return
  }
  saving.value = true
  try {
    const body: CreateWallpaperRequest = {
      templateSlug: form.value.templateSlug || undefined,
      name: form.value.name,
      imageUrl: form.value.imageUrl,
      thumbnailUrl: form.value.thumbnailUrl || form.value.imageUrl,
      category: form.value.category,
      sortOrder: form.value.sortOrder,
    }
    await systemAdminApi.createTemplateWallpaper(body)
    success(t('admin_catalog.seasonal_wallpapers.created'))
    showDialog.value = false
    await load()
  } catch {
    showError(t('admin_catalog.seasonal_wallpapers.create_failed'))
  } finally {
    saving.value = false
  }
}

async function toggleActive(item: WallpaperResponse) {
  try {
    if (item.active) {
      await systemAdminApi.deleteTemplateWallpaper(item.id)
      success(t('admin_catalog.seasonal_wallpapers.unpublish_done'))
    } else {
      await systemAdminApi.createTemplateWallpaper({
        templateSlug: item.templateSlug,
        name: item.name,
        imageUrl: item.imageUrl,
        thumbnailUrl: item.thumbnailUrl,
        category: item.category,
        sortOrder: item.sortOrder,
      })
      success(t('admin_catalog.seasonal_wallpapers.publish_done'))
    }
    await load()
  } catch {
    showError(t('admin_catalog.seasonal_wallpapers.toggle_failed'))
  }
}

async function remove(id: number) {
  try {
    await systemAdminApi.deleteTemplateWallpaper(id)
    success(t('admin_catalog.seasonal_wallpapers.deleted'))
    await load()
  } catch {
    showError(t('admin_catalog.seasonal_wallpapers.delete_failed'))
  }
}

onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="$t('admin_catalog.seasonal_wallpapers.title')" />
      <Button :label="$t('admin_catalog.seasonal_wallpapers.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <div v-else-if="items.length === 0" class="py-12 text-center text-surface-500">
      {{ $t('admin_catalog.seasonal_wallpapers.empty') }}
    </div>

    <div v-else class="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-3">
      <div
        v-for="item in items"
        :key="item.id"
        class="overflow-hidden rounded-lg border border-surface-200 bg-white shadow-sm dark:border-surface-700 dark:bg-surface-800"
      >
        <div
          class="relative h-40 cursor-pointer bg-surface-100 dark:bg-surface-700"
          @click="openPreview(item)"
        >
          <img
            v-if="item.thumbnailUrl"
            :src="item.thumbnailUrl"
            :alt="item.name"
            class="size-full object-cover"
          >
          <div
            v-else
            class="flex size-full items-center justify-center text-surface-400"
          >
            <i class="pi pi-image text-4xl" />
          </div>
          <Tag
            :value="statusLabel(item)"
            :severity="statusSeverity(item)"
            class="absolute right-2 top-2"
          />
        </div>

        <div class="p-3">
          <h3 class="mb-1 truncate text-sm font-semibold">{{ item.name }}</h3>
          <div class="mb-2 flex items-center gap-2 text-xs text-surface-500">
            <Tag :value="item.category" severity="info" class="text-xs" />
            <span>{{ $t('admin_catalog.seasonal_wallpapers.order_value', { order: item.sortOrder }) }}</span>
          </div>

          <div class="flex items-center justify-between">
            <ToggleSwitch
              :model-value="item.active"
              @update:model-value="() => toggleActive(item)"
            />
            <div class="flex gap-1">
              <Button
                icon="pi pi-eye"
                size="small"
                severity="secondary"
                text
                @click="openPreview(item)"
              />
              <Button
                icon="pi pi-trash"
                size="small"
                severity="danger"
                text
                @click="remove(item.id)"
              />
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- Create Dialog -->
    <Dialog
      v-model:visible="showDialog"
      :header="$t('admin_catalog.seasonal_wallpapers.dialog_title')"
      :style="{ width: '560px' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.name') }}</label>
          <InputText v-model="form.name" class="w-full" :placeholder="$t('admin_catalog.seasonal_wallpapers.name_placeholder')" />
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.image_upload') }}</label>
          <input
            type="file"
            accept="image/*"
            class="block w-full text-sm text-surface-500 file:mr-4 file:rounded file:border-0 file:bg-primary-50 file:px-4 file:py-2 file:text-sm file:font-semibold file:text-primary-700 hover:file:bg-primary-100 dark:file:bg-primary-900 dark:file:text-primary-300"
            @change="onFileSelect"
          >
        </div>

        <div v-if="form.imageUrl" class="overflow-hidden rounded-lg border border-surface-200">
          <img
            :src="form.imageUrl"
            :alt="$t('admin_catalog.seasonal_wallpapers.preview')"
            class="h-40 w-full object-cover"
          >
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.template_slug') }}</label>
          <InputText v-model="form.templateSlug" class="w-full" :placeholder="$t('admin_catalog.seasonal_wallpapers.template_slug_placeholder')" />
        </div>

        <div class="grid grid-cols-2 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.category') }}</label>
            <Select
              v-model="form.category"
              :options="categoryOptions"
              option-label="label"
              option-value="value"
              class="w-full"
            />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.sort_order') }}</label>
            <InputNumber v-model="form.sortOrder" class="w-full" :min="0" />
          </div>
        </div>

        <div class="grid grid-cols-2 gap-4">
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.start_date') }}</label>
            <DatePicker v-model="form.startDate" class="w-full" date-format="yy-mm-dd" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.end_date') }}</label>
            <DatePicker v-model="form.endDate" class="w-full" date-format="yy-mm-dd" />
          </div>
        </div>
      </div>

      <template #footer>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" @click="showDialog = false" />
          <Button :label="$t('button.create')" :loading="saving" @click="save" />
        </div>
      </template>
    </Dialog>

    <!-- Preview Dialog -->
    <Dialog
      v-model:visible="showPreview"
      :header="previewItem?.name ?? $t('admin_catalog.seasonal_wallpapers.preview')"
      :style="{ width: '720px' }"
      modal
    >
      <div v-if="previewItem" class="flex flex-col gap-4">
        <img
          :src="previewItem.imageUrl"
          :alt="previewItem.name"
          class="w-full rounded-lg object-contain"
        >
        <div class="grid grid-cols-2 gap-2 text-sm">
          <div><span class="font-medium">{{ $t('admin_catalog.seasonal_wallpapers.category') }}:</span> {{ previewItem.category }}</div>
          <div><span class="font-medium">{{ $t('admin_catalog.seasonal_wallpapers.slug') }}:</span> {{ previewItem.templateSlug }}</div>
          <div><span class="font-medium">{{ $t('admin_catalog.seasonal_wallpapers.sort_order') }}:</span> {{ previewItem.sortOrder }}</div>
          <div>
            <span class="font-medium">{{ $t('admin_catalog.seasonal_wallpapers.state') }}:</span>
            <Tag
              :value="statusLabel(previewItem)"
              :severity="statusSeverity(previewItem)"
              class="ml-1"
            />
          </div>
        </div>
      </div>
    </Dialog>
  </div>
</template>
