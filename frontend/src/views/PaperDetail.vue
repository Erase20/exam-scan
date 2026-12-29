<template>
  <div v-if="paper">
    <h2 v-if="!preview" class="page-title">{{ paper.title }}
      <el-tag style="margin-left:8px">总分 {{ paper.totalScore }} 分 · {{ paper.questionCount }} 题</el-tag>
      <el-button size="small" text type="primary" style="margin-left:10px" @click="renameTitle">✎ 修改名称</el-button>
    </h2>
    <div v-if="!preview" class="page-card">
      <el-button type="primary" @click="$router.push('/papers')">返回列表</el-button>
      <el-button type="warning" plain @click="startPreview">试卷预览</el-button>
      <el-dropdown style="margin-left:12px" @command="m => exportPaper(m)">
        <el-button>
          导出 Word ▾
        </el-button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="none">试卷（不含答案）</el-dropdown-item>
            <el-dropdown-item command="inline">试卷 + 答案填在相应位置</el-dropdown-item>
            <el-dropdown-item command="separate">试卷 + 答案页（末页集中）</el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
      <el-button @click="exportNumbering">导出题号对照表</el-button>
      <el-button type="info" plain @click="exportBackup">导出备份</el-button>
      <el-button type="info" plain @click="shuffleItems" :loading="shuffling">随机排序</el-button>
      <el-button type="info" plain @click="sortByCourseNo" :loading="sortingByCourse">按课号排序</el-button>
      <el-button type="success" @click="genSheet" :loading="genLoading">生成答题卡</el-button>
      <el-button type="primary" plain @click="openAddPicker">＋ 从题库添加题目</el-button>
      <el-button type="primary" plain @click="openAddSection">＋ 增加大题名称</el-button>
    </div>

    <!-- ==================== 试卷格式预览（可显隐答案、可直接打印） ==================== -->
    <template v-else>
      <div class="preview-bar no-print">
        <el-button @click="preview = false">← 返回编辑</el-button>
        <span style="font-weight:600">{{ singleMode ? '单题预览' : '试卷预览' }}</span>
        <el-switch v-model="showAnswer" active-text="显示答案" inactive-text="隐藏答案" />
        <el-switch v-model="answerDelay" active-text="答案缓出" inactive-text="立即显示"
                   :disabled="!showAnswer" />
        <el-input-number v-model="answerDelaySec" size="small" :min="0" :max="30" :step="0.5"
                         controls-position="right" style="width:88px" :disabled="!showAnswer || !answerDelay" />
        <span style="font-size:12px;color:#909399">秒后显示</span>
        <el-button size="small" :disabled="!showAnswer" title="按题型和题干字数推荐答案缓出时间"
                   @click="applyRecommendedAnswerDelay">推荐</el-button>
        <el-switch v-model="singleMode" active-text="单题模式" inactive-text="整卷模式" />
        <span style="font-size:12px;color:#909399">显示答案时：填空题答案逐空填入空位，选择/判断填入括号，其余题型答案标注在题后</span>
        <el-button type="primary" style="margin-left:auto" @click="printPaper">打印 / 另存 PDF</el-button>
      </div>

      <!-- 单题模式：上下翻页逐题查看，答案跟随上方开关显隐 -->
      <div v-if="singleMode && curQ" ref="singleSheet" class="paper-sheet single-sheet">
        <div class="sheet-inner" draggable="true" title="双击编辑；拖到 Word/PPT/Excel 可生成题目链接"
             @dragstart="onPreviewDragStart($event, curQ)" @dblclick="onPreviewDblClick($event, curQ.key)">
          <div class="single-head no-print">
            <div class="head-left">
              <span class="q-badge">{{ cnNum(curQ.secIdx) }}、{{ curQ.secName }}</span>
              <span class="head-title">第 {{ curQ.no }} 题 · {{ typeLabel(curQ.qType) }} · {{ fmtNum(curQ.score) }} 分</span>
            </div>
            <div class="single-tools">
              <el-switch v-model="showAnswer" active-text="显示答案" inactive-text="隐藏答案" />
              <el-switch v-model="autoNext" active-text="自动下一题" inactive-text="手动翻页" />
              <span>停留</span>
              <el-input-number v-model="autoNextSec" size="small" :min="1" :max="60" :step="1"
                               controls-position="right" style="width:88px"
                               :disabled="!autoNext || autoRecommend" />
              <span>秒</span>
              <el-switch v-model="autoRecommend" size="small" active-text="智能推荐"
                         inactive-text="固定时间" title="按题型、题干字数和图片逐题重算停留时间" />
              <span class="progress-chip" :title="wrongNav.length ? '该学生全部错题' : '整卷题目'">{{ progressText }}</span>
              <el-button size="small" type="warning" plain @click="toggleFull">{{ isFull ? '退出全屏' : '⛶ 全屏显示' }}</el-button>
            </div>
          </div>
          <div class="head-rule"></div>
          <p class="p-stem"><b>{{ curQ.no }}．</b><span v-html="answerVisible ? curQ.stemHtmlWithAns : curQ.stemHtml"></span></p>
          <div v-if="curQ.images.length" class="p-imgs">
            <img v-for="(u, i) in curQ.images" :key="i" :src="u" alt="">
          </div>
          <p v-if="curQ.opts.length" class="p-opts">
            <span v-for="o in curQ.opts" :key="o.key">{{ o.key }}．{{ o.content }}</span>
          </p>
          <p v-if="curQ.ansHtml && answerVisible" class="p-extra" v-html="curQ.ansHtml"></p>
          <div v-else-if="showAnswer && answerVisible" class="p-extra p-extra-empty">本题无答案信息</div>
          <div class="single-nav no-print">
            <el-button :disabled="!canPrev" @click="stepSingle(-1)">← 上一题</el-button>
            <el-button :disabled="!canNext" @click="stepSingle(1)">下一题 →</el-button>
          </div>
        </div>
      </div>

      <!-- 整卷模式 -->
      <div v-else class="paper-sheet">
        <h1 class="p-title">{{ paper.title }}</h1>
        <p class="p-sub">{{ paper.subject || '' }}（满分：{{ fmtNum(paper.totalScore) }}分　考试时间：{{ paper.duration }}分钟）</p>
        <p class="p-info">班级：____________　姓名：____________　学号：____________　得分：________</p>
        <div v-for="(sec, si) in previewSections" :key="si" class="p-section">
          <h3 class="p-sec-head">{{ cnNum(si) }}、{{ sec.name }}（共 {{ sec.questions.length }} 小题，{{ sec.total }}分）</h3>
          <div v-for="(q, qi) in sec.questions" :key="q.key" class="p-q" draggable="true"
               title="双击编辑；拖到 Word/PPT/Excel 可生成题目链接"
               @dragstart="onPreviewDragStart($event, q)" @dblclick="onPreviewDblClick($event, q.key)">
            <p class="p-stem"><b>{{ qi + 1 }}．</b><span v-html="answerVisible ? q.stemHtmlWithAns : q.stemHtml"></span></p>
            <div v-if="q.images.length" class="p-imgs">
              <img v-for="(u, i) in q.images" :key="i" :src="u" alt="">
            </div>
            <p v-if="q.opts.length" class="p-opts">
              <span v-for="o in q.opts" :key="o.key">{{ o.key }}．{{ o.content }}　　</span>
            </p>
            <p v-if="q.ansHtml && answerVisible" class="p-extra" v-html="q.ansHtml"></p>
          </div>
        </div>
      </div>
    </template>

    <template v-if="!preview">
    <div class="page-card" style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
      <b>试题多选</b>
      <span>已选 <b style="color:#409EFF">{{ selCount }}</b> 题</span>
      <el-button size="small" type="primary" :disabled="!selCount" @click="makeNewPaper">组成新卷</el-button>
      <el-button size="small" type="danger" :disabled="!selCount" @click="removeSelected">删除所选</el-button>
      <el-button size="small" text @click="qSel = {}">清空选择</el-button>
      <span style="font-size:12px;color:#909399">勾选题目可组成新试卷，或从本卷删除（题库不受影响）</span>
    </div>
    <div v-for="(sec, secIdx) in sectionDefs" :key="sec.sectionNo" class="page-card"
         :class="{ 'sec-drop-active': dragOverSec === String(sec.sectionNo) && dragOverIdx === null }"
         @dragover.prevent="onSectionDragOver($event, sec.sectionNo)"
         @dragleave="onSectionDragLeave"
         @drop.prevent="onSectionDrop($event, sec.sectionNo)">
      <h3 style="margin-top:0">{{ sec.sectionName }}
        <span style="color:#909399; font-size:13px">（共 {{ (sections[sec.sectionNo] || []).length }} 题）</span>
        <el-button size="small" text type="primary" style="margin-left:12px"
                   :disabled="secIdx === 0" @click="moveSection(sec.sectionNo, 'up')">↑ 上移大题</el-button>
        <el-button size="small" text type="primary"
                   :disabled="secIdx === sectionDefs.length - 1"
                   @click="moveSection(sec.sectionNo, 'down')">↓ 下移大题</el-button>
        <el-button size="small" text type="warning" @click="openSectionType(sec.sectionNo)">修改题型</el-button>
        <el-popconfirm v-if="!(sections[sec.sectionNo] || []).length"
                       :title="`删除空的大题名称「${sec.sectionName}」？`"
                       @confirm="deleteSection(sec.sectionNo)">
          <template #reference>
            <el-button size="small" text type="danger">删除大题名称</el-button>
          </template>
        </el-popconfirm>
      </h3>
      <div v-if="!(sections[sec.sectionNo] || []).length" class="empty-section-drop">
        暂无小题，可将其他大题的小题拖到此处
      </div>
      <div v-for="(row, idx) in (sections[sec.sectionNo] || [])" :key="row.item.id" class="q-row"
           :class="{ 'drag-over': dragOverSec === String(sec.sectionNo) && dragOverIdx === idx }"
           draggable="true"
           @dragstart="onDragStart($event, row, sec.sectionNo, idx)"
           @dragover.prevent="onDragOver($event, sec.sectionNo, idx)"
           @dragleave="onDragLeave"
           @drop.prevent="onDrop($event, sec.sectionNo, idx)"
           @dragend="onDragEnd">
        <div class="q-head">
          <span class="drag-handle" title="拖动调整顺序，可拖入其他大题">⋮⋮</span>
          <el-checkbox v-model="qSel[row.item.id]" style="margin-right:2px" />
          <b>{{ idx + 1 }}.</b>
          <el-tag size="small" style="margin:0 8px">{{ typeLabel(row.item.qType) }}</el-tag>
          <el-input-number v-model="row.item.score" size="small" :min="0.5" :max="50" :step="0.5"
                           style="width:100px" @change="s => updateScore(row.item, s)" />
          <span style="font-size:12px;color:#909399">分</span>
          <el-button size="small" text type="primary" style="margin-left:8px"
                     @click="openEdit(row)">编辑</el-button>
          <el-button size="small" text type="primary" @click="previewOne(row)">预览</el-button>
          <el-button size="small" text type="warning" @click="openReplacePicker(row)">替换</el-button>
          <el-button size="small" text title="上移"
                     :disabled="idx === 0"
                     @click="moveItem(row.item, 'up')">↑</el-button>
          <el-button size="small" text title="下移"
                     :disabled="idx === (sections[sec.sectionNo] || []).length - 1"
                     @click="moveItem(row.item, 'down')">↓</el-button>
          <el-popconfirm title="从试卷中移除该题？" @confirm="removeItem(row.item.id)">
            <template #reference><el-button size="small" type="danger" text style="margin-left:12px">移除</el-button></template>
          </el-popconfirm>
        </div>
        <div class="q-stem">{{ row.question?.stem }}</div>
        <div v-if="imgList(row.question?.imagePath).length" class="q-imgs">
          <el-image v-for="(u, i) in imgList(row.question.imagePath)" :key="i" :src="u"
                    :preview-src-list="imgList(row.question.imagePath)" :initial-index="i" preview-teleported
                    fit="contain"
                    style="max-width:260px;max-height:220px;margin:6px 8px 0 0;border:1px solid #eee;border-radius:4px" />
        </div>
        <div v-if="opts(row).length" class="q-opts">
          <span v-for="o in opts(row)" :key="o.key" style="margin-right:16px">{{ o.key }}. {{ o.content }}</span>
        </div>
        <details v-if="row.question?.answer" class="q-ans">
          <summary>答案与解析</summary>
          <div>答：{{ dispAns(row) }}</div>
          <div v-if="row.question.analysis">解析：{{ row.question.analysis }}</div>
        </details>
      </div>
    </div>
    </template>

    <QuestionEditDialog v-model="editVisible" :question="editQuestion" keep-paper-position @saved="onQuestionSaved" />
    <QuestionPickerDialog v-model="pickerVisible"
                          :title="pickerTarget ? '替换试卷中的这道题' : '从题库添加题目'"
                          :multiple="!pickerTarget" :exclude-ids="existingIds" @confirm="onPicked" />

    <el-dialog v-model="secTypeVisible" title="修改大题题型" width="440px">
      <el-form label-width="86px">
        <el-form-item label="大题题型">
          <el-select v-model="secTypeForm.qType" style="width:100%">
            <el-option v-for="o in Q_TYPE_OPTIONS" :key="o.code" :label="o.label" :value="o.code" />
          </el-select>
        </el-form-item>
        <el-form-item label="大题名称">
          <el-input v-model="secTypeForm.sectionName" placeholder="留空则使用题型名称" maxlength="100" />
        </el-form-item>
      </el-form>
      <div style="color:#909399;font-size:12px;line-height:1.7">
        只修改本卷这一大题，题库中的题目与其他试卷不受影响；已生成的答题卡会同步重新排版。
      </div>
      <template #footer>
        <el-button @click="secTypeVisible = false">取消</el-button>
        <el-button type="primary" :loading="secTypeSaving" @click="saveSectionType">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="addSecVisible" title="增加大题名称" width="440px">
      <el-form label-width="86px">
        <el-form-item label="大题名称">
          <el-input v-model="addSecForm.sectionName" placeholder="如：附加题 / 综合探究题" maxlength="100" />
        </el-form-item>
        <el-form-item label="大题题型">
          <el-select v-model="addSecForm.qType" style="width:100%">
            <el-option v-for="o in Q_TYPE_OPTIONS" :key="o.code" :label="o.label" :value="o.code" />
          </el-select>
        </el-form-item>
      </el-form>
      <div style="color:#909399;font-size:12px;line-height:1.7">
        新增的大题附加在本卷末尾，可把其他大题的小题拖入其中；大题下没有小题时可删除大题名称。仅作用于本卷，不改题库题型。
      </div>
      <template #footer>
        <el-button @click="addSecVisible = false">取消</el-button>
        <el-button type="primary" :loading="addSecSaving" @click="saveAddSection">新增大题</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import http, { Q_TYPE_LABELS, Q_TYPE_OPTIONS } from '../api'
