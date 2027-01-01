<template>
  <div class="rv-page">
    <div class="rv-head">
      <router-link to="/m" class="rv-back">← 主页</router-link>
      <h2 class="rv-title">✍️ 手机阅卷 · 快速打分</h2>
    </div>

    <!-- 试卷与筛选 -->
    <div class="rv-card rv-bar">
      <label>试卷</label>
      <select v-model="paperId" class="rv-select" @change="onPaperChange">
        <option v-for="p in papers" :key="p.id" :value="p.id">{{ p.title }}</option>
      </select>
      <label>班级</label>
      <select v-model="classFilter" class="rv-select rv-select-sm" @change="applyFilter">
        <option value="all">全部班级</option>
        <option v-for="c in classOpts" :key="c" :value="c">{{ c }}</option>
      </select>
      <label>状态</label>
      <select v-model="filter" class="rv-select rv-select-sm" @change="applyFilter">
        <option value="all">全部</option>
        <option value="pending">未确认</option>
        <option value="confirmed">已确认</option>
      </select>
      <label>学生</label>
      <input v-model="studentKey" class="rv-select" type="search" placeholder="考号 / 姓名 搜索"
             @input="applyFilter" />
    </div>

    <div v-if="loading" class="rv-loading">加载中…</div>
    <template v-else-if="list.length">
      <!-- 进度 + 成绩 -->
      <div class="rv-card rv-progress">
        <div class="rv-progress-top">
          <span>第 <b>{{ index + 1 }}</b> / {{ list.length }} 位</span>
          <span class="rv-progress-status">{{ row.status === 'CONFIRMED' ? '已确认' : '待确认' }}</span>
        </div>
        <div class="rv-stu">
          <div class="rv-stu-name">{{ row.studentName || '姓名未识别' }}</div>
          <div class="rv-stu-info">{{ row.className || '班级未识别' }} · 考号 {{ row.studentNo || '未识别' }}</div>
        </div>
        <div class="rv-score-row">
          <div class="rv-score-main">
            <span class="rv-score-num">{{ displayTotal }}</span>
            <span class="rv-score-full">/ {{ row.fullScore || 0 }}</span>
            <span class="rv-score-label">总分</span>
          </div>
          <div class="rv-score-sub">
            <div>客观题 <b>{{ displayObj }}</b> 分</div>
            <div>主观题 <b>{{ displaySubj }}</b> 分</div>
          </div>
        </div>
        <div v-if="dirty" class="rv-dirty">有未保存的分数修改</div>
      </div>

      <!-- 逐题打分 -->
      <div class="rv-card">
        <div class="rv-card-head">逐题打分（点分数直接改）</div>
        <div v-for="(d, i) in details" :key="d.paperItemId || i" class="rv-q"
             :class="{ 'rv-q-warn': isManual(d), 'rv-q-miss': isNotFull(d) }">
          <div class="rv-q-top">
            <span class="rv-q-no">{{ d.qNo || (i + 1) }}</span>
            <span class="rv-q-type">{{ typeLabel(d.qType) }}</span>
            <span class="rv-q-verdict" :class="verdictClass(d.verdict)">{{ verdictLabel(d.verdict) }}</span>
            <span v-if="isNotFull(d)" class="rv-q-miss-tag">未满分</span>
            <span class="rv-q-full">满分 {{ d.score }}</span>
          </div>
          <div class="rv-q-ans">
            <span>标准 <b class="rv-ok">{{ d.standardAnswer || '—' }}</b></span>
            <span>学生 <b class="rv-bad">{{ d.studentAnswer || '—' }}</b></span>
          </div>
          <div class="rv-q-give">
            <button type="button" class="rv-mini" @click="setScore(d, 0)">0 分</button>
            <button type="button" class="rv-mini" @click="setScore(d, Number(d.score) / 2)">半分</button>
            <button type="button" class="rv-mini" @click="setScore(d, d.score)">满分</button>
            <button type="button" class="rv-mini" @click="stepScore(d, -0.5)">−0.5</button>
            <button type="button" class="rv-mini" @click="stepScore(d, 0.5)">+0.5</button>
            <span class="rv-q-give-label">得分</span>
            <input type="number" class="rv-score-input" step="0.5" min="0" :max="d.score"
                   :value="d.gotScore" @input="onScoreInput(d, $event)" />
          </div>
          <div v-if="d.cellCrop" class="rv-q-img-wrap">
            <img :data-src="d.cellCrop" v-lazy-crop class="rv-q-img" loading="lazy" decoding="async"
                 @click="showImg = d.cellCrop" />
          </div>
        </div>
      </div>

      <!-- 底部导航 -->
      <div class="rv-nav">
        <button type="button" class="rv-nav-btn" :disabled="index <= 0" @click="go(-1)">← 上一位</button>
        <button type="button" class="rv-nav-btn rv-nav-save" :disabled="saving" @click="save(true)">
          {{ saving ? '保存中…' : (dirty ? '保存并下一位' : '下一位') }}
        </button>
        <button type="button" class="rv-nav-btn" :disabled="index >= list.length - 1" @click="go(1)">下一位 →</button>
      </div>
      <div class="rv-nav-sub">
        <button type="button" class="rv-link" @click="jumpDialog = true">跳到指定学生</button>
        <button type="button" class="rv-link" @click="goNextPending">跳到下一位未确认</button>
      </div>
    </template>
    <div v-else class="rv-card rv-empty">该试卷暂无阅卷记录，请先在「拍照阅卷」中录入。</div>

    <!-- 大图查看 -->
    <div v-if="showImg" class="rv-mask" @click.self="showImg = null">
      <img :src="showImg" class="rv-mask-img" @click="showImg = null" />
    </div>

    <!-- 跳转学生 -->
    <div v-if="jumpDialog" class="rv-mask" @click.self="jumpDialog = false">
      <div class="rv-jump">
        <div class="rv-jump-title">跳到指定学生（考号 / 姓名）</div>
        <input v-model="jumpKey" class="rv-select" placeholder="输入考号或姓名" />
        <div class="rv-jump-list">
          <div v-for="(r, i) in jumpResults" :key="r.id" class="rv-jump-item" @click="jumpTo(i)">
            {{ r.studentName || '未识别' }} · {{ r.studentNo || '无考号' }} · {{ r.totalScore }} 分
          </div>
        </div>
        <button type="button" class="rv-nav-btn" style="margin-top:8px" @click="jumpDialog = false">关闭</button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRoute } from 'vue-router'
