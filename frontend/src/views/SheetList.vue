<template>
  <div>
    <h2 class="page-title">答题卡管理</h2>
    <div class="page-card batch-bar">
      <el-button type="primary" @click="openCreateCustom">＋ 新建自定义答题卡</el-button>
      <el-button type="danger" plain :disabled="!selected.length" :loading="batchDeleting" @click="batchDel">
        批量删除{{ selected.length ? `（已选 ${selected.length} 张）` : '' }}
      </el-button>
      <span v-if="!selected.length" class="batch-hint">在表格中勾选答题卡后可批量删除</span>
    </div>

    <div class="page-card" style="margin-bottom:10px">
      <el-form inline @submit.prevent>
        <el-form-item label="标题关键词">
          <el-input v-model="sheetFilter.title" clearable placeholder="标题包含…"
                    style="width:200px" @keyup.enter="load" />
        </el-form-item>
        <el-form-item label="试卷ID">
          <el-input v-model="sheetFilter.paperId" clearable placeholder="如 12"
                    style="width:120px" @keyup.enter="load" />
        </el-form-item>
        <el-form-item label="生成时间">
          <el-date-picker v-model="sheetFilter.dateRange" type="daterange" value-format="YYYY-MM-DD"
                          start-placeholder="开始" end-placeholder="结束" range-separator="至"
                          style="width:250px" :clearable="true" @change="load" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="load">搜索</el-button>
          <el-button @click="resetSheetFilter">重置</el-button>
        </el-form-item>
      </el-form>
    </div>

    <div class="page-card">
      <el-table :data="sheets" size="small" @selection-change="s => (selected = s)">
        <el-table-column type="selection" width="42" />
        <el-table-column prop="id" label="ID" width="60" sortable />
        <el-table-column prop="title" label="标题" sortable>
          <template #default="{ row }">
            <span>{{ row.title }}</span>
            <el-tag v-if="row.custom" size="small" type="warning" style="margin-left:6px">自定义</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="paperId" label="试卷ID" width="90" sortable />
        <el-table-column prop="pageCount" label="页数" width="70" sortable />
        <el-table-column prop="markerCount" label="定位点" width="80" sortable />
        <el-table-column prop="createTime" label="生成时间" width="160" sortable />
        <el-table-column label="操作" width="620">
          <template #default="{ row }">
            <el-button size="small" type="primary" @click="preview(row.id)">预览</el-button>
            <el-button size="small" type="success" @click="openAnswers(row)">设置答案</el-button>
            <el-button size="small" @click="printSheet(row)">打印</el-button>
            <el-button size="small" type="primary" plain @click="downloadPdf(row)">下载PDF</el-button>
            <el-button size="small" type="warning" plain @click="goGrading(row)">去阅卷</el-button>
            <el-button v-if="row.custom" size="small" type="primary" plain @click="openEditCustom(row)">编辑</el-button>
            <el-button size="small" type="danger" @click="del(row.id)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="dlg" :title="curTitle" width="70%">
      <img v-if="previewUrl" :src="previewUrl" style="width:100%" />
    </el-dialog>

    <!-- 新建/编辑自定义答题卡 -->
    <el-dialog v-model="customDlg" :title="customEditingId ? '编辑自定义答题卡' : '新建自定义答题卡'"
               width="1020px" append-to-body :close-on-click-modal="false">
      <div class="custom-form">
        <el-form label-width="96px" @submit.prevent>
          <el-form-item label="答题卡标题">
            <el-input v-model="customForm.title" maxlength="100" show-word-limit
                      placeholder="请输入答题卡标题（默认：自定义答题卡）" style="max-width:460px" />
          </el-form-item>
          <el-form-item label="纸张尺寸">
            <el-tag type="info">A4（210×297mm）</el-tag>
            <span class="custom-hint" style="margin-left:10px">A4 固定尺寸，四角带定位标记，可直接打印与扫描阅卷</span>
          </el-form-item>
          <el-form-item label="答题卡页数">
            <el-input-number v-model="customForm.pageCount" :min="1" :max="64" :step="1"
                             controls-position="right" style="width:130px" />
            <el-button size="small" style="margin-left:8px" @click="addOnePage">+1 页</el-button>
            <span class="custom-hint" style="margin-left:10px">内容过多会自动续页；此处可增加附加页（带定位标记与考生信息区）</span>
          </el-form-item>
        </el-form>

        <div class="sec-head">
          <span class="sec-title">大题设置</span>
          <span class="custom-hint">大题类型来自题型字典；样式默认，也可自定义大小</span>
          <el-button size="small" type="primary" style="margin-left:auto" @click="addCustomSection">＋ 添加大题</el-button>
        </div>
        <el-empty v-if="!customForm.sections.length" description="暂无大题，请点击“添加大题”" :image-size="60" />
        <div v-for="(sec, idx) in customForm.sections" :key="idx" class="sec-card">
          <div class="sec-row">
            <span class="sec-no">{{ cnNum(idx) }}、</span>
            <el-select v-model="sec.qType" placeholder="选择题型" style="width:150px" @change="onSectionTypeChange(sec)">
              <el-option v-for="t in Q_TYPE_OPTIONS" :key="t.code" :label="t.label" :value="t.code" />
            </el-select>
            <el-input v-model="sec.sectionName" placeholder="大题名称（默认同题型）" maxlength="100" style="width:170px" />
            <span class="sec-label">小题数</span>
            <el-input-number v-model="sec.count" :min="1" :max="300" :step="1"
                             controls-position="right" style="width:105px" />
            <span class="sec-label">每题分</span>
            <el-input-number v-model="sec.score" :min="0.5" :max="1000" :step="0.5" :precision="1"
                             controls-position="right" style="width:105px" />
            <span class="sec-sub">小计 {{ fmtScore(secSubtotal(sec)) }} 分</span>
            <el-button size="small" text :disabled="idx === 0" title="上移" @click="moveCustomSection(idx, -1)">↑</el-button>
            <el-button size="small" text :disabled="idx === customForm.sections.length - 1" title="下移"
                       @click="moveCustomSection(idx, 1)">↓</el-button>
            <el-button size="small" text type="danger" @click="removeCustomSection(idx)">删除</el-button>
          </div>
          <div class="sec-row sec-row2">
            <span class="sec-label">样式</span>
            <el-radio-group v-model="sec.customSize" size="small">
              <el-radio-button :value="false">默认</el-radio-button>
              <el-radio-button :value="true">自定义大小</el-radio-button>
            </el-radio-group>
            <template v-if="sec.customSize">
              <span class="sec-label">{{ customSizeLabel(sec) }}</span>
              <el-input-number v-model="sec.size" :min="1" :max="customSizeMax(sec)" :step="1" size="small"
                               controls-position="right" style="width:100px" />
              <span class="custom-hint">{{ customSizeHint(sec) }}</span>
            </template>
            <span v-else class="custom-hint">{{ defaultSizeHint(sec) }}</span>
          </div>
        </div>

        <div class="total-bar">
          <span>自动计算总分：<b>{{ fmtScore(customTotal) }}</b> 分</span>
          <span>共 <b>{{ customCount }}</b> 小题 · {{ customForm.sections.length }} 个大题</span>
        </div>
      </div>
      <template #footer>
        <el-button @click="customDlg = false">取消</el-button>
        <el-button type="primary" :loading="customSaving" @click="saveCustom">
          {{ customEditingId ? '保存修改' : '创建答题卡' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 快速设置答案：选择/判断点按钮，其余文本录入，保存写入题库 -->
    <el-dialog v-model="answerDlg" :title="answerTitle" width="880px" append-to-body
               :close-on-click-modal="false">
      <div v-loading="answerLoading">
        <el-alert type="info" :closable="false" show-icon
                  :title="answerIsCustom
                    ? '保存后标准答案保存在本答题卡中，机器阅卷以这里设置的标准答案为准。'
                    : '保存后答案会写入题库，机器阅卷和「导出含答案」都以这里的标准答案为准。'" />

        <div class="ans-toolbar">
          <el-button size="small" @click="batchOpen = !batchOpen">批量录入</el-button>
          <el-button size="small" @click="resetFromBank">{{ answerIsCustom ? '恢复修改前' : '恢复题库答案' }}</el-button>
          <span class="ans-stat">已填 {{ answeredCount }} / {{ answerItems.length }}</span>
        </div>

        <div v-if="batchOpen" class="batch-box">
          <el-input v-model="batchText" type="textarea" :rows="4"
                    placeholder="每行一题：1 A、2 B；也支持 1-5 ABCDA 连续填充。判断题用 √ / ×。" />
          <div class="batch-foot">
            <el-button size="small" type="primary" @click="applyBatch">解析并填入</el-button>
            <span class="batch-hint">题号是左侧灰色数字（卷面连续序号）</span>
          </div>
        </div>

        <div class="ans-scroll">
          <el-empty v-if="!answerItems.length" description="该答题卡没有题目" :image-size="60" />
          <div v-for="g in answerGroups" :key="g.sectionNo" class="ans-group">
            <div class="ans-group-title">{{ g.sectionName }}（{{ g.items.length }} 题）</div>
            <div v-for="it in g.items" :key="it.paperItemId || it.questionId" class="ans-row">
              <div class="ans-line">
                <span class="ans-seq">{{ it.seq }}</span>
                <el-tag size="small" :type="it.qType === 'CHOICE' || it.qType === 'JUDGE' ? 'warning' : 'info'">
                  {{ typeLabel(it.qType) }}
                </el-tag>
                <span class="ans-stem" :title="it.stem">{{ it.stem }}</span>

                <el-radio-group v-if="it.qType === 'CHOICE'" v-model="it.answer" size="small">
                  <el-radio-button v-for="k in choiceKeys(it)" :key="k" :value="k">{{ k }}</el-radio-button>
                  <el-radio-button value="">空</el-radio-button>
                </el-radio-group>
                <el-radio-group v-else-if="it.qType === 'JUDGE'" v-model="it.answer" size="small">
                  <el-radio-button value="√">√ 对</el-radio-button>
                  <el-radio-button value="×">× 错</el-radio-button>
                  <el-radio-button value="">空</el-radio-button>
                </el-radio-group>
                <el-input v-else v-model="it.answer" size="small" style="width:240px" placeholder="参考答案（可选）" />
              </div>
              <!-- 选择题：展示题库里的选项内容，选中项高亮 -->
              <div v-if="it.qType === 'CHOICE' && it.opts.length" class="ans-opts">
                <span v-for="o in it.opts" :key="o.key" class="ans-opt"
                      :class="{ active: it.answer === (o.key || '').trim().toUpperCase() }">
                  {{ o.key }}. {{ o.content }}
                </span>
              </div>
            </div>
          </div>
        </div>
      </div>

      <template #footer>
        <el-button @click="answerDlg = false">取消</el-button>
        <el-button type="primary" :loading="answerSaving" @click="saveAnswers">
          {{ answerIsCustom ? '保存' : '保存并写入题库' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import http, { Q_TYPE_LABELS, Q_TYPE_OPTIONS, loadQuestionTypes } from '../api'

const router = useRouter()
const sheets = ref([]); const dlg = ref(false); const previewUrl = ref(''); const curTitle = ref('')
const selected = ref([]); const batchDeleting = ref(false)
const sheetFilter = reactive({ title: '', paperId: '', dateRange: null })
function resetSheetFilter() {
  Object.assign(sheetFilter, { title: '', paperId: '', dateRange: null })
  load()
}

const answerDlg = ref(false); const answerLoading = ref(false); const answerSaving = ref(false)
const answerSheet = ref(null); const answerItems = ref([]); const answerIsCustom = ref(false)
const batchOpen = ref(false); const batchText = ref('')

/* ---------- 自定义答题卡新建/编辑 ---------- */
const customDlg = ref(false); const customEditingId = ref(null); const customSaving = ref(false)
const customForm = reactive({ title: '', pageCount: 1, sections: [] })

const isBubble = sec => sec.qType === 'CHOICE' || sec.qType === 'JUDGE'
const secSubtotal = sec => (Number(sec.count) || 0) * (Number(sec.score) || 0)
const fmtScore = n => {
  const v = Number(n) || 0
  return Math.round(v * 100) / 100
}
const customTotal = computed(() => customForm.sections.reduce((s, x) => s + secSubtotal(x), 0))
const customCount = computed(() => customForm.sections.reduce((s, x) => s + (Number(x.count) || 0), 0))

function cnNum(i) {
  const arr = ['一', '二', '三', '四', '五', '六', '七', '八', '九', '十']
  return i < arr.length ? arr[i] : String(i + 1)
}
function customSizeLabel(sec) {
  if (isBubble(sec)) return '每行列数'
  if (sec.qType === 'DRAW') return '答题框高度'
  return '每题作答行数'
}
function customSizeMax(sec) {
  if (sec.qType === 'CHOICE') return 8
  if (sec.qType === 'JUDGE') return 10
  return 40
}
function customSizeHint(sec) {
  if (isBubble(sec)) return sec.qType === 'CHOICE' ? '2~8 列，默认 5 列' : '2~10 列，默认 6 列'
  if (sec.qType === 'DRAW') return '数值×40px，默认 480~560px'
  if (sec.qType === 'FILL') return '每题横线条数，默认 1 条'
  return '每题作答横线条数，默认按分值 4~6 行'
}
function defaultSizeHint(sec) {
  if (isBubble(sec)) return '选择题默认每行 5 题，判断题默认每行 6 题'
  if (sec.qType === 'FILL') return '填空题默认左右两列、每题 1 条横线'
  if (sec.qType === 'DRAW') return '作图题默认空白绘图框'
  return '按分值自动计算作答行数（不少于 4 行）'
}
function newSection(qType = 'CHOICE') {
  return {
    qType,
    sectionName: Q_TYPE_LABELS[qType] || '',
    count: 5,
    score: 2,
    customSize: false,
    size: 4,
  }
}
function onSectionTypeChange(sec) {
  sec.sectionName = Q_TYPE_LABELS[sec.qType] || ''
  if (sec.customSize) {
    sec.size = isBubble(sec) ? (sec.qType === 'JUDGE' ? 6 : 5) : 4
  }
}
function addCustomSection() {
  customForm.sections.push(newSection('CHOICE'))
}
function removeCustomSection(idx) {
  customForm.sections.splice(idx, 1)
}
function moveCustomSection(idx, dir) {
  const to = idx + dir
  if (to < 0 || to >= customForm.sections.length) return
  const arr = customForm.sections
  ;[arr[idx], arr[to]] = [arr[to], arr[idx]]
}
function addOnePage() {
  customForm.pageCount = Math.min(64, (Number(customForm.pageCount) || 1) + 1)
}
function openCreateCustom() {
  customEditingId.value = null
  customForm.title = ''
  customForm.pageCount = 1
  customForm.sections = [newSection('CHOICE')]
  customDlg.value = true
}
async function openEditCustom(row) {
  try {
    const d = await http.get(`/answer-sheet/${row.id}/custom`)
    customEditingId.value = row.id
    customForm.title = d.title || row.title || ''
    customForm.pageCount = Math.max(1, Number(d.minPages) || 1)
    customForm.sections = (d.sections || []).map(s => ({
      qType: s.qType || '',
      sectionName: s.sectionName || '',
      count: Math.max(1, Number(s.count) || 1),
      score: Number(s.score) || 1,
      customSize: !!s.customSize,
      size: Math.max(1, Number(s.size) || (isBubble(s) ? 5 : 4)),
    }))
    customDlg.value = true
  } catch (e) { /* 拦截器已提示 */ }
}
async function saveCustom() {
  if (!customForm.sections.length) {
    ElMessage.warning('请至少添加一个大题')
    return
  }
  for (let i = 0; i < customForm.sections.length; i++) {
    const s = customForm.sections[i]
    if (!s.qType) {
      ElMessage.warning(`第 ${i + 1} 个大题请选择题型`)
      return
    }
    if (!s.count || Number(s.count) < 1) {
      ElMessage.warning(`第 ${i + 1} 个大题的小题数量至少为 1`)
      return
    }
    if (!s.score || Number(s.score) <= 0) {
      ElMessage.warning(`第 ${i + 1} 个大题的每题分数必须大于 0`)
      return
    }
  }
  const payload = {
    title: (customForm.title || '').trim(),
    pageCount: Math.max(1, Number(customForm.pageCount) || 1),
    sections: customForm.sections.map(s => ({
      sectionName: (s.sectionName || '').trim() || (Q_TYPE_LABELS[s.qType] || ''),
      qType: s.qType,
      count: Number(s.count),
      score: Number(s.score),
      customSize: !!s.customSize,
      size: s.customSize ? Number(s.size) || 1 : null,
    })),
  }
  customSaving.value = true
  try {
    if (customEditingId.value) {
      await http.put(`/answer-sheet/${customEditingId.value}/custom`, payload)
      ElMessage.success('答题卡已更新')
    } else {
      await http.post('/answer-sheet/custom', payload)
      ElMessage.success('自定义答题卡已创建，可点击“去阅卷”或“预览”查看')
    }
    customDlg.value = false
    await load()
  } catch (e) { /* 拦截器已提示 */ } finally {
    customSaving.value = false
  }
}
function goGrading(row) {
  router.push({ path: '/grading', query: row.paperId ? { paperId: row.paperId } : {} })
}

const typeLabel = t => Q_TYPE_LABELS[t] || t || '其他'
const answerTitle = computed(() => `快速设置答案 · ${answerSheet.value?.title || ''}`)
const answeredCount = computed(() => answerItems.value.filter(x => (x.answer || '').trim()).length)

const answerGroups = computed(() => {
  const m = new Map()
  for (const it of answerItems.value) {
    const key = it.sectionNo == null ? 0 : it.sectionNo
    if (!m.has(key)) {
      m.set(key, { sectionNo: key, sectionName: it.sectionName || '未命名大题', items: [] })
    }
    m.get(key).items.push(it)
  }
  return [...m.values()]
})

async function load() {
  const params = { page: 1, size: 50 }
  if (sheetFilter.title) params.title = sheetFilter.title.trim()
  if (sheetFilter.paperId !== '' && sheetFilter.paperId != null) {
    params.paperId = Number(sheetFilter.paperId) || undefined
  }
  if (sheetFilter.dateRange?.length === 2) {
    params.startTime = sheetFilter.dateRange[0]
    params.endTime = sheetFilter.dateRange[1]
  }
  const d = await http.get('/answer-sheet/list', { params })
  sheets.value = (d.records || []).map(r => {
    if (r.custom != null) return r
    let custom = false
    try { custom = !!JSON.parse(r.layoutJson || '{}').custom } catch (e) { /* 忽略解析失败 */ }
    return { ...r, custom }
  })
  selected.value = []
}

function preview(id) {
  // 加时间戳，避免浏览器命中旧预览图缓存
  previewUrl.value = `/api/answer-sheet/${id}/image?scale=2&t=${Date.now()}`
  curTitle.value = '答题卡预览'
  dlg.value = true
}

/* 下载按 A4 分页的多页 PDF：每页答题卡对应一张 A4，直接打印不串页 */
function downloadPdf(row) {
  const a = document.createElement('a')
  a.href = `/api/answer-sheet/${row.id}/pdf`
  a.download = row.title + '.pdf'
  a.click()
}

/* 按 A4 逐页打印：每页单独出图，避免整张长图被压成一页 */
function printSheet(row) {
  const pages = Math.max(1, row.pageCount || 1)
  let imgs = ''
  for (let i = 0; i < pages; i++) {
    imgs += '<div class="pg"><img src="/api/answer-sheet/' + row.id + '/page/' + i +
      '/image?scale=1" onload="if(++n>=' + pages + ')window.print()"></div>'
  }
  const html = '<!doctype html><html><head><meta charset="utf-8"><title>' + row.title + '</title>' +
    '<style>@page{size:A4;margin:0}html,body{margin:0;padding:0}' +
    // 每页容器固定 A4 尺寸并裁掉溢出：答题卡图（2480x3508）比 A4 纸比例略高，
    // 若只按宽度缩放，每页会多出几毫米内容被挤到下一页，打印出现整页空白
    '.pg{width:210mm;height:297mm;overflow:hidden;page-break-after:always;break-after:page}' +
    '.pg:last-child{page-break-after:auto;break-after:auto}' +
    'img{width:100%;height:100%;object-fit:contain;display:block}</style>' +
    '</head><body><script>var n=0;<\/script>' + imgs + '</body></html>'
  const w = window.open('', '_blank')
  if (!w) { ElMessage.warning('浏览器拦截了打印窗口，请允许弹窗后重试'); return }
  w.document.open()
  w.document.write(html)
  w.document.close()
}

/* 判断题题库答案可能是 √/×/对/错/A/B，统一成答题卡按钮的值 */
function normalizeJudge(raw) {
  const v = (raw || '').trim()
  if (!v) return ''
  const u = v.toUpperCase()
  if (v === '×' || u === 'X' || v.includes('错') || v.includes('不正确')
      || ['F', 'FALSE', 'B'].includes(u)) return '×'
  if (v === '√' || v.includes('对') || v.includes('正确')
      || ['T', 'TRUE', 'A'].includes(u)) return '√'
  return v
}

/* 选择题答案统一成单个大写选项字母，避免「b.」之类的录入导致按钮选不中 */
function normalizeChoice(raw) {
  const v = (raw || '').trim().toUpperCase()
  const m = v.match(/[A-D]/)
  return m ? m[0] : (raw || '').trim()
}

/* 题库 options 是 JSON 字符串：[{key,content}] 或 {A:'xx'} 都要能解析 */
function parseOpts(raw) {
  let arr = raw
  if (typeof raw === 'string') {
    try { arr = JSON.parse(raw || '[]') } catch (e) { return [] }
  }
  if (Array.isArray(arr)) return arr.map(o => ({ key: o?.key || '', content: o?.content || '' }))
  if (arr && typeof arr === 'object') return Object.entries(arr).map(([k, v]) => ({ key: k, content: String(v) }))
  return []
}

/* 选择题按钮按题目实际选项生成；没有选项时退回 A-D */
function choiceKeys(it) {
  const ks = (it.opts || []).map(o => (o.key || '').trim().toUpperCase()).filter(Boolean)
  return ks.length ? ks : ['A', 'B', 'C', 'D']
}

async function openAnswers(row) {
  answerSheet.value = row
  answerIsCustom.value = !!row.custom
  answerDlg.value = true
  answerLoading.value = true
  batchOpen.value = false
  batchText.value = ''
  try {
    const d = await http.get(`/answer-sheet/${row.id}/answers`)
    answerIsCustom.value = !!(d.custom || row.custom)
    answerItems.value = (d.items || []).map(x => {
      let answer = x.answer || ''
      if (x.qType === 'JUDGE') answer = normalizeJudge(answer)
      else if (x.qType === 'CHOICE') answer = normalizeChoice(answer)
      return { ...x, answer, bankAnswer: answer, opts: parseOpts(x.options) }
    })
  } catch (e) {
    answerItems.value = []
  } finally {
    answerLoading.value = false
  }
}

function resetFromBank() {
  for (const it of answerItems.value) it.answer = it.bankAnswer
  ElMessage.success(answerIsCustom.value ? '已恢复为修改前答案' : '已恢复为题库现有答案')
}

function applyBatch() {
  const lines = batchText.value.split(/\r?\n/).map(s => s.trim()).filter(Boolean)
  let n = 0
  for (const line of lines) {
    const range = line.match(/^(\d+)\s*[-~]\s*(\d+)\s*[:：]?\s*([A-Da-d√×]+)$/)
    if (range) {
      const start = Number(range[1]); const end = Number(range[2]); const ans = range[3]
      for (let i = start; i <= end && i - start < ans.length; i++) {
        if (setBySeq(i, ans[i - start])) n++
      }
      continue
    }
    const one = line.match(/^(\d+)\s*[.、:：]?\s*(\S+)$/)
    if (one && setBySeq(Number(one[1]), one[2])) n++
  }
  ElMessage.success(n ? `已填入 ${n} 题，请核对后保存` : '没有识别到可填充的题号')
}

function setBySeq(seq, raw) {
  const it = answerItems.value.find(x => Number(x.seq) === seq)
  if (!it) return false
  const v = String(raw || '').trim()
  if (!v) return false
  if (it.qType === 'CHOICE') {
    it.answer = v.toUpperCase().slice(0, 1)
  } else if (it.qType === 'JUDGE') {
    it.answer = normalizeJudge(v)
  } else {
    it.answer = v
  }
  return true
}

async function saveAnswers() {
  if (!answerItems.value.length) return
  const changed = answerItems.value.filter(
    x => (x.answer || '').trim() !== (x.bankAnswer || '').trim()
  )
  if (!changed.length) {
    ElMessage.info('答案没有变化')
    return
  }
  answerSaving.value = true
  try {
    const r = await http.post(`/answer-sheet/${answerSheet.value.id}/answers`, {
      items: changed.map(x => ({
        questionId: x.questionId || undefined,
        paperItemId: x.paperItemId,
        answer: (x.answer || '').trim(),
      })),
    })
    ElMessage.success(answerIsCustom.value
      ? `已保存 ${r.updated} 题答案`
      : `已保存 ${r.updated} 题答案，并写入题库`)
    answerDlg.value = false
  } finally {
    answerSaving.value = false
  }
}

async function del(id) {
  let grades = 0
  try { grades = await http.post('/answer-sheet/grade-count', [id]) } catch { /* 忽略统计失败 */ }
  const msg = grades > 0
    ? `删除此答题卡将一并删除与其相关的 ${grades} 条阅卷记录（含成绩、作答截图与图片），且不可恢复。确定继续吗？`
    : '确定删除此答题卡吗？删除后不可在列表中恢复。'
  try {
    await ElMessageBox.confirm(msg, '删除答题卡', {
      type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消',
    })
  } catch { return }
  await http.delete(`/answer-sheet/${id}`)
  ElMessage.success(grades > 0 ? `已删除答题卡及 ${grades} 条关联阅卷记录` : '已删除')
  load()
}

/** 批量删除勾选的答题卡（同时删除关联阅卷记录） */
async function batchDel() {
  const n = selected.value.length
  let grades = 0
  try { grades = await http.post('/answer-sheet/grade-count', selected.value.map(s => s.id)) } catch { /* 忽略统计失败 */ }
  const msg = grades > 0
    ? `确定删除选中的 ${n} 张答题卡吗？将一并删除与其相关的 ${grades} 条阅卷记录（含成绩、作答截图与图片），且不可恢复。`
    : `确定删除选中的 ${n} 张答题卡吗？删除后不可在列表中恢复。`
  try {
    await ElMessageBox.confirm(msg, '批量删除', {
      type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消',
    })
  } catch { return }
  batchDeleting.value = true
  try {
    const cnt = await http.post('/answer-sheet/batch-delete', selected.value.map(s => s.id))
    if (!cnt) {
      ElMessage.warning('未删除任何答题卡（所选记录可能已不存在）')
    } else {
      ElMessage.success(`已删除 ${cnt} 张答题卡${grades > 0 ? `及 ${grades} 条关联阅卷记录` : ''}`)
    }
    selected.value = []
    await load()
  } catch (e) { /* 拦截器提示 */ } finally { batchDeleting.value = false }
}

onMounted(() => {
  loadQuestionTypes()
  load()
})
</script>

<style scoped>
.batch-bar { display: flex; align-items: center; gap: 12px; margin-bottom: 10px; }
.batch-hint { font-size: 12px; color: #909399; }
.ans-toolbar { display: flex; align-items: center; gap: 10px; margin: 10px 0; }
.ans-stat { margin-left: auto; font-size: 12px; color: #909399; }
.batch-box { margin-bottom: 10px; }
.batch-foot { display: flex; align-items: center; gap: 10px; margin-top: 8px; }
.batch-hint { font-size: 12px; color: #909399; }
.ans-scroll { max-height: 52vh; overflow-y: auto; padding-right: 6px; }
.ans-group { margin-bottom: 10px; }
.ans-group-title { font-weight: 600; font-size: 13px; margin: 8px 0 4px; color: #303133; }
.ans-row { padding: 5px 0; border-bottom: 1px dashed #f0f0f0; }
.ans-line { display: flex; align-items: center; gap: 8px; }
.ans-opts { display: flex; flex-wrap: wrap; gap: 4px 14px; padding: 3px 0 2px 38px; }
.ans-opt { font-size: 12px; color: #606266; }
.ans-opt.active { color: #409eff; font-weight: 600; }
.ans-seq { width: 30px; text-align: center; color: #909399; font-size: 12px; flex-shrink: 0; }
.ans-stem {
  flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis;
  white-space: nowrap; font-size: 12px; color: #606266;
}
.custom-form { max-height: 64vh; overflow-y: auto; padding-right: 4px; }
.custom-hint { font-size: 12px; color: #909399; }
.sec-head { display: flex; align-items: center; gap: 10px; margin: 6px 0 10px; }
.sec-title { font-weight: 600; font-size: 14px; color: #303133; }
.sec-card { border: 1px solid #ebeef5; border-radius: 6px; padding: 10px 12px; margin-bottom: 10px; background: #fafafa; }
.sec-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.sec-row2 { margin-top: 8px; padding-top: 8px; border-top: 1px dashed #ebeef5; }
.sec-no { font-weight: 600; color: #606266; min-width: 24px; }
.sec-label { font-size: 12px; color: #606266; }
.sec-sub { font-size: 12px; color: #409eff; min-width: 74px; }
.total-bar {
  display: flex; align-items: center; gap: 24px; padding: 10px 12px;
  background: #f4f9ff; border-radius: 6px; font-size: 13px; color: #303133;
}
</style>
