/** 按行增量解析 SSE，兼容跨网络分片、CRLF、多行 data、注释和末尾无换行。 */
export function createSseParser(onEvent) {
  let buffer = ''
  let event = { event: 'message', id: '', data: [] }
  let first = true
  const dispatch = () => {
    if (event.data.length) onEvent({ event: event.event, id: event.id, data: event.data.join('\n') })
    event = { event: 'message', id: '', data: [] }
  }
  const line = (text) => {
    if (text === '') return dispatch()
    if (text.startsWith(':')) return
    const colon = text.indexOf(':')
    const field = colon < 0 ? text : text.slice(0, colon)
    let value = colon < 0 ? '' : text.slice(colon + 1)
    if (value.startsWith(' ')) value = value.slice(1)
    if (field === 'data') event.data.push(value)
    else if (field === 'event') event.event = value
    else if (field === 'id' && !value.includes('\0')) event.id = value
  }
  const drain = (final) => {
    let cursor = 0
    for (let index = 0; index < buffer.length; index++) {
      if (buffer[index] !== '\n' && buffer[index] !== '\r') continue
      if (buffer[index] === '\r' && index === buffer.length - 1 && !final) break
      line(buffer.slice(cursor, index))
      if (buffer[index] === '\r' && buffer[index + 1] === '\n') index++
      cursor = index + 1
    }
    buffer = buffer.slice(cursor)
    if (final) { if (buffer) line(buffer); buffer = ''; dispatch() }
  }
  return {
    push(chunk) {
      if (first && chunk.length) { chunk = chunk.replace(/^\uFEFF/, ''); first = false }
      buffer += chunk
      drain(false)
    },
    finish() { drain(true) },
  }
}
