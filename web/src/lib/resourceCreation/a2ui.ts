import { z } from 'zod/v4'
import { creationActions, creationProtocol } from './protocol.ts'

const textBinding = z.object({ literalString: z.string().optional(), path: z.string().optional() }).strict()
const booleanBinding = z.object({ literalBoolean: z.boolean().optional(), path: z.string().optional() }).strict()
const arrayBinding = z.object({ literalArray: z.array(z.string()).optional(), path: z.string().optional() }).strict()
const actionValue = z.object({ path: z.string().optional(), literalString: z.string().optional(), literalNumber: z.number().optional(), literalBoolean: z.boolean().optional() }).strict()
const children = z.object({ explicitList: z.array(z.string()) }).strict()
const layout = z.object({ children, distribution: z.enum(['start', 'center', 'end', 'spaceBetween', 'spaceAround', 'spaceEvenly']).optional(), alignment: z.enum(['center', 'end', 'start', 'stretch']).optional() }).strict()
const buttonAction = z.object({ name: z.enum(creationActions), context: z.array(z.object({ key: z.string(), value: actionValue }).strict()).optional() }).strict()
const componentSchema = z.union([
  z.object({ Column: layout }).strict(), z.object({ Row: layout }).strict(),
  z.object({ Text: z.object({ text: textBinding, usageHint: z.enum(['h1', 'h2', 'h3', 'h4', 'h5', 'caption', 'body']).optional() }).strict() }).strict(),
  z.object({ TextField: z.object({ label: textBinding, text: textBinding.optional(), textFieldType: z.enum(['date', 'longText', 'number', 'shortText', 'obscured']).optional(), validationRegexp: z.string().optional() }).strict() }).strict(),
  z.object({ MultipleChoice: z.object({ selections: arrayBinding, options: z.array(z.object({ label: textBinding, value: z.string() }).strict()), maxAllowedSelections: z.number().int().optional(), variant: z.enum(['checkbox', 'chips']).optional(), filterable: z.boolean().optional() }).strict() }).strict(),
  z.object({ CheckBox: z.object({ label: textBinding, value: booleanBinding }).strict() }).strict(),
  z.object({ DateTimeInput: z.object({ value: textBinding, enableDate: z.boolean().optional(), enableTime: z.boolean().optional() }).strict() }).strict(),
  z.object({ Button: z.object({ child: z.string(), primary: z.boolean().optional(), action: buttonAction }).strict() }).strict(),
  z.object({ FileReference: z.object({ label: textBinding, fileIds: arrayBinding.refine(binding => binding.path !== undefined || binding.literalArray !== undefined), purpose: z.enum(['KNOWLEDGE_MATERIAL', 'SKILL_PACKAGE']) }).strict() }).strict(),
])
export type A2uiComponent = z.infer<typeof componentSchema>
export type A2uiBinding = z.infer<typeof actionValue> & { literalArray?: string[] }
type DataEntry = { key: string; valueString?: string; valueNumber?: number; valueBoolean?: boolean; valueMap?: DataEntry[] }
const scalarEntry = z.object({ key: z.string(), valueString: z.string().optional(), valueNumber: z.number().optional(), valueBoolean: z.boolean().optional() }).strict()
  .refine(entry => ['valueString', 'valueNumber', 'valueBoolean'].filter(key => key in entry).length === 1, 'A2UI_DATA_VALUE_INVALID')
const entrySchema = z.object({ key: z.string(), valueString: z.string().optional(), valueNumber: z.number().optional(), valueBoolean: z.boolean().optional(), valueMap: z.array(scalarEntry).optional() }).strict()
  .refine(entry => ['valueString', 'valueNumber', 'valueBoolean', 'valueMap'].filter(key => key in entry).length === 1, 'A2UI_DATA_VALUE_INVALID')
const messageSchema = z.union([
  z.object({ surfaceUpdate: z.object({ surfaceId: z.string(), components: z.array(z.object({ id: z.string(), weight: z.number().optional(), component: componentSchema }).strict()).min(1) }).strict() }).strict(),
  z.object({ dataModelUpdate: z.object({ surfaceId: z.string(), path: z.string().optional(), contents: z.array(entrySchema) }).strict() }).strict(),
  z.object({ beginRendering: z.object({ surfaceId: z.string(), root: z.string(), catalogId: z.string(), styles: z.record(z.string(), z.unknown()).optional() }).strict() }).strict(),
  z.object({ deleteSurface: z.object({ surfaceId: z.string() }).strict() }).strict(),
])
export const clientActionSchema = z.union([
  z.object({ userAction: z.object({ name: z.enum(creationActions), surfaceId: z.string(), sourceComponentId: z.string(), timestamp: z.iso.datetime({ offset: true }), context: z.record(z.string(), z.unknown()) }).strict() }).strict(),
  z.object({ error: z.record(z.string(), z.unknown()) }).strict(),
])
export type A2uiSurfaceState = { id: string; components: Record<string, A2uiComponent>; data: Record<string, unknown>; root: string | null; active: boolean; dirty: boolean; readOnly: boolean }

