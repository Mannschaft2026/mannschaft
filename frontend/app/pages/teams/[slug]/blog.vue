<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const teamId = String(route.params.slug)
// 記事の編集・公開切替・削除は BE がスコープの ADMIN/DEPUTY_ADMIN だけに許す（SYSTEM_ADMIN は含めない）ため、
// canManage には isAdminOrDeputy ではなく BE の scopeAdminOrDeputy と同じ canManageScope を渡す（CMP-261202-1046）。
// メンバー判定はロールシステムに委譲する（全メンバー取得→線形探索のアンチパターンを排除）
const { isMember, canManageScope, loadPermissions } = useRoleAccess('team', teamId)

onMounted(async () => {
  await loadPermissions()
})
</script>

<template>
  <div>
    <div class="mb-4 flex items-center gap-3">
      <PageHeader :title="$t('blog.pageTitle')" />
    </div>
    <BlogPostList scope-type="TEAM" :scope-id="teamId" :can-create="isMember" :can-manage="canManageScope" />
  </div>
</template>
