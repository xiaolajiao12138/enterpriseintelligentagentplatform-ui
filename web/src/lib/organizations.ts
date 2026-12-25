import {api} from './api'
import type {Organization} from './types'

/** 仅回显实际引用的组织；每批最多 100 个 ID，不遍历组织目录。 */
export async function lookupOrganizations(ids: string[]): Promise<Organization[]> {
    const selected = [...new Set(ids.map(id => id.trim()).filter(Boolean))]
    const organizations: Organization[] = []
    for (let offset = 0; offset < selected.length; offset += 100) {
        const params = new URLSearchParams({ids: selected.slice(offset, offset + 100).join(',')})
        organizations.push(...await api<Organization[]>(`/identity/organizations/lookup?${params}`))
    }
    return organizations
}
