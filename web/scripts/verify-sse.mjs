import assert from 'node:assert/strict'
import { createSseParser } from '../src/lib/sse.mjs'

// 针对任意分片、CRLF、多行数据和 UTF-8 中文验证 SSE 消费边界。
const source = '\uFEFF: heartbeat\r\nid: 1\r\nevent: message.delta\r\ndata: {"text":\r\ndata: "中文"}\r\n\r\nid: 2\nevent: terminal\ndata: {"done":true}\n\n'
const expected = [{event:'message.delta',id:'1',data:'{"text":\n"中文"}'},{event:'terminal',id:'2',data:'{"done":true}'}]
let count=0
for(let split=0;split<=source.length;split++) {
  const events=[]; const parser=createSseParser(event=>events.push(event))
  parser.push(source.slice(0,split));parser.push(source.slice(split));parser.finish()
  assert.deepEqual(events,expected,`character split ${split}`);count++
}
const bytes=new TextEncoder().encode(source)
for(let split=0;split<=bytes.length;split++) {
  const events=[];const parser=createSseParser(event=>events.push(event));const decoder=new TextDecoder()
  parser.push(decoder.decode(bytes.slice(0,split),{stream:true}));parser.push(decoder.decode(bytes.slice(split),{stream:true}));parser.push(decoder.decode());parser.finish()
  assert.deepEqual(events,expected,`UTF-8 split ${split}`);count++
}
const last=[];const parser=createSseParser(event=>last.push(event));for(const character of 'data: first\ndata: second')parser.push(character);parser.finish();assert.equal(last[0].data,'first\nsecond');count++
console.log(`SSE_VERIFICATION_PASSED checks=${count}`)
