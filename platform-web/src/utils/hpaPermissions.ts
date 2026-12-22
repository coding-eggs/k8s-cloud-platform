import { apiCodes } from '../apiCodes.ts'
import { pageCodes } from '../pageCodes.ts'

type Has = (code: string) => boolean

export function canCreateHpa(has: Has): boolean {
  return has(pageCodes.hpa.edit) && has(apiCodes.hpaCreate)
}

export function canEditHpa(has: Has): boolean {
  // 编辑器必须先读取完整的指标和伸缩策略。
  return has(pageCodes.hpa.edit) && has(apiCodes.hpaGet) && has(apiCodes.hpaUpdate)
}
