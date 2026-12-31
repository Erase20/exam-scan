<template>
  <div class="m-page">
    <div class="m-head">
      <router-link to="/m" class="m-back">← 主页</router-link>
      <h2 class="m-title">📷 手机拍照阅卷</h2>
    </div>

    <div v-if="connOk === false" class="m-conn-warn">
      ⚠️ 连不上服务器（拍照上传会失败）。请确认手机与电脑连的是同一个 WiFi；
      如果用的是<b>百度/QQ/UC 等浏览器</b>，请到「设置 → 高级设置」关闭
      <b>「云加速 / 极速模式」</b>后刷新，或改用系统自带浏览器打开本页。
    </div>

    <!-- 试卷选择：显示当前试卷，随时可点「更换试卷」切换 -->
    <div class="m-card">
      <template v-if="curPaper && !switching">
        <div class="m-paper-name">当前试卷</div>
        <div class="m-paper-title">{{ curPaper.title }}（{{ curPaper.totalScore }} 分）</div>
        <button type="button" class="m-change" :disabled="uploading" @click="switching = true">🔄 更换试卷</button>
      </template>
      <template v-else>
        <div class="m-paper-name">选择试卷</div>
        <select v-model="selPaperId" class="m-select">
          <option v-for="p in papers" :key="p.id" :value="p.id">{{ p.title }}（{{ p.totalScore }} 分）</option>
        </select>
        <button v-if="curPaper" type="button" class="m-change" @click="switching = false; mergeIntoId = null">✓ 使用该试卷</button>
      </template>
    </div>

    <!-- 拍照 / 相册 -->
    <div class="m-card m-actions">
      <div class="m-mode">
        <span>阅卷模式</span>
        <select v-model="gradeMode" class="m-select" @change="saveGradeMode">
          <option value="ocr">全部 OCR（识别手写答案）</option>
          <option value="fast">快速截图（主观题不 OCR，更快）</option>
        </select>
      </div>
      <div style="font-size:11px;color:#909399;margin:0 0 8px">
        异步模式：上传后即可继续拍下一张，系统在后台依次识别；两种模式均识别姓名 / 班级 / 考号
      </div>
      <div class="m-sheet-mode" :class="{ multi: isMultiPage }">
        <template v-if="isMultiPage">
          📑 当前答题卡共 {{ sheetPageCount }} 页：每扫完一页会提示继续扫该生下一页，全部收齐后提示换下一位学生
        </template>
        <template v-else>
          📄 当前答题卡为单页：每扫一张自动新建一条记录（即换下一位学生）
        </template>
      </div>
      <button type="button" class="m-shot" :class="{ disabled: !curPaperId || uploading || captureLocked }"
              :disabled="!curPaperId || uploading || captureLocked" @click="frameVisible = true">
        <span>{{ captureLocked ? '⏳ 正在识别本页，请稍候…' : '📷 拍照录入' }}</span>
      </button>
      <div v-if="uploading" class="m-progress m-progress-upload"><i></i></div>
      <div v-if="captureLocked" class="m-task-wait">
        多页答题卡正在识别该生本页，完成后会提示继续拍下一页或换下一位学生
      </div>
      <label class="m-album" :class="{ disabled: !curPaperId || uploading || captureLocked }">
        <input type="file" accept="image/*" hidden
               :disabled="!curPaperId || uploading || captureLocked" @change="e => onShot(e, false)" />
        从相册选择
      </label>
      <div class="m-page-merge">
        <span class="m-page-merge-state" :class="{ single: !isMultiPage }">{{ mergeHint }}</span>
        <button v-if="isMultiPage && mergeIntoId != null" type="button" class="m-page-new"
                :disabled="uploading || captureLocked" @click="mergeIntoId = null">换一位学生（新建记录）</button>
      </div>
      <div v-if="previewUrl" class="m-preview">
        <img :src="previewUrl" alt="拍照结果预览" />
      </div>
      <!-- 异步任务队列：进度条呈现，不再弹完成提示；每行可改考号、可删除 -->
      <div v-if="tasks.length" class="m-task-box">
        <div class="m-task-head">识别队列</div>
        <div class="m-progress m-progress-all"><i :style="{ width: queueProgress + '%' }"></i></div>
        <div v-for="t in tasks" :key="t.taskId" class="m-task">
          <div class="m-task-line" @click="t.status === 'DONE' && taskDetail(t)">
            <span class="m-task-name">
              <b>{{ taskNo(t) }}</b>
              <span class="m-task-stu"> · {{ taskName(t) }}</span>
              <span v-if="t.pageCount > 1" class="m-task-stu"> · 第 {{ (t.pageIndex ?? 0) + 1 }}/{{ t.pageCount }} 页</span>
            </span>
            <span v-if="t.status === 'DONE'" class="m-task-score">{{ t.totalScore }}/{{ t.fullScore }}</span>
            <button type="button" class="m-task-btn" @click.stop="openTaskEdit(t)">改</button>
            <button type="button" class="m-task-btn danger" @click.stop="deleteTask(t)">删</button>
          </div>
          <div class="m-progress" :class="t.status.toLowerCase()"><i :style="{ width: taskProgress(t) + '%' }"></i></div>
          <div v-if="t.status === 'FAILED'" class="m-task-err">{{ t.error }}</div>
        </div>
      </div>
      <div class="m-tip">
        拍照时绿色线框会贴合摄像头画面：请把整张答题卡（含四角黑色定位方块）放进框内，锁定四角后才能拍摄；
        裁切后会先显示预览，点「确认使用并排队」才进入识别队列。识别进度看上方进度条，不再弹提示。
        <br />若拍照/上传一直失败：百度等浏览器请关闭「云加速」，或改用系统自带浏览器。
      </div>
    </div>

    <!-- 最新一次判分结果 -->
    <div v-if="result" class="m-card">
      <div class="m-card-head">
        <span>本次结果</span>
        <el-tag size="small" :type="result.status === 'CONFIRMED' ? 'success' : 'warning'">
          {{ result.status === 'CONFIRMED' ? '已确认' : '待人工确认主观题' }}
        </el-tag>
      </div>
      <div class="m-score">
        <span class="m-score-num">{{ result.totalScore }}</span>
        <span class="m-score-full">/ {{ result.fullScore }}</span>
      </div>
      <div class="m-sub">考号 {{ result.studentNo || '未识别' }} · 姓名 {{ result.studentName || '未识别' }} · 班级 {{ result.className || '未识别' }}</div>
      <div class="m-sub">客观题 {{ result.objectiveScore }} 分 · {{ result.mode === 'fast' ? '快速截图模式' : '全部 OCR 模式' }}</div>
      <button v-if="result.gradeId && result.inLibrary !== false" type="button" class="m-edit-no" @click="openFixDlg">✏️ 修改考号</button>
      <div v-if="showNextPagePrompt" class="m-next-page">
        <div class="m-next-page-title">📄 多页答题卡：已收第 {{ (result.pageIndex ?? 0) + 1 }} 页 / 共 {{ result.pageCount }} 页</div>
        <div class="m-next-page-text">请继续拍摄该生第 {{ (result.nextPageIndex ?? 0) + 1 }} 页，下一张会自动合并到记录 #{{ result.gradeId }}</div>
        <button type="button" class="m-next-page-btn" @click="frameVisible = true">📷 拍摄第 {{ (result.nextPageIndex ?? 0) + 1 }} 页</button>
      </div>
      <div v-else-if="!result.needNextPage && result.pageCount > 1 && result.gradeId === latestScanId" class="m-next-page done">
        <div class="m-next-page-title">✅ 该生 {{ result.pageCount }} 页答题卡已全部扫描完成</div>
        <button type="button" class="m-next-page-btn" @click="mergeIntoId = null">换一位学生</button>
      </div>
      <div v-else-if="!result.needNextPage && !(result.pageCount > 1) && result.gradeId === latestScanId" class="m-next-page done">
        <div class="m-next-page-title">✅ 单页答题卡已保存（记录 #{{ result.gradeId }}）</div>
        <div class="m-next-page-text">下一位学生请直接拍摄下一张，将自动新建阅卷记录，不会合并到上一位学生</div>
      </div>
      <!-- 非考生库考生提示 + 修正入口 -->
      <div v-if="result.inLibrary === false" class="m-lib-warn">
        <div class="m-lib-warn-text">
          ⚠️ {{ result.studentNo && result.studentNo !== '未识别' && /^\d{4,8}$/.test(result.studentNo)
            ? '该考生不在考生库中，请核对是否为本库考生'
            : '考生信息识别不完整，请核对答题卡并修正' }}
        </div>
        <button type="button" class="m-lib-fix" @click="openFixDlg">✏️ 修改考号</button>
      </div>
      <div v-if="crops.length" class="m-crops">
        <div v-for="c in crops" :key="c.label" class="m-crop">
          <el-image :src="c.url" class="m-crop-img" fit="cover"
                    :preview-src-list="[c.url]" preview-teleported />
          <span>{{ c.label }}</span>
        </div>
      </div>
      <div class="m-counts">
        <span class="ok">对 {{ result.correct }}</span>
        <span class="bad">错 {{ result.wrong }}</span>
        <span class="muted">空白 {{ result.blank }}</span>
        <span class="warn">多涂 {{ result.multi }}</span>
      </div>
      <div class="m-detail">
        <div v-for="(d, i) in result.details" :key="i" class="m-q">
          <span class="m-q-no">{{ d.qNo }}</span>
          <el-tag size="small" :type="verdictType(d.verdict)">{{ verdictLabel(d.verdict) }}</el-tag>
          <span class="m-q-ans">
            答 <b>{{ d.studentAnswer || '—' }}</b> / 标准 <b>{{ d.standardAnswer || '—' }}</b>
          </span>
          <el-image v-if="d.cellCrop" :src="d.cellCrop" class="m-q-img" fit="cover"
                    :preview-src-list="[d.cellCrop]" preview-teleported />
          <span class="m-q-score">{{ d.verdict === 'MANUAL' ? '待人工' : `${d.gotScore}/${d.score}` }}</span>
        </div>
      </div>
    </div>

    <!-- 已提交记录（实时刷新） -->
    <div class="m-card">
      <div class="m-card-head">
        <span>已提交（{{ records.length }}）</span>
        <el-tag v-if="polling" size="small" type="success">实时刷新中</el-tag>
      </div>
      <div v-if="!records.length" class="m-muted">暂无记录，拍一张试试</div>
      <div v-for="r in records" :key="r.id" class="m-rec" @click="showRecord(r.id)">
        <span class="m-rec-no">{{ r.studentNo || '未识别考号' }}</span>
        <span class="m-rec-name">{{ recordName(r) }}</span>
        <span class="m-rec-score">{{ r.totalScore }} / {{ r.fullScore }}</span>
        <span class="m-rec-time">{{ (r.createTime || '').slice(5, 16) }}</span>
      </div>
    </div>

    <PhotoFrame v-model="frameVisible" title="拍照阅卷" :aspect="0.707"
                hint="请正对答题卡，把整张答题卡（含四角黑色定位方块）放入绿色线框内，避免倾斜、反光和遮挡"
                @confirm="onFramedPhoto" />

    <!-- 修改考号：可直接输入正确考号，也可从考生库选择 -->
    <div v-if="libDlg" class="m-modal-mask" @click.self="libDlg = false">
      <div class="m-modal">
        <div class="m-modal-title">修改考号（记录 #{{ fixTargetId }}）</div>
        <div class="m-muted" style="text-align:left;padding:0 0 8px">
          当前：{{ result && result.studentNo && result.studentNo !== '未识别' ? result.studentNo : '未识别考号' }}
          {{ result && result.studentName && result.studentName !== '待确认' ? ' · ' + result.studentName : '' }}
        </div>
        <label class="m-edit-label">正确考号（4~8 位数字，命中考生库会自动带出姓名/班级）</label>
        <div class="m-fix-row">
          <input v-model="fixNo" class="m-select" inputmode="numeric" maxlength="8"
                 placeholder="请输入正确考号" @keyup.enter="saveFixNo" />
          <button type="button" class="m-fix-save" :disabled="fixSaving" @click="saveFixNo">
            {{ fixSaving ? '保存中…' : '保存' }}
          </button>
        </div>
        <label class="m-edit-label">或从考生库选择</label>
        <input v-model="libKeyword" class="m-select" style="margin-bottom:8px"
               placeholder="搜索考号 / 姓名" @input="searchStudents" />
        <div class="m-lib-list">
          <div v-if="!libStudents.length" class="m-muted">无匹配考生，请到「考生管理」先导入考生名单</div>
          <div v-for="s in libStudents" :key="s.id" class="m-lib-item" @click="pickStudent(s)">
            <b>{{ s.name }}</b>
            <span class="m-muted">{{ s.studentNo }} · {{ s.className || '未设班级' }}</span>
          </div>
        </div>
        <button type="button" class="m-change" style="margin-top:10px" @click="libDlg = false">取消</button>
      </div>
    </div>

    <!-- 队列内修改考生信息：排队中暂存，识别后直接改库 -->
    <div v-if="taskEditDlg" class="m-modal-mask" @click.self="taskEditDlg = false">
      <div class="m-modal">
        <div class="m-modal-title">修改队列考生信息（{{ taskEdit.taskId }}）</div>
        <label class="m-edit-label">考号</label>
        <input v-model="taskEdit.studentNo" class="m-select" placeholder="4~8 位考号" />
        <label class="m-edit-label">姓名</label>
        <input v-model="taskEdit.studentName" class="m-select" placeholder="姓名（考号命中考生库时以库内为准）" />
        <label class="m-edit-label">班级</label>
        <input v-model="taskEdit.className" class="m-select" placeholder="班级" />
        <button type="button" class="m-lib-fix" style="margin-top:12px" @click="saveTaskEdit">保存修改</button>
        <button type="button" class="m-change" style="margin-top:8px" @click="taskEditDlg = false">取消</button>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import { useRoute } from 'vue-router'
