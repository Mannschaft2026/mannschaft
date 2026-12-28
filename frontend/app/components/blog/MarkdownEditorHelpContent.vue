<script setup lang="ts">
</script>

<template>
  <div class="flex-1 overflow-y-auto px-4 pb-6 text-xs leading-relaxed text-surface-700">
    <section class="help-section">
      <h4>{{ $t('markdown_editor.help.toc_heading') }}</h4>
      <ol class="help-ol">
        <i18n-t keypath="markdown_editor.help.toc_step1" tag="li" scope="global">
          <template #button><strong>{{ $t('markdown_editor.help.toc_button') }}</strong></template>
        </i18n-t>
        <li>
          {{ $t('markdown_editor.help.toc_step2') }}<br >
          <code>- {{ $t('markdown_editor.help.level1') }}</code><br >
          <code> - {{ $t('markdown_editor.help.level2') }}</code><br >
          <code> - {{ $t('markdown_editor.help.level3') }}</code>
        </li>
        <i18n-t keypath="markdown_editor.help.toc_step3" tag="li" scope="global">
          <template #button><strong>⚡ {{ $t('markdown_editor.toolbar.generate') }}</strong></template>
        </i18n-t>
        <li>{{ $t('markdown_editor.help.toc_step4') }}</li>
        <li>{{ $t('markdown_editor.help.toc_step5') }}</li>
      </ol>
      <div class="help-example">
        <div class="help-example-label">{{ $t('markdown_editor.help.example_input') }}</div>
        <pre>
- {{ $t('markdown_editor.sample.intro') }}
  - {{ $t('markdown_editor.sample.background') }}
  - {{ $t('markdown_editor.sample.purpose') }}
- {{ $t('markdown_editor.sample.main') }}
- {{ $t('markdown_editor.sample.summary') }}</pre
        >
        <div class="help-example-label mt-2">{{ $t('markdown_editor.help.example_output') }}</div>
        <pre>
