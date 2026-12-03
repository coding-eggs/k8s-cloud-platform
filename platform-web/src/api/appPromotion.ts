import http from './http'
import type { AppEnvRow } from '@/types'

interface PromotionSource {
  tenantId?: string
  appId: string
  releaseNo: number
}

export interface PromotionOptions {
  targets: Array<{
    appId: string
    name: string
    displayName?: string | null
    clusterId: string
    clusterName?: string | null
    namespace: string
    liveReleaseNo?: number | null
  }>
  services: Array<{ key: string; image?: string | null; digest?: string | null; runName?: string | null }>
}

export interface PromotionSelection extends PromotionSource {
  targetAppId: string
  serviceKeys: string[]
  envBindings: Record<string, AppEnvRow[]>
}

export interface PromotionPreview {
  targetLiveReleaseNo: number
  previewToken?: string | null
  services: Array<{
    key: string
    fromImage?: string | null
    toImage?: string | null
    missingEnv: string[]
    sourceReferences?: Record<string, string[]>
    draftPending: boolean
  }>
  dependencyKeys: string[]
  pendingKeys: string[]
  problems: string[]
  warnings: string[]
}

export const appPromotionApi = {
  options: (source: PromotionSource) => http.post<never, PromotionOptions>('/application/promotion/options', source),
  preview: (selection: PromotionSelection) => http.post<never, PromotionPreview>('/application/promotion/preview', selection),
  create: (request: PromotionSelection & { previewToken: string; note?: string }) =>
    http.post<never, number>('/application/promotion/create', request),
}
