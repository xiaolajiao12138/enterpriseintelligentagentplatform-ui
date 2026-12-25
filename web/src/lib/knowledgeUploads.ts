import { ApiError } from './api'
import type { Json } from './types'

/** 浏览器显式选择的上传项；进度只代表本文件传输和后续受理，不伪装后台索引完成。 */
export interface KnowledgeUploadItem { path: string; progress: number; status: string; error?: string; fileId?: string }

/** 用XHR获取真实逐文件传输进度，目录仅以相对路径元数据提交。 */
function transfer(file: File, relativePath: string, progress: (value: number) => void): Promise<Json> {
  return new Promise((resolve, reject) => {
    const request = new XMLHttpRequest()
    request.open('POST', `/api/files?${new URLSearchParams({ relativePath })}`)
    request.withCredentials = true
    request.upload.onprogress = event => { if (event.lengthComputable) progress(Math.min(95, Math.floor(event.loaded * 95 / event.total))) }
    request.onerror = () => reject(new Error('文件传输连接失败'))
    request.onabort = () => reject(new Error('文件传输已取消'))
    request.onload = () => {
      let body: Json
      try { body = JSON.parse(request.responseText) } catch { reject(new Error(`上传响应无效（${request.status}）`)); return }
      if (request.status < 200 || request.status >= 300) { reject(new ApiError(request.status, body.code || `HTTP_${request.status}`, body.message || '文件上传失败', body.traceId)); return }
      resolve(body)
    }
    // 目录只保存在relativePath；显式指定基名，避免浏览器把webkitRelativePath用作multipart文件名。
    const form = new FormData(); form.append('file', file, file.name); request.send(form)
  })
}

/** 顺序上传显式FileList，单项失败继续；可选回调用于提交知识入库，失败会保留已上传文件ID。 */
export async function uploadKnowledgeSelection(files: File[], directory: string, items: KnowledgeUploadItem[], afterUpload?: (file: Json) => Promise<void>) {
  items.splice(0, items.length, ...files.map(file => ({ path: [directory, file.webkitRelativePath || file.name].filter(Boolean).join('/'), progress: 0, status: '等待上传' })))
  let succeeded = 0
  for (let index = 0; index < files.length; index++) {
    const item = items[index]!
    try {
      item.status = '上传中'
      const stored = await transfer(files[index]!, item.path, value => { item.progress = value })
      item.fileId = stored.id; item.progress = 98; item.status = afterUpload ? '提交入库' : '保存元数据'
      if (afterUpload) await afterUpload(stored)
      item.progress = 100; item.status = afterUpload ? '已提交入库' : '已上传'; succeeded++
    } catch (cause) { item.status = '失败'; item.error = (cause as Error).message }
  }
  return { succeeded, failed: files.length - succeeded }
}
