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
        <el-button type="primary" @click="load">查询</el-button>
        <el-button type="danger" plain :loading="cleaning" @click="cleanMissingPapers">清理失效试卷</el-button>
        <el-upload :show-file-list="false" :auto-upload="false" accept=".xlsx,.xls"
                   :on-change="onFileChange">
          <el-button type="success">导入名单 (Excel)</el-button>
        </el-upload>
        <el-button plain @click="downloadTemplate">下载导入模板</el-button>
        <el-button type="warning" plain @click="exportGrades" :loading="exporting">导出成绩汇总表</el-button>
        <el-button @click="openEdit(null)">新增考生</el-button>
        <el-button type="danger" plain :disabled="!selected.length" :loading="batchDeleting" @click="batchDel">
          批量删除{{ selected.length ? `（已选 ${selected.length} 人）` : '' }}
        </el-button>
      </div>

      <el-table :data="rows" v-loading="loading" size="small" stripe @selection-change="s => (selected = s)">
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
        <el-table-column label="错题号" min-width="170">
          <template #default="{ row }">
            <template v-if="row.exams?.length">
              <div v-for="e in row.exams" :key="e.gradeId" class="wrong-line">
                <template v-if="e.wrongQnos?.length">
                  <el-link v-for="q in e.wrongQnos" :key="`${q.gradeId}-${q.qno}-${q.questionId}`"
                           type="danger" :underline="false" class="wrong-q"
                           @click="openWrongPreview(row, q)">第{{ q.qno }}题</el-link>
                </template>
                <span v-else style="color:#67C23A">全对</span>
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

    <!-- 错题题目预览：点击考生管理中的错题号直接打开，并可在该考生所有错题间前后导航 -->
    <el-dialog v-model="previewVisible" width="72%" top="5vh"
               :title="`错题预览：${previewStudent} · 第 ${curWrong?.qno || ''} 题`">
      <div class="wrong-nav">
        <el-button size="small" :disabled="previewIdx <= 0" @click="stepPreview(-1)">← 上一题</el-button>
        <span class="wrong-nav-info">
          {{ previewIdx + 1 }} / {{ previewList.length }} · {{ curWrong?.paperTitle || '' }}
        </span>
        <el-button size="small" :disabled="previewIdx >= previewList.length - 1" @click="stepPreview(1)">
          下一题 →
        </el-button>
      </div>
      <div v-loading="previewLoading" class="question-preview">
        <template v-if="previewQuestion">
          <div class="preview-meta">
            <el-tag size="small">{{ typeLabel(previewQuestion.qType) }}</el-tag>
            <span v-if="previewQuestion.score">满分 {{ previewQuestion.score }} 分</span>
            <span v-if="previewQuestion.difficulty">难度 {{ previewQuestion.difficulty }}</span>
            <span v-if="previewQuestion.knowledge">知识点 {{ previewQuestion.knowledge }}</span>
          </div>
          <div class="preview-stem" v-html="previewQuestion.stem || '（无题干）'"></div>
          <div v-if="previewImages.length" class="preview-images">
            <el-image v-for="(src, i) in previewImages" :key="i" :src="src" fit="contain"
                      class="preview-image" :preview-src-list="previewImages" preview-teleported />
          </div>
          <div v-for="opt in previewOptions" :key="opt.key" class="preview-option">
            <b>{{ opt.key }}.</b> <span v-html="opt.content"></span>
          </div>
          <div class="preview-answer">
            <b>标准答案：</b>{{ previewQuestion.answer || '—' }}
          </div>
          <div v-if="previewQuestion.analysis" class="preview-analysis">
            <b>解析：</b><span v-html="previewQuestion.analysis"></span>
          </div>
        </template>
        <el-empty v-else-if="!previewLoading" description="题目不存在或已被删除" />
      </div>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import http, { Q_TYPE_LABELS } from '../api'