import http, { Q_TYPE_LABELS } from '../api'

/** 逐题切图懒加载：只给进入视口附近（含 300px 预取）的 img 赋 src，
 *  避免一次进入学生就把整份试卷几十张切图全部拉下来（原生 loading=lazy 在部分手机浏览器仍会提前批量请求） */
const LAZY_MARGIN = 300
function loadVisibleCrops() {
  for (const el of document.querySelectorAll('.rv-q-img[data-src]')) {
    const r = el.getBoundingClientRect()
    if (r.top < window.innerHeight + LAZY_MARGIN && r.bottom > -LAZY_MARGIN) {
      const src = el.getAttribute('data-src')
      if (src) {
        el.src = src
        el.removeAttribute('data-src')
      }
    }
  }
}
const vLazyCrop = {
  mounted: bindCrop,
  updated: bindCrop,
}
function bindCrop(el) {
  const src = el.getAttribute('data-src')
  if (!src || el.dataset.lazyBound === src) return
  el.dataset.lazyBound = src
  el.removeAttribute('src') // 切换学生时避免短暂显示上一位学生的切图
  loadVisibleCrops()
}

const route = useRoute()
const papers = ref([])
const paperId = ref(route.query.paperId ? Number(route.query.paperId) : null)
const allRows = ref([])
const filter = ref('all')
const classFilter = ref('all')
const studentKey = ref('')
// 班级选项：从当前试卷的阅卷记录中提取，自然排序
const classOpts = computed(() => [...new Set(allRows.value.map(r => String(r.className || '').trim()).filter(Boolean))]
  .sort((a, b) => a.localeCompare(b, 'zh')))