import QuestionEditDialog from '../components/QuestionEditDialog.vue'
import QuestionPickerDialog from '../components/QuestionPickerDialog.vue'

const route = useRoute()
const router = useRouter()
const paper = ref(null); const items = ref([]); const genLoading = ref(false); const shuffling = ref(false)
const sortingByCourse = ref(false)
const dragItem = ref(null)
const dragSec = ref(null)
const dragIdx = ref(null)
const dragOverSec = ref(null)
const dragOverIdx = ref(null)
const reordering = ref(false)
let autoScrollRaf = 0
let autoScrollEl = null
let autoScrollSpeed = 0
const editVisible = ref(false); const editQuestion = ref(null)
const pickerVisible = ref(false); const pickerTarget = ref(null)  // null=添加题目，row=替换该题
const secTypeVisible = ref(false); const secTypeSaving = ref(false)
const secTypeForm = reactive({ sectionNo: null, qType: '', sectionName: '' })
const addSecVisible = ref(false); const addSecSaving = ref(false)
const addSecForm = reactive({ sectionName: '', qType: 'OTHER' })
const sectionList = ref([])
// ---------- 试卷预览 ----------
const preview = ref(false)
const showAnswer = ref(false)
// 单题自动翻页与答案缓出偏好（记住上次设置）
const savedNum = (key, fallback) => {
  const v = localStorage.getItem(key)
  if (v == null || v === '') return fallback
  const n = Number(v)
  return Number.isFinite(n) ? n : fallback
}
const autoNext = ref(localStorage.getItem('examAutoNext') === '1')
const autoRecommend = ref(localStorage.getItem('examAutoRecommend') === '1')
const autoNextSec = ref(Math.max(1, savedNum('examAutoNextSec', 15)))
const answerDelay = ref(localStorage.getItem('examAnswerDelay') === '1')
const answerDelaySec = ref(Math.max(0, savedNum('examAnswerDelaySec', 3)))
const answerVisible = ref(false)
let nextTimer = null
let answerTimer = null
const CN_NUMS = ['一', '二', '三', '四', '五', '六', '七', '八', '九', '十']
const cnNum = i => CN_NUMS[i] || String(i + 1)
const fmtNum = n => String(Number(n ?? 0)).replace(/\.0$/, '')
const escHtml = s => (s == null ? '' : String(s))
  .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