const router = useRouter()
const typeLabel = t => Q_TYPE_LABELS[t] || t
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
const editVisible = ref(false); const saving = ref(false); const exporting = ref(false)
const selected = ref([]); const batchDeleting = ref(false); const cleaning = ref(false)
const previewVisible = ref(false); const previewLoading = ref(false)
const previewList = ref([]); const previewIdx = ref(0)
const previewQuestion = ref(null); const previewStudent = ref('')
const curWrong = computed(() => previewList.value[previewIdx.value] || null)
const previewOptions = computed(() => parseOptions(previewQuestion.value?.options))
const previewImages = computed(() => String(previewQuestion.value?.imagePath || '')
  .split(',').map(s => s.trim()).filter(Boolean)
  .map(p => p.startsWith('/files/') ? p : '/files/' + p.replace(/^\/+/, '')))
function parseOptions(s) {
  if (!s) return []
  try {
    const v = JSON.parse(s)
    if (Array.isArray(v)) {
      return v.map((o, i) => ({
        key: o?.key || String.fromCharCode(65 + i),
        content: o?.content ?? o?.text ?? '',
      }))
    }
    if (v && typeof v === 'object') {
      return Object.entries(v).map(([k, c]) => ({ key: k, content: String(c) }))
    }
  } catch (e) { /* 非 JSON 时按行解析 */ }
  return String(s).split(/\n/).map((line, i) => ({
    key: String.fromCharCode(65 + i), content: line.trim(),
  })).filter(o => o.content)
}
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
function openWrongPreview(row, q) {
  const list = (row.exams || []).flatMap(e =>
    (e.wrongQnos || []).map(x => ({ ...x, paperTitle: e.paperTitle })))
  const idx = list.findIndex(x => x.gradeId === q.gradeId && String(x.qno) === String(q.qno))
  previewList.value = list
  previewIdx.value = idx >= 0 ? idx : 0
  previewStudent.value = `${row.name || ''}（${row.studentNo || ''}）`
  previewVisible.value = true
  loadPreviewQuestion()
}

async function loadPreviewQuestion() {
  const cur = curWrong.value
  if (!cur?.questionId) {
    previewQuestion.value = null
    return
  }
  previewLoading.value = true
  try {
    previewQuestion.value = await http.get(`/question/${cur.questionId}`)
  } catch (e) {
    previewQuestion.value = null
  } finally {
    previewLoading.value = false
  }
}

function stepPreview(d) {
  const n = previewIdx.value + d
  if (n < 0 || n >= previewList.value.length) return
  previewIdx.value = n
  loadPreviewQuestion()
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

onMounted(async () => {
  // 试卷被删除后，清理对应的失效参加记录
  try {
    const n = await http.post('/student/cleanup-missing-papers')
    if (n) ElMessage.success(`已自动清理 ${n} 条失效试卷记录`)
  } catch (e) { /* 清理失败不影响列表加载 */ }
  load()
  // 场次下拉选项：全部试卷（考试场次）
  http.get('/paper/list').then(l => paperOptions.value = l || []).catch(() => {})
})
</script>

<style scoped>
.toolbar { display: flex; gap: 10px; align-items: center; margin-bottom: 14px; flex-wrap: wrap; }
.exam-tag { cursor: pointer; margin-right: 6px; }
.wrong-line { line-height: 1.8; }
.wrong-q { margin-right: 8px; font-weight: 600; }
.wrong-nav { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px; }
.wrong-nav-info { color: #606266; font-size: 13px; }
.question-preview { max-height: 66vh; overflow: auto; padding: 4px 8px; }
.preview-meta { display: flex; gap: 12px; align-items: center; color: #909399; font-size: 12px; margin-bottom: 10px; }
.preview-stem { font-size: 15px; line-height: 1.8; padding: 10px 12px; background: #f5f7fa; border-radius: 4px; margin-bottom: 10px; }
.preview-images { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 10px; }
.preview-image { width: 180px; max-width: 100%; max-height: 180px; border: 1px solid #ebeef5; border-radius: 4px; background: #fff; }
.preview-option { padding: 5px 12px; line-height: 1.7; }
.preview-answer { margin-top: 12px; padding: 8px 12px; background: #f0f9eb; border-radius: 4px; color: #67c23a; }
.preview-analysis { margin-top: 10px; line-height: 1.8; color: #606266; }
</style>