const list = computed(() => {
  const key = studentKey.value.trim().toLowerCase()
  return allRows.value.filter(r => {
    if (classFilter.value !== 'all' && String(r.className || '').trim() !== classFilter.value) return false
    if (filter.value === 'pending' && r.status === 'CONFIRMED') return false
    if (filter.value === 'confirmed' && r.status !== 'CONFIRMED') return false
    if (key && !String(r.studentNo || '').toLowerCase().includes(key)
      && !String(r.studentName || '').toLowerCase().includes(key)) return false
    return true
  })
})
const index = ref(0)
const row = computed(() => list.value[index.value] || {})
const details = ref([])
const loading = ref(false)
const saving = ref(false)
const dirty = ref(false)
const showImg = ref(null)
const jumpDialog = ref(false)
const jumpKey = ref('')

const jumpResults = computed(() => {
  const k = jumpKey.value.trim().toLowerCase()
  if (!k) return list.value.slice(0, 30)
  return list.value.filter(r =>
    String(r.studentNo || '').toLowerCase().includes(k) ||
    String(r.studentName || '').toLowerCase().includes(k)).slice(0, 30)
})

const displayTotal = computed(() => {
  const sum = details.value.reduce((s, d) => s + (Number(d.gotScore) || 0), 0)
  return dirty.value ? sum : (row.value.totalScore ?? sum)
})
const displayObj = computed(() => {
  if (!dirty.value) return row.value.objectiveScore ?? 0
  return details.value.filter(d => !isManual(d)).reduce((s, d) => s + (Number(d.gotScore) || 0), 0)
})
const displaySubj = computed(() => {
  if (!dirty.value) return row.value.subjectiveScore ?? 0
  return details.value.filter(isManual).reduce((s, d) => s + (Number(d.gotScore) || 0), 0)
})

const typeLabel = t => (Q_TYPE_LABELS[t] ? Q_TYPE_LABELS[t].replace(/题$/, '') : (t || '题'))
const verdictLabel = v => ({ CORRECT: '对', WRONG: '错', BLANK: '空', MULTI: '多涂', PART: '部分分', MANUAL: '待判' }[v] || v || '—')
const verdictClass = v => ({ CORRECT: 'vc-ok', WRONG: 'vc-bad', BLANK: 'vc-gray', MULTI: 'vc-warn', PART: 'vc-warn', MANUAL: 'vc-warn' }[v] || 'vc-gray')
const isManual = d => d.verdict === 'MANUAL' || d.qType === 'ANSWER' || d.qType === 'CALC'
// 已阅题目只要得分低于满分就高亮：0 分、部分分、待判题都算，满分题保持原样
const isNotFull = d => {
  const full = Number(d?.score)
  const got = Number(d?.gotScore)
  return Number.isFinite(full) && full > 0 && (!Number.isFinite(got) || got < full - 0.001)
}

async function loadPapers() {
  papers.value = await http.get('/paper/list').catch(() => [])
  if (!paperId.value && papers.value.length) paperId.value = papers.value[0].id
}

async function loadRows() {
  if (!paperId.value) return
  loading.value = true
  try {
    allRows.value = await http.get(`/grading/list?paperId=${paperId.value}`) || []
    // 按考号排序（数字自然序，空号排最后）
    allRows.value.sort((a, b) => {
      const na = String(a.studentNo || '').trim(), nb = String(b.studentNo || '').trim()
      if (!na && !nb) return 0
      if (!na) return 1
      if (!nb) return -1
      const ca = /^\d+$/.test(na) ? Number(na) : na
      const cb = /^\d+$/.test(nb) ? Number(nb) : nb
      return ca === cb ? 0 : (ca > cb ? 1 : -1)
    })
    index.value = 0
    await loadDetail()
  } catch (e) { ElMessage.error('加载阅卷记录失败') } finally { loading.value = false }
}

async function loadDetail() {
  const id = row.value?.id
  if (!id) { details.value = []; return }
  try {
    const d = await http.get(`/grading/${id}`)
    details.value = (d.details || []).map(x => ({ ...x, gotScore: Number(x.gotScore) || 0 }))
    dirty.value = false
  } catch (e) { details.value = [] }
}

