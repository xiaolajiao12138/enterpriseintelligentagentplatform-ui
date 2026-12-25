<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import Icon from './Icon.vue'
import UiSelect from './UiSelect.vue'
import { isDefaultSchema, isObject, parseSchemaJson, rowsFromSchema, schemaFromRows, validateDescriptionOverride, validateParameterSchema } from '../lib/toolParameters.mjs'
import type { Json } from '../lib/types'

const props = withDefaults(defineProps<{
  modelValue?: any; label?: string; readonly?: boolean; saving?: boolean
  fixed?: boolean; baseSchema?: any; allowAdd?: boolean
}>(), { label: '模型输入参数', readonly: false, saving: false, fixed: false, allowAdd: true })
const emit = defineEmits<{ 'update:modelValue': [value: any]; valid: [value: boolean]; rename: [previous: string, next: string] }>()
const root = ref<any>({ type: 'object', properties: {} }), rows = ref<Json[]>([]), rawText = ref(''), rawError = ref(''), formErrors = ref<string[]>([])
let sequence = 0, serialized = ''
const defaultMode = computed(() => props.fixed && isDefaultSchema(props.modelValue))
const baseReady = computed(() => !props.fixed || isObject(props.baseSchema))
const locked = computed(() => props.readonly || props.saving || !baseReady.value)
const formLocked = computed(() => locked.value || defaultMode.value || !!rawError.value)
const errors = computed<string[]>(() => [
  ...formErrors.value, ...(rawError.value ? [rawError.value] : []),
  ...(props.fixed ? validateDescriptionOverride(props.baseSchema, props.modelValue) : validateParameterSchema(root.value)),
])
watch(errors, value => emit('valid', !value.length), { immediate: true, deep: true })
watch(() => props.fixed && isDefaultSchema(props.modelValue) ? props.baseSchema : props.modelValue, value => {
  const schema = isDefaultSchema(value) ? { type: 'object', properties: {} } : value
  if (JSON.stringify(schema) === serialized) return
  hydrate(schema)
}, { immediate: true, deep: true })

function hydrate(schema: any) {
  root.value = JSON.parse(JSON.stringify(schema))
  serialized = JSON.stringify(schema)
  rows.value = rowsFromSchema(schema).map(row => ({ ...row, id: ++sequence }))
  rawText.value = JSON.stringify(schema, null, 2); rawError.value = ''; formErrors.value = []
}
function commitRows() {
  const result = schemaFromRows(root.value, rows.value)
  formErrors.value = result.errors
  if (result.errors.length) return
  root.value = result.schema; serialized = JSON.stringify(result.schema)
  rawText.value = JSON.stringify(result.schema, null, 2)
  emit('update:modelValue', result.schema)
}
function description(row: Json, value: string) {
  row.description = value
  if (row.type === 'advanced' && isObject(row.definition)) row.definition = { ...row.definition, description: value }
  commitRows()
}
function rename(row: Json) {
  if (!row.name.trim() || rows.value.some(other => other.id !== row.id && other.name === row.name)) return
  if (row.originalName && row.originalName !== row.name) emit('rename', row.originalName, row.name)
  row.originalName = row.name
}
function add() {
  rows.value.push({ ...rowsFromSchema({ properties: { '': { type: 'string' } } })[0], id: ++sequence })
  commitRows()
}
function remove(id: number) { rows.value = rows.value.filter(row => row.id !== id); commitRows() }
function selectMode(mode: string) {
  if (props.readonly || props.saving || mode !== 'default' && !baseReady.value) return
  const value = mode === 'default' ? undefined : JSON.parse(JSON.stringify(props.baseSchema))
  hydrate(value ?? props.baseSchema ?? { type: 'object', properties: {} })
  emit('update:modelValue', value)
}
function advanced(event: Event) {
  const text = (event.target as HTMLTextAreaElement).value
  rawText.value = text
  try {
    const value = parseSchemaJson(text)
    if (!isObject(value)) { rawError.value = '输入参数 Schema 必须为 JSON 对象'; return }
    rawError.value = ''; formErrors.value = []; root.value = value; serialized = JSON.stringify(value)
    rows.value = rowsFromSchema(value).map(row => ({ ...row, id: ++sequence }))
    emit('update:modelValue', value)
  } catch (error) { rawError.value = error instanceof Error && error.message.includes('重复') ? error.message : 'JSON 无效，请检查引号、逗号及括号后保存' }
}
const rowErrors = (row: Json, index: number) => errors.value.filter(error => error.startsWith(`参数 ${index + 1}：`) || error.startsWith(`参数.${row.name}：`) || error.startsWith(`参数.${row.name}默认值：`))
</script>

