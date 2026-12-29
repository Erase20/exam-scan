<template>
  <div>
    <h2 class="page-title">题型管理</h2>
    <div class="page-card">
      <div style="color:#606266;font-size:13px;line-height:1.9">
        内置题型为系统固定定义，不可修改或删除；新增的自定义题型排在内置题型之后，
        可在「题库编辑」「智能组卷」以及「试卷大题题型修改」中选择，不会影响任何已有题型。
        删除自定义题型前需先将该题型下的题目/试卷题目改换为其他题型。
      </div>
    </div>

    <div class="page-card" style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
      <b>新增自定义题型</b>
      <el-input v-model="newName" placeholder="输入题型名称，如 连线题 / 口语题" maxlength="30"
                show-word-limit style="width:280px" @keyup.enter="create" />
      <el-button type="primary" :loading="adding" @click="create">＋ 新增题型</el-button>
    </div>

    <div class="page-card">
      <el-table :data="list" v-loading="loading" size="small" border>
        <el-table-column prop="displayOrder" label="顺序" width="70" align="center" />
        <el-table-column prop="code" label="题型编码" width="150" />
        <el-table-column prop="label" label="题型名称" width="180" />
        <el-table-column label="类型" width="100" align="center">
          <template #default="{ row }">
            <el-tag :type="row.builtin ? 'info' : 'success'" size="small">
              {{ row.builtin ? '内置' : '自定义' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作">
          <template #default="{ row }">
            <template v-if="!row.builtin">
              <el-button size="small" text type="primary" @click="rename(row)">重命名</el-button>
              <el-popconfirm :title="`删除题型「${row.label}」？`" @confirm="remove(row)">
                <template #reference>
                  <el-button size="small" text type="danger">删除</el-button>
                </template>
              </el-popconfirm>
            </template>
            <span v-else style="color:#c0c4cc;font-size:12px">系统固定</span>
          </template>
        </el-table-column>
      </el-table>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http, { loadQuestionTypes } from '../api'

const list = ref([])
const loading = ref(false)
const adding = ref(false)
const newName = ref('')

async function load() {
  loading.value = true
  try {
    list.value = await http.get('/question-types/list')
    await loadQuestionTypes()
  } finally { loading.value = false }
}

async function create() {
  const name = newName.value.trim()
  if (!name) { ElMessage.warning('请输入题型名称'); return }
  adding.value = true
  try {
    await http.post('/question-types/add', { name })
    newName.value = ''
    ElMessage.success(`已新增题型「${name}」`)
    await load()
  } finally { adding.value = false }
}

async function rename(row) {
  try {
    const { value } = await ElMessageBox.prompt('请输入新的题型名称', '重命名题型', {
      inputValue: row.label,
      inputPlaceholder: '题型名称',
      confirmButtonText: '保存', cancelButtonText: '取消',
      inputValidator: v => (v && v.trim() && v.trim().length <= 30) ? true : '名称不能为空且不超过 30 字',
    })
    await http.put(`/question-types/${row.id}`, { name: value.trim() })
    ElMessage.success('题型已重命名')
    await load()
  } catch (e) { /* 取消或接口错误由拦截器提示 */ }
}

async function remove(row) {
  try {
    await http.delete(`/question-types/${row.id}`)
    ElMessage.success(`已删除题型「${row.label}」`)
    await load()
  } catch (e) { /* 错误提示由拦截器统一弹出 */ }
}

onMounted(load)
</script>