function segments(pointer: string) {
  if (!pointer.startsWith('/')) throw new Error('A2UI_PATH_INVALID')
  const keys = pointer === '/' ? [] : pointer.slice(1).split('/').map(key => key.replaceAll('~1', '/').replaceAll('~0', '~'))
  if (keys.some(key => ['__proto__', 'prototype', 'constructor'].includes(key))) throw new Error('A2UI_PATH_INVALID')
  return keys
}
export function readBinding(surface: A2uiSurfaceState, binding: A2uiBinding): unknown {
  if (binding.path) {
    const value = segments(binding.path).reduce<unknown>((object, key) => object && typeof object === 'object' ? (object as Record<string, unknown>)[key] : undefined, surface.data)
    if (value !== undefined) return value
  }
  return binding.literalString ?? binding.literalNumber ?? binding.literalBoolean ?? binding.literalArray ?? ''
}
export function updateBinding(surface: A2uiSurfaceState, pointer: string, value: unknown) {
  if (surface.readOnly || !surface.active) throw new Error('A2UI_READ_ONLY')
  const keys = segments(pointer)
  if (!keys.length) throw new Error('A2UI_PATH_INVALID')
  let target = surface.data
  for (const key of keys.slice(0, -1)) {
    if (!target[key] || typeof target[key] !== 'object') target[key] = Object.create(null)
    target = target[key] as Record<string, unknown>
  }
  target[keys.at(-1)!] = value
  surface.dirty = true
}
function decodeEntries(entries: DataEntry[]): Record<string, unknown> {
  const data: Record<string, unknown> = Object.create(null)
  for (const entry of entries) {
    segments(`/${entry.key}`)
    data[entry.key] = entry.valueMap ? decodeEntries(entry.valueMap) : entry.valueString ?? entry.valueNumber ?? entry.valueBoolean
  }
  return data
}
function validateTree(surface: A2uiSurfaceState, root: string, ancestors = new Set<string>()) {
  if (ancestors.has(root)) throw new Error('A2UI_COMPONENT_CYCLE')
  const component = surface.components[root]
  if (!component) throw new Error('A2UI_COMPONENT_MISSING')
  const next = new Set(ancestors).add(root)
  if ('Column' in component || 'Row' in component) {
    const layout = 'Column' in component ? component.Column : component.Row
    layout.children.explicitList.forEach(child => validateTree(surface, child, next))
  } else if ('Button' in component) validateTree(surface, component.Button.child, next)
}
export function applyA2uiMessage(surfaces: Map<string, A2uiSurfaceState>, value: unknown) {
  const message = messageSchema.parse(value)
  const payload = Object.values(message)[0]
  if ('beginRendering' in message && message.beginRendering.catalogId !== creationProtocol.catalogId) throw new Error('CATALOG_UNSUPPORTED')
  if ('deleteSurface' in message) { surfaces.delete(payload.surfaceId); return }
  const surface = surfaces.get(payload.surfaceId) ?? { id: payload.surfaceId, components: Object.create(null), data: Object.create(null), root: null, active: false, dirty: false, readOnly: false }
  if ('surfaceUpdate' in message) {
    for (const component of message.surfaceUpdate.components) {
      segments(`/${component.id}`)
      surface.components[component.id] = component.component
    }
  } else if ('dataModelUpdate' in message) {
    const keys = segments(message.dataModelUpdate.path ?? '/')
    const data = decodeEntries(message.dataModelUpdate.contents)
    if (!keys.length) surface.data = data
    else {
      let target = surface.data
      for (const key of keys.slice(0, -1)) { target[key] ??= Object.create(null); target = target[key] as Record<string, unknown> }
      target[keys.at(-1)!] = data
    }
    surface.dirty = false
  } else if ('beginRendering' in message) {
    validateTree(surface, message.beginRendering.root)
    surface.root = message.beginRendering.root
    surface.active = true
  }
  surfaces.set(surface.id, surface)
}
export function createA2uiAction(surface: A2uiSurfaceState, sourceComponentId: string) {
  if (!surface.active || surface.readOnly) throw new Error('A2UI_READ_ONLY')
  const component = surface.components[sourceComponentId]
  if (!component || !('Button' in component)) throw new Error('A2UI_ACTION_INVALID')
  const action = component.Button.action
  if (surface.dirty && action.name === 'confirm_create') throw new Error('PROPOSAL_DIRTY')
  const context = Object.fromEntries((action.context ?? []).map(entry => [entry.key, readBinding(surface, entry.value)]))
  return clientActionSchema.parse({ userAction: { name: action.name, surfaceId: surface.id, sourceComponentId, timestamp: new Date().toISOString(), context } })
}
