<script setup lang="ts">
const props = defineProps<{
  modelValue: string
}>()
const emit = defineEmits<{
  'update:modelValue': [value: string]
}>()

const { t } = useI18n()

const modelValueRef = computed(() => props.modelValue)

const {
  textareaRef,
  previewPaneRef,
  headings,
  jumpToHeading,
  charCount,
  lineCount,
  previewHtml,
  wrap,
  insertLinePrefix,
  insertBlock,
  insertTocBlock,
  hasTocBlock,
  generateHeadingsFromToc,
  onKeydown,
} = useMarkdownEditor(modelValueRef, (_, v) => emit('update:modelValue', v))

const showPreview = ref(false)
const showToc = ref(true)
const showHelp = ref(false)
const isDesktop = useMediaQuery('(min-width: 1024px)')

interface ToolbarBtn {
  emoji?: string
  icon?: string
  label?: string
  title: string
  action: () => void
  color: string
  dividerAfter?: boolean
  disabled?: boolean | Ref<boolean>
}

/** 表の見本（3列・1行） */
function tableTemplate(): string {
  const columns = [1, 2, 3].map((n) => t('markdown_editor.sample.column', { n }))
  const cells = columns.map(() => t('markdown_editor.sample.cell'))
  return `| ${columns.join(' | ')} |\n| --- | --- | --- |\n| ${cells.join(' | ')} |\n`
}

/** 空の入力欄に出す書き方の見本 */
const placeholder = computed(() =>
  [
    t('markdown_editor.sample.start'),
    '',
    `# ${t('markdown_editor.sample.heading_tip')}`,
    t('markdown_editor.sample.style_tip', { bold: t('markdown_editor.help.bold'), italic: t('markdown_editor.help.italic') }),
    `- ${t('markdown_editor.sample.list_tip')}`,
    '```',
    t('markdown_editor.sample.code_tip'),
    '```',
  ].join('\n'),
)

const toolbarButtons = computed<ToolbarBtn[]>(() => [
  {
    label: 'B',
    title: t('markdown_editor.toolbar.bold'),
    color: 'text-green-700',
    action: () => wrap('**', '**', t('markdown_editor.sample.bold_text')),
  },
  {
    label: 'I',
    title: t('markdown_editor.toolbar.italic'),
    color: 'text-emerald-600',
    action: () => wrap('*', '*', t('markdown_editor.sample.italic_text')),
  },
  {
    label: 'S',
    title: t('markdown_editor.toolbar.strike'),
    color: 'text-teal-500',
    action: () => wrap('~~', '~~', t('markdown_editor.sample.strike_text')),
    dividerAfter: true,
  },
  { label: 'H1', title: t('markdown_editor.toolbar.heading1'), color: 'text-green-800', action: () => insertLinePrefix('# ') },
  { label: 'H2', title: t('markdown_editor.toolbar.heading2'), color: 'text-green-700', action: () => insertLinePrefix('## ') },
  {
    label: 'H3',
    title: t('markdown_editor.toolbar.heading3'),
    color: 'text-green-600',
    action: () => insertLinePrefix('### '),
    dividerAfter: true,
  },
  {
    icon: 'pi pi-list',
    label: '',
    title: t('markdown_editor.toolbar.bullet_list'),
    color: 'text-teal-600',
    action: () => insertLinePrefix('- '),
  },
  {
    emoji: '1.',
    title: t('markdown_editor.toolbar.numbered_list'),
    color: 'text-teal-700',
    action: () => insertLinePrefix('1. '),
  },
  {
    emoji: '☑',
    title: t('markdown_editor.toolbar.check_list'),
    color: 'text-green-600',
    action: () => insertLinePrefix('- [ ] '),
    dividerAfter: true,
  },
  {
    icon: 'pi pi-code',
    label: '',
    title: t('markdown_editor.toolbar.inline_code'),
    color: 'text-amber-600',
    action: () => wrap('`', '`', t('markdown_editor.sample.code')),
  },
  {
    label: '```',
    title: t('markdown_editor.toolbar.code_block'),
    color: 'text-amber-700',
    action: () => insertBlock(`\`\`\`\n${t('markdown_editor.sample.code_here')}\n\`\`\`\n`),
    dividerAfter: true,
  },
  { label: '❝', title: t('markdown_editor.toolbar.quote'), color: 'text-lime-600', action: () => insertLinePrefix('> ') },
  {
    icon: 'pi pi-link',
    label: '',
    title: t('markdown_editor.toolbar.link'),
    color: 'text-sky-500',
    action: () => wrap('[', '](https://)', t('markdown_editor.sample.link_text')),
  },
  {
    icon: 'pi pi-image',
    label: '',
    title: t('markdown_editor.toolbar.image'),
    color: 'text-blue-500',
    action: () => wrap('![', `](https://${t('markdown_editor.sample.image_url')})`, t('markdown_editor.sample.alt_text')),
  },
  {
    emoji: '⊞',
    title: t('markdown_editor.toolbar.table'),
    color: 'text-indigo-500',
    action: () => insertBlock(tableTemplate()),
  },
  {
    label: '—',
    title: t('markdown_editor.toolbar.rule'),
    color: 'text-surface-400',
    action: () => insertBlock('\n---\n'),
    dividerAfter: true,
  },
  {
    label: '☰',
    title: t('markdown_editor.toolbar.insert_toc'),
    color: 'text-green-700',
    action: () => insertTocBlock(),
    disabled: hasTocBlock,
  },
])