import http from '../api'
import { compressImage, checkConn, uploadErrMsg } from '../utils/mobile'
import PhotoFrame from '../components/PhotoFrame.vue'

const route = useRoute()
const papers = ref([])
const selPaperId = ref(null)
const uploading = ref(false)
const result = ref(null)
/** 多页答题卡：非空时下一张照片合并到该阅卷记录（同一位学生的第 2 页及以后） */
const mergeIntoId = ref(null)
/** 当前试卷答题卡模板页数：1=单页（每张独立新建），>1=多页（逐页合并并提示下一页） */
const sheetPageCount = ref(1)
/** 最近一次拍照识别出来的阅卷记录 id（用于只对刚扫的结果显示继续/完成提示） */
const latestScanId = ref(null)
const records = ref([])
const polling = ref(false)
const connOk = ref(null)      // null=检测中 true=正常 false=连不上
const previewUrl = ref(null)  // 拍照后的本地预览
const frameVisible = ref(false)
const tasks = ref([])          // 异步识别任务队列（上传即返回，后台依次处理）
let taskTimer = null
const shownTaskIds = new Set() // 已完成且已切到结果卡的任务，避免轮询替换对象后重复处理
const taskEditDlg = ref(false)
const taskEdit = ref({ taskId: '', studentNo: '', studentName: '', className: '' })
const gradeMode = ref(localStorage.getItem('examGradeMode') || 'fast')
const saveGradeMode = () => localStorage.setItem('examGradeMode', gradeMode.value)
let pollTimer = null
let lastRecId = 0

