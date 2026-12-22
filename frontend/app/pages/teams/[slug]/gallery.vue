<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
// ルートの slug は同じページインスタンスのまま変わりうるので、固定値でなく算出にする
const teamSlug = computed(() => String(route.params.slug))
</script>

<template>
  <div>
    <div class="mb-4 flex items-center gap-3">
      <PageHeader :title="$t('gallery.title')" />
    </div>
    <GalleryAlbumGrid scope-type="TEAM" :scope-id="teamSlug" />
  </div>
</template>
