<template>
  <div class="st-page">
    <div class="st-head">
      <router-link to="/m" class="st-back">← 主页</router-link>
      <h2 class="st-title">📊 数据观察</h2>
    </div>

    <div class="st-card st-bar">
      <label>考试场次</label>
      <select v-model="paperId" class="st-select" @change="onPaperChange">
        <option v-for="p in papers" :key="p.id" :value="p.id">{{ p.title }}</option>
      </select>
      <label>班级</label>
      <select v-model="className" class="st-select st-select-sm" @change="load">
        <option value="">全部班级</option>
        <option v-for="c in classNames" :key="c" :value="c">{{ c }}</option>
      </select>
      <label>排序</label>
      <select v-model="sortBy" class="st-select st-select-sm">
        <option value="scoreDesc">分值 ↓</option>
        <option value="scoreAsc">分值 ↑</option>
        <option value="name">姓名</option>
      </select>
    </div>

    <div v-if="loading" class="st-card st-loading">加载中…</div>

    <template v-else-if="stats">
      <div class="st-kpis">
        <div class="st-kpi"><span>参考人数</span><b>{{ stats.count }} 人</b></div>
        <div class="st-kpi"><span>平均分</span><b>{{ fmt(stats.avgScore) }}</b></div>
        <div class="st-kpi"><span>最高分</span><b>{{ fmt(stats.maxScore) }}</b></div>
        <div class="st-kpi"><span>满分</span><b>{{ fmt(fullScore) }}</b></div>
      </div>

      <div class="st-card">
        <div class="st-card-head">学生成绩分布 <span class="st-sub">共 {{ rows.length }} 人</span></div>
        <div class="st-chart-scroll">
          <div class="st-chart-inner" :style="{ width: chartW + 'px', height: chartH + 'px' }">
            <BarChart :labels="chartLabels" :values="chartValues" :max="fullScore"
                      unit="分" :width="chartW" :height="chartH" color="#409EFF" />
          </div>
        </div>
        <div class="st-tip">左右滑动查看全部学生；柱顶为实际得分，纵轴满分 {{ fmt(fullScore) }} 分。</div>
      </div>

      <div class="st-card">
        <div class="st-card-head">成绩明细</div>
        <div v-for="(r, i) in rows" :key="r.id || i" class="st-row">
          <span class="st-rank">{{ i + 1 }}</span>
          <span class="st-name">{{ r.studentName || '未识别' }}</span>
          <span class="st-class">{{ r.className || '未填班级' }}</span>
          <span class="st-score">{{ fmt(r.totalScore) }}</span>
        </div>
        <div v-if="!rows.length" class="st-empty">本场考试暂无成绩数据</div>
      </div>
    </template>

    <div v-else class="st-card st-empty">请选择考试场次查看成绩</div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRoute } from 'vue-router'
import http from '../api'
import BarChart from '../components/BarChart.vue'

const route = useRoute()
const papers = ref([])
const paperId = ref(route.query.paperId ? Number(route.query.paperId) : null)
const className = ref('')
const sortBy = ref('scoreDesc')
const stats = ref(null)
const loading = ref(false)

const fmt = v => Number(Number(v || 0).toFixed(1))
const num = v => Number(v) || 0

const classNames = computed(() => stats.value?.classNames || [])
const fullScore = computed(() => num(stats.value?.fullScore))

const rows = computed(() => {
  const list = [...(stats.value?.ranking || [])]
  if (sortBy.value === 'scoreAsc') {
    list.sort((a, b) => num(a.totalScore) - num(b.totalScore))
  } else if (sortBy.value === 'name') {
    list.sort((a, b) => String(a.studentName || '').localeCompare(String(b.studentName || ''), 'zh'))
  } else {
    list.sort((a, b) => num(b.totalScore) - num(a.totalScore))
  }
  return list
})