// 识别不出时的完整截图入口（点缩略图可放大人工辨认）
const crops = computed(() => {
  const r = result.value
  if (!r) return []
  return [
    { label: '信息区整图', url: r.infoCrop },
    { label: '姓名', url: r.nameCrop },
    { label: '班级', url: r.classCrop },
    { label: '学号手写', url: r.idCrop },
  ].filter(c => c.url)
})

// URL 带 paperId 时默认选中该卷；点「更换试卷」后可自由切换
const urlPaperId = route.query.paperId ? Number(route.query.paperId) : null
const switching = ref(false)
const curPaperId = computed(() => {
  if (switching.value) return selPaperId.value
  if (urlPaperId != null && papers.value.some(p => Number(p.id) === urlPaperId)) return urlPaperId
  return selPaperId.value
})
const curPaper = computed(() => papers.value.find(p => Number(p.id) === Number(curPaperId.value)))
const isMultiPage = computed(() => sheetPageCount.value > 1)
const pendingTask = computed(() => tasks.value.some(t => t.status === 'PENDING' || t.status === 'PROCESSING'))
// 多页答题卡必须等本页识别完再提示下一页，避免连拍时后续页找不到/误合并到上一位学生
const captureLocked = computed(() => isMultiPage.value && pendingTask.value)
const mergeHint = computed(() => {
  if (!isMultiPage.value) return '单页答题卡：下一张照片将自动新建阅卷记录'
  if (mergeIntoId.value == null) return `多页答题卡（共 ${sheetPageCount.value} 页）：下一张照片将新建阅卷记录`
  const nextNo = result.value?.needNextPage && result.value?.gradeId === mergeIntoId.value && result.value?.nextPageIndex != null
    ? result.value.nextPageIndex + 1 : null
  return nextNo
    ? `下一张照片将合并到记录 #${mergeIntoId.value}（该生第 ${nextNo} 页）`
    : `下一张照片将合并到记录 #${mergeIntoId.value}（同一位学生的下一页）`
})
const showNextPagePrompt = computed(() =>
  !!(result.value?.needNextPage && result.value?.gradeId === latestScanId.value
    && result.value?.gradeId === mergeIntoId.value))

