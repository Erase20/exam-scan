<template>
  <div>
    <h2>考生管理</h2>
    <div class="page-card">
      <div class="toolbar">
        <el-input v-model="keyword" placeholder="搜索考号 / 姓名" clearable style="width:220px"
                  @keyup.enter="load" @clear="load" />
        <el-select v-model="className" placeholder="按班级筛选" clearable filterable style="width:160px"
                   @change="load">
          <el-option v-for="c in classOptions" :key="c" :label="c" :value="c" />
        </el-select>
        <el-select v-model="examPaperId" placeholder="按考试场次筛选" clearable filterable style="width:200px"
                   @change="load">
          <el-option v-for="p in paperOptions" :key="p.id" :label="p.title" :value="p.id" />
        </el-select>
        <el-select v-model="sortMode" style="width:190px" placeholder="排序">
          <el-option label="默认顺序" value="default" />
          <el-option label="成绩（高→低）" value="scoreDesc" />
          <el-option label="成绩（低→高）" value="scoreAsc" />
          <el-option label="错题数（多→少）" value="wrongDesc" />
          <el-option label="错题数（少→多）" value="wrongAsc" />
        </el-select>
        <el-button type="primary" @click="load">查询</el-button>
        <el-button type="danger" plain :loading="cleaning" @click="cleanMissingPapers">清理失效试卷</el-button>
        <el-upload :show-file-list="false" :auto-upload="false" accept=".xlsx,.xls"
                   :on-change="onFileChange">
          <el-button type="success">导入名单 (Excel)</el-button>
        </el-upload>
        <el-button plain @click="downloadTemplate">下载导入模板</el-button>
        <el-button type="warning" plain @click="exportGrades" :loading="exporting">导出成绩汇总表</el-button>
        <el-button type="warning" plain @click="exportWrongDocx" :loading="exportingWrong">
          导出错题重测卷 (Word){{ selected.length ? `（已选 ${selected.length} 人）` : '' }}
        </el-button>
        <el-button @click="openEdit(null)">新增考生</el-button>
        <el-button type="danger" plain :disabled="!selected.length" :loading="batchDeleting" @click="batchDel">
          批量删除{{ selected.length ? `（已选 ${selected.length} 人）` : '' }}
        </el-button>
      </div>

      <el-table :data="sortedRows" v-loading="loading" size="small" stripe
                @selection-change="s => (selected = s)" @sort-change="onSortChange">
        <el-table-column type="selection" width="42" />
        <el-table-column prop="studentNo" label="考号" width="120" />
        <el-table-column prop="name" label="姓名" width="100">
          <template #default="{ row }">
            <el-tag v-if="row.name === '待确认'" type="warning" size="small">待确认</el-tag>
            <span v-else>{{ row.name }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="className" label="班级" width="120" />
        <el-table-column prop="grade" label="年级" width="100" />
        <el-table-column prop="gender" label="性别" width="80" />
        <el-table-column label="参加试卷" min-width="170">
          <template #default="{ row }">
            <template v-if="row.exams?.length">
              <el-tag v-for="e in row.exams" :key="e.gradeId" size="small" type="primary"
                      class="exam-tag" @click="goStats(e)">{{ e.paperTitle }}</el-tag>
            </template>
            <span v-else style="color:#c0c4cc">未参加考试</span>
          </template>
        </el-table-column>
        <el-table-column prop="score" label="成绩" min-width="130" sortable="custom" :sort-orders="['descending', 'ascending', null]">
          <template #default="{ row }">
            <template v-if="row.exams?.length">
              <div v-for="e in row.exams" :key="e.gradeId" class="score-line">
                <b>{{ fmtScore(e.totalScore) }}</b>
                <span v-if="e.fullScore" class="score-full"> / {{ fmtScore(e.fullScore) }}</span>
              </div>
              <div v-if="row.exams.length > 1" class="score-total">合计 {{ fmtScore(scoreOf(row)) }}</div>
            </template>
            <span v-else style="color:#c0c4cc">—</span>
          </template>
        </el-table-column>
        <el-table-column label="错题号" min-width="220" sortable="custom" :sort-orders="['descending', 'ascending', null]">
          <template #default="{ row }">
            <template v-if="row.exams?.length">
              <div v-for="e in row.exams" :key="e.gradeId" class="wrong-line">
                <template v-if="e.wrongQnos?.length">
                  <div v-for="g in wrongGroups(e)" :key="g.key" class="wrong-group">
                    <span class="wrong-sec">{{ g.sectionNo ? cnNum(g.sectionNo) + '、' + (g.sectionName || '大题') : '其他' }}：</span>
                    <el-link v-for="q in g.items" :key="`${q.gradeId}-${q.paperItemId}-${q.qno}`"
                             type="danger" :underline="false" class="wrong-q"
                             @click="openWrongPreview(row, q)">第{{ q.qno }}题</el-link>
                  </div>
                </template>
                <span v-else style="color:#67C23A">全对</span>
                <span class="wrong-count">（{{ e.wrongQnos?.length || 0 }}）</span>
              </div>
            </template>
            <span v-else style="color:#c0c4cc">—</span>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="登记时间" min-width="150" />
        <el-table-column label="操作" width="120" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
            <el-button link type="danger" size="small" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="editVisible" :title="editForm.id ? '编辑考生' : '新增考生'" width="420px">
      <el-form label-width="70px">
        <el-form-item label="考号" required>
          <el-input v-model="editForm.studentNo" placeholder="与答题卡填涂/书写考号一致" />
        </el-form-item>
        <el-form-item label="姓名">
          <el-input v-model="editForm.name" />
        </el-form-item>
        <el-form-item label="班级">
          <el-input v-model="editForm.className" />
        </el-form-item>
        <el-form-item label="年级">
          <el-input v-model="editForm.grade" />
        </el-form-item>
        <el-form-item label="性别">
          <el-select v-model="editForm.gender" clearable placeholder="未填" style="width:100%">
            <el-option label="男" value="男" />
            <el-option label="女" value="女" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" @click="save" :loading="saving">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import http from '../api'

const router = useRouter()
const rows = ref([]); const keyword = ref(''); const loading = ref(false)
const className = ref('')          // 班级筛选（空=全部）
const examPaperId = ref(null)      // 考试场次（试卷）筛选，null=全部
const paperOptions = ref([])       // 场次下拉选项（试卷列表）
let allClasses = []                // 班级选项缓存（从全量数据抽取，筛选后选项不缩窄）
const classOptions = computed(() => {
  const set = new Set(allClasses)
  for (const r of rows.value) if (r.className) set.add(r.className)
  return [...set].sort((a, b) => String(a).localeCompare(String(b), 'zh'))
})
const sortMode = ref('default')
function wrongCount(row) {
  return (row.exams || []).reduce((n, e) => n + (e.wrongQnos?.length || 0), 0)
}
function fmtScore(v) {
  if (v == null || v === '') return '—'
  const n = Number(v)
  return Number.isFinite(n) ? String(Math.round(n * 100) / 100) : String(v)
}
function scoreOf(row) {
  const vals = (row.exams || [])
    .filter(e => e.totalScore != null && e.totalScore !== '')
    .map(e => Number(e.totalScore))
    .filter(Number.isFinite)
  return vals.length ? vals.reduce((a, b) => a + b, 0) : null
}
function cnNum(n) {
  const cn = ['零', '一', '二', '三', '四', '五', '六', '七', '八', '九', '十']
  return cn[n] || String(n)
}
function wrongGroups(exam) {
  const m = new Map()
  for (const q of exam.wrongQnos || []) {
    const key = `${q.sectionNo ?? ''}-${q.sectionName || ''}`
    if (!m.has(key)) m.set(key, { key, sectionNo: q.sectionNo, sectionName: q.sectionName, items: [] })
    m.get(key).items.push(q)
  }
  return [...m.values()].sort((a, b) => (Number(a.sectionNo) || 0) - (Number(b.sectionNo) || 0))
}
const sortedRows = computed(() => {
  if (sortMode.value === 'default') return rows.value
  const arr = [...rows.value]
  arr.sort((a, b) => {
    if (sortMode.value === 'scoreDesc' || sortMode.value === 'scoreAsc') {
      const sa = scoreOf(a), sb = scoreOf(b)
      if (sa === null && sb === null) return 0
      if (sa === null) return 1
      if (sb === null) return -1
      return sortMode.value === 'scoreDesc' ? sb - sa : sa - sb
    }
    const d = wrongCount(a) - wrongCount(b)
    return sortMode.value === 'wrongDesc' ? -d : d
  })
  return arr
})
function onSortChange({ prop, order }) {
  if (prop === 'score') {
    sortMode.value = order === 'descending' ? 'scoreDesc'
      : order === 'ascending' ? 'scoreAsc' : 'default'
  } else {
    sortMode.value = order === 'descending' ? 'wrongDesc'
      : order === 'ascending' ? 'wrongAsc' : 'default'
  }
}

const editVisible = ref(false); const saving = ref(false); const exporting = ref(false)
const exportingWrong = ref(false)
const selected = ref([]); const batchDeleting = ref(false); const cleaning = ref(false)
const editForm = ref({ id: null, studentNo: '', name: '', className: '', grade: '', gender: '' })

async function load() {
  loading.value = true
  try {
    rows.value = await http.get('/student/list', {
      params: {
        keyword: keyword.value || undefined,
        className: className.value || undefined,
        paperId: examPaperId.value || undefined,
      },
    })
    // 未按班级筛选时刷新班级选项缓存（保证选项与库内班级一致）
    if (!className.value) {
      allClasses = rows.value.map(r => r.className).filter(Boolean)
    }
  } finally { loading.value = false }
}

function openEdit(row) {
  editForm.value = row
    ? { id: row.id, studentNo: row.studentNo, name: row.name, className: row.className, grade: row.grade,
        gender: row.gender || '' }
    : { id: null, studentNo: '', name: '', className: '', grade: '', gender: '' }
  editVisible.value = true
}

async function save() {
  saving.value = true
  try {
    const f = editForm.value
    if (f.id) {
      await http.post(`/student/${f.id}`, f)
    } else {
      await http.post('/student', f)
    }
    ElMessage.success('已保存')
    editVisible.value = false
    await load()
  } catch (e) { /* 拦截器提示 */ } finally { saving.value = false }
}

async function remove(row) {
  await ElMessageBox.confirm(`确定删除考生「${row.name}（${row.studentNo}）」？`, '提示', { type: 'warning' })
  await http.delete(`/student/${row.id}`)
  ElMessage.success('已删除')
  await load()
}

/** 批量删除勾选的考生（阅卷成绩记录保留，可通过重新导入名单关联） */
async function batchDel() {
  const n = selected.value.length
  try {
    await ElMessageBox.confirm(
      `确定删除选中的 ${n} 名考生吗？其阅卷成绩记录会保留。`,
      '批量删除', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch { return }
  batchDeleting.value = true
  try {
    const cnt = await http.post('/student/batch-delete', selected.value.map(s => s.id))
    if (!cnt) {
      ElMessage.warning('未删除任何考生（所选记录可能已不存在）')
    } else {
      ElMessage.success(`已删除 ${cnt} 名考生`)
    }
    selected.value = []
    await load()
  } catch (e) { /* 拦截器提示 */ } finally { batchDeleting.value = false }
}

/** 跳转到该场考试的阅卷统计 */
function goStats(e) {
  router.push({ path: '/grading-stats', query: { paperId: e.paperId } })
}

/** 清理试卷已删除的阅卷记录，避免考生管理继续显示失效试卷 */
async function cleanMissingPapers() {
  cleaning.value = true
  try {
    const n = await http.post('/student/cleanup-missing-papers')
    ElMessage.success(n ? `已清理 ${n} 条失效试卷记录` : '没有失效试卷记录')
    await load()
  } finally { cleaning.value = false }
}

/** 点击错题号：打开题目预览，并把该考生所有错题组成可前后切换的列表 */
/** 错题号跳转到对应试卷的单题预览页，并定位到该题 */
function openWrongPreview(row, q) {
  if (!q?.paperId) {
    ElMessage.warning('该错题没有关联试卷，无法打开单题预览')
    return
  }
  // 将该考生全部错题作为一组导航：跨试卷也能前后切换
  const list = (row.exams || []).flatMap(e =>
    (e.wrongQnos || []).map(x => ({
      paperId: x.paperId,
      paperTitle: e.paperTitle,
      paperItemId: x.paperItemId,
      questionId: x.questionId,
      qno: x.qno,
    })))
  const idx = list.findIndex(x => x.paperId === q.paperId
    && String(x.paperItemId) === String(q.paperItemId))
  const navKey = 'examscanWrongNav_' + Date.now()
  sessionStorage.setItem(navKey, JSON.stringify(list))
  router.push({
    path: `/papers/${q.paperId}`,
    query: {
      preview: 'single',
      wrongNavKey: navKey,
      wrongIdx: String(Math.max(0, idx)),
      paperItemId: q.paperItemId || '',
      questionId: q.questionId || '',
    },
  })
}

/** 下载考生导入模板（表头 + 示例行 + 填写说明页） */
function downloadTemplate() {
  const a = document.createElement('a')
  a.href = '/api/student/import-template'
  a.download = '考生导入模板.xlsx'
  a.click()
}

async function onFileChange(file) {
  const fd = new FormData()
  fd.append('file', file.raw)
  const r = await http.post('/student/import', fd, { headers: { 'Content-Type': 'multipart/form-data' } })
  ElMessage.success(`导入完成：新增 ${r.inserted}，更新 ${r.updated}，跳过 ${r.skipped}`)
  await load()
}

async function exportGrades() {
  exporting.value = true
  try {
    const resp = await fetch('/api/student/export/grades')
    if (!resp.ok) {
      const msg = await resp.json().catch(() => null)
      ElMessage.error(msg?.message || '没有阅卷记录，请先完成阅卷')
      return
    }
    const blob = await resp.blob()
    const a = document.createElement('a')
    a.href = URL.createObjectURL(blob)
    a.download = '考生成绩汇总表.xlsx'
    a.click()
  } finally { exporting.value = false }
}

/** 按当前筛选条件导出错题重测卷（Word，按考生分组，不含答案，供重新测试） */
async function exportWrongDocx() {
  exportingWrong.value = true
  try {
    const params = new URLSearchParams()
    if (examPaperId.value) params.set('paperId', examPaperId.value)
    if (className.value) params.set('className', className.value)
    if (keyword.value) params.set('keyword', keyword.value)
    // 勾选了考生时只导出所选考生（其余筛选条件仍叠加）
    if (selected.value.length) {
      for (const r of selected.value) params.append('studentIds', r.id)
    }
    const resp = await fetch(`/api/student/export/wrong-docx?${params.toString()}`)
    if (!resp.ok) {
      const msg = await resp.json().catch(() => null)
      ElMessage.error(msg?.message || '没有可导出的错题，请先完成阅卷')
      return
    }
    const blob = await resp.blob()
    const a = document.createElement('a')
    a.href = URL.createObjectURL(blob)
    a.download = '错题重测卷（按考生分组）.docx'
    a.click()
  } finally { exportingWrong.value = false }
}

onMounted(async () => {
  // 试卷被删除后，清理对应的失效参加记录
  try {
    const n = await http.post('/student/cleanup-missing-papers')
    if (n) ElMessage.success(`已自动清理 ${n} 条失效试卷记录`)
  } catch (e) { /* 清理失败不影响列表加载 */ }
  load()
  // 场次下拉选项：只列已生成答题卡的试卷（与扫描阅卷/阅卷统计一致）
  Promise.all([
    http.get('/paper/list').catch(() => []),
    http.get('/answer-sheet/list?size=1000').catch(() => ({ records: [] })),
  ]).then(([all, sheets]) => {
    const ids = new Set((sheets?.records || []).map(s => String(s.paperId)))
    paperOptions.value = (all || []).filter(p => ids.has(String(p.id)))
  })
})
</script>

<style scoped>
.toolbar { display: flex; gap: 10px; align-items: center; margin-bottom: 14px; flex-wrap: wrap; }
.exam-tag { cursor: pointer; margin-right: 6px; }
.wrong-line { line-height: 1.8; }
.wrong-group { margin-bottom: 2px; }
.wrong-sec { color: #606266; font-size: 12px; font-weight: 600; margin-right: 4px; }
.wrong-q { margin-right: 8px; font-weight: 600; }
.score-line { line-height: 1.8; }
.score-full, .score-total { color: #909399; font-size: 12px; }
.score-total { border-top: 1px dashed #eee; margin-top: 2px; }
.wrong-count { color: #909399; font-size: 12px; margin-left: 2px; }
</style>