// 与后端 PaperAnswerUtil 同一套规则：括号空位 / 连续下划线
const BLANK_RE = /[（(][\s\u3000_＿]*[)）]|[_＿]{2,}/g
const countBlanks = s => ((s || '').match(BLANK_RE) || []).length
const splitAnswers = a => (a || '').split(/[\s；;，,]+/).map(s => s.trim()).filter(Boolean)
const canFill = t => t === 'FILL' || t === 'CHOICE' || t === 'JUDGE'

const previewSections = computed(() => Object.entries(sections.value).filter(([, rows]) => rows.length).map(([secNo, rows]) => {
  const questions = rows.map(row => {
    const q = row.question || {}
    // 选择题答案按选项重排映射转换，与卷面选项顺序一致
    const answers = showAnswer.value
      ? splitAnswers(q.answer).map(a => q.qType === 'CHOICE' ? remapAns(row, a) : a)
      : []
    const stem = escHtml(q.stem || '').trim()
    let stemWithAns = stem
    let leftover = []
    if (answers.length && canFill(q.qType)) {
      let i = 0
      stemWithAns = stem.replace(BLANK_RE, m => i < answers.length
        ? `<span class="blank-ans">（${escHtml(answers[i++])}）</span>` : m)
      leftover = answers.slice(i)
    }
    const parts = []
    if (showAnswer.value) {
      // 答案已全部填入空位时不再重复；未填入的（含解答/计算类）标注在题后
      const filled = canFill(q.qType) && answers.length && leftover.length === 0 && countBlanks(q.stem) > 0
      if (answers.length && !filled) {
        const ansText = canFill(q.qType) ? leftover.join('；') : (q.answer || '')
        if (ansText) parts.push('<span class="ans-red">【答案】' + escHtml(ansText) + '</span>')
      }
      if (q.analysis) parts.push((parts.length ? '　' : '') + '<span class="ans-analysis">【解析】' + escHtml(q.analysis) + '</span>')
    }
    return {
      key: row.item.id,
      questionId: q.id,
      stemText: String(q.stem || '').replace(/\s+/g, ' ').trim(),
      stemHtml: stem,
      stemHtmlWithAns: stemWithAns,
      ansHtml: parts.join(''),
      images: imgList(q.imagePath),
      opts: opts(row),
      qType: q.qType,
      score: row.item.score,
    }
  })
  const total = rows.reduce((s, r) => s + Number(r.item.score || 0), 0)
  const def = sectionDefs.value.find(s => String(s.sectionNo) === String(secNo))
  return { name: def?.sectionName || rows[0].item.sectionName, questions, total: fmtNum(total) }
}))