const taskNo = t => (t.studentNo ? `考号 ${t.studentNo}` : '考号未识别')
const taskName = t => (t.studentName && t.studentName !== '待确认' ? t.studentName : '姓名未识别')
const recordName = r => (r.studentName && r.studentName !== '待确认' ? r.studentName : '姓名未识别')

/** 读取当前试卷答题卡模板页数 */
async function loadSheetPages(pid) {
  sheetPageCount.value = 1
  if (!pid) return
  try {
    const d = await http.get('/answer-sheet/list', { params: { paperId: pid, size: 1 } })
    const rec = d?.records?.[0]
    sheetPageCount.value = Math.max(1, Number(rec?.pageCount || 1))
  } catch (e) { /* 读取失败按单页处理，后端仍会兜底拒绝单页合并 */ }
}
watch(curPaperId, pid => {
  mergeIntoId.value = null
  result.value = null
  latestScanId.value = null
  lastRecId = 0
  records.value = []
  loadSheetPages(pid)
  if (pid) loadRecords()
}, { immediate: true })

const verdictLabel = v => ({ CORRECT: '正确', WRONG: '错误', BLANK: '未作答', MULTI: '多涂', MANUAL: '待人工' }[v] || v)
const verdictType = v => ({ CORRECT: 'success', WRONG: 'danger', BLANK: 'info', MULTI: 'warning', MANUAL: 'warning' }[v] || 'info')

// 进度条：后端给 progress，老服务兜底按状态映射
const taskProgress = t => {
  if (t?.progress != null) return Number(t.progress) || 0
  return { PENDING: 8, PROCESSING: 45, DONE: 100, FAILED: 100 }[t?.status] || 0
}
const queueProgress = computed(() => {
  if (!tasks.value.length) return 0
  return Math.round(tasks.value.reduce((s, t) => s + taskProgress(t), 0) / tasks.value.length)
})

// ---------- 修改考号 / 考生信息 ----------
const libDlg = ref(false)
const libKeyword = ref('')
const libStudents = ref([])
let libSearchTimer = null
const fixTargetId = ref(null)
const fixNo = ref('')
const fixSaving = ref(false)

function openFixDlg() {
  fixTargetId.value = result.value?.gradeId || null
  if (!fixTargetId.value) return
  fixNo.value = result.value?.studentNo && result.value.studentNo !== '未识别' ? result.value.studentNo : ''
  libKeyword.value = ''
  libStudents.value = []
  libDlg.value = true
  searchStudents()
}

function searchStudents() {
  clearTimeout(libSearchTimer)
  libSearchTimer = setTimeout(async () => {
    const d = await http.get('/student/list', { params: { keyword: libKeyword.value } }).catch(() => ({ data: [] }))
    libStudents.value = (d.data || d || []).slice(0, 20)
  }, 300)
}

/** 把修改后的考生信息同步到结果卡与已提交列表 */
function applyFixedInfo(gs, studentNo) {
  const r = result.value
  if (!r || r.gradeId !== fixTargetId.value) return
  r.studentNo = gs?.studentNo || studentNo || ''
  r.studentName = gs?.studentName || ''
  r.className = gs?.className || ''
  r.inLibrary = !!(r.studentName && r.studentName !== '待确认')
  const row = records.value.find(x => x.id === r.gradeId)
  if (row) {
    row.studentNo = r.studentNo
    row.studentName = r.studentName
    row.className = r.className
  }
}

async function saveFixNo() {
  if (!fixTargetId.value) return
  const no = (fixNo.value || '').trim()
  if (!no) { ElMessage.warning('请输入考号'); return }
  if (!/^\d{4,8}$/.test(no)) { ElMessage.warning('考号应为 4~8 位数字'); return }
  fixSaving.value = true
  try {
    const gs = await http.post(`/grading/${fixTargetId.value}/info`, { studentNo: no })
    applyFixedInfo(gs, no)
    ElMessage.success(gs?.studentName ? `已修改考号为 ${no}（${gs.studentName}）` : `已修改考号为 ${no}`)
    libDlg.value = false
    loadRecords()
  } catch (e) { /* 拦截器已提示 */ } finally { fixSaving.value = false }
}