const previewComponentRef = ref<{ rootRef: HTMLElement | null } | null>(null)

watch(
  () => previewComponentRef.value?.rootRef,
  (el) => {
    previewPaneRef.value = el ?? null
  },
)

function handleJumpToHeading(heading: { level: number; text: string; lineIndex: number; id: string }) {
  jumpToHeading(heading, showPreview)
}
</script>

<template>
  <!-- relative: 使い方パネルをエディタの中に収める（無いとページ全体に広がり、閉じるボタンがヘッダーに隠れる） -->
  <div class="editor-root relative flex flex-col overflow-hidden rounded-2xl shadow-lg">
    <MarkdownEditorToolbar
      :buttons="toolbarButtons"
      :show-toc="showToc"
      :show-preview="showPreview"
      :show-help="showHelp"
      :has-toc-block="hasTocBlock"
      :char-count="charCount"
      :line-count="lineCount"
      @update:show-toc="showToc = $event"
      @update:show-preview="showPreview = $event"
      @update:show-help="showHelp = $event"
      @generate-headings="generateHeadingsFromToc"
    />

    <div
      class="body-area flex flex-1 overflow-hidden"
      :class="isDesktop && showPreview ? 'split-mode' : ''"
    >
      <MarkdownEditorToc
        :headings="headings"
        :show-toc="showToc"
        @update:show-toc="showToc = $event"
        @jump-to-heading="handleJumpToHeading"
      />

      <div
        class="editor-pane flex flex-1 flex-col transition-all duration-300"
        :class="{ 'pane-hidden': !isDesktop && showPreview }"
      >
        <textarea
          ref="textareaRef"
          :value="modelValue"
          :placeholder="placeholder"
          class="editor-textarea flex-1 resize-none p-5 font-mono text-sm leading-relaxed outline-none"
          style="min-height: 480px"
          @input="emit('update:modelValue', ($event.target as HTMLTextAreaElement).value)"
          @keydown="onKeydown"
        />
      </div>

      <Transition name="preview-slide">
        <MarkdownEditorPreview
          v-show="showPreview"
          ref="previewComponentRef"
          :html="previewHtml"
          :is-desktop="isDesktop"
          @close="showPreview = false"
        />
      </Transition>
    </div>

    <div class="footer px-3 py-1.5 text-right text-xs text-surface-400 lg:hidden">
      {{ $t('markdown_editor.toolbar.chars', { count: charCount }) }}
    </div>

    <MarkdownEditorHelp :show-help="showHelp" @update:show-help="showHelp = $event" />
  </div>
</template>

<style scoped>
.editor-root {
  background: #ffffff;
  border: 1.5px solid #bbf7d0;
}
:global(.dark) .editor-root {
  background: #0f1f14;
  border-color: #166534;
}

.body-area {
  position: relative;
}

.editor-textarea {
  background: #fefffe;
  color: #1a2e1e;
  caret-color: #16a34a;
}
:global(.dark) .editor-textarea {
  background: #0a160d;
  color: #d1fae5;
}
.editor-textarea::placeholder {
  color: #86efac;
  font-style: italic;
}
.editor-textarea:focus {
  background: #fffffe;
}

.pane-hidden {
  display: none;
}

.preview-slide-enter-active,
.preview-slide-leave-active {
  transition: all 0.28s cubic-bezier(0.4, 0, 0.2, 1);
}
.preview-slide-enter-from,
.preview-slide-leave-to {
  opacity: 0;
  transform: translateX(16px);
}

.footer {
  background: #f0fdf4;
  border-top: 1px solid #bbf7d0;
}
</style>
