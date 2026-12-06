<script setup lang="ts">
/** 时间轴默认使用折线，离散计数可选整数刻度柱状图。 */
import * as echarts from 'echarts/core'
import { BarChart, LineChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent, MarkLineComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { LabelLayout } from 'echarts/features'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { MetricSeries } from '@/types/metrics'
import { metricLineData } from './metricLineData'
import { cpuDisplayUnit, formatCpuAxisDisplay, formatCpuDisplay, formatMetricAxis, formatMetricValue } from '@/utils/metrics'

echarts.use([LineChart, BarChart, LabelLayout, GridComponent, TooltipComponent, LegendComponent, MarkLineComponent, CanvasRenderer])

const props = withDefaults(defineProps<{
  title: string
  unit: string
  chartType?: 'bar' | 'line'
  barTone?: (ts: number) => 'warning' | 'danger' | undefined
  series?: MetricSeries[]
  loading?: boolean
  emptyText?: string
  /** 是否允许切百分比（仅 CPU/内存） */
  percentable?: boolean
  /** 配额上限（与 value 同单位：CPU=核、内存=字节）；>0 且 percentable 时显示切换 */
  limit?: number | null
  /** 可选：时间范围选项（分钟）；提供时图头显示独立的时间范围切换 */
  ranges?: number[]
  /** 当前时间范围（分钟），配合 ranges + update:range 使用 */
  range?: number
  /** 应用监控使用相同时间轴，标注时间窗内的发布。单位为 Unix 秒。 */
  window?: { start: number; end: number; step: number }
  markers?: { releaseNo: number; ts: number }[]
}>(), {
  series: () => [],
  loading: false,
  emptyText: '此时段没有采样数据',
  percentable: false,
  limit: null,
  ranges: undefined,
  range: undefined,
})

const emit = defineEmits<{ 'update:range': [value: number] }>()

/** 'abs' = 绝对值；'pct' = 百分比（value / limit * 100） */
const mode = ref<'abs' | 'pct'>('abs')
const percent = computed(() => mode.value === 'pct')
const showToggle = computed(() => props.percentable && (props.limit ?? 0) > 0)
const series = computed(() => props.series.map(s => ({
  ...s, points: (s.points ?? []).filter(p => Number.isFinite(p.ts) && Number.isFinite(p.value)),
})))
const hasData = computed(() => series.value.some(s => s.points.length > 0))

/** CPU（unit=核）且绝对值模式：按整图最大值量级选 core / 毫核(m)；其余为 null（走通用格式化）。 */
const cpuUnit = computed(() => {
  if (props.unit !== '核' || percent.value) return null
  let max = 0
  for (const s of series.value) for (const p of s.points) if (p.value > max) max = p.value
  return cpuDisplayUnit(max)
})

const chartEl = ref<HTMLDivElement>()
let chart: echarts.ECharts | null = null
let themeObserver: MutationObserver | null = null
let resizeObserver: ResizeObserver | null = null

/** canvas 读不到 CSS 变量：把主题 token 解析成当前生效的具体色值（.dark 切换后取值随之变化）。 */
function cssVar(name: string, fallback: string): string {
  const v = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return v || fallback
}

function buildOption(): echarts.EChartsCoreOption {
  const bar = props.chartType === 'bar'
  const pct = percent.value
  const limit = props.limit ?? 0
  const cpu = cpuUnit.value // CPU abs 的动态单位（core/毫核）；非 CPU 或百分比为 null
  const transform = (v: number) => {
    if (pct && limit > 0) return (v / limit) * 100
    if (cpu) return v * cpu.scale
    return v
  }
  const fmtValue = (val: number | string): string => {
    const num = Number(val)
    if (cpu) return formatCpuDisplay(num, cpu.suffix)
    const value = formatMetricValue(num, props.unit, pct)
    return props.window && !pct && props.unit && !['核', '字节', '字节/秒'].includes(props.unit)
      ? `${value} ${props.unit}` : value
  }
  const fmtAxis = (v: number): string => {
    return cpu ? formatCpuAxisDisplay(v, cpu.suffix) : formatMetricAxis(v, props.unit, pct)
  }
  // 主题色：canvas 不能直接用 var()，这里解析成具体色值；.dark 切换后重绘即取到新值
  const borderColor = cssVar('--border', '#e6eaf2')
  const axisColor = cssVar('--text-2', '#475569')
  const panelColor = cssVar('--panel', '#ffffff')
  const mainText = cssVar('--text-1', '#1e293b')
  const colors = { warning: cssVar('--warning', '#d97706'), danger: cssVar('--danger', '#dc2626') }

  // x 轴时间刻度：按图宽请求尽量多的刻度（越宽越多），hideOverlap 自动隐藏会重叠的 → 不挤且尽量多
  const chartWidth = chart ? chart.getWidth() : 600
  const splitNumber = Math.max(2, Math.min(12, Math.floor(chartWidth / 90)))
  // 时间跨度 ≤ 1h 时精确到秒，区分度更高（配合 hideOverlap 不会挤）
  let minTs = Infinity
  let maxTs = -Infinity
  for (const s of series.value) for (const p of s.points) { if (p.ts < minTs) minTs = p.ts; if (p.ts > maxTs) maxTs = p.ts }
  const showSeconds = props.window ? props.window.end - props.window.start < 600 : (maxTs - minTs) <= 3600

  return {
    animation: false,
    grid: { left: 12, right: showSeconds ? 32 : 22, top: props.series.length > 1 || bar ? 28 : 16, bottom: 4, containLabel: true },
    tooltip: {
      trigger: 'axis',
      confine: true,
      backgroundColor: panelColor,
      borderColor,
      borderWidth: 1,
      textStyle: { color: mainText },
      valueFormatter: fmtValue,
    },
    legend: props.series.length > 1
      ? { top: 0, right: 0, icon: 'roundRect', itemWidth: 12, itemHeight: 8, textStyle: { fontSize: 12, color: axisColor } }
      : undefined,
    xAxis: {
      type: 'time',
      min: props.window ? props.window.start * 1000 : undefined,
      max: props.window ? props.window.end * 1000 : undefined,
      axisLine: { lineStyle: { color: borderColor } },
      splitNumber,
      axisLabel: {
        color: axisColor,
        hideOverlap: true,
        formatter: (v: number) => {
          const d = new Date(v)
          const p = (n: number) => String(n).padStart(2, '0')
          return showSeconds ? `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}` : `${p(d.getHours())}:${p(d.getMinutes())}`
        },
      },
    },
    yAxis: {
      type: 'value',
      min: 0,
      minInterval: bar ? 1 : undefined,
      splitLine: { lineStyle: { color: borderColor } },
      axisLabel: { color: axisColor, formatter: fmtAxis },
    },
    series: series.value.map((s, i) => ({
      name: s.legend,
      type: bar ? 'bar' : 'line',
      barMaxWidth: 32,
      barCategoryGap: '10%',
      labelLayout: bar ? { hideOverlap: true } : undefined,
      showSymbol: true,
      symbol: 'circle',
      symbolSize: 0,
      smooth: false,
      itemStyle: props.window && series.value.length === 1 ? { color: cssVar('--accent', '#2563eb') } : undefined,
      lineStyle: { width: 2 },
      emphasis: { focus: 'series' },
      markLine: i === 0 && props.markers?.length ? {
        symbol: 'none',
        lineStyle: { type: 'dashed', color: axisColor, width: 1 },
        label: { show: false },
        tooltip: { trigger: 'item', formatter: '{b}' },
        data: props.markers.map(m => ({ name: '发布 #' + m.releaseNo, xAxis: m.ts * 1000 })),
      } : undefined,
      data: bar ? s.points.map((p, index) => {
        const tone = props.barTone?.(p.ts)
        const previous = s.points[index - 1]
        const changed = !previous || p.value !== previous.value || (props.window && p.ts - previous.ts > props.window.step)
        return {
          value: [p.ts * 1000, p.value],
          itemStyle: tone ? { color: colors[tone] } : undefined,
          label: tone && changed && p.value > 0 ? { show: true, position: 'top', color: mainText } : undefined,
        }
      }) : metricLineData(s.points, transform, props.window?.step),
    })),
  }
}

function render(): void {
  if (!chart) return
  chart.setOption(buildOption(), true)
}

watch(chartEl, (el, _, onCleanup) => {
  if (!el) return
  chart = echarts.init(el)
  render()
  resizeObserver = new ResizeObserver(() => {
    if (chart && (chart.getWidth() !== el.clientWidth || chart.getHeight() !== el.clientHeight)) {
      chart.resize()
      render()
    }
  })
  resizeObserver.observe(el)
  onCleanup(() => {
    resizeObserver?.disconnect()
    chart?.dispose()
    chart = null
  })
}, { flush: 'post' })
onMounted(() => {
  // 主题切换 = <html> 的 class 增删 .dark；canvas 不会自动跟随 CSS 变量，需监听并手动重绘
  themeObserver = new MutationObserver((muts) => {
    if (muts.some((m) => m.type === 'attributes' && m.attributeName === 'class')) render()
  })
  themeObserver.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] })
})
onBeforeUnmount(() => {
  themeObserver?.disconnect()
  themeObserver = null
})