async function pickStudent(s) {
  try {
    const gs = await http.post(`/grading/${fixTargetId.value}/info`, { studentNo: s.studentNo })
    applyFixedInfo(gs, s.studentNo)
    ElMessage.success(`已修改为考生：${gs?.studentName || s.name}（${gs?.studentNo || s.studentNo}）`)
    libDlg.value = false
    loadRecords()
  } catch (e) { /* 拦截器已提示 */ }
}

/** 手机照片先压缩再上传（公共实现见 utils/mobile.js） */

async function onShot(e, fromCamera) {
  const raw = e.target.files?.[0]
  e.target.value = ''
  await handlePhoto(raw, fromCamera)
}

/** 取景线框组件回传的是已按框对齐/裁切的照片 */
function onFramedPhoto(file) {
  handlePhoto(file, true)
}

async function handlePhoto(raw, fromCamera) {
  if (!raw) {
    ElMessage.warning('未获取到照片，请重试或改用「从相册选择」')
    return
  }
  if (!curPaperId.value) { ElMessage.warning('请先选择试卷'); return }
  if (captureLocked.value) {
    ElMessage.warning('正在识别该生本页，请等完成后按提示继续拍下一页')
    return
  }
  uploading.value = true
  try {
    const file = await compressImage(raw)
    if (previewUrl.value) URL.revokeObjectURL(previewUrl.value)
    previewUrl.value = URL.createObjectURL(file)
    const fd = new FormData()
    fd.append('file', file)
    let url = `/grading/grade-async?paperId=${curPaperId.value}&mode=${gradeMode.value}`
    if (mergeIntoId.value != null) url += `&mergeInto=${mergeIntoId.value}`
    // 异步提交：秒级返回 taskId，接着可以马上拍下一张
    const r = await http.post(url, fd,
      { headers: { 'Content-Type': 'multipart/form-data' }, timeout: 30000 })
    tasks.value.unshift({ taskId: r.taskId, status: 'PENDING', progress: 8 })
    startTaskPolling()
  } catch (err) {
    ElMessage.error((fromCamera ? '上传失败：' : '上传失败：') + uploadErrMsg(err))
  } finally {
    uploading.value = false
  }
}

/** 拉取任务列表；新完成的切结果卡并移出识别队列（保留阅卷记录），不弹完成提示 */
async function refreshTasks() {
  const all = (await http.get('/grading/tasks')) || []
  const doneAck = []
  // 按提交顺序处理刚完成的任务，保证多页连续提交时最终状态对应最后一张
  const doneNow = all
    .filter(t => t.status === 'DONE' && !shownTaskIds.has(t.taskId))
    .sort((a, b) => (a.submitTime || 0) - (b.submitTime || 0))
  for (const t of doneNow) {
    shownTaskIds.add(t.taskId)
    const pc = Number(t.pageCount || sheetPageCount.value || 1)
    // 仅多页答题卡且该生还有未扫页时才保持合并；单页/已收齐一律清空，下一张新建记录
    const keepMerge = pc > 1 && t.needNextPage && t.gradeId != null
    mergeIntoId.value = keepMerge ? t.gradeId : null
    // 修正弹窗打开时不切走当前结果，避免改错记录
    if (!libDlg.value) {
      result.value = { ...t, status: 'PENDING', gradeId: t.gradeId }
      latestScanId.value = t.gradeId ?? null
      if (keepMerge) {
        ElMessage.warning(`请继续拍摄该生第 ${(t.nextPageIndex ?? 0) + 1} 页（共 ${pc} 页）`)
      } else if (pc > 1) {
        ElMessage.success(`该生 ${pc} 页答题卡已全部扫描完成，请换下一位学生`)
      }
    }
    loadRecords()
    doneAck.push(t.taskId)
  }
  // 确认后的答题卡记录移出识别队列（仅清任务，不删阅卷记录；记录仍在「已提交」与阅卷记录中）
  for (const taskId of doneAck) {
    try { await http.post(`/grading/task/${taskId}/ack`) } catch (e) { /* 队列清失败不影响结果 */ }
  }
  // 已确认过的 DONE 任务也不再回显（防止 ack 失败后反复出现在队列）
  tasks.value = all
    .filter(t => !(t.status === 'DONE' && shownTaskIds.has(t.taskId)))
    .map(t => ({ ...t }))
  return tasks.value
}

/** 有排队/处理中的任务时每 2 秒刷新进度，全部完成停止 */
function startTaskPolling() {
  if (taskTimer) return
  taskTimer = setInterval(async () => {
    if (document.hidden) return
    try {
      const cur = await refreshTasks()
      if (!cur.some(t => t.status === 'PENDING' || t.status === 'PROCESSING')) {
        clearInterval(taskTimer); taskTimer = null
      }
    } catch (e) { /* 网络抖动下次轮询重试 */ }
  }, 2000)
}

function openTaskEdit(t) {
  taskEdit.value = {
    taskId: t.taskId,
    studentNo: t.studentNo || '',
    studentName: t.studentName || '',
    className: t.className || '',
  }
  taskEditDlg.value = true
}

async function saveTaskEdit() {
  const d = taskEdit.value
  try {
    await http.put(`/grading/task/${d.taskId}/info`, {
      studentNo: d.studentNo, studentName: d.studentName, className: d.className,
    })
    taskEditDlg.value = false
    await refreshTasks()
    loadRecords()
  } catch (e) { /* 全局拦截器已提示 */ }
}