// ---------------- 单题预览 ----------------
const singleMode = ref(false)
const singleIdx = ref(0)
const previewList = computed(() => previewSections.value.flatMap((sec, si) =>
  sec.questions.map((q, qi) => ({ ...q, secName: sec.name, secIdx: si, no: qi + 1 }))))
const curQ = computed(() => previewList.value[singleIdx.value] || null)

// 从考生管理错题号进入时，按「该学生全部错题」作为一组导航
const wrongNav = ref([])
const wrongNavIdx = ref(0)
const wrongNavKey = ref('')
const canPrev = computed(() => wrongNav.value.length
  ? wrongNavIdx.value > 0 : singleIdx.value > 0)
const canNext = computed(() => wrongNav.value.length
  ? wrongNavIdx.value < wrongNav.value.length - 1 : singleIdx.value < previewList.value.length - 1)
const progressText = computed(() => wrongNav.value.length
  ? `错题 ${wrongNavIdx.value + 1} / ${wrongNav.value.length}`
  : `${singleIdx.value + 1} / ${previewList.value.length}`)
function locateWrong(item) {
  if (!item) return false
  const idx = previewList.value.findIndex(q =>
    (item.paperItemId && String(q.key) === String(item.paperItemId)) ||
    (item.questionId && String(q.questionId) === String(item.questionId)))
  if (idx < 0) return -1
  singleIdx.value = idx
  return idx
}
function stepSingle(d) {
  if (wrongNav.value.length) {
    const n = wrongNavIdx.value + d
    if (n < 0 || n >= wrongNav.value.length) return
    const cur = wrongNav.value[wrongNavIdx.value]
    const next = wrongNav.value[n]
    if (String(next.paperId) === String(cur.paperId)) {
      wrongNavIdx.value = n
      locateWrong(next)
      router.replace({ path: route.path, query: { ...route.query, wrongIdx: String(n) } })
    } else {
      router.push({
        path: `/papers/${next.paperId}`,
        query: {
          preview: 'single',
          wrongNavKey: wrongNavKey.value,
          wrongIdx: String(n),
          paperItemId: next.paperItemId || '',
          questionId: next.questionId || '',
        },
      })
    }
    return
  }
  const n = singleIdx.value + d
  if (n >= 0 && n < previewList.value.length) singleIdx.value = n
}

/** 单题自动翻页：末题停止；任何手动翻页都会重新计时 */
function resetAutoNext() {
  clearTimeout(nextTimer)
  nextTimer = null
  if (!preview.value || !singleMode.value || !autoNext.value) return
  if (!canNext.value) return
  const sec = Math.max(1, Number(autoNextSec.value) || 15)
  nextTimer = setTimeout(() => {
    nextTimer = null
    if (canNext.value) stepSingle(1)
  }, sec * 1000)
}

/** 答案缓出：开启后按设定延迟呈现，切题/关答案时立即重置 */
function resetAnswerReveal() {
  clearTimeout(answerTimer)
  answerTimer = null
  answerVisible.value = false
  if (!preview.value || !showAnswer.value) return
  if (!answerDelay.value) {
    answerVisible.value = true
    return
  }
  const sec = Math.max(0, Number(answerDelaySec.value) || 0)
  answerTimer = setTimeout(() => {
    answerTimer = null
    answerVisible.value = true
  }, sec * 1000)
}

watch([preview, singleMode, autoNext, autoNextSec, singleIdx, wrongNavIdx, wrongNav], resetAutoNext, { immediate: true })
watch([preview, showAnswer, answerDelay, answerDelaySec, singleIdx], resetAnswerReveal, { immediate: true })
watch(autoNext, v => localStorage.setItem('examAutoNext', v ? '1' : '0'))
watch(autoNextSec, v => localStorage.setItem('examAutoNextSec', String(v)))
watch(answerDelay, v => localStorage.setItem('examAnswerDelay', v ? '1' : '0'))
watch(answerDelaySec, v => localStorage.setItem('examAnswerDelaySec', String(v)))

/** 按题型/字数/图片给出推荐时间：中文审题约 5 字/秒 */
const clamp = (v, min, max) => Math.min(max, Math.max(min, v))
const textLen = q => String(q?.stemText || '').replace(/\s/g, '').length

function recommendedAutoNextSec(q) {
  if (!q) return 15
  const think = ['CHOICE', 'JUDGE'].includes(q.qType) ? 8 : (q.qType === 'FILL' ? 14 : 30)
  let sec = Math.ceil(textLen(q) / 5) + think + (q.images?.length || 0) * 5
  // 若答案会缓出，需把答案展示时间也算进去，避免答案刚出现就翻页
  if (answerDelay.value) sec += Math.max(0, Number(answerDelaySec.value) || 0) + 3
  return clamp(Math.round(sec), 5, 60)
}
function applyRecommendedAutoNext() {
  autoNextSec.value = recommendedAutoNextSec(curQ.value)
  autoNext.value = true
}
watch(autoRecommend, v => {
  localStorage.setItem('examAutoRecommend', v ? '1' : '0')
  if (v && preview.value) applyRecommendedAutoNext()
  else if (!v) autoNextSec.value = 15
}, { immediate: true })
// 智能推荐开启时，进入预览、切题或答案时长变化都会重新计算当前题停留时间
watch([autoRecommend, preview, singleMode, singleIdx, answerDelay, answerDelaySec], () => {
  if (autoRecommend.value && preview.value) applyRecommendedAutoNext()
}, { immediate: true })

function recommendedAnswerDelaySec(q) {
  if (!q) return 3
  let sec = q.qType === 'JUDGE' ? 2 : (q.qType === 'CHOICE' ? 3 : (q.qType === 'FILL' ? 4 : 8))
  if (textLen(q) > 80) sec += 2
  if ((q.images?.length || 0) > 0) sec += 1
  return clamp(Math.round(sec), 0, 30)
}
function applyRecommendedAnswerDelay() {
  const list = singleMode.value && curQ.value ? [curQ.value] : previewList.value
  if (!list.length) return
  const avg = list.reduce((s, q) => s + recommendedAnswerDelaySec(q), 0) / list.length
  answerDelaySec.value = clamp(Math.round(avg), 0, 30)
  answerDelay.value = true
}

/** 单题卡片全屏（Fullscreen API），Esc 或再次点击退出 */
const singleSheet = ref(null)
const isFull = ref(false)
function toggleFull() {
  const el = singleSheet.value
  if (!el) return
  if (document.fullscreenElement) {
    document.exitFullscreen()
  } else {
    el.requestFullscreen?.()
  }
}
function onFsChange() { isFull.value = !!document.fullscreenElement }

function startPreview() { showAnswer.value = false; singleMode.value = false; preview.value = true }

