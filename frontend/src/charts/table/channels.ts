// Drop zones of the table (US-42): detail columns in DETAIL mode, dimensions + measures in
// AGGREGATE mode. Counts follow spec/rules.ts `TABLE_CHANNEL_LIMITS` (R15).
import type { ChannelDef } from '../types'

export const TABLE_CHANNELS: readonly ChannelDef[] = [
  { key: 'columns', label: '列', accepts: 'any', min: 1, max: 50, modes: ['DETAIL'] },
  // US-48: dimension fields can be dropped on measures and the other way round.
  { key: 'dimensions', label: '维度', accepts: 'any', min: 0, max: 10, modes: ['AGGREGATE'] },
  { key: 'measures', label: '度量', accepts: 'any', min: 0, max: 20, modes: ['AGGREGATE'] },
]
