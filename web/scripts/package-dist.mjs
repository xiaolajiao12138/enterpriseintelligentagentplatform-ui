// 跨平台纯 Node 标准库归档脚本：零外部 zip/powershell 命令依赖，强制使用 POSIX 正斜杠（顶层 dist/），原子替换压缩包。
import {readdirSync, readFileSync, renameSync, rmSync, statSync, writeFileSync} from 'node:fs'
import {join, relative} from 'node:path'
import {fileURLToPath} from 'node:url'
import {deflateRawSync} from 'node:zlib'

const webRoot = fileURLToPath(new URL('../', import.meta.url))
const distDir = join(webRoot, 'dist')
const archivePath = join(webRoot, 'dist.zip')
const temporaryPath = join(webRoot, `dist-${process.pid}.tmp.zip`)

// 预计算标准 IEEE 802.3 CRC-32 查找表
const CRC_TABLE = new Uint32Array(256)
for (let i = 0; i < 256; i += 1) {
  let c = i
  for (let k = 0; k < 8; k += 1) {
    c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1)
  }
  CRC_TABLE[i] = c >>> 0
}

function crc32(buf) {
  let crc = 0xffffffff
  for (let i = 0; i < buf.length; i += 1) {
    crc = CRC_TABLE[(crc ^ buf[i]) & 0xff] ^ (crc >>> 8)
  }
  return (crc ^ 0xffffffff) >>> 0
}

function toDosDateTime(date) {
  const year = Math.max(1980, Math.min(2107, date.getFullYear()))
  const dosDate = ((year - 1980) << 9) | ((date.getMonth() + 1) << 5) | date.getDate()
  const dosTime = (date.getHours() << 11) | (date.getMinutes() << 5) | (date.getSeconds() >> 1)
  return {dosDate, dosTime}
}

function collectFiles(dir, entries = []) {
  const names = readdirSync(dir).sort()
  for (const name of names) {
    const full = join(dir, name)
    const st = statSync(full)
    const relPosix = 'dist/' + relative(distDir, full).split('\\').join('/')
    if (st.isDirectory()) {
      entries.push({entryName: relPosix + '/', isDir: true, fullPath: full, mtime: st.mtime})
      collectFiles(full, entries)
    } else if (st.isFile()) {
      entries.push({entryName: relPosix, isDir: false, fullPath: full, mtime: st.mtime})
    }
  }
  return entries
}

function buildZipBuffer(rootDir) {
  const rootStat = statSync(rootDir)
  if (!rootStat.isDirectory()) {
    throw new Error(`dist 目录不存在: ${rootDir}`)
  }
  const items = [
    {entryName: 'dist/', isDir: true, fullPath: rootDir, mtime: rootStat.mtime},
    ...collectFiles(rootDir),
  ]
  if (items.length > 65535) {
    throw new Error(`前端产物条目数超出标准 ZIP 16 位上限: ${items.length}`)
  }

  const localParts = []
  const centralParts = []
  let offset = 0

  for (const item of items) {
    const nameBytes = Buffer.from(item.entryName, 'utf8')
    const {dosDate, dosTime} = toDosDateTime(item.mtime)
    const rawData = item.isDir ? Buffer.alloc(0) : readFileSync(item.fullPath)
    const checksum = item.isDir ? 0 : crc32(rawData)
    let method = 0
    let bodyData = rawData
    if (!item.isDir && rawData.length > 0) {
      const deflated = deflateRawSync(rawData, {level: 9})
      if (deflated.length < rawData.length) {
        method = 8
        bodyData = deflated
      }
    }

    const utf8Flag = 0x0800
    const localHeader = Buffer.alloc(30)
    localHeader.writeUInt32LE(0x04034b50, 0)
    localHeader.writeUInt16LE(20, 4)
    localHeader.writeUInt16LE(utf8Flag, 6)
    localHeader.writeUInt16LE(method, 8)
    localHeader.writeUInt16LE(dosTime, 10)
    localHeader.writeUInt16LE(dosDate, 12)
    localHeader.writeUInt32LE(checksum, 14)
    localHeader.writeUInt32LE(bodyData.length, 18)
    localHeader.writeUInt32LE(rawData.length, 22)
    localHeader.writeUInt16LE(nameBytes.length, 26)
    localHeader.writeUInt16LE(0, 28)

    const centralHeader = Buffer.alloc(46)
    centralHeader.writeUInt32LE(0x02014b50, 0)
    centralHeader.writeUInt16LE((3 << 8) | 20, 4) // Created by UNIX, version 2.0
    centralHeader.writeUInt16LE(20, 6)
    centralHeader.writeUInt16LE(utf8Flag, 8)
    centralHeader.writeUInt16LE(method, 10)
    centralHeader.writeUInt16LE(dosTime, 12)
    centralHeader.writeUInt16LE(dosDate, 14)
    centralHeader.writeUInt32LE(checksum, 16)
    centralHeader.writeUInt32LE(bodyData.length, 20)
    centralHeader.writeUInt32LE(rawData.length, 24)
    centralHeader.writeUInt16LE(nameBytes.length, 28)
    centralHeader.writeUInt16LE(0, 30)
    centralHeader.writeUInt16LE(0, 32)
    centralHeader.writeUInt16LE(0, 34)
    centralHeader.writeUInt16LE(0, 36)
    const unixMode = item.isDir ? ((0o40755 << 16) | 0x10) : (0o100644 << 16)
    centralHeader.writeUInt32LE(unixMode >>> 0, 38)
    centralHeader.writeUInt32LE(offset, 42)

    localParts.push(localHeader, nameBytes, bodyData)
    centralParts.push(centralHeader, nameBytes)
    offset += localHeader.length + nameBytes.length + bodyData.length
  }

  const centralBuffer = Buffer.concat(centralParts)
  const eocd = Buffer.alloc(22)
  eocd.writeUInt32LE(0x06054b50, 0)
  eocd.writeUInt16LE(0, 4)
  eocd.writeUInt16LE(0, 6)
  eocd.writeUInt16LE(items.length, 8)
  eocd.writeUInt16LE(items.length, 10)
  eocd.writeUInt32LE(centralBuffer.length, 12)
  eocd.writeUInt32LE(offset, 16)
  eocd.writeUInt16LE(0, 20)

  return Buffer.concat([...localParts, centralBuffer, eocd])
}

try {
  const zipBytes = buildZipBuffer(distDir)
  writeFileSync(temporaryPath, zipBytes)
  renameSync(temporaryPath, archivePath)
} finally {
  rmSync(temporaryPath, {force: true})
}
console.log('FRONTEND_ARCHIVE_CREATED web/dist.zip (root: dist/)')