/** 从编辑区某题直接进入单题预览 */
function previewOne(row) {
  const idx = previewList.value.findIndex(q => q.key === row.item.id)
  singleMode.value = true
  preview.value = true
  if (idx >= 0) singleIdx.value = idx
}

function onPreviewKey(e) {
  if (!preview.value || !singleMode.value) return
  if (e.key === 'ArrowLeft' && canPrev.value) stepSingle(-1)
  if (e.key === 'ArrowRight' && canNext.value) stepSingle(1)
}
onMounted(() => {
  window.addEventListener('keydown', onPreviewKey)
  document.addEventListener('fullscreenchange', onFsChange)
  document.addEventListener('dragover', onDocDragOver)
  document.addEventListener('drop', stopAutoScroll)
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onPreviewKey)
  document.removeEventListener('fullscreenchange', onFsChange)
  document.removeEventListener('dragover', onDocDragOver)
  document.removeEventListener('drop', stopAutoScroll)
  stopAutoScroll()
  clearTimeout(nextTimer)
  clearTimeout(answerTimer)
})

function printPaper() { window.print() }
const existingIds = computed(() => items.value.map(r => r.item.questionId))
const sections = computed(() => {
  const m = {}
  for (const r of items.value) {
    (m[r.item.sectionNo] = m[r.item.sectionNo] || []).push(r)
  }
  return m
})
// 大题定义（含空大题），按 sectionNo 升序；来自后端 paper_section，非空则兼容历史卷回退
const sectionDefs = computed(() => {
  if (sectionList.value.length) {
    return [...sectionList.value].sort((a, b) => a.sectionNo - b.sectionNo)
  }
  return Object.keys(sections.value)
    .map(Number).sort((a, b) => a - b)
    .map(no => ({
      sectionNo: no,
      sectionName: sections.value[no]?.[0]?.item?.sectionName || '',
      qType: sections.value[no]?.[0]?.item?.qType || 'OTHER',
    }))
})
const typeLabel = t => Q_TYPE_LABELS[t] || t
const imgList = p => (p || '').split(',').map(s => s.trim()).filter(Boolean)
const opts = row => {
  let list = []
  try { list = JSON.parse(row.question?.options || '[]') || [] } catch (e) { list = [] }
  // 选项随机排序后按映射重排显示（新位置 i 显示原选项 order[i]，字母重编 A/B/C/D）
  const order = row.item?.optionOrder
  if (order) {
    try {
      const arr = JSON.parse(order)
      list = arr.map((oi, i) => ({ ...(list[oi] || {}), key: String.fromCharCode(65 + i) }))
        .filter(o => o.content !== undefined)
    } catch (e) { /* 保持原序 */ }
  }
  return list
}

/** 选择题答案字母按选项重排映射转换（与卷面选项一致） */
const remapAns = (row, ans) => {
  const order = row.item?.optionOrder
  if (!order || !ans || !/^[A-Ha-h]+$/.test(ans)) return ans
  try {
    const arr = JSON.parse(order)
    return ans.toUpperCase().split('').map(c => {
      const idx = c.charCodeAt(0) - 65
      const p = arr.indexOf(idx)
      return p >= 0 ? String.fromCharCode(65 + p) : c
    }).join('')
  } catch (e) { return ans }
}
const dispAns = row => row.question?.qType === 'CHOICE' ? remapAns(row, row.question.answer) : row.question?.answer

async function load() {
  // 从考生管理错题号跳转时，读取该学生的全部错题作为导航组
  const key = route.query.wrongNavKey
  if (key) {
    if (key !== wrongNavKey.value) {
      wrongNavKey.value = key
      try {
        const arr = JSON.parse(sessionStorage.getItem(key) || '[]')
        wrongNav.value = Array.isArray(arr) ? arr : []
      } catch (e) {
        wrongNav.value = []
      }
    }
    const wi = Number(route.query.wrongIdx)
    if (Number.isFinite(wi) && wi >= 0 && wi < wrongNav.value.length) wrongNavIdx.value = wi
  } else {
    wrongNavKey.value = ''
    wrongNav.value = []
    wrongNavIdx.value = 0
  }
  const d = await http.get(`/paper/${route.params.id}`)
  paper.value = d.paper
  items.value = d.items
  sectionList.value = d.sectionList || []
  // 从考生管理错题号跳转：直接进入单题预览并定位到该题
  if (route.query.preview === 'single') {
    let idx = -1
    if (wrongNav.value.length) {
      idx = locateWrong(wrongNav.value[wrongNavIdx.value])
    } else {
      const itemId = route.query.paperItemId
      const qid = route.query.questionId
      idx = previewList.value.findIndex(q =>
        (itemId && String(q.key) === String(itemId)) ||
        (qid && String(q.questionId) === String(qid)))
    }
    if (idx >= 0) singleIdx.value = idx
    showAnswer.value = false
    singleMode.value = true
    preview.value = true
  }
}
watch(() => route.params.id, () => { load() })

// ---------------- 试题多选：组成新卷 / 删除所选 ----------------
const qSel = ref({})
const selItems = computed(() => items.value.filter(r => qSel.value[r.item.id]).map(r => r.item))
const selCount = computed(() => selItems.value.length)

/** 把选中的题目组成一份新试卷（题目与分值原样复制，走 add-questions 新建卷） */
async function makeNewPaper() {
  if (!selCount.value) return
  try {
    const { value } = await ElMessageBox.prompt(
      `把选中的 ${selCount.value} 题组成一份新试卷（题目与分值原样复制）：`, '组成新试卷', {
        inputValue: `${paper.value.title || '试卷'}-选卷`,
        inputPlaceholder: '新试卷标题',
        confirmButtonText: '创建', cancelButtonText: '取消',
        inputValidator: v => (v && v.trim() && v.trim().length <= 100) ? true : '标题不能为空且不超过 100 字',
      })
    const r = await http.post('/paper/add-questions', {
      questionIds: selItems.value.map(it => it.questionId),
      newTitle: value.trim(),
      newSubject: paper.value.subject,
      newGrade: paper.value.grade,
    })
    ElMessage.success(`新试卷已创建：${r.paperTitle}（${r.added} 题${r.skipped ? `，跳过 ${r.skipped} 题重复` : ''}），可到「智能组卷」查看`)
    qSel.value = {}
  } catch (e) { /* 取消或拦截器提示 */ }
}

/** 从本卷删除选中的题目（题库不受影响） */
async function removeSelected() {
  const n = selCount.value
  if (!n) return
  try {
    await ElMessageBox.confirm(`从本卷删除选中的 ${n} 题？（题库中的题目不受影响）`, '删除所选', { type: 'warning' })
  } catch (e) { return }
  for (const it of selItems.value) {
    await http.delete(`/paper/item/${it.id}`).catch(() => {})
  }
  qSel.value = {}
  ElMessage.success(`已删除 ${n} 题`)
  await load()
}

