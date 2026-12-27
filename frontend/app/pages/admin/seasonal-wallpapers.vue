<script setup lang="ts">
import type { WallpaperCategory, WallpaperResponse, WallpaperTemplateOption } from '~/types/system-admin'

definePageMeta({ middleware: ['auth', 'system-admin'] })

/** BE の upload-url が受け付ける形式・サイズと一致させる。 */
const ALLOWED_TYPES = ['image/jpeg', 'image/png', 'image/webp']
const MAX_BYTES = 10 * 1024 * 1024
/** 全テンプレート共通を表す slug。 */
const COMMON_SLUG = '*'
/** 利用者側の壁紙一覧はこの slug 固定で読むので、テンプレート一覧に無くても選べるようにする。 */
const FAMILY_SLUG = 'family'
const CATEGORIES: WallpaperCategory[] = ['DEFAULT', 'SEASONAL', 'FUN']

const { t } = useI18n()
const wallpaperApi = useTemplateWallpaperApi()
const { success, error: showError } = useNotification()
const { confirmAction } = useConfirmDialog()

const items = ref<WallpaperResponse[]>([])
const templates = ref<WallpaperTemplateOption[]>([])
const loading = ref(true)
const loadError = ref<unknown>(null)
const showDialog = ref(false)
const previewItem = ref<WallpaperResponse | null>(null)
const showPreview = ref(false)
const saving = ref(false)
const submitted = ref(false)

const form = ref({ name: '', templateSlug: '', category: 'SEASONAL' as WallpaperCategory, sortOrder: 0 })
const imageFile = ref<File | null>(null)
const imagePreview = ref('')
const imageError = ref('')
const imageInput = ref<HTMLInputElement | null>(null)

function categoryLabel(category: WallpaperCategory): string {
  return t(`admin_catalog.seasonal_wallpapers.category_${category.toLowerCase()}`)
}

const categoryOptions = computed(() => CATEGORIES.map((value) => ({ label: categoryLabel(value), value })))

const slugOptions = computed(() => {
  const options = templates.value.map((tpl) => ({ label: `${tpl.name} (${tpl.slug})`, value: tpl.slug }))
  if (!options.some((option) => option.value === FAMILY_SLUG)) {
    options.unshift({ label: FAMILY_SLUG, value: FAMILY_SLUG })
  }
  return [{ label: t('admin_catalog.seasonal_wallpapers.slug_common'), value: COMMON_SLUG }, ...options]
})

