<template>
  <div>
    <h2 class="page-title">题库搜题</h2>
    <div class="page-card">
      <el-form inline>
        <el-form-item label="关键词">
          <el-input v-model="q.keyword" placeholder="输入题干关键词，多个用空格分隔" style="width:260px" clearable @keyup.enter="load" />
        </el-form-item>
        <el-form-item label="题型">
          <el-select v-model="q.qType" style="width:130px" clearable>
            <el-option v-for="(l, k) in Q_TYPE_LABELS" :key="k" :label="l" :value="k" />
          </el-select>
        </el-form-item>
        <el-form-item label="学科">
          <el-select v-model="q.subject" style="width:110px" clearable>
            <el-option v-for="s in ['数学','语文','英语','物理','化学','科学']" :key="s" :label="s" :value="s" />
          </el-select>
        </el-form-item>
        <el-form-item label="年级">
          <el-select v-model="q.grade" style="width:110px" clearable filterable allow-create
                     default-first-option placeholder="全部">
            <el-option v-for="g in GRADE_OPTS" :key="g" :label="g" :value="g" />
          </el-select>
        </el-form-item>
        <el-form-item label="难度">
          <el-select v-model="q.difficulty" style="width:100px" clearable placeholder="全部">
            <el-option v-for="n in 5" :key="n" :label="n + ' ★'" :value="n" />
          </el-select>
        </el-form-item>
        <el-form-item label="课号">
          <el-select v-model="q.courseNo" multiple clearable collapse-tags collapse-tags-tooltip
                     placeholder="可单选/多选" style="width:200px">
            <el-option v-for="n in courseNoOpts" :key="n" :label="n" :value="n" />
          </el-select>
          <el-checkbox v-model="q.courseNoEmpty" style="margin-left:8px">仅看未设置</el-checkbox>
        </el-form-item>
        <el-form-item label="入库日期">
          <el-date-picker v-model="dateRange" type="daterange" value-format="YYYY-MM-DD"
                          start-placeholder="开始日期" end-placeholder="结束日期"
                          style="width:240px" clearable @change="onDateChange" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="load">搜索</el-button>
          <el-button type="success" @click="startCreate">+ 手动新增题目</el-button>
          <el-button @click="simText = !simText">相似题搜题</el-button>
          <el-button type="warning" plain @click="openDedup">查找重复题</el-button>
          <el-popconfirm
            :title="`确认删除选中的 ${selection.length} 道题？删除后将从题库移除`"
            width="240"
            @confirm="delBatch"
          >
            <template #reference>
              <el-button type="danger" :disabled="!selection.length" :loading="delLoading">
                批量删除{{ selection.length ? `（${selection.length}）` : '' }}
              </el-button>
            </template>
          </el-popconfirm>
          <el-button type="primary" :disabled="!selection.length" @click="openAddToPaper">
            加入试卷{{ selection.length ? `（${selection.length}）` : '' }}
          </el-button>
          <el-button type="warning" plain :disabled="!selection.length" @click="openBatchCourseNo">
            批量设置课号{{ selection.length ? `（${selection.length}）` : '' }}
          </el-button>
          <el-button type="primary" plain :disabled="selection.length < 2" @click="mergeVisible = true">
            合并选中{{ selection.length ? `（${selection.length}）` : '' }}
          </el-button>
          <el-button @click="exportBank(true)" :loading="expLoading">导出选中</el-button>
          <el-button type="primary" plain @click="exportBank(false)" :loading="expLoading">导出全部</el-button>
          <el-button type="danger" plain @click="openClear">清空题库</el-button>
        </el-form-item>
      </el-form>
      <el-input v-if="simText" v-model="simInput" type="textarea" :rows="2"
                placeholder="粘贴一段题目文本，系统按语义相似度找出最接近的题目" style="margin-bottom:12px" />
      <el-button v-if="simText" type="success" @click="doSim" :loading="simLoading">按文本搜相似题</el-button>
    </div>

    <div class="page-card" v-if="simResults.length">
      <h3 style="margin-top:0">相似题结果</h3>
      <el-table :data="simResults" size="small">
        <el-table-column label="相似度" width="90">
          <template #default="{ row }"><el-tag type="success" size="small">{{ row.similarity }}%</el-tag></template>
        </el-table-column>
        <el-table-column label="题型" width="90">
          <template #default="{ row }">{{ typeLabel(row.question.qType) }}</template>
        </el-table-column>
        <el-table-column label="题干" show-overflow-tooltip>
          <template #default="{ row }">{{ row.question.stem }}</template>
        </el-table-column>
      </el-table>
    </div>

    <div class="page-card">
      <el-table :data="rows" v-loading="loading" size="small" @row-click="openDetail"
                @selection-change="s => (selection = s)" @sort-change="onSortChange"
                :default-sort="{ prop: '', order: null }">
        <el-table-column type="selection" width="42" />
        <el-table-column prop="id" label="ID" width="60" />
        <el-table-column prop="qType" label="题型" width="100" sortable="custom">
          <template #default="{ row }"><el-tag size="small">{{ typeLabel(row.qType) }}</el-tag></template>
        </el-table-column>
        <el-table-column prop="stem" label="题干" show-overflow-tooltip />
        <el-table-column label="配图" width="70" align="center">
          <template #default="{ row }">
            <el-image v-if="row.hasImage === 1 && row.imagePath"
                      :src="imgList(row.imagePath)[0]" :preview-src-list="imgList(row.imagePath)"
                      preview-teleported fit="cover"
                      style="width:40px;height:40px;border-radius:4px;border:1px solid #eee" />
            <span v-else style="color:#c0c4cc">—</span>
          </template>
        </el-table-column>
        <el-table-column label="来源" width="80">
          <template #default="{ row }">
            <el-tag size="small" :type="row.source === 'MANUAL' ? 'warning' : 'info'" effect="plain">
              {{ row.source === 'MANUAL' ? '手动' : (row.source === 'IMPORT' ? '导入' : '扫描') }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="subject" label="学科" width="80" sortable="custom" />
        <el-table-column prop="grade" label="年级" width="90" sortable="custom" />
        <el-table-column prop="courseNo" label="课号" width="130" sortable="custom">
          <template #default="{ row }">
            <el-input v-model="row.courseNo" size="small" placeholder="课号"
                      @click.stop @change="saveCourseNo(row)"
                      @keyup.enter="onCourseNoEnter(row, $event)" />
          </template>
        </el-table-column>
        <el-table-column label="难度" width="90">
          <template #default="{ row }"><el-rate :model-value="row.difficulty" disabled size="small" /></template>
        </el-table-column>
        <el-table-column prop="score" label="分值" width="70" />
        <el-table-column prop="knowledge" label="知识点" width="160" show-overflow-tooltip sortable="custom" />
        <el-table-column prop="createTime" label="入库时间" width="145" sortable="custom">
          <template #default="{ row }">{{ fmtTime(row.createTime) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="460">
          <template #default="{ row }">
            <el-button size="small" type="warning" @click.stop="startEdit(row)">编辑</el-button>
            <el-button size="small" @click.stop="openDetail(row)">详情</el-button>
            <el-button size="small" type="warning" plain @click.stop="openSplit(row)">拆分</el-button>
            <el-button size="small" type="primary" @click.stop="findSim(row)">相似题</el-button>
            <el-button size="small" plain @click.stop="copyQuestionLink(row)">复制链接</el-button>
            <el-button size="small" type="success" plain @click.stop="openQuestionLink(row)">独立打开</el-button>
            <el-popconfirm title="确认删除该题？删除后将从题库移除" @confirm="del(row.id)">
              <template #reference><el-button size="small" type="danger">删除</el-button></template>
            </el-popconfirm>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination style="margin-top:12px" layout="total, prev, pager, next" :total="total"
                     :page-size="q.size" v-model:current-page="q.page" @current-change="load" />
    </div>

    <!-- 清空题库确认 -->
    <el-dialog v-model="clearDlg" title="清空题库" width="460px" :close-on-click-modal="false" append-to-body>
      <div v-if="clearInfo">
        <el-alert type="warning" :closable="false" show-icon style="margin-bottom:12px"
                  title="清空后将物理删除题目记录，无法恢复，请谨慎操作。" />
        <el-descriptions :column="1" border size="small">
          <el-descriptions-item label="题库总数">{{ clearInfo.total }} 道</el-descriptions-item>
          <el-descriptions-item label="扫描识别入库">{{ clearInfo.scanCount }} 道</el-descriptions-item>
          <el-descriptions-item label="手动/导入">{{ clearInfo.otherCount }} 道</el-descriptions-item>
          <el-descriptions-item label="试卷引用条目">{{ clearInfo.paperItemCount }} 条</el-descriptions-item>
        </el-descriptions>
        <div style="margin:12px 0 6px">清空范围</div>
        <el-radio-group v-model="clearScope">
          <el-radio value="all">全部题目（{{ clearInfo.total }} 道）</el-radio>
          <el-radio value="scan">仅扫描识别入库（{{ clearInfo.scanCount }} 道）</el-radio>
        </el-radio-group>
        <div style="margin:12px 0 6px">请输入 <b>CLEAR</b> 以确认操作</div>
        <el-input v-model="clearWord" placeholder="输入 CLEAR" />
        <el-checkbox v-model="clearAware" style="margin-top:10px">
          我已知悉：题目记录将被永久删除，试卷中对该题的引用会一并移除
        </el-checkbox>
      </div>
      <template #footer>
        <el-button @click="clearDlg = false">取消</el-button>
        <el-button type="danger" :loading="clearLoading" :disabled="!canClear" @click="doClear">
          {{ canClear ? '确认清空' : '请输入 CLEAR 并勾选确认' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 题库去重 -->
    <el-dialog v-model="dedupDlg" title="查找并去除重复题" width="860px" :close-on-click-modal="false" append-to-body>
      <div v-loading="dedupLoading">
        <el-alert type="info" :closable="false" show-icon style="margin-bottom:10px"
                  title="按题干与选项内容判重（忽略标点、空白与选项顺序）；保留被试卷引用最多的题，重复题的试卷引用自动改指向保留题。" />
        <template v-if="dedupInfo">
          <div style="margin-bottom:10px;font-size:14px">
            共 {{ dedupInfo.totalQuestions }} 道题，发现 <b style="color:#E6A23C">{{ dedupInfo.groupCount }}</b> 组重复，
            可去除 <b style="color:#F56C6C">{{ dedupInfo.dupCount }}</b> 道重复题。
          </div>
          <div v-if="!dedupInfo.groupCount" style="text-align:center;padding:30px;color:#67C23A">
            未发现重复题，题库很干净。
          </div>
          <div v-else style="max-height:52vh;overflow:auto">
            <div v-for="(g, gi) in dedupInfo.groups" :key="g.fingerprint" class="dedup-group">
              <div style="display:flex;align-items:center;gap:8px;margin-bottom:6px">
                <el-checkbox v-model="dedupSelected[gi]" style="margin-right:0">处理</el-checkbox>
                <b>第 {{ gi + 1 }} 组（{{ g.count }} 道）</b>
                <span style="color:#909399;font-size:12px">保留 ID {{ g.keepId }}</span>
              </div>
              <div v-for="x in g.questions" :key="x.id" class="dedup-row"
                   :style="x.keep ? 'background:#f0f9eb' : ''">
                <el-tag :type="x.keep ? 'success' : 'danger'" size="small" style="margin-right:8px">
                  {{ x.keep ? '保留' : '删除' }}
                </el-tag>
                <span style="flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap" :title="x.stem">
                  #{{ x.id }} {{ x.stem }}
                </span>
                <el-tag size="small" type="info" style="margin-left:6px">答案 {{ x.answer || '—' }}</el-tag>
                <el-tag size="small" type="warning" style="margin-left:6px">引用 {{ x.refs }}</el-tag>
              </div>
            </div>
          </div>
        </template>
      </div>
      <template #footer>
        <el-button @click="dedupDlg = false">取消</el-button>
        <el-button @click="openDedup" :loading="dedupLoading">重新扫描</el-button>
        <el-button type="danger" :loading="dedupDeleting" :disabled="!dedupInfo || !dedupInfo.groupCount || !dedupSelected.some(Boolean)"
                   @click="doDedup">
          去除选中的重复题
        </el-button>
      </template>
    </el-dialog>

    <!-- 批量加入试卷 -->
    <el-dialog v-model="addToPaperDlg" title="将选中题目加入试卷" width="480px" :close-on-click-modal="false" append-to-body>
      <el-alert type="info" :closable="false" style="margin-bottom:14px"
                :title="`已选中 ${selection.length} 道题，已存在于目标试卷中的题目会自动跳过`" />
      <el-radio-group v-model="addTarget" style="margin-bottom:14px">
        <el-radio value="exist">加入已有试卷</el-radio>
        <el-radio value="new">新建试卷</el-radio>
      </el-radio-group>
      <template v-if="addTarget === 'exist'">
        <el-select v-model="addPaperId" filterable placeholder="选择目标试卷" style="width:100%">
          <el-option v-for="p in paperList" :key="p.id" :value="p.id"
                     :label="`${p.title}（${p.grade || '未设年级'}${p.subject ? '·' + p.subject : ''}，${p.questionCount ?? 0} 题）`" />
        </el-select>
      </template>
      <template v-else>
        <el-form label-width="80px" size="default">
          <el-form-item label="试卷标题" required>
            <el-input v-model="newPaper.title" placeholder="如：六年级期中测试" />
          </el-form-item>
          <el-form-item label="学科">
            <el-select v-model="newPaper.subject" clearable style="width:100%">
              <el-option v-for="s in ['数学','语文','英语','物理','化学','科学']" :key="s" :label="s" :value="s" />
            </el-select>
          </el-form-item>
          <el-form-item label="年级">
            <el-select v-model="newPaper.grade" clearable filterable allow-create style="width:100%">
              <el-option v-for="g in GRADE_OPTS" :key="g" :label="g" :value="g" />
            </el-select>
          </el-form-item>
          <el-form-item label="时长(分)">
            <el-input-number v-model="newPaper.duration" :min="10" :max="300" style="width:100%" />
          </el-form-item>
        </el-form>
      </template>
      <template #footer>
        <el-button @click="addToPaperDlg = false">取消</el-button>
        <el-button type="primary" :loading="addLoading" :disabled="addTarget === 'exist' ? !addPaperId : !newPaper.title.trim()"
                   @click="doAddToPaper">确认加入</el-button>
      </template>
    </el-dialog>

    <!-- 批量设置课号 -->
    <el-dialog v-model="courseNoDlg" title="批量设置课号" width="440px" :close-on-click-modal="false" append-to-body>
      <div style="margin-bottom:10px;font-size:13px;color:#606266">
        将为已选的 <b style="color:#409EFF">{{ selection.length }}</b> 道题统一设置课号；留空则批量清空课号。
      </div>
      <el-input v-model="batchCourseNo" maxlength="64" placeholder="例如 K03 / 第3课 / 3" clearable />
      <template #footer>
        <el-button @click="courseNoDlg = false">取消</el-button>
        <el-button type="primary" :loading="batchCourseLoading" @click="doBatchCourseNo">确认设置</el-button>
      </template>
    </el-dialog>

    <!-- 合并选中试题：保留第一道，其余内容并入并重定向试卷引用 -->
    <el-dialog v-model="mergeVisible" title="合并选中试题" width="760px" :close-on-click-modal="false" append-to-body>
      <el-alert type="warning" :closable="false" show-icon
                title="将把所选题目合并为一道题：保留第一道，题干/选项/答案/解析/配图合并，分值相加；其余题目从题库移除，其试卷引用自动指向保留题。" />
      <el-table :data="selection" size="small" style="margin-top:10px" max-height="360px">
        <el-table-column type="index" label="顺序" width="60" />
        <el-table-column prop="qNo" label="题号" width="90" />
        <el-table-column label="题干" min-width="320" show-overflow-tooltip>
          <template #default="{ row }">{{ row.stem }}</template>
        </el-table-column>
        <el-table-column prop="qType" label="题型" width="90">
          <template #default="{ row }">{{ typeLabel(row.qType) }}</template>
        </el-table-column>
        <el-table-column prop="score" label="分值" width="70" />
        <el-table-column prop="courseNo" label="课号" width="90" />
      </el-table>
      <template #footer>
        <el-button @click="mergeVisible = false">取消</el-button>
        <el-button type="primary" :loading="mergeLoading" @click="doMerge">确认合并</el-button>
      </template>
    </el-dialog>

    <!-- 拆分试题：用空行或 --- 分段，每段生成一道题 -->
    <el-dialog v-model="splitVisible" :title="`拆分试题 #${splitRow?.id || ''}`" width="720px" :close-on-click-modal="false" append-to-body>
      <el-alert type="info" :closable="false" show-icon
                title="用空行或单独一行 --- 分隔各小题；答案按行顺序对应，第一段保留原题与试卷引用。" />
      <div style="margin-top:10px;font-size:13px;color:#606266">题干 / 选项</div>
      <el-input v-model="splitText" type="textarea" :rows="12" placeholder="每段一道题，用空行或 --- 分隔" />
      <div style="margin-top:10px;font-size:13px;color:#606266">答案（每行一道，可留空）</div>
      <el-input v-model="splitAnswers" type="textarea" :rows="3" placeholder="每行对应一段的答案" />
      <template #footer>
        <el-button @click="splitVisible = false">取消</el-button>
        <el-button type="primary" :loading="splitLoading" @click="doSplit">确认拆分</el-button>
      </template>
    </el-dialog>

    <el-drawer v-model="drawer" :title="editMode ? (isCreate ? '手动新增题目' : '编辑题目') : '题目详情'" size="520px" :close-on-click-modal="false">
      <template v-if="cur">
        <!-- 编辑模式 -->
        <el-form v-if="editMode" label-position="top" size="small">
          <el-form-item label="题干">
            <el-input v-model="form.stem" type="textarea" :rows="5" />
          </el-form-item>
          <el-form-item label="选项">
            <div v-for="(o, i) in optRows" :key="i" style="display:flex;gap:6px;margin-bottom:6px;width:100%">
              <el-input v-model="o.key" style="width:60px" />
              <el-input v-model="o.content" placeholder="选项内容" />
              <el-button type="danger" plain @click="removeOpt(i)">删除</el-button>
            </div>
            <el-button size="small" @click="addOpt">+ 添加选项</el-button>
          </el-form-item>
          <el-row :gutter="10">
            <el-col :span="12">
              <el-form-item label="题型">
                <el-select v-model="form.qType" style="width:100%">
                  <el-option v-for="(l, k) in Q_TYPE_LABELS" :key="k" :label="l" :value="k" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="题号">
                <el-input v-model="form.qNo" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="学科">
                <el-select v-model="form.subject" allow-create filterable style="width:100%">
                  <el-option v-for="s in subjectOpts" :key="s" :label="s" :value="s" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="年级">
                <el-select v-model="form.grade" clearable filterable allow-create
                           default-first-option placeholder="选择或输入年级">
                  <el-option v-for="g in GRADE_OPTS" :key="g" :label="g" :value="g" />
                </el-select>
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="课号">
                <el-input v-model="form.courseNo" placeholder="如 K03 / 第3课 / 3" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="难度">
                <el-rate v-model="form.difficulty" />
              </el-form-item>
            </el-col>
            <el-col :span="12">
              <el-form-item label="分值">
                <el-input-number v-model="form.score" :min="0.5" :step="0.5" />
              </el-form-item>
            </el-col>
          </el-row>
          <el-form-item :label="form.qType === 'CHOICE' ? '选择答案' : '答案'">
            <!-- 选择题：按选项点选答案 -->
            <el-radio-group v-if="form.qType === 'CHOICE'" v-model="form.answer" size="small">
              <el-radio-button v-for="k in choiceKeys" :key="k" :value="k">{{ k }}</el-radio-button>
              <el-radio-button value="">空</el-radio-button>
            </el-radio-group>
            <el-radio-group v-else-if="form.qType === 'JUDGE'" v-model="form.answer" size="small">
              <el-radio-button value="√">√ 对</el-radio-button>
              <el-radio-button value="×">× 错</el-radio-button>
              <el-radio-button value="">空</el-radio-button>
            </el-radio-group>
            <el-input v-else v-model="form.answer" type="textarea" :rows="2" />
          </el-form-item>
          <el-form-item label="解析">
            <el-input v-model="form.analysis" type="textarea" :rows="3" />
          </el-form-item>
          <el-form-item label="知识点">
            <el-input v-model="form.knowledge" />
          </el-form-item>
          <el-form-item label="配图">
            <div v-if="images.length" class="img-list">
              <div v-for="(u, i) in images" :key="u + i" class="img-item">
                <el-image :src="u" :preview-src-list="images" :initial-index="i" preview-teleported
                          fit="cover" style="width:88px;height:88px;border-radius:4px;border:1px solid #eee" />
                <el-button type="danger" text size="small" @click="removeImage(i)">移除</el-button>
              </div>
            </div>
            <el-upload drag multiple :show-file-list="false" :http-request="uploadImage"
                       accept="image/png,image/jpeg,image/gif,image/bmp" class="image-dropzone">
              <div>将图片拖到此处，或点击上传（可多选）</div>
            </el-upload>
            <div class="hint">配图会随题干显示并插入导出的 Word；移除后保存会一并删除图片资源（仍被其他题目引用时保留）。</div>
          </el-form-item>
        </el-form>

        <!-- 详情模式 -->
        <template v-else>
          <el-descriptions :column="1" border size="small">
            <el-descriptions-item label="题号">{{ cur.qNo }}</el-descriptions-item>
            <el-descriptions-item label="题型">{{ typeLabel(cur.qType) }}</el-descriptions-item>
            <el-descriptions-item label="题干"><div class="preserve-space">{{ trimStem(cur.stem) }}</div></el-descriptions-item>
            <el-descriptions-item v-if="cur.hasImage === 1 && imgList(cur.imagePath).length" label="配图">
              <div style="display:flex;flex-wrap:wrap;gap:8px">
                <el-image v-for="(u, i) in imgList(cur.imagePath)" :key="i" :src="u"
                          :preview-src-list="imgList(cur.imagePath)" :initial-index="i" preview-teleported
                          fit="contain"
                          style="max-width:180px;max-height:180px;border:1px solid #eee;border-radius:4px" />
              </div>
            </el-descriptions-item>
            <el-descriptions-item v-if="optList.length" label="选项">
              <div v-for="o in optList" :key="o.key" class="preserve-space">{{ o.key }}. {{ o.content }}</div>
            </el-descriptions-item>
            <el-descriptions-item label="答案"><div class="preserve-space">{{ cur.answer || '（暂无）' }}</div></el-descriptions-item>
            <el-descriptions-item label="解析"><div class="preserve-space">{{ cur.analysis || '（暂无）' }}</div></el-descriptions-item>
            <el-descriptions-item label="知识点">{{ cur.knowledge || '（暂无）' }}</el-descriptions-item>
            <el-descriptions-item label="课号">{{ cur.courseNo || '（未设置）' }}</el-descriptions-item>
            <el-descriptions-item label="入库时间">{{ fmtTime(cur.createTime) }}</el-descriptions-item>
            <el-descriptions-item v-if="cur.updateTime && cur.updateTime !== cur.createTime" label="更新时间">{{ fmtTime(cur.updateTime) }}</el-descriptions-item>
          </el-descriptions>
          <div v-if="simOfCur.length" style="margin-top:16px">
            <h4>相似题推荐</h4>
            <div v-for="s in simOfCur" :key="s.question.id" class="sim-item">
              <el-tag size="small" type="success">{{ s.similarity }}%</el-tag>
              {{ s.question.stem.slice(0, 60) }}
            </div>
          </div>
        </template>
      </template>
      <template #footer>
        <template v-if="editMode">
          <el-button :disabled="isCreate || navIdx < 0" @click="goPrev">上一题</el-button>
          <el-button :disabled="isCreate || navIdx < 0" @click="goNext">下一题</el-button>
          <span v-if="!isCreate && navIdx >= 0" class="nav-pos">
            第 {{ (q.page - 1) * q.size + navIdx + 1 }} / {{ total }} 题
          </span>
          <el-button @click="cancelEdit">{{ isCreate ? '取消' : '取消编辑' }}</el-button>
          <el-button type="primary" :loading="saving" @click="saveEdit">{{ isCreate ? '新增入库' : '保存' }}</el-button>
        </template>
        <template v-else>
          <el-button @click="goPrev">上一题</el-button>
          <el-button @click="goNext">下一题</el-button>
          <span v-if="navIdx >= 0" class="nav-pos">
            第 {{ (q.page - 1) * q.size + navIdx + 1 }} / {{ total }} 题
          </span>
          <el-button type="warning" @click="switchEdit">转为编辑</el-button>
        </template>
      </template>
    </el-drawer>
  </div>
</template>

<script setup>
import { ref, reactive, computed, watch, onMounted, nextTick } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import http, { Q_TYPE_LABELS } from '../api'

const GRADE_OPTS = ['一年级','二年级','三年级','四年级','五年级','六年级','七年级','八年级','九年级','高一','高二','高三']
const q = reactive({ page: 1, size: 10, keyword: '', qType: '', subject: '', grade: '', difficulty: null, sortBy: '', sortOrder: '', courseNo: [], courseNoEmpty: false, startDate: '', endDate: '' })
const dateRange = ref([])
function onDateChange(v) {
  q.startDate = Array.isArray(v) && v[0] ? v[0] : ''
  q.endDate = Array.isArray(v) && v[1] ? v[1] : ''
  q.page = 1
  load()
}
const rows = ref([]); const total = ref(0); const loading = ref(false)
const drawer = ref(false); const cur = ref(null); const simOfCur = ref([])
// 打开抽屉时固定一份导航顺序：保存后即使题目因筛选/排序变化离开当前页，也能继续上一题/下一题
const navIds = ref([])
const simText = ref(false); const simInput = ref(''); const simResults = ref([]); const simLoading = ref(false)
const typeLabel = t => Q_TYPE_LABELS[t] || t
const fmtTime = t => (t || '').slice(0, 16)
const trimStem = s => (s || '').trim()
const imgList = p => (p || '').split(',').map(s => s.trim()).filter(Boolean)
const courseNoOpts = ref([])
async function loadCourseNos() {
  courseNoOpts.value = await http.get('/question/course-nos').catch(() => [])
}
const optList = computed(() => {
  try { return JSON.parse(cur.value?.options || '[]') } catch (e) { return [] }
})

// ---------- 题目编辑 ----------
const subjectOpts = ['数学', '语文', '英语', '物理', '化学', '科学']
const editMode = ref(false); const saving = ref(false)
const form = ref({}); const optRows = ref([])
const images = ref([]); const uploadingImg = ref(false)
const originalImages = ref([]); const removedImages = ref([])
const mergeVisible = ref(false); const mergeLoading = ref(false)
const splitVisible = ref(false); const splitLoading = ref(false)
const splitRow = ref(null); const splitText = ref(''); const splitAnswers = ref('')

function parseOpts(raw) {
  try {
    const arr = JSON.parse(raw || '[]')
    if (Array.isArray(arr)) return arr.map(o => ({ key: o.key || '', content: o.content || '' }))
    return Object.entries(arr || {}).map(([k, v]) => ({ key: k, content: String(v) }))
  } catch (e) {
    return []
  }
}

function buildForm(row) {
  return {
    id: row.id, qNo: row.qNo || '', qType: row.qType || 'OTHER', stem: row.stem || '',
    answer: row.answer || '', analysis: row.analysis || '', knowledge: row.knowledge || '',
    subject: row.subject || '', grade: row.grade || '',
    difficulty: Number(row.difficulty) || 3, score: Number(row.score) || 5,
    courseNo: row.courseNo || '',
    source: row.source || 'SCAN',
  }
}

function snapshotNav() {
  if (rows.value.length) navIds.value = rows.value.map(r => r.id)
  else if (cur.value?.id != null && !navIds.value.includes(cur.value.id)) navIds.value = [cur.value.id]
}

function startEdit(row, keepNav = false) {
  if (row) {
    cur.value = row
    if (!keepNav) snapshotNav()
  }
  if (!cur.value) return
  form.value = buildForm(cur.value)
  optRows.value = parseOpts(cur.value.options)
  images.value = imgList(cur.value.imagePath)
  originalImages.value = [...images.value]
  removedImages.value = []
  editMode.value = true
  drawer.value = true
  simOfCur.value = []
}
function switchEdit() {
  if (!cur.value) return
  startEdit(cur.value, true)
}
function cancelEdit() {
  editMode.value = false
  if (isCreate.value) drawer.value = false
}
function addOpt() {
  const next = String.fromCharCode(65 + optRows.value.length)
  optRows.value.push({ key: next, content: '' })
}
function removeOpt(i) {
  optRows.value.splice(i, 1)
}

/* 选择题答案按钮按实际选项生成；没有选项时退回 A-D */
const choiceKeys = computed(() => {
  const ks = optRows.value.map(o => (o.key || '').trim().toUpperCase()).filter(Boolean)
  return ks.length ? ks : ['A', 'B', 'C', 'D']
})

function removeImage(i) {
  const url = images.value.splice(i, 1)[0]
  if (url && originalImages.value.includes(url) && !removedImages.value.includes(url)) {
    removedImages.value.push(url)
  }
}

async function uploadImage(opt) {
  uploadingImg.value = true
  try {
    const fd = new FormData()
    fd.append('file', opt.file)
    const r = await http.post('/file/upload', fd)
    images.value.push(r.url)
    removedImages.value = removedImages.value.filter(u => u !== r.url)
    ElMessage.success('配图已上传')
  } finally {
    uploadingImg.value = false
  }
}

async function saveEdit() {
  if (!(form.value.stem || '').trim()) {
    ElMessage.warning('题干不能为空')
    return
  }
  saving.value = true
  try {
    const opts = optRows.value.filter(o => (o.content || '').trim())
    const creating = isCreate.value
    const body = {
      ...form.value,
      options: JSON.stringify(opts),
      imagePath: images.value.join(','),
      hasImage: images.value.length ? 1 : 0,
    }
    const saved = await http.post('/question', body)
    if (!creating && removedImages.value.length) {
      try { await http.post('/file/delete', { urls: removedImages.value }) } catch (e) { /* 文件清理失败不影响题目保存 */ }
    }
    removedImages.value = []
    ElMessage.success(creating ? '已新增题目' : '已保存')
    editMode.value = false
    if (creating) {
      // 手动题 seq=0，排在列表最前：回到第 1 页就能看到
      q.page = 1
      await load()
      navIds.value = rows.value.map(r => r.id)
      if (!navIds.value.includes(saved.id)) navIds.value.unshift(saved.id)
      cur.value = { ...(cur.value || {}), ...saved }
      if (!rows.value.some(r => r.id === saved.id)) drawer.value = false
    } else {
      const savedId = form.value.id
      await load()
      // 若改动后不再符合当前筛选/排序，rows 里找不到该题；仍用保存结果更新 cur，
      // 保持 navIdx 有效，避免「保存后上一题/下一题失效」。
      const fresh = rows.value.find(r => r.id === savedId) || saved
      cur.value = { ...(cur.value || {}), ...fresh }
      if (!navIds.value.includes(savedId)) navIds.value = [savedId, ...navIds.value]
    }
  } catch (e) {
    ElMessage.error('保存失败：' + (e?.message || e))
  } finally {
    saving.value = false
  }
}

/** 列表内联更正课号：只提交 id + 课号，其余字段不传（不会被 updateById 清空） */
async function saveCourseNo(row) {
  const next = row.courseNo || ''
  // Enter 会同时触发 keyup 与 change，这里用已保存值防止重复提交
  if (row._savedCourseNo === next) return
  try {
    await http.post('/question', {
      id: row.id,
      courseNo: next,
    })
    row._savedCourseNo = next
    ElMessage.success('课号已保存')
    if (cur.value && cur.value.id === row.id) cur.value = { ...cur.value, courseNo: next }
  } catch (e) {
    ElMessage.error('课号保存失败：' + (e?.message || e))
    await load()
  }
}

function focusCourseNoInput(input) {
  if (!input) return
  input.focus()
  input.select?.()
  input.scrollIntoView?.({ block: 'center', behavior: 'smooth' })
}

async function focusNextCourseNo(e) {
  const tr = e.target?.closest?.('tr')
  let input = tr?.nextElementSibling?.querySelector('input[placeholder="课号"]')
  if (input) {
    focusCourseNoInput(input)
    return
  }
  // 当前页最后一题：翻到下一页并聚焦第一行课号
  if (q.page < Math.ceil(total.value / q.size)) {
    q.page += 1
    await load()
    await nextTick()
    input = document.querySelector('input[placeholder="课号"]')
    if (input) focusCourseNoInput(input)
  }
}

async function onCourseNoEnter(row, e) {
  await saveCourseNo(row)
  await focusNextCourseNo(e)
}

// ---------- 上一题 / 下一题导航 ----------
// 以打开抽屉时的列表快照为导航顺序，到页边界时自动翻页；
// 编辑中未保存的修改会先询问「保存并切换」还是「放弃修改」。
const navIdx = computed(() =>
  cur.value?.id == null ? -1 : navIds.value.indexOf(cur.value.id))

function eqNum(a, b) {
  return (a == null ? null : Number(a)) === (b == null ? null : Number(b))
}

function isDirty() {
  if (!editMode.value || isCreate.value || !cur.value) return false
  const c = cur.value, f = form.value
  const optsA = optRows.value.filter(o => (o.content || '').trim())
  const optsB = parseOpts(c.options)
  return (f.stem || '') !== (c.stem || '')
    || (f.answer || '') !== (c.answer || '')
    || (f.analysis || '') !== (c.analysis || '')
    || (f.knowledge || '') !== (c.knowledge || '')
    || (f.qNo || '') !== (c.qNo || '')
    || f.qType !== c.qType
    || (f.subject || '') !== (c.subject || '')
    || (f.grade || '') !== (c.grade || '')
    || !eqNum(f.difficulty, c.difficulty)
    || !eqNum(f.score, c.score)
    || (f.courseNo || '') !== (c.courseNo || '')
    || JSON.stringify(optsA) !== JSON.stringify(optsB)
    || images.value.join(',') !== imgList(c.imagePath).join(',')
}

async function fetchQuestion(id) {
  return await http.get(`/question/${id}`).catch(() => rows.value.find(r => r.id === id) || null)
}

async function gotoQuestion(targetId) {
  if (isDirty()) {
    try {
      await ElMessageBox.confirm('当前题目的修改尚未保存，是否保存后再切换？', '未保存的修改', {
        confirmButtonText: '保存并切换',
        cancelButtonText: '放弃修改',
        distinguishCancelAndClose: true,
        type: 'warning',
      })
      await saveEdit()
    } catch (e) {
      if (e === 'close') return // 直接关闭弹窗：留在当前题
      // 「放弃修改」：继续切换
    }
  }
  // 始终按 id 取最新题目：目标题可能已因保存而被筛出当前页，rows 里不再有它
  const target = await fetchQuestion(targetId)
  if (!target) {
    ElMessage.error('题目已不存在')
    return
  }
  cur.value = target
  if (editMode.value && !isCreate.value) {
    form.value = buildForm(target)
    optRows.value = parseOpts(target.options)
    images.value = imgList(target.imagePath)
  } else if (!editMode.value) {
    simOfCur.value = await http.get(`/question/${target.id}/similar?topK=5`).catch(() => [])
  }
}

async function goNext() {
  const ids = navIds.value.length ? navIds.value : rows.value.map(r => r.id)
  const i = cur.value?.id == null ? -1 : ids.indexOf(cur.value.id)
  if (i < 0) return
  if (i < ids.length - 1) return gotoQuestion(ids[i + 1])
  if (q.page < Math.ceil(total.value / q.size)) {
    q.page += 1
    await load()
    navIds.value = rows.value.map(r => r.id)
    if (navIds.value.length) return gotoQuestion(navIds.value[0])
  }
  ElMessage.info('已经是最后一题')
}

async function goPrev() {
  const ids = navIds.value.length ? navIds.value : rows.value.map(r => r.id)
  const i = cur.value?.id == null ? -1 : ids.indexOf(cur.value.id)
  if (i < 0) return
  if (i > 0) return gotoQuestion(ids[i - 1])
  if (q.page > 1) {
    q.page -= 1
    await load()
    navIds.value = rows.value.map(r => r.id)
    if (navIds.value.length) return gotoQuestion(navIds.value[navIds.value.length - 1])
  }
  ElMessage.info('已经是第一题')
}

// ---------- 手动新增题目 ----------
const isCreate = computed(() => editMode.value && !form.value.id)

function startCreate() {
  cur.value = { source: 'MANUAL' }
  form.value = {
    id: null, qNo: '', qType: 'CHOICE', stem: '',
    answer: '', analysis: '', knowledge: '',
    subject: q.subject || '数学', grade: '',
    difficulty: 3, score: 5, courseNo: '', source: 'MANUAL',
  }
  optRows.value = ['A', 'B', 'C', 'D'].map(k => ({ key: k, content: '' }))
  images.value = []
  editMode.value = true
  drawer.value = true
  simOfCur.value = []
}

// 题型切到选择题且还没有选项时，自动预置 A-D 四个空选项
watch(() => form.value.qType, t => {
  if (t === 'CHOICE' && !optRows.value.length) {
    optRows.value = ['A', 'B', 'C', 'D'].map(k => ({ key: k, content: '' }))
  }
})

async function load() {
  loading.value = true
  try {
    const d = await http.post('/question/search', { ...q })
    rows.value = (d.records || []).map(r => ({ ...r, _savedCourseNo: r.courseNo || '' }))
    total.value = Number(d.total || 0)
  } finally { loading.value = false }
}

// 表头点击排序：交给后端全库排序，避免只排当前页
function onSortChange({ prop, order }) {
  q.sortBy = order ? prop : ''
  q.sortOrder = order === 'descending' ? 'desc' : order === 'ascending' ? 'asc' : ''
  q.page = 1
  load()
}

async function openDetail(row) {
  cur.value = row
  snapshotNav()
  drawer.value = true
  simOfCur.value = await http.get(`/question/${row.id}/similar?topK=5`).catch(() => [])
}

async function findSim(row) {
  cur.value = row
  snapshotNav()
  simOfCur.value = await http.get(`/question/${row.id}/similar?topK=5`).catch(() => [])
  drawer.value = true
}

async function doSim() {
  if (!simInput.value.trim()) return
  simLoading.value = true
  try {
    simResults.value = await http.post('/question/similar-by-text', { text: simInput.value })
  } finally { simLoading.value = false }
}

async function del(id) {
  await http.delete(`/question/${id}`)
  ElMessage.success('已删除')
  load()
}

const selection = ref([])

// ---------- 独立题目链接 ----------
function questionUrl(row) {
  return `${window.location.origin}/question/${row.id}`
}
async function copyQuestionLink(row) {
  const url = questionUrl(row)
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
function openQuestionLink(row) {
  window.open(questionUrl(row), '_blank')
}

// ---------- 批量设置课号 ----------
const courseNoDlg = ref(false); const batchCourseNo = ref(''); const batchCourseLoading = ref(false)
function openBatchCourseNo() {
  if (!selection.value.length) return
  batchCourseNo.value = ''
  courseNoDlg.value = true
}
async function doBatchCourseNo() {
  if (!selection.value.length) return
  batchCourseLoading.value = true
  try {
    const r = await http.post('/question/batch-update-course-no', {
      ids: selection.value.map(s => s.id),
      courseNo: batchCourseNo.value.trim(),
    })
    ElMessage.success(batchCourseNo.value.trim()
      ? `已设置 ${r.updated} 道题的课号`
      : `已清空 ${r.updated} 道题的课号`)
    courseNoDlg.value = false
    selection.value = []
    await Promise.all([load(), loadCourseNos()])
  } catch (e) {
    ElMessage.error('批量设置课号失败：' + (e?.message || e))
  } finally {
    batchCourseLoading.value = false
  }
}

// ---------- 合并 / 拆分试题 ----------
async function doMerge() {
  if (selection.value.length < 2) return
  mergeLoading.value = true
  try {
    const r = await http.post('/question/merge', { ids: selection.value.map(s => s.id) })
    ElMessage.success(`已合并 ${r.merged} 道题，重定向 ${r.redirected} 处试卷引用`)
    mergeVisible.value = false
    selection.value = []
    await load()
  } catch (e) {
    ElMessage.error('合并失败：' + (e?.message || e))
  } finally {
    mergeLoading.value = false
  }
}

function openSplit(row) {
  splitRow.value = row
  const opts = parseOpts(row.options).map(o => `${o.key}. ${o.content}`).join('\n')
  splitText.value = (row.stem || '') + (opts ? '\n' + opts : '')
  splitAnswers.value = String(row.answer || '').split(/[；;]\s*/).join('\n')
  splitVisible.value = true
}

async function doSplit() {
  if (!splitRow.value) return
  const segments = splitText.value.split(/\n\s*-{2,}\s*\n|\n\s*\n/)
    .map(s => s.trim()).filter(Boolean)
  if (segments.length < 2) {
    ElMessage.warning('请用空行或 --- 至少分成两段')
    return
  }
  const answers = splitAnswers.value.split('\n').map(s => s.trim())
  splitLoading.value = true
  try {
    const r = await http.post('/question/split', {
      id: splitRow.value.id,
      parts: segments.map((s, i) => ({
        stem: s,
        options: '[]',
        answer: answers[i] || '',
        analysis: '',
        imagePath: i === 0 ? splitRow.value.imagePath : '',
      })),
    })
    ElMessage.success(`已拆分为 ${r.count} 道题`)
    splitVisible.value = false
    await load()
  } catch (e) {
    ElMessage.error('拆分失败：' + (e?.message || e))
  } finally {
    splitLoading.value = false
  }
}

// ---------- 批量加入试卷 ----------
const addToPaperDlg = ref(false); const addTarget = ref('exist')
const addPaperId = ref(null); const paperList = ref([])
const newPaper = ref({ title: '', subject: '', grade: '', duration: 90 })
const addLoading = ref(false)

async function openAddToPaper() {
  if (!selection.value.length) return
  addTarget.value = 'exist'
  addPaperId.value = null
  newPaper.value = { title: '', subject: selection.value[0]?.subject || '', grade: selection.value[0]?.grade || '', duration: 90 }
  if (!paperList.value.length) {
    paperList.value = (await http.get('/paper/list').catch(() => []))
      .filter(p => p.paperType !== 'CUSTOM_SHEET')
  }
  addToPaperDlg.value = true
}

async function doAddToPaper() {
  addLoading.value = true
  try {
    const body = {
      questionIds: selection.value.map(s => s.id),
      paperId: addTarget.value === 'exist' ? addPaperId.value : null,
    }
    if (addTarget.value === 'new') {
      Object.assign(body, {
        newTitle: newPaper.value.title,
        newSubject: newPaper.value.subject || null,
        newGrade: newPaper.value.grade || null,
        newDuration: newPaper.value.duration || 90,
      })
    }
    const r = await http.post('/paper/add-questions', body)
    addToPaperDlg.value = false
    ElMessage.success(`已加入试卷「${r.paperTitle}」：新增 ${r.added} 道${r.skipped ? `，跳过重复 ${r.skipped} 道` : ''}`)
    if (addTarget.value === 'new') paperList.value = []
    selection.value = []
  } finally {
    addLoading.value = false
  }
}; const delLoading = ref(false)
async function delBatch() {
  delLoading.value = true
  try {
    await http.post('/question/batch-delete', selection.value.map(r => r.id))
    ElMessage.success(`已删除 ${selection.value.length} 道题`)
    selection.value = []
    load()
  } finally { delLoading.value = false }
}

// ---------- 导出题库 ----------
const expLoading = ref(false)
async function exportBank(onlySelected) {
  if (onlySelected && !selection.value.length) {
    ElMessage.warning('请先勾选要导出的题目')
    return
  }
  expLoading.value = true
  try {
    const body = onlySelected ? { ids: selection.value.map(r => r.id) } : { ...q }
    const resp = await fetch('/api/question/export', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    })
    if (!resp.ok) throw new Error('导出失败')
    const blob = await resp.blob()
    const cd = resp.headers.get('Content-Disposition') || ''
    const m = cd.match(/filename\*=UTF-8''(.+)/)
    const a = document.createElement('a')
    a.href = URL.createObjectURL(blob)
    a.download = m ? decodeURIComponent(m[1]) : '题库导出.xlsx'
    a.click()
    URL.revokeObjectURL(a.href)
    ElMessage.success(onlySelected ? `已导出选中的 ${selection.value.length} 道题` : '已导出当前筛选的题目')
  } catch (e) {
    ElMessage.error('导出失败：' + (e?.message || e))
  } finally {
    expLoading.value = false
  }
}

// ---------- 清空题库 ----------
// ---------- 题库去重 ----------
const dedupDlg = ref(false); const dedupInfo = ref(null); const dedupSelected = ref([])
const dedupLoading = ref(false); const dedupDeleting = ref(false)
async function openDedup() {
  dedupDlg.value = true
  dedupLoading.value = true
  try {
    dedupInfo.value = await http.get('/question/dedup-preview')
    dedupSelected.value = (dedupInfo.value?.groups || []).map(() => true)
  } catch (e) {
    ElMessage.error('扫描重复题失败：' + (e?.message || e))
  } finally {
    dedupLoading.value = false
  }
}
async function doDedup() {
  const groups = dedupInfo.value?.groups || []
  const keepIds = groups.filter((_, i) => dedupSelected.value[i]).map(g => g.keepId)
  if (!keepIds.length) return
  await ElMessageBox.confirm(
    `将去除所选 ${keepIds.length} 组中的重复题，重复的试卷引用自动改指向保留题。此操作不可恢复，确认继续？`,
    '确认去重', { type: 'warning' }
  )
  dedupDeleting.value = true
  try {
    const r = await http.post('/question/dedupe', keepIds)
    ElMessage.success(`已删除 ${r.deleted} 道重复题，重定向 ${r.redirected} 条试卷引用，移除 ${r.removedRefs} 条同卷重复引用`)
    dedupDlg.value = false
    await load()
  } catch (e) {
    ElMessage.error('去重失败：' + (e?.message || e))
  } finally {
    dedupDeleting.value = false
  }
}

const clearDlg = ref(false); const clearInfo = ref(null)
const clearScope = ref('all'); const clearWord = ref(''); const clearAware = ref(false); const clearLoading = ref(false)
const canClear = computed(() => clearWord.value.trim().toUpperCase() === 'CLEAR' && clearAware.value)

async function openClear() {
  const d = await http.get('/question/clear-preview').catch(() => null)
  if (!d) { ElMessage.error('获取题库统计失败'); return }
  clearInfo.value = d
  clearScope.value = 'all'
  clearWord.value = ''
  clearAware.value = false
  clearDlg.value = true
}

async function doClear() {
  if (!canClear.value) return
  clearLoading.value = true
  try {
    const r = await http.delete(`/question/clear?scope=${clearScope.value}&confirm=CLEAR`)
    ElMessage.success(`已清空 ${r.deletedQuestions} 道题${r.deletedPaperItems ? `，并移除 ${r.deletedPaperItems} 条试卷引用` : ''}`)
    clearDlg.value = false
    selection.value = []
    await load()
  } catch (e) {
    ElMessage.error('清空失败：' + (e?.message || e))
  } finally {
    clearLoading.value = false
  }
}

onMounted(async () => {
  await load()
  await loadCourseNos()
})
</script>

<style scoped>
.dedup-group { border: 1px solid #ebeef5; border-radius: 6px; padding: 10px; margin-bottom: 10px; }
.dedup-row { display: flex; align-items: center; padding: 5px 6px; border-radius: 3px; font-size: 13px; }
.sim-item { padding: 6px 0; border-bottom: 1px dashed #eee; font-size: 13px; }
.img-list { display: flex; flex-wrap: wrap; gap: 10px; margin-bottom: 10px; }
.img-item { display: flex; flex-direction: column; align-items: center; }
.hint { font-size: 12px; color: #909399; margin-top: 6px; }
.image-dropzone { width: 100%; }
.image-dropzone :deep(.el-upload) { width: 100%; }
.nav-pos { margin: 0 10px; font-size: 12px; color: #909399; }
.preserve-space { white-space: pre-wrap; word-break: break-word; }
</style>