async function renameTitle() {
  try {
    const { value } = await ElMessageBox.prompt('请输入新的试卷名称', '修改试卷名称', {
      inputValue: paper.value.title,
      inputPlaceholder: '试卷名称',
      inputValidator: v => (v && v.trim() && v.trim().length <= 100) ? true : '名称不能为空且不超过 100 字',
      confirmButtonText: '保存', cancelButtonText: '取消',
    })
    const p = await http.post(`/paper/${paper.value.id}/title?title=${encodeURIComponent(value.trim())}`)
    paper.value.title = p?.title || value.trim()
    ElMessage.success('试卷名称已修改')
  } catch (e) { /* 取消或接口错误由拦截器提示 */ }
}

async function updateScore(item, score) {
  await http.post(`/paper/item/${item.id}/score?score=${score}`)
  ElMessage.success('分值已更新')
  await load()
}

async function removeItem(id) {
  await http.delete(`/paper/item/${id}`)
  load()
}

async function moveItem(item, direction) {
  try {
    await http.post(`/paper/item/${item.id}/move?direction=${direction}`)
    await load()
  } catch (e) { /* 错误提示由拦截器统一弹出 */ }
}

function openEdit(row) {
  editQuestion.value = row.question
  editVisible.value = true
}

/** 拖动题目到 Word/PPT/Excel：写入独立预览页 URL，Office 会生成可点击超链接 */
function onPreviewDragStart(e, q) {
  if (!q?.questionId) return
  if (e.target?.closest?.('button, .el-switch, input, textarea, a')) {
    e.preventDefault()
    return
  }
  const dt = e.dataTransfer
  if (!dt) return
  const url = `${window.location.origin}/question/${q.questionId}`
  const stem = q.stemText || ''
  const label = stem.length > 42 ? stem.slice(0, 42) + '…' : (stem || `${paper.value?.title || '试卷'} 第 ${q.no || ''} 题`)
  dt.effectAllowed = 'copyLink'
  dt.setData('text/uri-list', url)
  dt.setData('text/plain', url)
  dt.setData('URL', url)
  dt.setData('text/html', `<a href="${url}">${escHtml(label)}</a>`)
}

/** 双击题干区域也可编辑；按钮、开关、输入框上的双击不触发 */
function onPreviewDblClick(e, itemId) {
  if (e.target?.closest?.('button, .el-switch, input, textarea, a')) return
  editPreviewQuestion(itemId)
}

/** 预览页编辑母题：按试卷项 id 找到对应的题库题目 */
function editPreviewQuestion(itemId) {
  const row = items.value.find(r => r.item?.id === itemId)
  if (!row?.question) {
    ElMessage.warning('未找到对应的题库题目')
    return
  }
  editQuestion.value = row.question
  editVisible.value = true
}

async function onQuestionSaved() {
  // 预览状态与当前题号保持不变，只刷新试卷数据
  await load()
}

function openAddPicker() {
  pickerTarget.value = null
  pickerVisible.value = true
}

function openReplacePicker(row) {
  pickerTarget.value = row
  pickerVisible.value = true
}

async function onPicked(questions) {
  if (!questions.length) return
  try {
    if (pickerTarget.value) {
      await http.post(`/paper/item/${pickerTarget.value.item.id}/replace?questionId=${questions[0].id}`)
      ElMessage.success('题目已替换，如需同步答题卡请点「生成答题卡」')
    } else {
      for (const q of questions) {
        await http.post(`/paper/${paper.value.id}/item?questionId=${q.id}`)
      }
      ElMessage.success(`已添加 ${questions.length} 道题，如需同步答题卡请点「生成答题卡」`)
    }
    await load()
  } catch (e) { /* 错误提示由拦截器统一弹出 */ }
}

async function genSheet() {
  genLoading.value = true
  try {
    const s = await http.post(`/answer-sheet/generate?paperId=${paper.value.id}`)
    ElMessage.success('答题卡已生成，去「答题卡」页面查看')
  } finally { genLoading.value = false }
}

async function shuffleItems() {
  shuffling.value = true
  try {
    const r = await http.post(`/paper/${paper.value.id}/shuffle`)
    const n = r?.sheetsRegenerated || 0
    const on = r?.optionsShuffled || 0
    ElMessage.success(`已随机打乱各大题内的小题顺序${on ? `，${on} 道选择题的选项也已重排` : ''}${n > 0 ? `，${n} 张答题卡已同步重新排版` : ''}`)
    await load()
  } catch (e) { /* 拦截器提示 */ } finally { shuffling.value = false }
}

function openSectionType(secNo) {
  const def = sectionDefs.value.find(s => String(s.sectionNo) === String(secNo))
  if (!def) return
  secTypeForm.sectionNo = Number(secNo)
  secTypeForm.qType = def.qType || 'OTHER'
  secTypeForm.sectionName = def.sectionName || ''
  secTypeVisible.value = true
}

function openAddSection() {
  addSecForm.sectionName = ''
  addSecForm.qType = 'OTHER'
  addSecVisible.value = true
}

async function saveAddSection() {
  const name = (addSecForm.sectionName || '').trim()
  if (!name) {
    ElMessage.warning('请输入大题名称')
    return
  }
  addSecSaving.value = true
  try {
    await http.post(`/paper/${paper.value.id}/section`, {
      sectionName: name, qType: addSecForm.qType || 'OTHER',
    })
    addSecVisible.value = false
    ElMessage.success(`已新增大题「${name}」，可把其他大题的小题拖入其中`)
    await load()
  } catch (e) { /* 错误提示由拦截器统一弹出 */ } finally { addSecSaving.value = false }
}

async function deleteSection(secNo) {
  try {
    await http.delete(`/paper/${paper.value.id}/section/${secNo}`)
    ElMessage.success('大题名称已删除')
    await load()
  } catch (e) { /* 错误提示由拦截器统一弹出 */ }
}

async function saveSectionType() {
  secTypeSaving.value = true
  try {
    const r = await http.post(`/paper/${paper.value.id}/section-type`, {
      sectionNo: secTypeForm.sectionNo,
      qType: secTypeForm.qType,
      sectionName: secTypeForm.sectionName,
    })
    secTypeVisible.value = false
    ElMessage.success(`大题题型已修改${r?.sheetsRegenerated ? `，${r.sheetsRegenerated} 张答题卡已同步重排` : ''}`)
    await load()
  } catch (e) { /* 错误提示由拦截器统一弹出 */ } finally { secTypeSaving.value = false }
}

