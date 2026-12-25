/** 按 interactionId 独立归并人工节点，避免一个响应错误地清除并行等待项。 */
export function pendingInteractions(events,acceptedIds=[]) {
  const pending=new Map()
  const accepted=new Set(acceptedIds)
  for(const event of events) {
    const payload=event.payload||{}
    const id=payload.interactionId||payload.id
    if(!id)continue
    if(event.type==='interaction.required')pending.set(id,{...payload,interactionId:id})
    if(['interaction.responded','interaction.completed','interaction.accepted'].includes(event.type))pending.delete(id)
  }
  return [...pending.values()].filter(item=>!accepted.has(item.interactionId))
}