# {{ $t('markdown_editor.sample.intro') }}
## {{ $t('markdown_editor.sample.background') }}
## {{ $t('markdown_editor.sample.purpose') }}
# {{ $t('markdown_editor.sample.main') }}
# {{ $t('markdown_editor.sample.summary') }}</pre
        >
      </div>
    </section>

    <section class="help-section">
      <h4>{{ $t('markdown_editor.help.sync_heading') }}</h4>
      <p class="mb-2 text-surface-500">
        {{ $t('markdown_editor.help.sync_intro') }}
      </p>
      <table class="help-table">
        <thead>
          <tr>
            <td style="font-weight: 700; color: #15803d">{{ $t('markdown_editor.help.sync_action') }}</td>
            <td style="font-weight: 700; color: #15803d">{{ $t('markdown_editor.help.sync_result') }}</td>
          </tr>
        </thead>
        <tbody>
          <tr>
            <td>{{ $t('markdown_editor.help.sync_add') }}</td>
            <td>{{ $t('markdown_editor.help.sync_add_result') }}</td>
          </tr>
          <tr>
            <td>{{ $t('markdown_editor.help.sync_remove') }}</td>
            <td>{{ $t('markdown_editor.help.sync_remove_result', { marker: $t('markdown_editor.sample.removed') }) }}</td>
          </tr>
          <tr>
            <td>{{ $t('markdown_editor.help.sync_reorder') }}</td>
            <td>{{ $t('markdown_editor.help.sync_reorder_result') }}</td>
          </tr>
          <tr>
            <td>{{ $t('markdown_editor.help.sync_none') }}</td>
            <td>{{ $t('markdown_editor.help.sync_none_result') }}</td>
          </tr>
        </tbody>
      </table>
      <i18n-t keypath="markdown_editor.help.sync_note" tag="p" scope="global" class="mt-2 text-surface-400">
        <template #marker>
          <code>── {{ $t('markdown_editor.sample.removed') }} ──</code>
        </template>
      </i18n-t>
    </section>

    <section class="help-section">
      <h4>{{ $t('markdown_editor.help.cheat_heading') }}</h4>
      <table class="help-table">
        <tr>
          <td><code>**{{ $t('markdown_editor.sample.text') }}**</code></td>
          <td><strong>{{ $t('markdown_editor.help.bold') }}</strong></td>
        </tr>
        <tr>
          <td><code>*{{ $t('markdown_editor.sample.text') }}*</code></td>
          <td><em>{{ $t('markdown_editor.help.italic') }}</em></td>
        </tr>
        <tr>
          <td><code>~~{{ $t('markdown_editor.sample.text') }}~~</code></td>
          <td><del>{{ $t('markdown_editor.help.strike') }}</del></td>
        </tr>
        <tr>
          <td><code># {{ $t('markdown_editor.sample.heading') }}</code></td>
          <td>{{ $t('markdown_editor.toc.level1') }} (H1)</td>
        </tr>
        <tr>
          <td><code>## {{ $t('markdown_editor.sample.heading') }}</code></td>
          <td>{{ $t('markdown_editor.toc.level2') }} (H2)</td>
        </tr>
        <tr>
          <td><code>### {{ $t('markdown_editor.sample.heading') }}</code></td>
          <td>{{ $t('markdown_editor.toc.level3') }} (H3)</td>
        </tr>
        <tr>
          <td><code>- {{ $t('markdown_editor.sample.item') }}</code></td>
          <td>{{ $t('markdown_editor.toolbar.bullet_list') }}</td>
        </tr>
        <tr>
          <td><code>1. {{ $t('markdown_editor.sample.item') }}</code></td>
          <td>{{ $t('markdown_editor.help.numbered') }}</td>
        </tr>
        <tr>
          <td><code>- [ ] {{ $t('markdown_editor.sample.task') }}</code></td>
          <td>{{ $t('markdown_editor.help.checkbox') }}</td>
        </tr>
        <tr>
          <td><code>`{{ $t('markdown_editor.sample.code') }}`</code></td>
          <td>{{ $t('markdown_editor.toolbar.inline_code') }}</td>
        </tr>
        <tr>
          <td><code>> {{ $t('markdown_editor.sample.quote') }}</code></td>
          <td>{{ $t('markdown_editor.help.quote_block') }}</td>
        </tr>
        <tr>
          <td><code>[{{ $t('markdown_editor.sample.characters') }}](URL)</code></td>
          <td>{{ $t('markdown_editor.toolbar.link') }}</td>
        </tr>
        <tr>
          <td><code>![{{ $t('markdown_editor.sample.description') }}](URL)</code></td>
          <td>{{ $t('markdown_editor.toolbar.image') }}</td>
        </tr>
        <tr>
          <td><code>---</code></td>
          <td>{{ $t('markdown_editor.toolbar.rule') }}</td>
        </tr>
      </table>
    </section>

    <section class="help-section">
      <h4>{{ $t('markdown_editor.help.toolbar_heading') }}</h4>
      <div class="space-y-1">
        <div class="help-row">
          <span class="help-badge">B I S</span>{{ $t('markdown_editor.help.tool_style') }}
        </div>
        <div class="help-row"><span class="help-badge">H1 H2 H3</span>{{ $t('markdown_editor.help.tool_heading') }}</div>
        <div class="help-row"><span class="help-badge">{{ $t('markdown_editor.help.tool_list_badge') }}</span>{{ $t('markdown_editor.help.tool_list') }}</div>
        <div class="help-row">
          <span class="help-badge">` / ```</span>{{ $t('markdown_editor.help.tool_code') }}
        </div>
        <div class="help-row"><span class="help-badge">❝</span>{{ $t('markdown_editor.toolbar.quote') }}</div>
        <div class="help-row"><span class="help-badge">🔗 🖼</span>{{ $t('markdown_editor.help.tool_media') }}</div>
        <div class="help-row"><span class="help-badge">⊞</span>{{ $t('markdown_editor.toolbar.table') }}</div>
        <div class="help-row">
          <span class="help-badge">☰</span>{{ $t('markdown_editor.toolbar.insert_toc') }}
        </div>
        <div class="help-row">
          <span class="help-badge">⚡</span
          >{{ $t('markdown_editor.help.tool_generate') }}
        </div>
      </div>
    </section>

    <section class="help-section">
      <h4>{{ $t('markdown_editor.help.shortcut_heading') }}</h4>
      <div class="space-y-1">
        <div class="help-row"><span class="help-badge">{{ $t('markdown_editor.toolbar.ctrl') }}+B</span>{{ $t('markdown_editor.help.bold') }}</div>
        <div class="help-row"><span class="help-badge">{{ $t('markdown_editor.toolbar.ctrl') }}+I</span>{{ $t('markdown_editor.help.italic') }}</div>
        <div class="help-row">
          <span class="help-badge">{{ $t('markdown_editor.toolbar.ctrl') }}+S</span>{{ $t('markdown_editor.help.shortcut_save') }}
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.help-section {
  margin-top: 1.25rem;
}
.help-section h4 {
  font-size: 0.75rem;
  font-weight: 700;
  color: #15803d;
  margin-bottom: 0.5rem;
  padding-bottom: 0.25rem;
  border-bottom: 1px dashed #bbf7d0;
}
.help-ol {
  padding-left: 1.1rem;
  margin: 0;
  color: #374151;
  line-height: 1.9;
}
.help-ol li {
  margin-bottom: 0.25rem;
}
.help-ol code {
  background: #dcfce7;
  color: #15803d;
  padding: 0.05em 0.3em;
  border-radius: 0.25rem;
  font-size: 0.75rem;
  font-family: monospace;
}
.help-example {
  margin-top: 0.5rem;
  border: 1px solid #bbf7d0;
  border-radius: 0.5rem;
  overflow: hidden;
}
.help-example-label {
  background: #dcfce7;
  color: #166534;
  font-size: 0.65rem;
  font-weight: 600;
  padding: 0.2rem 0.5rem;
}
.help-example pre {
  margin: 0;
  padding: 0.4rem 0.6rem;
  background: #f7fef9;
  color: #166534;
  font-size: 0.72rem;
  font-family: monospace;
  line-height: 1.7;
  white-space: pre;
}
.help-table {
  width: 100%;
  border-collapse: collapse;
  margin-top: 0.25rem;
}
.help-table tr:nth-child(even) td {
  background: #f0fdf4;
}
.help-table td {
  padding: 0.25rem 0.4rem;
  font-size: 0.72rem;
  color: #374151;
}
.help-table td:first-child {
  font-family: monospace;
  color: #15803d;
  white-space: nowrap;
  width: 55%;
}
.help-row {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.2rem 0;
  font-size: 0.72rem;
  color: #374151;
}
.help-badge {
  background: #dcfce7;
  color: #15803d;
  border: 1px solid #86efac;
  border-radius: 0.25rem;
  padding: 0.1rem 0.4rem;
  font-size: 0.65rem;
  font-family: monospace;
  font-weight: 600;
  white-space: nowrap;
  flex-shrink: 0;
}
</style>