async function moveSection(secNo, direction) {
  try {
    const r = await http.post(`/paper/${paper.value.id}/section-move`, {
      sectionNo: Number(secNo), direction,
    })
    ElMessage.success(`已${direction === 'up' ? '前移' : '后移'}大题${r?.sheetsRegenerated ? `，${r.sheetsRegenerated} 张答题卡已同步重排` : ''}`)
    await load()
  } catch (e) { /* 拦截器提示 */ }
}

async function sortByCourseNo() {
  sortingByCourse.value = true
  try {
    const r = await http.post(`/paper/${paper.value.id}/sort-by-course-no`)
    ElMessage.success(`已按课号排序各大题内小题，调整 ${r?.changed || 0} 处${r?.sheetsRegenerated ? `，${r.sheetsRegenerated} 张答题卡已同步重排` : ''}`)
    await load()
  } catch (e) { /* 拦截器提示 */ } finally { sortingByCourse.value = false }
}

function scrollableParent(el) {
  let node = el && el.nodeType === 1 ? el : document.documentElement
  while (node && node !== document.documentElement) {
    const st = getComputedStyle(node)
    if (/(auto|scroll)/.test(st.overflowY) && node.scrollHeight > node.clientHeight + 1) return node
    node = node.parentElement
  }
  return document.scrollingElement || document.documentElement
}
function stopAutoScroll() {
  if (autoScrollRaf) cancelAnimationFrame(autoScrollRaf)
  autoScrollRaf = 0
  autoScrollSpeed = 0
  autoScrollEl = null
}
function autoScrollStep() {
  if (!dragItem.value || !autoScrollSpeed || !autoScrollEl) { autoScrollRaf = 0; return }
  if (autoScrollEl === document.documentElement || autoScrollEl === document.body) {
    window.scrollBy(0, autoScrollSpeed)
  } else {
    autoScrollEl.scrollTop += autoScrollSpeed
  }
  autoScrollRaf = requestAnimationFrame(autoScrollStep)
}
function updateAutoScroll(e) {
  if (!dragItem.value) { stopAutoScroll(); return }
  const edge = 72
  const max = 22
  const y = e.clientY
  let speed = 0
  if (y < edge) speed = -Math.ceil((edge - y) / edge * max)
  else if (y > window.innerHeight - edge) speed = Math.ceil((y - (window.innerHeight - edge)) / edge * max)
  if (!speed) { stopAutoScroll(); return }
  autoScrollEl = scrollableParent(e.target)
  autoScrollSpeed = speed
  if (!autoScrollRaf) autoScrollRaf = requestAnimationFrame(autoScrollStep)
}
function onDocDragOver(e) {
  if (!dragItem.value) return
  e.preventDefault()
  updateAutoScroll(e)
}

function onDragStart(e, row, secNo, idx) {
  if (reordering.value) { e.preventDefault(); return }
  dragItem.value = row
  dragSec.value = String(secNo)
  dragIdx.value = idx
  e.dataTransfer.effectAllowed = 'move'
  e.dataTransfer.setData('text/plain', String(row.item.id))
}
function onDragOver(e, secNo, idx) {
  updateAutoScroll(e)
  if (!dragItem.value) return
  e.dataTransfer.dropEffect = 'move'
  dragOverSec.value = String(secNo)
  dragOverIdx.value = idx
}
function onSectionDragOver(e, secNo) {
  updateAutoScroll(e)
  if (!dragItem.value || e.target?.closest?.('.q-row')) return
  e.dataTransfer.dropEffect = 'move'
  dragOverSec.value = String(secNo)
  dragOverIdx.value = null
}
function onDragLeave(e) {
  if (e?.currentTarget?.contains?.(e.relatedTarget)) return
  dragOverSec.value = null; dragOverIdx.value = null
}
function onSectionDragLeave(e) {
  if (e?.currentTarget?.contains?.(e.relatedTarget)) return
  dragOverSec.value = null; dragOverIdx.value = null
}
function onDragEnd() {
  dragItem.value = null; dragSec.value = null; dragIdx.value = null
  dragOverSec.value = null; dragOverIdx.value = null
  stopAutoScroll()
}
async function moveItemToSection(itemId, secNo, index) {
  reordering.value = true
  try {
    const r = await http.post(`/paper/${paper.value.id}/move-item`, {
      itemId, sectionNo: Number(secNo), index,
    })
    const name = sectionDefs.value.find(s => String(s.sectionNo) === String(secNo))?.sectionName || ''
    ElMessage.success(`已移入「${name}」${r?.sheetsRegenerated ? `，${r.sheetsRegenerated} 张答题卡已同步重排` : ''}`)
    await load()
  } catch (e) { /* 拦截器提示 */ } finally { reordering.value = false }
}
async function onDrop(e, secNo, idx) {
  if (!dragItem.value) return
  e.stopPropagation()
  const itemId = dragItem.value.item.id
  const fromSec = dragSec.value
  const from = dragIdx.value
  onDragEnd()
  if (String(fromSec) === String(secNo) && from === idx) return
  await moveItemToSection(itemId, secNo, idx)
}
async function onSectionDrop(e, secNo) {
  if (!dragItem.value) return
  const itemId = dragItem.value.item.id
  const fromSec = dragSec.value
  const from = dragIdx.value
  onDragEnd()
  if (String(fromSec) === String(secNo) && from === null) return
  await moveItemToSection(itemId, secNo, null)
}

async function exportNumbering() {
  const resp = await fetch(`/api/paper/${paper.value.id}/export/numbering`)
  if (!resp.ok) {
    ElMessage.error('导出失败')
    return
  }
  const blob = await resp.blob()
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = paper.value.title + '_题号对照表.xlsx'
  a.click()
}

async function exportPaper(mode = 'none') {
  const tag = { inline: '_含答案', separate: '_含答案(答案页)' }[mode] || ''
  const resp = await fetch(`/api/paper/${paper.value.id}/export?answerMode=${mode}`)
  const blob = await resp.blob()
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = paper.value.title + tag + '.docx'
  a.click()
}

async function exportBackup() {
  const resp = await fetch(`/api/paper/${paper.value.id}/export/backup`)
  if (!resp.ok) {
    const e = await resp.json().catch(() => ({}))
    ElMessage.error(e?.message || '导出备份失败')
    return
  }
  const blob = await resp.blob()
  const cd = resp.headers.get('Content-Disposition') || ''
  let name = paper.value.title + '_备份.zip'
  const m = cd.match(/filename\*=UTF-8''(.+)/)
  if (m) name = decodeURIComponent(m[1])
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = name
  a.click()
  ElMessage.success('备份已导出')
}

onMounted(load)
</script>

