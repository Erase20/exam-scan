<template>
  <div v-loading="loading">
    <div v-if="!loading" class="page-card no-print">
      <el-button @click="$router.push('/questions')">← 返回题库</el-button>
      <el-button @click="copyLink">复制本题链接</el-button>
      <el-button type="info" plain @click="toggleFull">{{ isFull ? '退出全屏' : '⛶ 全屏显示' }}</el-button>
      <el-button type="primary" @click="printQuestion">打印 / 另存 PDF</el-button>
      <el-switch v-model="showAnswer" active-text="显示答案" inactive-text="隐藏答案" style="margin-left:12px" />
      <span v-if="q" style="margin-left:12px;font-size:12px;color:#909399">
        题目 ID：{{ q.id }} · {{ typeLabel(q.qType) }} · {{ fmtNum(q.score) }} 分
      </span>
    </div>

    <div v-if="q" ref="sheet" class="paper-sheet single-sheet">
      <div class="single-head no-print">
        <span>
          <b>{{ q.qNo ? `第 ${q.qNo} 题` : '题目详情' }}</b>
          　{{ typeLabel(q.qType) }}　{{ fmtNum(q.score) }} 分
        </span>
        <span class="single-tools">
          <span v-if="q.courseNo">课号：{{ q.courseNo }}</span>
          <span v-if="q.knowledge">知识点：{{ q.knowledge }}</span>
        </span>
      </div>
      <p class="p-stem"><span v-html="stemHtml"></span></p>
      <div v-if="images.length" class="p-imgs">
        <img v-for="(u, i) in images" :key="i" :src="u" alt="">
      </div>
      <p v-if="opts.length" class="p-opts">
        <span v-for="o in opts" :key="o.key">{{ o.key }}．{{ o.content }}　　</span>
      </p>
      <p v-if="ansHtml" class="p-extra" v-html="ansHtml"></p>
      <div v-else-if="showAnswer" class="p-extra" style="color:#c0c4cc">本题无答案信息</div>
    </div>
    <el-empty v-else-if="!loading" description="题目不存在或已被删除" />
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import http, { Q_TYPE_LABELS } from '../api'

const route = useRoute()
const q = ref(null)
const loading = ref(false)
const showAnswer = ref(false)
const sheet = ref(null)
const isFull = ref(false)

const typeLabel = t => Q_TYPE_LABELS[t] || t
const fmtNum = n => String(Number(n ?? 0)).replace(/\.0$/, '')
const imgList = p => (p || '').split(',').map(s => s.trim()).filter(Boolean)
const escHtml = s => (s == null ? '' : String(s))
  .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
// 与试卷预览同一套规则：括号空位 / 连续下划线
const BLANK_RE = /[（(][\s\u3000_＿]*[)）]|[_＿]{2,}/g
const splitAnswers = a => (a || '').split(/[\s；;，,]+/).map(s => s.trim()).filter(Boolean)
const canFill = t => t === 'FILL' || t === 'CHOICE' || t === 'JUDGE'

const images = computed(() => imgList(q.value?.imagePath))
const opts = computed(() => {
  try {
    const arr = JSON.parse(q.value?.options || '[]')
    return Array.isArray(arr)
      ? arr
      : Object.entries(arr || {}).map(([k, v]) => ({ key: k, content: String(v) }))
  } catch (e) {
    return []
  }
})

const stemHtml = computed(() => {
  if (!q.value) return ''
  let stem = escHtml(q.value.stem || '').trim()
  if (!showAnswer.value) return stem
  const answers = splitAnswers(q.value.answer)
  if (!answers.length || !canFill(q.value.qType)) return stem
  let i = 0
  stem = stem.replace(BLANK_RE, m => i < answers.length
    ? `<span class="blank-ans">（${escHtml(answers[i++])}）</span>` : m)
  if (i < answers.length) {
    stem += '<br><span class="ans-red">【其余答案】' + answers.slice(i).map(escHtml).join('；') + '</span>'
  }
  return stem
})

