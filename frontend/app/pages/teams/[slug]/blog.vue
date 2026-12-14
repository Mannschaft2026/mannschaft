<script setup lang="ts">
definePageMeta({ middleware: 'auth' })
const route = useRoute()
const teamId = String(route.params.slug)
// 記事の編集・公開切替・削除は BE がスコープの ADMIN/DEPUTY_ADMIN だけに許す（SYSTEM_ADMIN は含めない）ため、
// canManage には isAdminOrDeputy ではなく BE の scopeAdminOrDeputy と同じ canManageScope を渡す（CMP-261202-1046）。
// メンバー判定はロールシステムに委譲する（全メンバー取得→線形探索のアンチパターンを排除）
const { isMember, canManageScope, isScopeAdmin, can, loadPermissions } = useRoleAccess('team', teamId)
// 記事の作成・編集・公開切替・削除はスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）だけ。
// 作者本人でも MEMBER は BE の書込の門で 403 になるため出さない（掲載申請モデル。CMP-261207-0832）。
// タグの更新・削除は従来どおり ADMIN/DEPUTY_ADMIN（canManageScope）。
const canWriteBlog = computed(() => canManageScope.value && (isScopeAdmin.value || can('MANAGE_CONTENT')))

onMounted(async () => {
  await loadPermissions()
})
</script>

<template>
  <div>
    <div class="mb-4 flex items-center gap-3">
      <PageHeader :title="$t('blog.pageTitle')" />
    </div>
    <BlogPostList scope-type="TEAM" :scope-id="teamId" :can-create="isMember" :can-manage="canWriteBlog" :can-manage-tags="canManageScope" />
  </div>
</template>
