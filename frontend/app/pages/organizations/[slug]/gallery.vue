<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
// ルートの slug は同じページインスタンスのまま変わりうるので、固定値でなく算出にする
const orgSlug = computed(() => String(route.params.slug))
</script>

<template>
  <div>
    <div class="mb-4">
      <PageHeader :title="$t('gallery.title')" />
    </div>
    <GalleryAlbumGrid scope-type="ORGANIZATION" :scope-id="orgSlug" />
  </div>
</template>