async function deleteTask(t) {
  const tip = t.status === 'DONE' ? '删除这条阅卷记录？' : '从识别队列删除这张答题卡？'
  if (!window.confirm(tip)) return
  try {
    await http.delete(`/grading/task/${t.taskId}`)
    shownTaskIds.delete(t.taskId)
    tasks.value = tasks.value.filter(x => x.taskId !== t.taskId)
    if (!tasks.value.some(x => x.status === 'PENDING' || x.status === 'PROCESSING')) {
      clearInterval(taskTimer); taskTimer = null
    }
    loadRecords()
  } catch (e) { /* 全局拦截器已提示 */ }
}

/** 点已完成的任务回看结果 */
async function taskDetail(t) {
  if (!t.gradeId) return
  try {
    const d = await http.get(`/grading/${t.gradeId}`)
    const g = d.grade || {}
    const cnt = { CORRECT: 0, WRONG: 0, BLANK: 0, MULTI: 0 }
    for (const x of d.details || []) cnt[x.verdict] = (cnt[x.verdict] || 0) + 1
    result.value = {
      gradeId: g.id, mode: g.mode, studentNo: g.studentNo, studentName: g.studentName, className: g.className,
      inLibrary: d.inLibrary !== false,
      nameCrop: d.nameCrop, classCrop: d.classCrop, idCrop: d.idCrop, infoCrop: d.infoCrop,
      objectiveScore: g.objectiveScore, totalScore: g.totalScore, fullScore: g.fullScore, status: g.status,
      correct: cnt.CORRECT, wrong: cnt.WRONG, blank: cnt.BLANK, multi: cnt.MULTI, details: d.details || [],
      pageCount: d.pageCount || 1, pages: d.pages || [], pageIndex: d.pageIndex,
      nextPageIndex: d.nextPageIndex, needNextPage: d.needNextPage, sectionScores: d.sectionScores || [],
    }
    window.scrollTo({ top: 0, behavior: 'smooth' })
  } catch (e) { /* 拦截器已提示 */ }
}

async function showRecord(id) {
  try {
    const d = await http.get(`/grading/${id}`)
    const g = d.grade || {}
    const cnt = { CORRECT: 0, WRONG: 0, BLANK: 0, MULTI: 0 }
    for (const x of d.details || []) cnt[x.verdict] = (cnt[x.verdict] || 0) + 1
    result.value = {
      gradeId: g.id, mode: g.mode, studentNo: g.studentNo, studentName: g.studentName, className: g.className,
      inLibrary: d.inLibrary !== false,
      nameCrop: d.nameCrop, classCrop: d.classCrop, idCrop: d.idCrop, infoCrop: d.infoCrop,
      objectiveScore: g.objectiveScore,
      totalScore: g.totalScore, fullScore: g.fullScore, status: g.status,
      correct: cnt.CORRECT, wrong: cnt.WRONG, blank: cnt.BLANK, multi: cnt.MULTI,
      details: d.details || [],
      pageCount: d.pageCount || 1, pages: d.pages || [], pageIndex: d.pageIndex,
      nextPageIndex: d.nextPageIndex, needNextPage: d.needNextPage, sectionScores: d.sectionScores || [],
    }
    window.scrollTo({ top: 0, behavior: 'smooth' })
  } catch (e) { /* 拦截器已提示 */ }
}

async function loadRecords() {
  if (!curPaperId.value) return
  try {
    const d = await http.get(`/grading/list?paperId=${curPaperId.value}`)
    records.value = d || []
    lastRecId = Math.max(0, ...(d || []).map(r => Number(r.id) || 0))
    polling.value = true
  } catch (e) {}
}

/** 定时轮询只拉 id 大于上次最大值的新记录，避免每次传输整个列表 */
async function pollNewRecords() {
  if (!curPaperId.value) return
  try {
    const params = { paperId: curPaperId.value }
    if (lastRecId) params.afterId = lastRecId
    const d = await http.get('/grading/list', { params })
    if (!Array.isArray(d) || !d.length) return
    lastRecId = Math.max(lastRecId, ...d.map(r => Number(r.id) || 0))
    const existing = new Set((records.value || []).map(r => String(r.id)))
    const fresh = d.filter(r => !existing.has(String(r.id)))
    if (fresh.length) records.value = [...fresh, ...(records.value || [])]
    polling.value = true
  } catch (e) {}
}

onMounted(async () => {
  checkConn().then(ok => { connOk.value = ok })
  // 与「答题卡」页及桌面阅卷页一致：下拉只列已生成答题卡的试卷
  const [all, sheets] = await Promise.all([
    http.get('/paper/list').catch(() => []),
    http.get('/answer-sheet/list?size=1000').catch(() => ({ records: [] })),
  ])
  const sheetPaperIds = new Set((sheets?.records || []).map(s => String(s.paperId)))
  papers.value = (all || []).filter(p => sheetPaperIds.has(String(p.id)))
  if (papers.value.length && !papers.value.some(p => Number(p.id) === Number(curPaperId.value))) {
    selPaperId.value = papers.value[0].id
  }
  await loadRecords()
  // 刷新/重进页面也要看到仍在队列里的答题卡
  await refreshTasks().catch(() => [])
  if (tasks.value.some(t => t.status === 'PENDING' || t.status === 'PROCESSING')) startTaskPolling()
  pollTimer = setInterval(() => { if (!document.hidden) pollNewRecords() }, 3000)   // 实时刷新已提交记录（增量拉取，页面不可见时暂停）
})