const ansHtml = computed(() => {
  if (!showAnswer.value || !q.value) return ''
  const parts = []
  const hasBlank = !!((q.value.stem || '').match(BLANK_RE))
  if (q.value.answer && !(canFill(q.value.qType) && hasBlank)) {
    parts.push('<span class="ans-red">【答案】' + escHtml(q.value.answer) + '</span>')
  }
  if (q.value.analysis) {
    parts.push('<span class="ans-analysis">【解析】' + escHtml(q.value.analysis) + '</span>')
  }
  return parts.join('　')
})

async function load() {
  loading.value = true
  try {
    q.value = await http.get(`/question/${route.params.id}`)
  } catch (e) {
    q.value = null
  } finally {
    loading.value = false
  }
}

function toggleFull() {
  const el = sheet.value
  if (!el) return
  if (document.fullscreenElement) document.exitFullscreen()
  else el.requestFullscreen?.()
}
function onFsChange() { isFull.value = !!document.fullscreenElement }
function printQuestion() { window.print() }

async function copyLink() {
  const url = window.location.href
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(url)
    } else {
      const ta = document.createElement('textarea')
      ta.value = url
      ta.style.position = 'fixed'
      ta.style.opacity = '0'
      document.body.appendChild(ta)
      ta.select()
      document.execCommand('copy')
      document.body.removeChild(ta)
    }
    ElMessage.success('题目链接已复制')
  } catch (e) {
    ElMessage.error('复制失败，请手动复制：' + url)
  }
}

watch(() => route.params.id, load)
onMounted(() => {
  load()
  document.addEventListener('fullscreenchange', onFsChange)
})
onBeforeUnmount(() => document.removeEventListener('fullscreenchange', onFsChange))
</script>

<style scoped>
.page-card { margin-bottom: 12px; }
.single-sheet {
  max-width: 900px; margin: 0 auto; min-height: 50vh;
  background: #fffdf0; border: 1px solid #f0dfae;
  padding: 44px 56px;
  box-shadow: 0 2px 12px rgba(0,0,0,.1);
  font-family: '宋体', SimSun, 'STSong', serif; font-size: 14px;
}
.single-head { display: flex; justify-content: space-between; align-items: center; margin-bottom: 18px; font-size: 16px; }
.single-tools { display: inline-flex; align-items: center; gap: 10px; font-size: 12px; color: #606266; }
.p-stem { line-height: 1.9; margin: 6px 0 2px; }
.p-opts { color: #333; margin: 2px 0 2px 24px; }
.p-imgs img { max-width: 300px; max-height: 240px; margin: 6px 8px 0 0; border: 1px solid #eee; }
.p-extra { color: #c00000; font-size: 15px; margin: 2px 0 0 24px; }
.single-sheet .p-stem { font-size: 24px; line-height: 2; }
.single-sheet .p-opts { font-size: 21px; line-height: 2.2; }
.single-sheet .p-extra { font-size: 20px; line-height: 1.8; }
.single-sheet .p-imgs img { max-height: 340px; }
.single-sheet:fullscreen {
  max-width: none; width: 100vw; height: 100vh;
  padding: 4vh 9vw; box-shadow: none;
  display: flex; flex-direction: column;
  overflow-y: auto;
  background: linear-gradient(180deg, #fffef5 0%, #fff6d9 100%);
  font-family: '黑体', SimHei, 'Microsoft YaHei', sans-serif;
}
.single-sheet:fullscreen > .single-head { margin-top: auto; }
.single-sheet:fullscreen .single-head { font-size: 24px; margin-bottom: 32px; }
.single-sheet:fullscreen .p-stem { font-size: 42px; line-height: 1.8; font-weight: 700; }
.single-sheet:fullscreen .p-opts { font-size: 36px; line-height: 1.9; }
.single-sheet:fullscreen .p-extra { font-size: 32px; line-height: 1.7; }
.single-sheet:fullscreen .p-imgs { text-align: center; }
.single-sheet:fullscreen .p-imgs img { max-height: 38vh; max-width: 100%; }
@media print {
  .no-print { display: none !important; }
  .single-sheet { box-shadow: none; margin: 0; max-width: none; padding: 0; }
}
</style>

<style>
/* v-html 注入的元素不带 scoped 属性，答案相关类必须放全局块才生效 */
.ans-red { color: #c00000; font-weight: 700; }
.ans-analysis { color: #606266; }
.blank-ans { color: #c00000; font-weight: 700; }
.single-sheet:fullscreen { border: 5px solid #409EFF; }
</style>