// 每个学生固定宽度横向滚动，viewBox 宽度与像素宽度一致，横轴姓名字号保持 11px 不随人数放大
const chartW = computed(() => Math.max(340, rows.value.length * 50))
const chartH = 260
const chartLabels = computed(() => rows.value.map(r => {
  const name = String(r.studentName || '未识别')
  return name.length > 4 ? name.slice(0, 3) + '…' : name
}))
const chartValues = computed(() => rows.value.map(r => num(r.totalScore)))

function onPaperChange() {
  className.value = ''
  load()
}

async function load() {
  if (!paperId.value) {
    stats.value = null
    return
  }
  loading.value = true
  try {
    const params = { paperId: paperId.value }
    if (className.value) params.className = className.value
    stats.value = await http.get('/grading/stats', { params })
  } catch {
    stats.value = null
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  // 考试场次只列已生成答题卡的试卷，与手机阅卷/桌面阅卷口径一致
  const [all, sheets] = await Promise.all([
    http.get('/paper/list').catch(() => []),
    http.get('/answer-sheet/list?size=1000').catch(() => ({ records: [] })),
  ])
  const sheetPaperIds = new Set((sheets?.records || []).map(s => String(s.paperId)))
  papers.value = (all || []).filter(p => sheetPaperIds.has(String(p.id)))
  if (paperId.value && !papers.value.some(p => Number(p.id) === Number(paperId.value))) {
    paperId.value = null
  }
  if (!paperId.value) {
    const recent = await http.get('/grading/list').catch(() => [])
    const recentPid = recent.find(r => r.paperId && papers.value.some(p => Number(p.id) === Number(r.paperId)))?.paperId
    paperId.value = recentPid || papers.value[0]?.id || null
  }
  load()
})
</script>

<style scoped>
.st-page { max-width: 560px; margin: 0 auto; padding: 14px 12px 40px; }
.st-head { position: relative; text-align: center; margin: 6px 0 14px; }
.st-title { font-size: 20px; margin: 0; }
.st-back {
  position: absolute; left: 0; top: 2px; font-size: 13px; color: #409eff;
  text-decoration: none; background: #ecf5ff; padding: 5px 10px; border-radius: 14px;
}
.st-card { background: #fff; border-radius: 12px; padding: 14px; margin-bottom: 12px; box-shadow: 0 1px 4px rgba(0,0,0,.06); }
.st-bar { display: grid; grid-template-columns: auto 1fr auto 1fr auto 1fr; align-items: center; gap: 6px 8px; }
.st-bar label { font-size: 13px; color: #606266; white-space: nowrap; }
.st-select {
  width: 100%; min-width: 0; padding: 9px 8px; font-size: 14px;
  border: 1px solid #dcdfe6; border-radius: 8px; background: #fff; color: #303133;
}
.st-select-sm { font-size: 13px; }
.st-kpis { display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px; margin-bottom: 12px; }
.st-kpi { background: #fff; border-radius: 12px; padding: 12px 14px; box-shadow: 0 1px 4px rgba(0,0,0,.06); display: flex; flex-direction: column; gap: 4px; }
.st-kpi span { font-size: 12px; color: #909399; }
.st-kpi b { font-size: 18px; color: #409eff; }
.st-card-head { font-weight: 600; font-size: 14px; margin-bottom: 10px; }
.st-sub { float: right; font-size: 12px; color: #909399; font-weight: 400; }
.st-chart-scroll { overflow-x: auto; overflow-y: hidden; -webkit-overflow-scrolling: touch; }
.st-chart-inner { height: 260px; }
.st-tip { font-size: 11px; color: #a8abb2; margin-top: 8px; }
.st-row { display: flex; align-items: center; gap: 8px; padding: 9px 2px; border-bottom: 1px dashed #f0f0f0; font-size: 14px; }
.st-row:last-child { border-bottom: none; }
.st-rank { width: 20px; color: #c0c4cc; text-align: center; }
.st-name { flex: 1; color: #303133; }
.st-class { color: #909399; font-size: 12px; }
.st-score { width: 48px; text-align: right; color: #409eff; font-weight: 600; }
.st-loading, .st-empty { text-align: center; color: #909399; padding: 28px 10px; }
</style>