function onPaperChange() {
  allRows.value = []
  index.value = 0
  loadRows()
}
function applyFilter() {
  index.value = 0
  loadDetail()
}

function setScore(d, v) {
  const n = Math.max(0, Math.min(Number(d.score) || 0, Number(v) || 0))
  d.gotScore = n
  dirty.value = true
}
function stepScore(d, delta) {
  setScore(d, (Number(d.gotScore) || 0) + delta)
}
function onScoreInput(d, e) {
  d.gotScore = Math.max(0, Math.min(Number(d.score) || 0, Number(e.target.value) || 0))
  dirty.value = true
}

function go(step) {
  const next = index.value + step
  if (next < 0 || next >= list.value.length) return
  if (dirty.value && !window.confirm('当前分数尚未保存，确定离开吗？')) return
  index.value = next
  loadDetail()
}
function goNextPending() {
  for (let i = index.value + 1; i < list.value.length; i++) {
    if (list.value[i].status !== 'CONFIRMED') {
      if (dirty.value && !window.confirm('当前分数尚未保存，确定离开吗？')) return
      index.value = i
      loadDetail()
      return
    }
  }
  ElMessage.info('后面没有未确认的学生了')
}
function jumpTo(i) {
  if (dirty.value && !window.confirm('当前分数尚未保存，确定离开吗？')) return
  index.value = i
  jumpDialog.value = false
  loadDetail()
}

async function save(andNext) {
  if (saving.value || !row.value?.id) return
  saving.value = true
  try {
    const items = details.value.map(d => ({ paperItemId: d.paperItemId, score: Number(d.gotScore) || 0 }))
    const g = await http.post(`/grading/${row.value.id}/adjust`, items)
    // 同步列表中的成绩（adjust 返回更新后的 GradeSheet）
    const r = allRows.value.find(x => x.id === row.value.id)
    if (r) Object.assign(r, { totalScore: g.totalScore, objectiveScore: g.objectiveScore, subjectiveScore: g.subjectiveScore, status: g.status })
    dirty.value = false
    ElMessage.success(`已保存：${g.totalScore} / ${g.fullScore}`)
    if (andNext && index.value < list.value.length - 1) {
      index.value++
      await loadDetail()
    }
  } catch (e) { /* 拦截器已提示 */ } finally { saving.value = false }
}

onMounted(async () => {
  window.addEventListener('scroll', loadVisibleCrops, { passive: true })
  window.addEventListener('resize', loadVisibleCrops)
  await loadPapers()
  await loadRows()
})
onBeforeUnmount(() => {
  window.removeEventListener('scroll', loadVisibleCrops)
  window.removeEventListener('resize', loadVisibleCrops)
})
</script>