<style scoped>
.q-row { padding: 10px 0; border-bottom: 1px dashed #eee; cursor: grab; }
.q-row:active { cursor: grabbing; }
.q-row.drag-over { background: #ecf5ff; outline: 2px dashed #409eff; outline-offset: -2px; }
.sec-drop-active { outline: 2px dashed #409eff; outline-offset: -2px; background: #f5faff; }
.empty-section-drop {
  padding: 18px; text-align: center; color: #909399; font-size: 13px;
  border: 1px dashed #dcdfe6; border-radius: 6px; background: #fafbfc;
}
.drag-handle { color: #c0c4cc; font-size: 16px; margin-right: 6px; user-select: none; }
.drag-handle:hover { color: #409eff; }
.q-stem { margin: 6px 0 4px; line-height: 1.7; }
.q-opts { color: #555; font-size: 13px; }
.q-ans { margin-top: 6px; font-size: 13px; color: #67C23A; }

/* ---------- 试卷预览 ---------- */
/* 单题模式：与题目独立页一致的醒目卡片样式 */
.paper-sheet.single-sheet {
  max-width: 900px; margin: 0 auto; min-height: 50vh; padding: 0;
  border: 1px solid #ead9a6; border-radius: 18px; overflow: hidden;
  background: linear-gradient(145deg, #fffef9 0%, #fff8e6 100%);
  box-shadow: 0 14px 36px rgba(103, 75, 20, .10);
}
.sheet-inner { padding: 36px 48px 42px; cursor: grab; }
.sheet-inner:active, .p-q:active { cursor: grabbing; }
.single-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; }
.head-left { display: flex; align-items: center; gap: 12px; }
.q-badge {
  display: inline-block; padding: 8px 18px; border-radius: 12px; white-space: nowrap;
  background: linear-gradient(135deg, #409eff, #1d66c4); color: #fff;
  font-family: 'Microsoft YaHei', sans-serif; font-size: 17px; font-weight: 700;
  box-shadow: 0 6px 14px rgba(64, 158, 255, .25);
}
.head-title { font-family: 'Microsoft YaHei', sans-serif; font-size: 15px; font-weight: 600; color: #5a4632; }
.single-tools { display: inline-flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 12px; color: #6b7280; }
.progress-chip {
  padding: 5px 12px; border-radius: 999px; background: #fff; color: #409eff;
  border: 1px solid #cfe3ff; font-weight: 700;
}
.head-rule {
  height: 4px; margin: 20px 0 26px; border-radius: 4px;
  background: linear-gradient(90deg, #409eff 0%, #67c23a 45%, #e6a23c 100%);
  box-shadow: 0 2px 8px rgba(64, 158, 255, .2);
}
.single-sheet .p-stem { margin: 0; line-height: 1.95; font-size: 24px; font-weight: 600; color: #1f2329; }
.single-sheet .p-opts { margin: 18px 0 0; color: #333; font-size: 20px; line-height: 2.1; }
.single-sheet .p-opts span { display: inline-block; margin: 0 18px 6px 0; padding: 2px 12px; border-radius: 10px; background: rgba(255, 255, 255, .65); }
.p-imgs { display: flex; flex-wrap: wrap; gap: 14px; margin-top: 18px; }
.single-sheet .p-imgs img {
  max-width: 320px; max-height: 300px; border: 1px solid #eadfc4; border-radius: 10px;
  box-shadow: 0 4px 12px rgba(90, 60, 10, .08);
}
.single-sheet .p-extra {
  margin: 26px 0 0; padding: 16px 20px; border-radius: 12px;
  background: rgba(192, 0, 0, .05); border-left: 4px solid #c00000;
  font-size: 18px; line-height: 1.8;
}
.single-sheet .p-extra-empty { color: #909399; background: #f5f7fa; border-left-color: #c0c4cc; }
.single-nav { display: flex; justify-content: center; gap: 18px; margin-top: 36px; }

/* 全屏：auto margin 让内容整体居中；超出一屏时仍可正常滚动 */
.paper-sheet.single-sheet:fullscreen {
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
.single-sheet:fullscreen .progress-chip { font-size: clamp(13px, 1.1vw, 18px); padding: 7px 16px; }
.single-sheet:fullscreen .single-tools .el-switch__label { font-size: clamp(13px, 1.1vw, 18px); }
.single-sheet:fullscreen .single-tools .el-switch { --el-switch-on-color: #67C23A; }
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
.single-sheet:fullscreen .p-extra-empty { color: #909399; background: #f5f7fa; border-color: #e4e7ed; box-shadow: none; }
.single-sheet:fullscreen .single-nav { margin: 5vh auto 0; gap: 24px; }
.single-sheet:fullscreen .single-nav .el-button {
  font-size: 18px; padding: 14px 32px; border-radius: 12px;
  box-shadow: 0 6px 16px rgba(64, 158, 255, .16);
}
.preview-bar { display: flex; align-items: center; gap: 14px; margin-bottom: 12px; flex-wrap: wrap; }
.paper-sheet {
  max-width: 820px; margin: 0 auto; background: #fff; color: #111;
  padding: 44px 56px; box-shadow: 0 2px 12px rgba(0,0,0,.1);
  font-family: '宋体', SimSun, 'STSong', serif; font-size: 14px;
}
.p-title { text-align: center; font-size: 22px; font-weight: 700; margin: 0 0 10px; }
.p-sub, .p-info { text-align: center; font-size: 13px; margin: 4px 0; color: #222; }
.p-sec-head { font-size: 15px; font-weight: 700; margin: 20px 0 8px; }
.p-q { margin-bottom: 12px; cursor: grab; }
.p-stem { line-height: 1.9; margin: 6px 0 2px; white-space: pre-wrap; word-break: break-word; }
.p-opts { color: #333; margin: 2px 0 2px 24px; }
.p-opts span { white-space: pre-wrap; word-break: break-word; }
.p-imgs img { max-width: 300px; max-height: 240px; margin: 6px 8px 0 0; border: 1px solid #eee; }
.p-extra { color: #c00000; font-size: 15px; margin: 2px 0 0 24px; white-space: pre-wrap; word-break: break-word; }

@media print {
  .no-print { display: none !important; }
  .paper-sheet { box-shadow: none; margin: 0; max-width: none; padding: 0; }
  .paper-sheet.single-sheet { border: 0; border-radius: 0; background: #fff; }
  .sheet-inner { padding: 0; }
}
</style>

<style>
/* v-html 注入的元素不带 scoped 属性，答案相关类必须放全局块才生效 */
.ans-red { color: #c00000; font-weight: 700; }
.ans-analysis { color: #606266; }
.blank-ans { color: #c00000; font-weight: 700; }

/* 单题预览全屏时加边框，突出试题区域 */
.single-sheet:fullscreen {
  border: 5px solid #409EFF;
}
</style>