<template>
  <section class="tool-parameters-editor" :aria-label="label">
    <div class="parameter-heading"><strong>{{ label }}</strong><button v-if="!fixed && allowAdd" type="button" class="button small" :disabled="formLocked" @click="add"><Icon name="Plus" />添加参数</button></div>
    <p class="hint">这些参数由模型在调用时填写；固定请求数据请填写静态参数配置。</p>
    <label v-if="fixed" class="field"><span>参数说明来源</span><UiSelect :model-value="defaultMode ? 'default' : 'custom'" :disabled="readonly || saving" @update:model-value="selectMode"><option value="default">默认说明（沿用实现）</option><option value="custom" :disabled="!baseReady">自定义说明覆盖</option></UiSelect><small>类型、必填、默认值与范围由固定实现决定。覆盖仅改变模型看到的说明。</small></label>
    <p v-if="!baseReady" :class="defaultMode ? 'hint' : 'text-danger'">尚未加载所选实现的参数基准，暂无法预览或编辑说明。默认模式仍沿用实现，可保存绑定；显式说明覆盖需先取得可查看的参数定义。</p>
    <fieldset v-if="baseReady" :disabled="formLocked" class="parameter-list">
      <p v-if="!rows.length" class="hint">{{ isObject(root.properties) ? '当前没有命名参数。可添加参数，或在高级 JSON 中维护复杂定义。' : '当前定义使用高级 Schema，请在下方查看或编辑完整定义。' }}</p>
      <article v-for="(row, index) in rows" :key="row.id" class="parameter-row" :aria-label="`参数 ${index + 1}`">
        <div class="parameter-row-title"><strong>参数 {{ index + 1 }}</strong><button v-if="!fixed && allowAdd" class="text-button" type="button" :disabled="formLocked" :aria-label="`移除参数 ${index + 1}`" @click="remove(row.id)">移除</button></div>
        <div class="parameter-fields">
          <label class="field"><span>参数名</span><input v-model="row.name" :readonly="fixed" :aria-invalid="rowErrors(row, index).some(error => /参数名/.test(error))" @input="commitRows" @blur="rename(row)"></label>
          <label class="field"><span>类型</span><UiSelect v-model="row.type" :disabled="fixed || row.type === 'advanced'" @update:model-value="commitRows"><option v-for="type in ['string', 'integer', 'number', 'boolean', 'object', 'array', 'null']" :key="type" :value="type">{{ type }}</option><option v-if="row.type === 'advanced'" value="advanced">高级定义（保留）</option></UiSelect></label>
          <label class="field description-field"><span>参数说明</span><textarea :value="row.description" rows="2" :readonly="!isObject(row.definition)" @input="description(row, ($event.target as HTMLTextAreaElement).value)"></textarea></label>
          <label class="parameter-required"><input v-model="row.required" type="checkbox" :disabled="fixed" @change="commitRows">必填参数</label>
          <template v-if="row.type !== 'advanced'">
            <label class="field"><span>默认值（JSON，可选）</span><input v-model="row.defaultText" :readonly="fixed" placeholder='例如："华南"、5、true' @input="commitRows"><small>留空表示无默认值；字符串请加双引号。</small></label>
            <label class="field"><span>枚举（JSON 数组，可选）</span><input v-model="row.enumText" :readonly="fixed" placeholder='例如：["华南", "华东"]' @input="commitRows"></label>
            <template v-if="['integer', 'number'].includes(row.type)">
              <label class="field"><span>最小值</span><input v-model="row.minimum" :readonly="fixed" inputmode="decimal" @input="commitRows"></label>
              <label class="field"><span>最大值</span><input v-model="row.maximum" :readonly="fixed" inputmode="decimal" @input="commitRows"></label>
            </template>
            <template v-if="row.type === 'string'">
              <label class="field"><span>最小长度</span><input v-model="row.minLength" :readonly="fixed" inputmode="numeric" @input="commitRows"></label>
              <label class="field"><span>最大长度</span><input v-model="row.maxLength" :readonly="fixed" inputmode="numeric" @input="commitRows"></label>
            </template>
          </template>
          <p v-else class="hint description-field">组合类型、引用及嵌套定义保留在高级 JSON 中，有效类型与约束由服务端校验。</p>
        </div>
        <p v-for="error in rowErrors(row, index)" :key="error" class="text-danger" role="alert">{{ error }}</p>
      </article>
    </fieldset>
    <details v-if="baseReady" class="parameter-json"><summary>{{ fixed ? '完整参数定义（只读预览）' : '高级 Schema JSON' }}</summary><label class="field"><span>{{ fixed ? '完整参数定义' : '输入参数 Schema JSON' }}</span><textarea :value="rawText" :readonly="fixed || readonly" :disabled="saving || !!formErrors.length" rows="10" spellcheck="false" class="code-input" :aria-invalid="!!rawError" @input="advanced"></textarea><small>表单未展示的属性原样保留；高级定义与上方参数共用同一份保存数据。</small></label></details>
    <div v-if="errors.length" class="parameter-errors" aria-live="polite"><p v-for="error in errors" :key="error" class="text-danger">{{ error }}</p></div>
  </section>
</template>

<style scoped>
.tool-parameters-editor{display:flex;flex-direction:column;gap:12px;min-width:0}.parameter-heading,.parameter-row-title{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}.parameter-heading strong{font-size:14px}.parameter-list{display:flex;flex-direction:column;gap:12px}.parameter-row{border:1px solid var(--border);border-radius:var(--radius-md,8px);padding:14px;min-width:0;background:var(--surface)}.parameter-row-title{margin-bottom:12px;font-size:12px;color:var(--muted)}.parameter-fields{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.description-field,.parameter-required{grid-column:1/-1}.parameter-required{display:flex;align-items:center;gap:8px;font-size:12px}.parameter-json{padding:0}.parameter-errors{overflow-wrap:anywhere;font-size:12px}.parameter-row>.text-danger{margin-top:8px;font-size:12px}@media(max-width:600px){.parameter-fields{grid-template-columns:1fr}.description-field,.parameter-required{grid-column:auto}.parameter-row{padding:12px}.parameter-fields input,.parameter-fields textarea{font-size:14px}}
</style>