/** 選択肢に無い slug（削除済みのテンプレートなど）は、そのまま出す。 */
function slugLabel(slug: string): string {
  return slugOptions.value.find((option) => option.value === slug)?.label ?? slug
}

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const [wallpapers, templateList] = await Promise.all([
      wallpaperApi.getTemplateWallpapers(),
      wallpaperApi.getWallpaperTemplateOptions(),
    ])
    items.value = wallpapers.data
    templates.value = templateList.data
  } catch (e) {
    loadError.value = e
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

function clearImage() {
  if (imagePreview.value) URL.revokeObjectURL(imagePreview.value)
  imagePreview.value = ''
  imageFile.value = null
}

function openCreate() {
  form.value = { name: '', templateSlug: '', category: 'SEASONAL', sortOrder: 0 }
  clearImage()
  imageError.value = ''
  submitted.value = false
  showDialog.value = true
}

function openPreview(item: WallpaperResponse) {
  previewItem.value = item
  showPreview.value = true
}

function onFileSelect(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  clearImage()
  imageError.value = ''
  if (!file) return

  if (!ALLOWED_TYPES.includes(file.type)) {
    imageError.value = t('admin_catalog.seasonal_wallpapers.image_type_invalid')
  } else if (file.size <= 0 || file.size > MAX_BYTES) {
    imageError.value = t('admin_catalog.seasonal_wallpapers.image_size_invalid')
  }
  if (imageError.value) {
    input.value = ''
    return
  }
  imageFile.value = file
  imagePreview.value = URL.createObjectURL(file)
}

/** 拡張子だけ画像のファイルは type では見分けられないので、プレビューを開けたかで確かめる。 */
function onPreviewError() {
  clearImage()
  if (imageInput.value) imageInput.value.value = ''
  imageError.value = t('admin_catalog.seasonal_wallpapers.image_type_invalid')
}

async function save() {
  submitted.value = true
  const file = imageFile.value
  if (!form.value.name.trim() || !form.value.templateSlug || !file) return

  saving.value = true
  try {
    let key: string
    try {
      key = await wallpaperApi.uploadTemplateWallpaperImage(file)
    } catch {
      showError(t('admin_catalog.seasonal_wallpapers.upload_failed'))
      return
    }
    try {
      await wallpaperApi.createTemplateWallpaper({
        ...form.value,
        imageUrl: key,
        thumbnailUrl: key,
      })
    } catch {
      showError(t('admin_catalog.seasonal_wallpapers.create_failed'))
      return
    }
    success(t('admin_catalog.seasonal_wallpapers.created'))
    showDialog.value = false
    await load()
  } finally {
    saving.value = false
  }
}

async function toggleActive(item: WallpaperResponse) {
  try {
    await wallpaperApi.updateTemplateWallpaperStatus(item.id, !item.active)
    success(
      item.active
        ? t('admin_catalog.seasonal_wallpapers.unpublish_done')
        : t('admin_catalog.seasonal_wallpapers.publish_done'),
    )
    await load()
  } catch {
    showError(t('admin_catalog.seasonal_wallpapers.toggle_failed'))
    // ToggleSwitch は内部状態を持ち、modelValue が変わらないと戻らない。一覧を取り直して作り直す
    await load()
  }
}

async function remove(item: WallpaperResponse) {
  try {
    await wallpaperApi.deleteTemplateWallpaper(item.id)
    success(t('admin_catalog.seasonal_wallpapers.deleted'))
    await load()
  } catch {
    showError(t('admin_catalog.seasonal_wallpapers.delete_failed'))
    // 他の人が先に消した場合などに一覧を実際の状態へ合わせる
    await load()
  }
}

function confirmRemove(item: WallpaperResponse) {
  confirmAction({
    header: t('admin_catalog.seasonal_wallpapers.delete_confirm_header'),
    message: t('admin_catalog.seasonal_wallpapers.delete_confirm_message', { name: item.name }),
    onAccept: () => remove(item),
  })
}

onBeforeUnmount(clearImage)
onMounted(load)
</script>

<template>
  <div class="mx-auto max-w-6xl">
    <div class="mb-4 flex flex-wrap items-center justify-between gap-2">
      <PageHeader :title="$t('admin_catalog.seasonal_wallpapers.title')" />
      <Button :label="$t('admin_catalog.seasonal_wallpapers.create_new')" icon="pi pi-plus" @click="openCreate" />
    </div>

    <PageLoading v-if="loading" />

    <DashboardErrorState
      v-else-if="loadError"
      :error="loadError"
      :title="$t('admin_catalog.seasonal_wallpapers.load_failed')"
      testid="admin-wallpapers-error-state"
      @retry="load"
    />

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
            <Tag :value="categoryLabel(item.category)" severity="info" class="text-xs" data-testid="wallpaper-category" />
            <span>{{ $t('admin_catalog.seasonal_wallpapers.order_value', { order: item.sortOrder }) }}</span>
          </div>

          <div class="flex items-center justify-between">
            <ToggleSwitch
              :model-value="item.active"
              :aria-label="`${$t('admin_catalog.seasonal_wallpapers.state')}: ${item.name}`"
              @update:model-value="() => toggleActive(item)"
            />
            <div class="flex gap-1">
              <Button
                icon="pi pi-eye"
                size="small"
                severity="secondary"
                text
                :aria-label="$t('admin_catalog.seasonal_wallpapers.preview')"
                @click="openPreview(item)"
              />
              <Button
                icon="pi pi-trash"
                size="small"
                severity="danger"
                text
                :aria-label="$t('button.delete')"
                data-testid="wallpaper-delete"
                @click="confirmRemove(item)"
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
      :style="{ width: 'min(560px, 95vw)' }"
      modal
    >
      <div class="flex flex-col gap-4">
        <div>
          <label class="mb-1 block text-sm font-medium" for="wallpaper-name">{{ $t('admin_catalog.seasonal_wallpapers.name') }}<span class="ml-1 text-red-500" aria-hidden="true">*</span></label>
          <InputText
            id="wallpaper-name"
            v-model="form.name"
            class="w-full"
            maxlength="100"
            required
            :invalid="submitted && !form.name.trim()"
            :placeholder="$t('admin_catalog.seasonal_wallpapers.name_placeholder')"
          />
          <small v-if="submitted && !form.name.trim()" class="text-red-500" data-testid="wallpaper-name-error">
            {{ $t('admin_catalog.seasonal_wallpapers.name_required') }}
          </small>
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium" for="wallpaper-image">{{ $t('admin_catalog.seasonal_wallpapers.image_upload') }}<span class="ml-1 text-red-500" aria-hidden="true">*</span></label>
          <input
            id="wallpaper-image"
            ref="imageInput"
            type="file"
            accept="image/jpeg,image/png,image/webp"
            required
            class="block w-full text-sm text-surface-500 file:mr-4 file:rounded file:border-0 file:bg-primary-50 file:px-4 file:py-2 file:text-sm file:font-semibold file:text-primary-700 hover:file:bg-primary-100 dark:file:bg-primary-900 dark:file:text-primary-300"
            @change="onFileSelect"
          >
          <small class="block text-surface-500">{{ $t('admin_catalog.seasonal_wallpapers.image_hint') }}</small>
          <small v-if="imageError || (submitted && !imageFile)" class="block text-red-500" data-testid="wallpaper-image-error">
            {{ imageError || $t('admin_catalog.seasonal_wallpapers.image_required') }}
          </small>
        </div>

        <div v-if="imagePreview" class="overflow-hidden rounded-lg border border-surface-200">
          <img
            :src="imagePreview"
            :alt="$t('admin_catalog.seasonal_wallpapers.preview')"
            class="h-40 w-full object-cover"
            @error="onPreviewError"
          >
        </div>

        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.template_slug') }}<span class="ml-1 text-red-500" aria-hidden="true">*</span></label>
          <Select
            v-model="form.templateSlug"
            :options="slugOptions"
            option-label="label"
            option-value="value"
            class="w-full"
            data-testid="wallpaper-slug"
            :invalid="submitted && !form.templateSlug"
            :aria-label="$t('admin_catalog.seasonal_wallpapers.template_slug')"
            :placeholder="$t('admin_catalog.seasonal_wallpapers.template_slug_placeholder')"
          />
          <small v-if="submitted && !form.templateSlug" class="text-red-500" data-testid="wallpaper-slug-error">
            {{ $t('admin_catalog.seasonal_wallpapers.slug_required') }}
          </small>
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
              data-testid="wallpaper-category-select"
            />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">{{ $t('admin_catalog.seasonal_wallpapers.sort_order') }}</label>
            <InputNumber v-model="form.sortOrder" class="w-full" :min="0" />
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
      :style="{ width: 'min(720px, 95vw)' }"
      modal
    >
      <div v-if="previewItem" class="flex flex-col gap-4">
        <img
          :src="previewItem.imageUrl"
          :alt="previewItem.name"
          class="w-full rounded-lg object-contain"
        >
        <div class="grid grid-cols-2 gap-2 text-sm">
          <div><span class="font-medium">{{ $t('admin_catalog.seasonal_wallpapers.category') }}:</span> {{ categoryLabel(previewItem.category) }}</div>
          <div><span class="font-medium">{{ $t('admin_catalog.seasonal_wallpapers.template_slug') }}:</span> {{ slugLabel(previewItem.templateSlug) }}</div>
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
