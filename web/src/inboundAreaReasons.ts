export const pendingAreaReasons = {
  MISSING_ADDRESS: '地址缺街道或小区',
  NO_EFFECTIVE_RULE: '没有匹配的有效规则',
  MATCH_UNCONFIRMED: '片区匹配结果无法确认',
  DELIVERY_ADDRESS_CONFLICT: '预报与已记录的派送地址冲突，请核对原单',
}

export type PendingAreaReason = keyof typeof pendingAreaReasons