<style scoped>
.rv-page { max-width: 560px; margin: 0 auto; padding: 12px 12px 92px; }
.rv-head { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; }
.rv-back { color: #409eff; text-decoration: none; font-size: 13px; }
.rv-title { font-size: 18px; margin: 0; flex: 1; text-align: center; }
.rv-card { background: #fff; border-radius: 12px; padding: 12px; box-shadow: 0 1px 4px rgba(0,0,0,.06); margin-bottom: 10px; }
.rv-bar { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; font-size: 12px; color: #606266; }
.rv-select { flex: 1; min-width: 120px; padding: 7px 8px; border: 1px solid #dcdfe6; border-radius: 6px; background: #fff; font-size: 13px; }
.rv-select-sm { flex: 0 0 92px; min-width: 92px; }
.rv-loading, .rv-empty { text-align: center; color: #909399; padding: 30px 0; }
.rv-progress-top { display: flex; justify-content: space-between; font-size: 13px; color: #606266; }
.rv-progress-status { color: #e6a23c; }
.rv-stu { margin: 8px 0 4px; }
.rv-stu-name { font-size: 20px; font-weight: 700; }
.rv-stu-info { font-size: 12px; color: #909399; margin-top: 2px; }
.rv-score-row { display: flex; align-items: center; justify-content: space-between; margin-top: 8px; padding-top: 8px; border-top: 1px dashed #eee; }
.rv-score-num { font-size: 34px; font-weight: 700; color: #409eff; }
.rv-score-full { font-size: 15px; color: #909399; }
.rv-score-label { font-size: 12px; color: #c0c4cc; margin-left: 6px; }
.rv-score-sub { font-size: 12px; color: #606266; line-height: 1.7; text-align: right; }
.rv-dirty { margin-top: 6px; font-size: 12px; color: #f56c6c; }
.rv-card-head { font-weight: 600; font-size: 14px; margin-bottom: 8px; }
.rv-q { border: 1px solid #ebeef5; border-radius: 8px; padding: 8px; margin-bottom: 8px; }
.rv-q-warn { background: #fdf6ec; }
.rv-q-miss { background: #fff1f0; border-color: #ffa39e; border-left: 4px solid #f5222d; padding-left: 7px; }
.rv-q-miss .rv-q-no, .rv-q-miss .rv-q-full { color: #f5222d; }
.rv-q-miss-tag { background: #f5222d; color: #fff; border-radius: 8px; padding: 1px 6px; font-size: 11px; }
.rv-q-miss .rv-score-input { border-color: #f5222d; color: #f5222d; background: #fff7f7; }
.rv-q-top { display: flex; align-items: center; gap: 6px; font-size: 12px; }
.rv-q-no { font-weight: 700; font-size: 14px; min-width: 30px; }
.rv-q-type { color: #909399; }
.rv-q-verdict { padding: 1px 6px; border-radius: 8px; font-size: 11px; }
.vc-ok { background: #f0f9eb; color: #67c23a; }
.vc-bad { background: #fef0f0; color: #f56c6c; }
.vc-warn { background: #fdf6ec; color: #e6a23c; }
.vc-gray { background: #f4f4f5; color: #909399; }
.rv-q-full { margin-left: auto; color: #909399; }
.rv-q-ans { display: flex; gap: 16px; font-size: 13px; margin: 6px 0; color: #606266; }
.rv-ok { color: #67c23a; }
.rv-bad { color: #f56c6c; }
.rv-q-give { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
.rv-mini { border: 1px solid #dcdfe6; background: #fff; border-radius: 5px; padding: 4px 7px; font-size: 11px; color: #606266; }
.rv-mini:active { background: #ecf5ff; }
.rv-q-give-label { margin-left: auto; font-size: 12px; color: #909399; }
.rv-score-input { width: 62px; padding: 5px; border: 1px solid #409eff; border-radius: 5px; text-align: center; font-size: 14px; font-weight: 600; }
.rv-q-img-wrap { margin-top: 6px; }
.rv-q-img { width: 100%; max-height: 120px; object-fit: contain; border: 1px solid #eee; border-radius: 4px; }
.rv-nav { position: fixed; left: 0; right: 0; bottom: 0; display: flex; gap: 6px; padding: 8px 12px calc(8px + env(safe-area-inset-bottom));
  background: #fff; box-shadow: 0 -2px 8px rgba(0,0,0,.08); max-width: 560px; margin: 0 auto; z-index: 10; }
.rv-nav-btn { flex: 1; padding: 11px 4px; border: 1px solid #dcdfe6; border-radius: 8px; background: #fff; font-size: 13px; }
.rv-nav-btn:disabled { opacity: .45; }
.rv-nav-save { flex: 1.4; background: #67c23a; border-color: #67c23a; color: #fff; font-weight: 600; }
.rv-nav-sub { display: flex; justify-content: space-between; margin-top: 6px; }
.rv-link { border: none; background: none; color: #409eff; font-size: 12px; padding: 4px; }
.rv-mask { position: fixed; inset: 0; background: rgba(0,0,0,.9); z-index: 100; display: flex; align-items: center; justify-content: center; }
.rv-mask-img { max-width: 100%; max-height: 100%; }
.rv-jump { background: #fff; border-radius: 12px; padding: 16px; width: 86%; max-width: 400px; }
.rv-jump-title { font-weight: 600; margin-bottom: 8px; }
.rv-jump-list { max-height: 50vh; overflow: auto; margin-top: 8px; }
.rv-jump-item { padding: 9px 4px; border-bottom: 1px dashed #eee; font-size: 13px; }
</style>
