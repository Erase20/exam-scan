<template>
  <div v-loading="loading">
    <div v-if="!loading" class="view-toolbar no-print">
      <div class="toolbar-main">
        <span class="toolbar-badge">单题视图</span>
        <el-button @click="$router.push('/questions')">← 返回题库</el-button>
        <el-button @click="copyLink">复制本题链接</el-button>
        <el-button type="info" plain @click="toggleFull">{{ isFull ? '退出全屏' : '⛶ 全屏显示' }}</el-button>
        <el-button type="primary" @click="printQuestion">打印 / 另存 PDF</el-button>
      </div>
      <div class="toolbar-side">
        <el-switch v-model="showAnswer" active-text="显示答案" inactive-text="隐藏答案" />
        <span v-if="q" class="toolbar-meta">
          题目 ID：{{ q.id }} · {{ typeLabel(q.qType) }} · {{ fmtNum(q.score) }} 分
        </span>
      </div>
    </div>

    <div v-if="q" ref="sheet" class="paper-sheet single-sheet">
      <div class="sheet-inner">
        <div class="single-head no-print">
          <div class="head-left">
            <span class="q-badge">{{ q.qNo ? `第 ${q.qNo} 题` : '题目详情' }}</span>
            <span class="head-title">{{ typeLabel(q.qType) }} · {{ fmtNum(q.score) }} 分</span>
          </div>
          <div class="head-tools">
            <span v-if="q.courseNo" class="meta-chip">课号 {{ q.courseNo }}</span>
            <span v-if="q.knowledge" class="meta-chip">知识点 {{ q.knowledge }}</span>
            <template v-if="isFull">
              <el-switch v-model="showAnswer" size="small" active-text="显示答案" inactive-text="隐藏答案" />
              <el-button size="small" text bg @click="toggleFull">退出全屏</el-button>
            </template>
          </div>
        </div>
        <div class="head-rule"></div>
        <p class="p-stem"><span v-html="stemHtml"></span></p>
        <div v-if="images.length" class="p-imgs">
          <img v-for="(u, i) in images" :key="i" :src="u" alt="">
        </div>
        <p v-if="opts.length" class="p-opts">
          <span v-for="o in opts" :key="o.key">{{ o.key }}．{{ o.content }}</span>
        </p>
        <p v-if="ansHtml" class="p-extra" v-html="ansHtml"></p>
        <div v-else-if="showAnswer" class="p-extra p-extra-empty">本题无答案信息</div>
      </div>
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
.view-toolbar {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 12px 16px; margin-bottom: 16px;
  background: linear-gradient(120deg, #ffffff, #f7fbff);
  border: 1px solid #e4ecf7; border-radius: 14px;
  box-shadow: 0 4px 18px rgba(31, 89, 148, .06);
}
.toolbar-main, .toolbar-side { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.toolbar-badge {
  padding: 6px 12px; border-radius: 999px; color: #fff; font-size: 13px; font-weight: 700;
  letter-spacing: .5px; background: linear-gradient(135deg, #409eff, #337ecc);
  box-shadow: 0 4px 10px rgba(64, 158, 255, .28);
}
.toolbar-meta { font-size: 12px; color: #7b8794; }

.single-sheet {
  max-width: 900px; margin: 0 auto; min-height: 50vh; padding: 0;
  border: 1px solid #ead9a6; border-radius: 18px; overflow: hidden;
  background: linear-gradient(145deg, #fffef9 0%, #fff8e6 100%);
  box-shadow: 0 14px 36px rgba(103, 75, 20, .10);
  font-family: '宋体', SimSun, 'STSong', serif; font-size: 14px; color: #1f2329;
}
.sheet-inner { padding: 36px 48px 42px; }
.single-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; }
.head-left { display: flex; align-items: center; gap: 12px; }
.q-badge {
  display: inline-block; padding: 8px 18px; border-radius: 12px; white-space: nowrap;
  background: linear-gradient(135deg, #409eff, #1d66c4); color: #fff;
  font-family: 'Microsoft YaHei', sans-serif; font-size: 17px; font-weight: 700;
  box-shadow: 0 6px 14px rgba(64, 158, 255, .25);
}
.head-title { font-family: 'Microsoft YaHei', sans-serif; font-size: 15px; font-weight: 600; color: #5a4632; }
.head-tools { display: flex; align-items: center; justify-content: flex-end; gap: 10px; flex-wrap: wrap; font-size: 12px; color: #6b7280; }
.meta-chip {
  padding: 5px 12px; border-radius: 999px; background: #fff; color: #8a6d3b;
  border: 1px solid #eadfc4; box-shadow: 0 2px 6px rgba(120, 90, 20, .05);
}
.head-rule {
  height: 4px; margin: 20px 0 26px; border-radius: 4px;
  background: linear-gradient(90deg, #409eff 0%, #67c23a 45%, #e6a23c 100%);
  box-shadow: 0 2px 8px rgba(64, 158, 255, .2);
}
.p-stem { margin: 0; line-height: 1.95; font-size: 24px; font-weight: 600; color: #1f2329; white-space: pre-wrap; word-break: break-word; }
.p-opts { margin: 18px 0 0; color: #333; font-size: 20px; line-height: 2.1; }
.p-opts span { display: inline-block; margin: 0 18px 6px 0; padding: 2px 12px; border-radius: 10px; background: rgba(255, 255, 255, .65); white-space: pre-wrap; word-break: break-word; }
.p-imgs { display: flex; flex-wrap: wrap; gap: 14px; margin-top: 18px; }
.p-imgs img {
  max-width: 320px; max-height: 300px; border: 1px solid #eadfc4; border-radius: 10px;
  box-shadow: 0 4px 12px rgba(90, 60, 10, .08);
}
.p-extra {
  margin: 26px 0 0; padding: 16px 20px; border-radius: 12px;
  background: rgba(192, 0, 0, .05); border-left: 4px solid #c00000;
  color: #c00000; font-size: 18px; line-height: 1.8; white-space: pre-wrap; word-break: break-word;
}
.p-extra-empty { color: #909399; background: #f5f7fa; border-left-color: #c0c4cc; }

/* 全屏：auto margin 让内容整体居中；内容超出一屏时仍可正常滚动 */
.single-sheet:fullscreen {
  width: 100vw; height: 100vh; max-width: none; min-height: 0; padding: 3vh 5vw;
  border: 0; border-radius: 0; box-shadow: none; overflow: auto;
  display: flex; align-items: stretch; justify-content: center;
  background:
    radial-gradient(circle at 20% 15%, rgba(64, 158, 255, .14), transparent 38%),
    radial-gradient(circle at 82% 80%, rgba(230, 162, 60, .18), transparent 42%),
    linear-gradient(135deg, #f4f8ff 0%, #fff9e8 100%);
  font-family: '黑体', SimHei, 'Microsoft YaHei', sans-serif;
}
.single-sheet:fullscreen .sheet-inner {
  width: min(100%, 1320px); margin: auto; padding: 5vh 5vw;
  position: relative; overflow: hidden;
  border: 1px solid rgba(255, 255, 255, .9); border-radius: 28px;
  background: rgba(255, 254, 248, .96);
  box-shadow: 0 30px 80px rgba(50, 70, 110, .22), inset 0 1px 0 rgba(255, 255, 255, .9);
  backdrop-filter: blur(6px);
}
.single-sheet:fullscreen .sheet-inner::before {
  content: ''; position: absolute; left: 0; right: 0; top: 0; height: 8px;
  background: linear-gradient(90deg, #409eff, #67c23a, #e6a23c, #f56c6c);
}
.single-sheet:fullscreen .single-head { align-items: center; }
.single-sheet:fullscreen .head-title { font-size: clamp(18px, 1.6vw, 26px); }
.single-sheet:fullscreen .q-badge { font-size: clamp(20px, 1.8vw, 30px); padding: 10px 24px; }
.single-sheet:fullscreen .meta-chip { font-size: clamp(13px, 1.1vw, 18px); padding: 7px 16px; }
.single-sheet:fullscreen .head-rule { height: 5px; margin: 3vh 0 4vh; }
.single-sheet:fullscreen .p-stem {
  font-size: clamp(30px, 3.2vw, 54px); line-height: 1.75; font-weight: 700;
  text-align: left; letter-spacing: .5px;
}
.single-sheet:fullscreen .p-opts {
  margin-top: 4vh; text-align: left; font-size: clamp(24px, 2.3vw, 38px); line-height: 1.9;
}
.single-sheet:fullscreen .p-opts span {
  margin: 0 20px 12px; padding: 10px 22px; border-radius: 16px;
  background: #fffaf0; border: 1px solid #f0dfae; box-shadow: 0 4px 12px rgba(120, 90, 20, .06);
}
.single-sheet:fullscreen .p-imgs { justify-content: center; margin-top: 4vh; }
.single-sheet:fullscreen .p-imgs img { max-height: 38vh; max-width: min(100%, 720px); }
.single-sheet:fullscreen .p-extra {
  display: block; margin: 4vh 0 0; padding: 18px 30px; border-radius: 18px;
  font-size: clamp(22px, 2vw, 34px); text-align: left;
  background: rgba(192, 0, 0, .06); border: 1px solid rgba(192, 0, 0, .16);
  box-shadow: 0 8px 20px rgba(192, 0, 0, .08);
}
.single-sheet:fullscreen .p-extra-empty {
  color: #909399; background: #f5f7fa; border-color: #e4e7ed; box-shadow: none;
}
@media print {
  .no-print { display: none !important; }
  .single-sheet { box-shadow: none; margin: 0; max-width: none; border: 0; border-radius: 0; }
  .sheet-inner { padding: 0; }
}
</style>

<style>
/* v-html 注入的元素不带 scoped 属性，答案相关类必须放全局块才生效 */
.ans-red { color: #c00000; font-weight: 700; }
.ans-analysis { color: #606266; }
.blank-ans { color: #c00000; font-weight: 700; }
.single-sheet:fullscreen { border: 5px solid #409EFF; }
</style>