onBeforeUnmount(() => {
  clearInterval(pollTimer)
  clearInterval(taskTimer)
  clearTimeout(libSearchTimer)
  if (previewUrl.value) URL.revokeObjectURL(previewUrl.value)
})
</script>

<style scoped>
.m-page { max-width: 560px; margin: 0 auto; padding: 14px 12px 40px; }
.m-title { text-align: center; font-size: 20px; margin: 6px 0 14px; }
.m-head { position: relative; display: flex; align-items: center; justify-content: center; min-height: 38px; }
.m-head .m-title { margin: 0; font-size: 19px; }
.m-back {
  position: absolute; left: 0; display: inline-flex; align-items: center;
  min-height: 34px; padding: 0 12px; border-radius: 18px;
  background: #ecf5ff; border: 1px solid #b3d8ff; color: #409eff;
  font-size: 13px; text-decoration: none; white-space: nowrap;
}
.m-card { background: #fff; border-radius: 12px; padding: 14px; margin-bottom: 12px; box-shadow: 0 1px 4px rgba(0,0,0,.06); }
.m-paper-name { font-size: 12px; color: #909399; margin-bottom: 4px; }
.m-paper-title { font-size: 15px; font-weight: 600; }
.m-change {
  display: block; width: 100%; box-sizing: border-box; padding: 9px 0; margin-top: 8px;
  border: 1px solid #dcdfe6; border-radius: 8px; background: #f5f7fa;
  font-size: 14px; font-family: inherit; cursor: pointer; user-select: none;
}
/* 非考生库考生提示条 */
.m-lib-warn {
  margin: 8px 0; padding: 10px; border-radius: 8px;
  background: #fdf6ec; border: 1px solid #f5dab1;
}
.m-lib-warn-text { font-size: 13px; color: #b88230; font-weight: 600; margin-bottom: 8px; }
.m-lib-fix {
  display: block; width: 100%; box-sizing: border-box; padding: 10px 0;
  border: 0; border-radius: 8px; background: #e6a23c; color: #fff;
  font-size: 15px; font-weight: 600; font-family: inherit; cursor: pointer;
}
/* 多页答题卡：继续拍摄下一页提示 */
.m-next-page {
  margin: 8px 0; padding: 10px; border-radius: 8px;
  background: #fdf6ec; border: 1px solid #f5dab1; text-align: center;
}
.m-next-page.done { background: #f0f9eb; border-color: #c2e7b0; }
.m-next-page-title { font-size: 13px; color: #b88230; font-weight: 600; margin-bottom: 5px; }
.m-next-page.done .m-next-page-title { color: #67c23a; }
.m-next-page-text { font-size: 12px; color: #606266; margin-bottom: 8px; }
.m-next-page-btn {
  display: block; width: 100%; box-sizing: border-box; padding: 9px 0;
  border: 0; border-radius: 8px; background: #e6a23c; color: #fff;
  font-size: 14px; font-weight: 600; font-family: inherit; cursor: pointer;
}
.m-next-page.done .m-next-page-btn { background: #67c23a; }
/* 修正弹窗 */
.m-modal-mask {
  position: fixed; inset: 0; background: rgba(0,0,0,.45); z-index: 2000;
  display: flex; align-items: flex-end; justify-content: center;
}
.m-modal {
  width: 100%; max-width: 480px; box-sizing: border-box;
  background: #fff; border-radius: 14px 14px 0 0; padding: 16px;
  max-height: 70vh; display: flex; flex-direction: column;
}
.m-modal-title { font-size: 16px; font-weight: 600; margin-bottom: 12px; }
.m-lib-list { overflow-y: auto; flex: 1; min-height: 120px; }
.m-lib-item {
  padding: 10px 6px; border-bottom: 1px solid #f0f0f0;
  display: flex; justify-content: space-between; align-items: center;
  font-size: 14px; cursor: pointer;
}
.m-lib-item:active { background: #f5f7fa; }
.m-select { width: 100%; padding: 10px; font-size: 15px; border: 1px solid #dcdfe6; border-radius: 8px; }
.m-actions { text-align: center; }
.m-shot, .m-album {
  display: block; width: 100%; box-sizing: border-box; padding: 15px 0; margin-bottom: 10px;
  border: 0; border-radius: 10px; font-size: 17px; font-family: inherit; font-weight: 600;
  text-align: center; cursor: pointer; user-select: none;
}
.m-shot { background: #409eff; color: #fff; }
.m-shot.disabled, .m-album.disabled { opacity: .5; pointer-events: none; }
.m-album { background: #f0f2f5; color: #409eff; }
.m-page-merge { display: flex; flex-direction: column; gap: 6px; margin: 4px 0 10px; }
.m-page-merge-state { font-size: 12px; color: #67c23a; }
.m-page-merge-state.single { color: #409eff; }
.m-sheet-mode {
  margin: 0 0 10px; padding: 8px 10px; border-radius: 8px; text-align: left;
  font-size: 12px; line-height: 1.5; color: #409eff; background: #ecf5ff; border: 1px solid #b3d8ff;
}
.m-sheet-mode.multi { color: #b88230; background: #fdf6ec; border-color: #f5dab1; }
.m-task-wait { font-size: 12px; color: #e6a23c; margin: -4px 0 10px; }
.m-page-new { border: 1px solid #dcdfe6; background: #fff; border-radius: 8px; padding: 9px 0; font-size: 14px; font-family: inherit; color: #606266; cursor: pointer; }
.m-page-new:disabled { opacity: .5; }
.m-loading { animation: blink 1.2s infinite; }
@keyframes blink { 50% { opacity: .55; } }
.m-tip { font-size: 12px; color: #909399; line-height: 1.6; }
.m-conn-warn {
  background: #fef0f0; border: 1px solid #fbc4c4; color: #c45656;
  border-radius: 10px; padding: 10px 12px; font-size: 13px; line-height: 1.7; margin-bottom: 12px;
}
.m-preview { text-align: center; margin-bottom: 10px; }
.m-preview img { max-width: 100%; max-height: 220px; border-radius: 8px; border: 1px solid #eee; }
.m-preview .m-loading { display: block; font-size: 13px; color: #409eff; margin-top: 4px; }
.m-task-box { border: 1px solid #ebeef5; border-radius: 8px; padding: 8px; margin-bottom: 10px; }
.m-task-head { font-weight: 600; font-size: 12px; margin-bottom: 6px; color: #606266; }
.m-progress { height: 6px; border-radius: 4px; background: #ebeef5; overflow: hidden; margin: 4px 0 8px; }
.m-progress i { display: block; height: 100%; border-radius: 4px; background: #409eff; transition: width .5s ease; }
.m-progress.pending i { background: #c0c4cc; }
.m-progress.done i { background: #67c23a; }
.m-progress.failed i { background: #f56c6c; }
.m-progress-all { height: 8px; }
.m-progress-upload { height: 5px; margin: 0 0 10px; }
.m-progress-upload i { width: 35%; animation: mslide 1.1s infinite ease-in-out; }
@keyframes mslide { 0% { transform: translateX(-100%); } 100% { transform: translateX(300%); } }
.m-task { padding: 7px 2px; border-bottom: 1px dashed #f0f0f0; }
.m-task:last-child { border-bottom: none; }
.m-task-line { display: flex; align-items: center; gap: 6px; font-size: 12px; }
.m-task-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.m-task-stu { color: #909399; font-weight: 400; }
.m-task-score { font-weight: 700; color: #409eff; }
.m-task-btn { border: 1px solid #dcdfe6; background: #fff; border-radius: 5px; padding: 2px 7px; font-size: 11px; color: #606266; cursor: pointer; font-family: inherit; }
.m-task-btn.danger { color: #f56c6c; border-color: #fbc4c4; }
.m-task-err { color: #f56c6c; font-size: 11px; }
.m-edit-label { display: block; font-size: 12px; color: #909399; margin: 10px 0 4px; }
.m-card-head { display: flex; justify-content: space-between; align-items: center; font-weight: 600; font-size: 14px; margin-bottom: 8px; }
.m-score { text-align: center; }
.m-score-num { font-size: 44px; font-weight: 700; color: #409eff; }
.m-score-full { font-size: 16px; color: #909399; margin-left: 6px; }
.m-sub { text-align: center; font-size: 12px; color: #606266; margin: 4px 0 8px; }
.m-edit-no {
  display: block; margin: 0 auto 8px; padding: 6px 14px;
  border: 1px solid #b3d8ff; border-radius: 16px; background: #ecf5ff; color: #409eff;
  font-size: 13px; font-family: inherit; cursor: pointer;
}
.m-fix-row { display: flex; gap: 8px; align-items: stretch; margin-bottom: 4px; }
.m-fix-row .m-select { flex: 1; min-width: 0; }
.m-fix-save {
  flex: 0 0 auto; padding: 0 16px; border: 0; border-radius: 8px; background: #409eff; color: #fff;
  font-size: 15px; font-weight: 600; font-family: inherit; cursor: pointer;
}
.m-fix-save:disabled { opacity: .6; }
.m-counts { display: flex; justify-content: center; gap: 14px; font-size: 13px; margin-bottom: 10px; }
.ok { color: #67c23a; } .bad { color: #f56c6c; } .warn { color: #e6a23c; } .muted { color: #909399; }
.m-detail { border-top: 1px dashed #eee; padding-top: 6px; max-height: 300px; overflow-y: auto; }
.m-q { display: flex; align-items: center; gap: 8px; padding: 5px 0; font-size: 12px; border-bottom: 1px dashed #f5f5f5; }
.m-q-no { width: 28px; text-align: center; color: #909399; }
.m-q-ans { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: #606266; }
.m-q-score { color: #303133; font-weight: 600; flex-shrink: 0; }
.m-q-img { width: 36px; height: 24px; border-radius: 4px; border: 1px solid #eee; flex-shrink: 0; }
.m-mode { display: flex; align-items: center; gap: 8px; font-size: 13px; color: #606266; margin-bottom: 10px; }
.m-mode .m-select { flex: 1; min-width: 0; }
.m-crops { display: flex; gap: 10px; flex-wrap: wrap; margin: 8px 0; }
.m-crop { display: flex; flex-direction: column; align-items: center; gap: 2px; font-size: 11px; color: #909399; }
.m-crop-img { width: 66px; height: 44px; border: 1px solid #eee; border-radius: 4px; }
.m-muted { font-size: 12px; color: #909399; text-align: center; padding: 8px 0; }
.m-rec { display: flex; align-items: center; gap: 8px; padding: 8px 0; border-bottom: 1px dashed #f0f0f0; font-size: 13px; cursor: pointer; }
.m-rec-no { flex: 0 0 auto; min-width: 76px; max-width: 110px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.m-rec-name { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: #606266; }
.m-rec-score { font-weight: 600; color: #409eff; }
.m-rec-time { color: #c0c4cc; font-size: 11px; }
</style>
