<script setup lang="ts">
// 安全地将助手 Markdown 转为可阅读的富文本，原始 HTML 始终按文本处理。
import MarkdownIt from 'markdown-it'

defineProps<{ content: string }>()

const markdown = new MarkdownIt({ html: false, linkify: false, breaks: true })
markdown.renderer.rules.link_open = (tokens, index, options, _env, self) => {
  const token = tokens[index]
  token.attrSet('target', '_blank')
  token.attrSet('rel', 'noopener noreferrer')
  return self.renderToken(tokens, index, options)
}
</script>

<template>
  <div class="message-content markdown-content" v-html="markdown.render(content)" />
</template>

<style scoped>
.markdown-content {
  display: block;
  width: fit-content;
  min-width: 0;
  max-width: 100%;
  white-space: normal;
  overflow-wrap: anywhere;
  line-height: 1.75;
}

.markdown-content :deep(:first-child) { margin-top: 0; }
.markdown-content :deep(:last-child) { margin-bottom: 0; }
.markdown-content :deep(p),
.markdown-content :deep(ul),
.markdown-content :deep(ol),
.markdown-content :deep(blockquote),
.markdown-content :deep(pre),
.markdown-content :deep(table) { margin: 0 0 12px; }
.markdown-content :deep(h1),
.markdown-content :deep(h2),
.markdown-content :deep(h3),
.markdown-content :deep(h4) { margin: 15px 0 8px; line-height: 1.45; }
.markdown-content :deep(h1) { font-size: 1.35em; }
.markdown-content :deep(h2) { font-size: 1.2em; }
.markdown-content :deep(h3),
.markdown-content :deep(h4) { font-size: 1.08em; }
.markdown-content :deep(ul),
.markdown-content :deep(ol) { padding-left: 24px; }
.markdown-content :deep(li + li) { margin-top: 4px; }
.markdown-content :deep(blockquote) { border-left: 3px solid #9aabc0; padding-left: 12px; color: #718198; }
.markdown-content :deep(a) { color: #2665cf; text-decoration: underline; overflow-wrap: anywhere; }
.markdown-content :deep(code) { background: #e9eef5; border-radius: 3px; padding: 2px 5px; }
.markdown-content :deep(pre) { max-width: 100%; overflow-x: auto; padding: 12px; background: #e9eef5; border-radius: 5px; white-space: pre; }
.markdown-content :deep(pre code) { padding: 0; background: transparent; white-space: pre; overflow-wrap: normal; }
.markdown-content :deep(table) { display: block; width: max-content; max-width: 100%; overflow-x: auto; border-collapse: collapse; }
.markdown-content :deep(th),
.markdown-content :deep(td) { padding: 7px 10px; border: 1px solid #cbd5e1; text-align: left; }
.markdown-content :deep(th) { background: #e9eef5; }
:root[data-theme="dark"] .markdown-content :deep(blockquote) { color: #a8b6ca; }
:root[data-theme="dark"] .markdown-content :deep(code),
:root[data-theme="dark"] .markdown-content :deep(pre),
:root[data-theme="dark"] .markdown-content :deep(th) { background: #1c2b40; }
:root[data-theme="dark"] .markdown-content :deep(td),
:root[data-theme="dark"] .markdown-content :deep(th) { border-color: #44546b; }
</style>