watch([() => props.series, () => props.window, () => props.markers, () => props.chartType, () => props.barTone, mode], render)
</script>

<template>
  <section class="metric-card">
    <header class="mc-head">
      <span class="mc-title">{{ title }}</span>
      <div class="mc-controls">
        <el-radio-group v-if="ranges && ranges.length" :model-value="range" size="small" @change="(v: number) => emit('update:range', v)">
          <el-radio-button v-for="r in ranges" :key="r" :value="r">{{ r }}m</el-radio-button>
        </el-radio-group>
        <el-radio-group v-if="showToggle" v-model="mode" size="small">
          <el-radio-button value="abs">值</el-radio-button>
          <el-radio-button value="pct">%</el-radio-button>
        </el-radio-group>
      </div>
    </header>
    <div class="mc-body" v-loading="loading">
      <div v-if="hasData" ref="chartEl" class="mc-chart" role="img" :aria-label="title + '时间趋势'"></div>
      <div v-else class="mc-empty">{{ loading ? '' : emptyText }}</div>
    </div>
  </section>
</template>

<style scoped>
.metric-card {
  min-width: 0;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--panel, #fff);
  padding: 12px 14px;
}
.mc-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 6px; }
.mc-controls { display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.mc-title { font-size: 14px; font-weight: 650; color: var(--text-1); }
.mc-body { position: relative; }
.mc-chart { width: 100%; height: 220px; }
.mc-empty {
  min-height: 64px; display: flex; align-items: center;
  font-size: 14px; line-height: 1.5; color: var(--text-2);
}
</style>
