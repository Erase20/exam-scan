<template>
  <div>
    <h2 class="page-title">扫描阅卷</h2>
    <div class="page-card">
      <el-form inline>
        <el-form-item label="选择试卷">
        <el-select v-model="paperId" style="width:260px" placeholder="选择已生成答题卡的试卷">
          <el-option v-for="p in papers" :key="p.id" :label="`${p.title}（${p.totalScore}分）`" :value="p.id" />
        </el-select>
        <span style="margin-left:8px;font-size:12px;color:#909399">仅显示已生成答题卡的试卷，与「答题卡」页一致</span>
        </el-form-item>
        <el-form-item label="阅卷模式">
          <el-select v-model="gradeMode" style="width:190px" @change="saveGradeMode">
            <el-option label="全部 OCR（识别手写答案）" value="ocr" />
            <el-option label="快速截图（主观题不 OCR）" value="fast" />
          </el-select>
          <span style="margin-left:10px;font-size:12px;color:#909399">两种模式均识别姓名/班级/考号</span>
        </el-form-item>
        <el-form-item v-if="sheetPageCount > 1" label="起始页模板">
          <el-select v-model="scanPageIdx" style="width:150px">
            <el-option v-for="i in sheetPageCount" :key="i - 1" :label="`第 ${i} 页`" :value="i - 1" />
          </el-select>
          <span style="margin-left:8px;font-size:12px;color:#909399">
            多页答题卡按选择顺序逐页套用对应页模板
          </span>
        </el-form-item>
        <el-form-item>
          <el-upload ref="uploadRef" :auto-upload="false" :limit="10" multiple accept="image/*"
                     :on-change="onPickFile" :on-remove="onRemoveFile">
            <el-button>选择答题卡扫描件（多页可多选）</el-button>
          </el-upload>
          <div v-if="files.length > 1" class="multi-page-hint">
            <template v-if="sheetPageCount > 1">
              已选 {{ files.length }} 页，将按顺序逐页识别；同一位学生的多页自动合并为一条阅卷记录
            </template>
            <template v-else>
              已选 {{ files.length }} 张单页答题卡：每张独立生成一条阅卷记录（每位学生一条）
            </template>
          </div>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="grading" :disabled="!paperId || !file" @click="doGrade">
            开始阅卷
          </el-button>
        </el-form-item>
        <el-form-item>
          <el-button type="success" :disabled="!paperId" @click="openMobile">📱 手机拍照录入</el-button>
        </el-form-item>
      </el-form>
      <el-alert type="info" :closable="false"
                title="说明：客观题（选择/判断）按涂点自动判分；主观题在明细中手工给分后确认。扫描件需包含答题卡四角的黑色定位方块。" />
    </div>

    <!-- 手机拍照录入：扫码打开手机页，提交结果实时回显到本页 -->
    <el-dialog v-model="mobileDlg" title="📱 手机拍照录入" width="440px" :close-on-click-modal="false"
               @open="startMobilePoll" @close="stopMobilePoll">
      <div class="mobile-qr-box">
        <canvas ref="qrCanvas" class="mobile-qr"></canvas>
        <el-input v-model="mobileUrl" size="small" style="margin-top:10px">
          <template #prepend>链接</template>
        </el-input>
        <div class="mobile-hint">
          用手机（与电脑同一局域网）扫码或输入链接打开拍照页，拍一张自动识别一张，
          结果实时显示在本页。手机拍照时请保证答题卡四角定位方块完整。
        </div>
        <el-alert v-if="isLocalHost" type="warning" :closable="false" show-icon style="margin-top:8px"
                  title="当前地址是 localhost，手机无法访问。请用电脑局域网 IP 打开本系统后重新生成，或把上方链接中的 localhost 改成电脑 IP。" />
        <div class="mobile-stat">已收到 {{ mobileCount }} 张答题卡，新记录会自动展示到「阅卷结果」</div>
      </div>
    </el-dialog>

    <div v-if="result" class="page-card">
      <h3 style="margin-top:0">
        阅卷结果
        <el-tag size="small" :type="result.status === 'CONFIRMED' ? 'success' : 'warning'" style="margin-left:8px">
          {{ result.status === 'CONFIRMED' ? '已确认' : '待确认' }}
        </el-tag>
        <el-tag size="small" type="info" style="margin-left:6px">
          {{ result.mode === 'fast' ? '快速截图模式' : '全部 OCR 模式' }}
        </el-tag>
      </h3>
      <el-descriptions :column="narrow ? 2 : 4" border size="small">
        <el-descriptions-item label="考号">
          <span>{{ result.studentNo || '未识别' }}</span>
          <el-popover v-if="result.idCrop" placement="bottom" width="300" trigger="hover" :show-after="80" :hide-after="120">
            <template #reference>
              <el-button size="small" text type="primary" style="padding:0 4px">看手写</el-button>
            </template>
            <el-image :src="result.idCrop" style="width:100%"
                      :preview-src-list="[result.idCrop]" preview-teleported />
          </el-popover>
          <el-popover v-if="result.infoCrop" placement="bottom" width="480" trigger="hover" :show-after="80" :hide-after="120">
            <template #reference>
              <el-button size="small" text type="primary" style="padding:0 4px">看信息区整图</el-button>
            </template>
            <el-image :src="result.infoCrop" style="width:100%"
                      :preview-src-list="[result.infoCrop]" preview-teleported />
          </el-popover>
        </el-descriptions-item>
        <el-descriptions-item label="姓名">
          <span :style="result.studentName && result.studentName !== '待确认' ? 'color:#67c23a;font-weight:600' : 'color:#909399'">
            {{ result.studentName || '未识别' }}
          </span>
          <el-popover v-if="result.nameCrop" placement="bottom" width="300" trigger="hover" :show-after="80" :hide-after="120">
            <template #reference>
              <el-button size="small" text type="primary" style="padding:0 4px">看截图</el-button>
            </template>
            <el-image :src="result.nameCrop" style="width:100%"
                      :preview-src-list="[result.nameCrop]" preview-teleported />
          </el-popover>
        </el-descriptions-item>
        <el-descriptions-item label="班级">
          <span :style="result.className ? 'color:#67c23a;font-weight:600' : 'color:#909399'">
            {{ result.className || '未识别' }}
          </span>
          <el-popover v-if="result.classCrop" placement="bottom" width="300" trigger="hover" :show-after="80" :hide-after="120">
            <template #reference>
              <el-button size="small" text type="primary" style="padding:0 4px">看截图</el-button>
            </template>
            <el-image :src="result.classCrop" style="width:100%"
                      :preview-src-list="[result.classCrop]" preview-teleported />
          </el-popover>
        </el-descriptions-item>
        <el-descriptions-item label="客观题得分">
          <span style="color:#409EFF;font-weight:700">{{ result.objectiveScore }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="总分">{{ result.totalScore }} / {{ result.fullScore }}</el-descriptions-item>
        <el-descriptions-item label="统计">
          对 {{ result.correct }} · 错 {{ result.wrong }} · 空白 {{ result.blank }} · 多涂 {{ result.multi }}
        </el-descriptions-item>
      </el-descriptions>

      <!-- 多页答题卡：提示扫描下一页，直到该生所有页收齐 -->
      <el-alert v-if="result.needNextPage" type="warning" :closable="false" show-icon style="margin-top:10px"
                :title="`已扫描第 ${(result.pageIndex ?? 0) + 1} 页 / 共 ${result.pageCount} 页，请继续扫描该生第 ${(result.nextPageIndex ?? 0) + 1} 页`">
        <template #default>
          <div style="display:flex;gap:10px;align-items:center;margin-top:6px;flex-wrap:wrap">
            <el-upload :show-file-list="false" :auto-upload="false" :on-change="onNextPageFile">
              <el-button size="small" type="warning" :loading="grading">
                选择第 {{ (result.nextPageIndex ?? 0) + 1 }} 页扫描件继续
              </el-button>
            </el-upload>
            <span style="font-size:12px;color:#909399">
              将自动合并到当前阅卷记录 #{{ result.gradeId }}（{{ result.studentName || '待确认' }} {{ result.studentNo || '' }}）
            </span>
          </div>
        </template>
      </el-alert>
      <el-alert v-else-if="result.pageCount > 1" type="success" :closable="false" show-icon style="margin-top:10px"
                :title="`该生 ${result.pageCount} 页答题卡已全部扫描完成`" />

      <!-- 多页答题卡：逐页导航查看原图与各大题得分 -->
      <div v-if="result.pages?.length > 1" class="page-nav">
        <div class="page-nav-head">
          <b>多页答题卡（共 {{ result.pageCount }} 页，已收 {{ result.pages.length }} 页）</b>
          <span style="font-size:12px;color:#909399">点击任意页原图查看对错标记与各大题得分</span>
        </div>
        <div class="page-nav-list">
          <div v-for="p in result.pages" :key="p.pageIndex" class="page-nav-item"
               :class="{ active: resultPageIdx === p.pageIndex }">
            <el-image :src="p.image" fit="contain" class="page-nav-thumb"
                      @click="openMarkById(result.gradeId, p.pageIndex)" />
            <span>第 {{ p.pageIndex + 1 }} 页</span>
          </div>
        </div>
        <div v-if="currentResultPage" class="page-nav-scores">
          <span>第 {{ resultPageIdx + 1 }} 页各大题得分：</span>
          <el-tag v-for="s in currentResultPage.sectionScores" :key="s.sectionName" size="small" style="margin-right:6px">
            {{ s.sectionName }} {{ s.gotScore }}/{{ s.score }}
          </el-tag>
        </div>
      </div>

      <!-- 回车跳到下一题时短暂显示下一题作答情况：OCR 识别学生答案 + 完整作答区截图 -->
      <div v-if="nextHint" class="next-hint" :style="hintStyle">
        <div class="hint-head">
          <span>下一题 <b>第 {{ nextHint.qNo }} 题</b>（{{ typeLabel(nextHint.qType) }}）</span>
          <span>学生作答 <b class="hint-ans">{{ nextHint.studentAnswer || cellOcr || '—' }}</b></span>
          <span>标准答案 {{ nextHint.standardAnswer || '—' }}</span>
          <span>{{ verdictLabel(nextHint.verdict) }} · 满分 {{ nextHint.score }}</span>
        </div>
        <div class="hint-body">
          <el-image v-if="hintCropUrl" :key="hintCropUrl" :src="hintCropUrl" class="hint-img" fit="contain"
                    loading="eager" :preview-src-list="[hintCropUrl]" preview-teleported />
          <div v-else class="hint-img hint-img-hint">
            {{ hintCropLoading ? '切分快照加载中…' : hintCropFailed ? '快照加载失败，可到明细行点击查看' : '暂无切分快照' }}
          </div>
          <div class="hint-ocr">
            <div class="hint-ocr-title">OCR 识别的学生答案</div>
            <div class="hint-ocr-text">{{ cellOcr || (ocrLoading ? '识别中…' : result.mode === 'fast' ? '快速截图模式该题答案未做 OCR，请看截图人工判分' : '未识别出，请看完整截图') }}</div>
          </div>
        </div>
      </div>

      <el-table :data="result.details" size="small" style="margin-top:12px">
        <el-table-column prop="qNo" label="题号" width="70" />
        <el-table-column label="题型" width="100">
          <template #default="{ row }">{{ typeLabel(row.qType) }}</template>
        </el-table-column>
        <el-table-column prop="standardAnswer" label="标准答案" min-width="140" show-overflow-tooltip />
        <el-table-column label="学生作答" width="160">
          <template #default="{ row }">
            <span class="stu-ans" :title="row.studentAnswer || ''">{{ row.studentAnswer || '—' }}</span>
            <el-tag v-if="row.ocrAnswer" size="small" type="info" style="margin-left:4px">OCR</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="涂点填充率" min-width="180">
          <template #default="{ row }">
            <el-tag v-for="(v, k) in row.fills || {}" :key="k" size="small" style="margin:2px"
                    :type="v >= 0.38 ? 'danger' : 'info'">
              {{ k }}:{{ (v * 100).toFixed(0) }}%
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="判定" width="100">
          <template #default="{ row }">
            <el-tag :type="verdictType(row.verdict)" size="small">{{ verdictLabel(row.verdict) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="作答区截图" width="100">
          <template #default="{ row }">
            <el-popover v-if="row.cellCrop" placement="left" :width="340" trigger="hover" :show-after="80" :hide-after="120">
              <template #reference>
                <el-button size="small" text type="primary" style="padding:0">看截图</el-button>
              </template>
              <div v-if="resultStem(row.paperItemId)" class="mark-stem">
                <b>题干：</b>{{ resultStem(row.paperItemId) }}
              </div>
              <el-image :src="row.cellCrop" style="width:100%"
                        :preview-src-list="[row.cellCrop]" preview-teleported />
            </el-popover>
            <span v-else style="color:#c0c4cc;font-size:12px">无</span>
          </template>
        </el-table-column>
        <el-table-column label="得分（可修改）" width="160">
          <template #default="{ row, $index }">
            <el-input-number v-model="row.gotScore" size="small" :min="0" :max="row.score" :step="0.5"
                             style="width:120px" :ref="el => setScoreRef(el, $index)"
                             @keyup.enter="onScoreEnter($index)" />
            <span style="color:#909399;font-size:12px"> / {{ row.score }}</span>
          </template>
        </el-table-column>
      </el-table>
      <div style="margin-top:12px;display:flex;gap:10px;align-items:center">
        <el-button ref="saveBtnRef" type="success" :loading="savingScore" @click="saveScores">保存分数修改</el-button>
        <span style="font-size:12px;color:#909399">保存后自动重算客观/主观/总分，可反复修改</span>
      </div>
    </div>

    <div class="page-card">
      <div style="display:flex;align-items:center;gap:10px;flex-wrap:wrap">
        <h3 style="margin:0 0 4px;flex:1;min-width:200px">
          阅卷记录（结果已自动保存；班级/姓名可直接填写，点「查看 / 改分」可重新打开修改）
        </h3>
        <el-button size="small" type="warning" plain @click="goStats">📊 阅卷统计</el-button>
        <el-button size="small" type="success" :loading="exporting" @click="exportExcel">📥 导出 Excel</el-button>
        <el-button size="small" type="primary" plain :loading="exportingImgs" @click="exportImages">
          🖼 导出答题卡原图
        </el-button>
        <el-button size="small" type="danger" :disabled="!recSel.length" @click="delRecordsBatch">
          🗑 批量删除{{ recSel.length ? `（${recSel.length}）` : '' }}
        </el-button>
      </div>
      <div style="display:flex;gap:10px;align-items:center;flex-wrap:wrap;margin-top:8px">
        <el-input v-model="recFilter.no" placeholder="筛选考号" clearable style="width:150px" size="small" />
        <el-input v-model="recFilter.name" placeholder="筛选姓名" clearable style="width:130px" size="small" />
        <el-select v-model="recSort" size="small" style="width:130px" placeholder="排序">
          <el-option label="按考号↑" value="noAsc" />
          <el-option label="按考号↓" value="noDesc" />
          <el-option label="按姓名↑" value="nameAsc" />
          <el-option label="按总分↓" value="scoreDesc" />
          <el-option label="按总分↑" value="scoreAsc" />
          <el-option label="按时间↓" value="timeDesc" />
          <el-option label="按ID↓" value="idDesc" />
        </el-select>
        <el-select v-model="recFilter.className" placeholder="按班级筛选" clearable filterable allow-create
                   style="width:150px" size="small">
          <el-option v-for="c in recClassOptions" :key="c" :label="c" :value="c" />
        </el-select>
        <el-select v-model="recFilter.paperTitle" placeholder="按试卷名称筛选" clearable filterable
                   style="width:200px" size="small">
          <el-option v-for="p in papers" :key="p.id" :label="p.title" :value="p.title" />
        </el-select>
        <el-button size="small" @click="resetRecFilter">清空筛选</el-button>
        <el-button size="small" @click="collapseAllGroups">折叠全部试卷</el-button>
        <el-button size="small" @click="expandAllGroups">展开全部试卷</el-button>
        <span style="font-size:12px;color:#909399">
          显示 {{ filteredRecords.length }} / {{ records.length }} 条；已按试卷名称分组，导出与批量删除仍只作用于筛选后的记录
        </span>
      </div>
      <el-table :key="recordTableKey" ref="recTableRef" :data="groupedRecords" :row-key="recordRowKey" size="small"
                style="margin-top:8px" :span-method="recordSpanMethod" :row-class-name="recordRowClass"
                @selection-change="s => recSel = s">
        <el-table-column type="selection" width="40" reserve-selection :selectable="r => !r.__group" />
        <el-table-column prop="id" label="ID" width="60">
          <template #default="{ row }">
            <div v-if="row.__group" class="rec-group-head" @click="toggleGroup(row.groupKey)">
              <span class="rec-group-arrow">{{ isGroupCollapsed(row.groupKey) ? '▶' : '▼' }}</span>
              <b>{{ row.paperTitle }}</b>
              <span class="rec-group-meta">{{ row.groupCount }} 条 · 合计 {{ row.groupTotal }} 分</span>
              <el-button link type="primary" size="small" @click.stop="toggleGroup(row.groupKey)">
                {{ isGroupCollapsed(row.groupKey) ? '展开' : '折叠' }}
              </el-button>
            </div>
            <span v-else>{{ row.id }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="createTime" label="时间" width="150" class-name="col-optional">
          <template #default="{ row }">{{ (row.createTime || '').replace('T', ' ').slice(0, 19) }}</template>
        </el-table-column>
        <el-table-column label="班级" width="145">
          <template #default="{ row }">
            <div style="display:flex;align-items:center;gap:2px">
              <el-input v-model="row.className" size="small" readonly
                        :class="{ 'stu-warn': !row.className }"
                        placeholder="按考号自动填充" />
              <el-popover v-if="row.imagePath" placement="left" :width="280" trigger="hover" :show-after="80" :hide-after="120">
                <template #reference>
                  <el-button size="small" text type="primary" style="padding:0 3px">图</el-button>
                </template>
                <div style="font-size:12px;color:#909399;margin-bottom:4px">班级选区截图</div>
                <el-image :src="`/api/grading/${row.id}/crop/class`" style="width:100%"
                          :preview-src-list="[`/api/grading/${row.id}/crop/class`]" preview-teleported />
              </el-popover>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="姓名" width="135">
          <template #default="{ row }">
            <div style="display:flex;align-items:center;gap:2px">
              <el-input v-model="row.studentName" size="small" readonly
                        :class="{ 'stu-warn': !row.studentName }"
                        placeholder="按考号自动填充" />
              <el-popover v-if="row.imagePath" placement="left" :width="280" trigger="hover" :show-after="80" :hide-after="120">
                <template #reference>
                  <el-button size="small" text type="primary" style="padding:0 3px">图</el-button>
                </template>
                <div style="font-size:12px;color:#909399;margin-bottom:4px">姓名选区截图</div>
                <el-image :src="`/api/grading/${row.id}/crop/name`" style="width:100%"
                          :preview-src-list="[`/api/grading/${row.id}/crop/name`]" preview-teleported />
              </el-popover>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="学号/考号" min-width="240">
          <template #default="{ row }">
            <div style="display:flex;align-items:center;gap:6px">
              <el-input v-model="row.studentNo" size="small" placeholder="修正考号后按回车"
                        class="rec-no-input"
                        :class="{ 'stu-warn': !row.studentName }"
                        :ref="el => setNoRef(row.id, el)"
                        @input="dirtyInfoIds.add(row.id)" @change="saveInfo(row)" @keyup.enter="fixNo(row)" />
              <el-image v-if="row.imagePath" :src="`/api/grading/${row.id}/crop/id`"
                        fit="contain" loading="lazy"
                        style="width:66px;height:30px;flex:none;background:#fafafa;border:1px solid #ebeef5;border-radius:3px"
                        :preview-src-list="[`/api/grading/${row.id}/crop/id`]" preview-teleported>
                <template #error><div style="font-size:11px;color:#c0c4cc;text-align:center;line-height:28px">无截图</div></template>
              </el-image>
            </div>
          </template>
        </el-table-column>
        <el-table-column prop="objectiveScore" label="客观题" width="80" />
        <el-table-column prop="subjectiveScore" label="主观题" width="80" />
        <el-table-column prop="totalScore" label="总分" width="80" />
        <el-table-column prop="fullScore" label="满分" width="80" class-name="col-optional" />
        <el-table-column prop="status" label="状态" width="100" class-name="col-optional">
          <template #default="{ row }">
            <el-tag size="small" :type="row.status === 'CONFIRMED' ? 'success' : 'warning'">
              {{ row.status === 'CONFIRMED' ? '已确认' : '自动判分' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="原图" width="90">
          <template #default="{ row }">
            <div v-if="row.pages?.length" class="rec-pages">
              <el-tooltip v-for="p in row.pages" :key="p.pageIndex"
                          :content="`点击第 ${p.pageIndex + 1} 页原图，查看对错标记与各大题得分`" placement="top">
                <div class="rec-page-item" @click="openMarkById(row.id, p.pageIndex)">
                  <el-image :src="p.image" fit="cover" loading="lazy" class="rec-page-thumb" />
                  <span v-if="row.pages.length > 1" class="rec-page-no">{{ p.pageIndex + 1 }}</span>
                </div>
              </el-tooltip>
            </div>
            <el-tooltip v-else-if="row.imagePath" content="点击查看答题卡原图（含对错标记）" placement="top">
              <el-image :src="`/api/grading/${row.id}/thumb`" fit="cover" loading="lazy"
                        style="width:42px;height:56px;border-radius:3px;cursor:zoom-in"
                        @click="openMark(row)" />
            </el-tooltip>
            <span v-else style="color:#c0c4cc;font-size:12px">无</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="250" fixed="right">
          <template #default="{ row }">
            <el-button size="small" text type="primary" @click="viewRecord(row.id)">查看 / 改分</el-button>
            <el-button size="small" text type="warning" @click="openRecheck(row)">调整重新识别</el-button>
            <el-button size="small" text type="danger" @click="delRecord(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 原图对错标记：校正整图上叠加每题判定（对=绿勾，错/空/部分分=红框，待判=橙框） -->
    <el-dialog v-model="markVisible" width="92%" top="2vh" :fullscreen="markFullscreen"
               :close-on-press-escape="!markFullscreen"
               :title="markData ? `答题卡原图：${markData.name}` : '答题卡原图'">
      <div v-loading="markLoading" class="mark-wrap" :class="{ 'mark-wrap-full': markFullscreen }">
        <template v-if="markData">
          <div class="mark-student-nav">
            <el-button size="small" :disabled="markLoading || markNavIndex <= 0" @click="switchMarkStudent(-1)">
              ← 上一位学生
            </el-button>
            <span class="mark-student-pos">
              <template v-if="markNavList.length && markNavIndex >= 0">第 {{ markNavIndex + 1 }} / {{ markNavList.length }} 位</template>
              <template v-else>本次考试暂无其他记录</template>
            </span>
            <el-button size="small" :disabled="markLoading || markNavIndex < 0 || markNavIndex >= markNavList.length - 1"
                       @click="switchMarkStudent(1)">
              下一位学生 →
            </el-button>
            <span class="mark-student-jump">
              <span class="mark-jump-label">跳转到</span>
              <el-select :model-value="markNavGradeId" size="small" filterable class="mark-student-select"
                         placeholder="姓名 / 考号" :disabled="markLoading || !markNavList.length"
                         @change="jumpMarkStudent">
                <el-option v-for="(r, idx) in markNavList" :key="r.id"
                           :label="`${idx + 1}. ${r.studentName || '待确认'}（${r.studentNo || '未识别'}）`"
                           :value="String(r.id)" />
              </el-select>
            </span>
            <span v-if="markPaperTitle" class="mark-student-exam">考试：{{ markPaperTitle }}</span>
            <span v-if="markCurrentRow?.studentNo || markCurrentRow?.studentName" class="mark-student-exam">
              当前：{{ markCurrentRow.studentName || '待确认' }}（{{ markCurrentRow.studentNo || '未识别' }}）
            </span>
            <el-button class="mark-fullscreen-btn" size="small" @click="toggleMarkFullscreen">
              {{ markFullscreen ? '退出全屏' : '全屏显示' }}
            </el-button>
          </div>
          <div v-if="markData.pages?.length > 1" class="mark-page-nav">
            <el-button size="small" :disabled="markData.pageIdx <= 0" @click="switchMarkPage(-1)">← 上一页</el-button>
            <span>第 {{ markData.pageIdx + 1 }} 页 / 共 {{ markData.pageCount }} 页</span>
            <el-button size="small" :disabled="markData.pageIdx >= markData.pageCount - 1" @click="switchMarkPage(1)">下一页 →</el-button>
            <el-radio-group v-model="markData.pageIdx" size="small" style="margin-left:10px">
              <el-radio-button v-for="p in markData.pages" :key="p.pageIndex" :value="p.pageIndex">
                第 {{ p.pageIndex + 1 }} 页
              </el-radio-button>
            </el-radio-group>
          </div>
          <div class="mark-body">
            <div class="mark-img-area">
              <div class="mark-img-box">
                <img :key="markData.pageIdx" :src="markNormImage(markData, markData.pageIdx)" class="mark-img" alt="答题卡">
                <div v-for="(m, i) in markMarks" :key="i" class="mark-box"
                     :class="{ 'mark-warn': m.warn, 'mark-ok': m.ok, 'mark-active': markSelectedItemId === m.paperItemId }"
                     :style="{ left: m.left + '%', top: m.top + '%', width: m.width + '%', height: m.height + '%' }"
                     :title="`点击查看第 ${m.qNo} 题切图与题目讲解`"
                     @click.stop="selectMarkRegion(m)">
                  <span class="mark-tag">{{ m.text }}</span>
                </div>
              </div>
            </div>
            <div ref="markSideRef" class="mark-side">
              <div v-if="markSelected" class="mark-qpanel">
                <div class="mark-qpanel-head">
                  <div class="mark-qpanel-title">
                    <b>第 {{ markSelected.qNo || '-' }} 题</b>
                    <el-tag size="small" effect="plain">{{ typeLabel(markSelected.qType) }}</el-tag>
                    <span v-if="markSelected.sectionName" class="mark-qpanel-sub">{{ markSelected.sectionName }}</span>
                  </div>
                  <div class="mark-qpanel-score">
                    <el-tag v-if="markSelected.verdictText" size="small" :type="verdictType(markSelected.verdict)">
                      {{ markSelected.verdictText }}
                    </el-tag>
                    <b>{{ markSelected.scoreText }} 分</b>
                    <el-button link type="primary" size="small" @click="markSelectedItemId = null">收起</el-button>
                  </div>
                </div>
                <div class="mark-qpanel-label">
                  原题{{ markSelected.paperCrop ? '（试卷切图）' : '题干' }}
                  <span v-if="markSelected.paperCrop" class="mark-qpanel-tip">点击图片可全屏缩放</span>
                </div>
                <el-image v-if="markSelected.paperCrop" :key="markSelected.paperCrop" :src="markSelected.paperCrop"
                          class="mark-paper-crop" fit="contain" :preview-src-list="[markSelected.paperCrop]"
                          preview-teleported hide-on-click-modal loading="eager">
                  <template #error>
                    <div class="mark-qcrop-err">原卷切图加载失败</div>
                  </template>
                </el-image>
                <div v-if="markSelected.stem" class="mark-stem-text">{{ markSelected.stem }}</div>
                <div v-else-if="markQuestionLoading && !markSelected.paperCrop" class="mark-qpanel-empty">题干加载中…</div>
                <div v-else-if="!markSelected.paperCrop" class="mark-qpanel-empty">
                  该题未关联题库，暂无题干{{ markSelected.options.length ? '' : '与选项' }}
                </div>
                <div v-if="markSelected.options.length" class="mark-options">
                  <div v-for="o in markSelected.options" :key="o.key" class="mark-option"
                       :class="{
                         'is-correct': answerHasOption(markSelected.refRaw, o.key) && !answerHasOption(markSelected.rawStu, o.key),
                         'is-picked-ok': answerHasOption(markSelected.refRaw, o.key) && answerHasOption(markSelected.rawStu, o.key),
                         'is-picked-wrong': !answerHasOption(markSelected.refRaw, o.key) && answerHasOption(markSelected.rawStu, o.key),
                       }">
                    <span class="mark-option-key">{{ o.key }}</span>
                    <span class="mark-option-content">{{ o.content }}</span>
                    <span class="mark-option-tags">
                      <el-tag v-if="answerHasOption(markSelected.refRaw, o.key)" size="small" type="success">正确答案</el-tag>
                      <el-tag v-if="answerHasOption(markSelected.rawStu, o.key)" size="small"
                              :type="answerHasOption(markSelected.refRaw, o.key) ? 'success' : 'danger'">学生所选</el-tag>
                    </span>
                  </div>
                </div>
                <div class="mark-qpanel-label">
                  学生作答切图 <span class="mark-qpanel-tip">点击图片可全屏缩放</span>
                </div>
                <el-image :key="`${markData.gradeId}-${markSelected.paperItemId}`" :src="markSelected.cropUrl"
                          class="mark-qcrop" fit="contain" :preview-src-list="[markSelected.cropUrl]"
                          preview-teleported hide-on-click-modal loading="eager">
                  <template #error>
                    <div class="mark-qcrop-err">该区域暂无切图，请查看左侧原图</div>
                  </template>
                </el-image>
                <div class="mark-qpanel-label">学生答案</div>
                <div class="mark-stu-ans" :class="{ 'is-empty': markSelected.stuEmpty, 'is-long': markSelected.stuLong }">
                  {{ markSelected.stuText }}<span v-if="markSelected.stuSub" class="mark-stu-ans-sub">{{ markSelected.stuSub }}</span>
                </div>
                <div v-if="markSelected.fillsText" class="mark-qpanel-extra">
                  涂点识别：{{ markSelected.fillsText }}
                </div>
                <div class="mark-ref-head">
                  <span class="mark-qpanel-label">参考答案</span>
                  <el-button class="mark-ref-btn" :type="markRefOpen ? 'info' : 'success'" plain
                             @click="toggleMarkRef">
                    {{ markRefOpen ? '隐藏参考答案' : '显示参考答案' }}
                  </el-button>
                  <span class="mark-qpanel-tip">默认隐藏，便于课堂先让学生思考</span>
                </div>
                <template v-if="markRefOpen">
                  <div class="mark-ref-ans">{{ markSelected.refText }}</div>
                  <template v-if="markSelected.analysis">
                    <div class="mark-qpanel-label">解析</div>
                    <div class="mark-stem-text mark-analysis">{{ markSelected.analysis }}</div>
                  </template>
                </template>
              </div>
              <div v-else class="mark-qpanel mark-qpanel-hint">
                <div class="mark-qpanel-hint-title">点击左侧答题卡上的题目区域</div>
                <div class="mark-qpanel-hint-sub">在右侧查看原题题干选项、学生作答切图与参考答案（默认隐藏）</div>
              </div>
              <div v-if="markSections.length" class="mark-sections">
                <div class="mark-sections-title">第 {{ markData.pageIdx + 1 }} 页各大题得分</div>
                <div v-for="s in markSections" :key="s.sectionName" class="mark-section-row">
                  <span>{{ s.sectionName }}</span>
                  <b>{{ s.gotScore }} / {{ s.score }}</b>
                </div>
                <div class="mark-section-total">
                  <span>本页合计</span>
                  <b>{{ markSectionTotal.got }} / {{ markSectionTotal.full }}</b>
                </div>
              </div>
            </div>
          </div>
          <div class="mark-legend">
            <span class="mark-legend-item"><i class="mark-dot ok" /> 答对</span>
            <span class="mark-legend-item"><i class="mark-dot wrong" /> 失分（错/空白/多涂/部分分）</span>
            <span class="mark-legend-item"><i class="mark-dot warn" /> 待人工给分的主观题</span>
            <span style="color:#909399;font-size:12px">共 {{ markMarks.length }} 处标记；点击任意题目区域查看右侧讲解，改分保存后重新点开即为最新状态</span>
          </div>
        </template>
      </div>
      <template #footer>
        <el-button @click="markVisible = false">关闭</el-button>
        <el-button type="danger" plain :loading="markDeleting" @click="markDelete">
          删除这张答题卡
        </el-button>
        <el-button type="primary" :loading="markRecapturing" @click="markRecapture">
          删除并重新采集
        </el-button>
      </template>
    </el-dialog>

    <!-- 调整重新识别：修改识别答案后按标准答案重判客观题 -->
    <el-dialog v-model="recheckDlg" width="88%" top="3vh" :close-on-click-modal="false"
               :title="`调整重新识别：${recheckTitle}`">
      <div v-loading="recheckLoading">
        <el-alert type="info" :closable="false" show-icon
                  title="选择题/判断题请点「重新识别涂点」重算涂卡；主观题可点「重新OCR」。修改识别答案后点保存并重新判分。" />
        <div style="display:flex;align-items:center;gap:10px;margin:10px 0;flex-wrap:wrap">
          <span style="font-size:12px;color:#909399">共 {{ recheckRows.length }} 题，已修改 {{ recheckChangedCount }} 题</span>
          <el-button size="small" @click="recheckDlg = false">取消</el-button>
          <el-button size="small" type="primary" :loading="recheckSaving"
                     :disabled="!recheckRows.length || !recheckChangedCount" @click="saveRecheck">
            保存并重新判分
          </el-button>
        </div>
        <el-table :data="recheckRows" size="small" max-height="58vh">
          <el-table-column prop="qNo" label="题号" width="60" />
          <el-table-column prop="qType" label="题型" width="90">
            <template #default="{ row }">{{ typeLabel(row.qType) }}</template>
          </el-table-column>
          <el-table-column prop="standardAnswer" label="标准答案" min-width="100" show-overflow-tooltip />
          <el-table-column label="识别答案（可修改）" min-width="220">
            <template #default="{ row }">
              <el-input v-model="row.editAnswer" size="small" clearable placeholder="学生作答 / OCR 文本" />
              <div v-if="row.fills && Object.keys(row.fills).length" style="font-size:12px;color:#909399;margin-top:2px">
                涂点：{{ fillText(row.fills) }}
              </div>
              <div v-if="row.ocrAnswer" style="font-size:12px;color:#909399;margin-top:2px">
                OCR：{{ row.ocrAnswer }}
              </div>
            </template>
          </el-table-column>
          <el-table-column label="得分" width="100">
            <template #default="{ row }">{{ row.gotScore ?? 0 }} / {{ row.score ?? 0 }}</template>
          </el-table-column>
          <el-table-column label="作答区截图" width="110">
            <template #default="{ row }">
              <el-image v-if="row.cellCrop" :src="row.cellCrop" fit="contain"
                        style="width:76px;height:48px;background:#fafafa;border:1px solid #ebeef5;border-radius:3px"
                        :preview-src-list="[row.cellCrop]" preview-teleported />
              <span v-else style="font-size:12px;color:#c0c4cc">无</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="110">
            <template #default="{ row }">
              <el-button size="small" :loading="row._ocrLoading" @click="reocrRow(row)">
                {{ isBubbleQ(row) ? '重新识别涂点' : '重新OCR' }}
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, reactive, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import QRCode from 'qrcode'
import http, { Q_TYPE_LABELS } from '../api'
import { compressImage } from '../utils/mobile'

const route = useRoute(); const router = useRouter()
const papers = ref([]); const paperId = ref(null); const file = ref(null)
/** 多页答题卡模板：当前试卷答题卡页数与起始识别页（第几页模板） */
const sheetPageCount = ref(1); const scanPageIdx = ref(0)
/** 多页答题卡：一次可选多张扫描件，按选择顺序逐页识别并合并到同一条阅卷记录 */
const files = ref([])
const uploadRef = ref(null)
const clearPickedFiles = () => {
  files.value = []
  file.value = null
  uploadRef.value?.clearFiles?.()
}
watch(paperId, async pid => {
  scanPageIdx.value = 0
  sheetPageCount.value = 1
  clearPickedFiles()
  if (!pid) return
  try {
    const d = await http.get('/answer-sheet/list', { params: { paperId: pid, size: 1 } })
    sheetPageCount.value = Math.max(1, d?.records?.[0]?.pageCount || 1)
  } catch { /* 忽略模板页数读取失败 */ }
})
const onPickFile = f => {
  files.value.push(f.raw)
  file.value = f.raw // 兼容单页流程的禁用判断
}
const onRemoveFile = f => {
  files.value = files.value.filter(x => x !== f.raw)
  file.value = files.value[0] || null
}

function goStats() {
  router.push({ path: '/grading-stats', query: paperId.value ? { paperId: paperId.value } : {} })
}
const grading = ref(false); const result = ref(null); const records = ref([])
// 考号本地已改、尚未保存确认的行：轮询时保留本地值，避免被服务器旧值打回
const dirtyInfoIds = new Set()

// ---------- 阅卷记录筛选（考号/姓名/班级/试卷名称） ----------
const recFilter = reactive({ no: '', name: '', className: '', paperTitle: '' })
const paperTitleOf = pid => papers.value.find(p => String(p.id) === String(pid))?.title || `试卷 ${pid}`
function resetRecFilter() {
  recFilter.no = ''
  recFilter.name = ''
  recFilter.className = ''
  recFilter.paperTitle = ''
}
// 默认按考号升序：纯数字考号按数值排（2 排在 10 前），非数字按文本排，空号排最后
const recSort = ref(localStorage.getItem('examRecSort') || 'noAsc')
const saveRecSort = () => localStorage.setItem('examRecSort', recSort.value)
watch(recSort, saveRecSort)
function noKey(r) {
  const s = String(r.studentNo || '').trim()
  return /^\d+$/.test(s) ? Number(s) : s
}
function compareNo(a, b, desc) {
  const ka = noKey(a), kb = noKey(b)
  if (!String(a.studentNo || '').trim()) return 1
  if (!String(b.studentNo || '').trim()) return -1
  let c = ka === kb ? 0 : (ka > kb ? 1 : -1)
  return desc ? -c : c
}
function sortRecordsByMode(rows, mode) {
  if (mode === 'noAsc' || mode === 'noDesc') {
    return rows.slice().sort((a, b) => compareNo(a, b, mode === 'noDesc'))
  }
  if (mode === 'nameAsc') {
    return rows.slice().sort((a, b) => String(a.studentName || 'zzzz').localeCompare(String(b.studentName || 'zzzz'), 'zh'))
  }
  if (mode === 'scoreDesc' || mode === 'scoreAsc') {
    const dir = mode === 'scoreDesc' ? -1 : 1
    return rows.slice().sort((a, b) =>
      (Number(a.totalScore || 0) - Number(b.totalScore || 0)) * dir || compareNo(a, b, false))
  }
  if (mode === 'timeDesc') {
    return rows.slice().sort((a, b) => String(b.createTime || '').localeCompare(String(a.createTime || '')))
  }
  return rows.slice().sort((a, b) => Number(b.id || 0) - Number(a.id || 0))
}
const filteredRecords = computed(() => {
  const no = recFilter.no.trim().toLowerCase()
  const nm = recFilter.name.trim().toLowerCase()
  const cls = recFilter.className.trim().toLowerCase()
  const pt = recFilter.paperTitle.trim().toLowerCase()
  const rows = (records.value || []).filter(r =>
    (!no || String(r.studentNo || '').toLowerCase().includes(no)) &&
    (!nm || String(r.studentName || '').toLowerCase().includes(nm)) &&
    (!cls || String(r.className || '').toLowerCase().includes(cls)) &&
    (!pt || paperTitleOf(r.paperId).toLowerCase().includes(pt))
  )
  return sortRecordsByMode(rows, recSort.value)
})
const recClassOptions = computed(() => {
  const set = new Set((records.value || []).map(r => r.className).filter(c => c && c !== '待确认'))
  return [...set].sort((a, b) => String(a).localeCompare(String(b), 'zh'))
})

// ---------- 阅卷记录按试卷名称分组 ----------
const collapsedGroups = ref(new Set())
const recordTableKey = ref(0)
// 筛选条件变化时强制重建表格，避免分组行合并后残留空白
watch(recFilter, () => {
  recordTableKey.value++
  nextTick(() => recTableRef.value?.doLayout())
}, { deep: true })
const groupedRecords = computed(() => {
  const groups = new Map()
  for (const r of filteredRecords.value) {
    const title = paperTitleOf(r.paperId)
    if (!groups.has(title)) {
      groups.set(title, { title, count: 0, total: 0, rows: [] })
    }
    const g = groups.get(title)
    g.count++
    g.total += Number(r.totalScore || 0)
    g.rows.push(r)
  }
  const out = []
  for (const g of [...groups.values()].sort((a, b) => a.title.localeCompare(b.title, 'zh'))) {
    out.push({
      __group: true,
      groupKey: g.title,
      paperTitle: g.title,
      groupCount: g.count,
      groupTotal: Number(g.total.toFixed(1)),
    })
    if (!collapsedGroups.value.has(g.title)) out.push(...g.rows)
  }
  return out
})
watch(groupedRecords, () => nextTick(() => recTableRef.value?.doLayout()))
function isGroupCollapsed(key) { return collapsedGroups.value.has(key) }
function toggleGroup(key) {
  const s = new Set(collapsedGroups.value)
  if (s.has(key)) s.delete(key); else s.add(key)
  collapsedGroups.value = s
}
function collapseAllGroups() {
  collapsedGroups.value = new Set([...new Set(filteredRecords.value.map(r => paperTitleOf(r.paperId)))])
}
function expandAllGroups() { collapsedGroups.value = new Set() }
function recordRowKey(row) { return row.__group ? `group-${row.groupKey}` : row.id }
function recordRowClass({ row }) { return row.__group ? 'rec-group-row' : '' }
function recordSpanMethod({ row, columnIndex }) {
  if (!row.__group) return
  if (columnIndex === 0) return { rowspan: 1, colspan: 1 }
  if (columnIndex === 1) return { rowspan: 1, colspan: 12 }
  return { rowspan: 0, colspan: 0 }
}
const savingScore = ref(false)
const gradeMode = ref(localStorage.getItem('examGradeMode') || 'fast')
const saveGradeMode = () => localStorage.setItem('examGradeMode', gradeMode.value)
const narrow = ref(window.innerWidth <= 768)
const onNarrowResize = () => { narrow.value = window.innerWidth <= 768 }
const typeLabel = t => Q_TYPE_LABELS[t] || t
const verdictLabel = v => ({ CORRECT: '正确', DONE: '正确', WRONG: '错误', BLANK: '未作答', MULTI: '多涂', MANUAL: '待人工', PART: '部分分' }[v] || v)
const verdictType = v => ({ CORRECT: 'success', DONE: 'success', WRONG: 'danger', BLANK: 'info', MULTI: 'warning', MANUAL: 'warning', PART: 'warning' }[v] || 'info')

// ---------- 题干映射（答卷详情/看截图时显示题干） ----------
const stemMap = ref({})       // paperItemId -> 题干
let stemPaperId = null
async function ensureStems(paperId) {
  if (!paperId || stemPaperId === paperId) return
  stemPaperId = paperId
  stemMap.value = {}
  const d = await http.get(`/paper/${paperId}`).catch(() => null)
  const map = {}
  for (const r of d?.items || []) {
    map[r.item.id] = String(r.question?.stem || '').replace(/\s+/g, ' ').slice(0, 220)
  }
  stemMap.value = map
}
const resultStem = p => stemMap.value[p] || ''

// ---------- 原图对错标记（支持多页导航 + 各大题得分） ----------
const markVisible = ref(false)
const markFullscreen = ref(false)   // 原图弹窗全屏（课堂投屏放大观看）
function toggleMarkFullscreen() {
  if (markFullscreen.value) {
    markFullscreen.value = false
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
    return
  }
  markFullscreen.value = true
  // 同时尝试浏览器原生全屏（隐藏浏览器栏）；不支持或被拒绝时仍保持弹窗全屏
  if (!document.fullscreenElement && document.documentElement.requestFullscreen) {
    try {
      const p = document.documentElement.requestFullscreen()
      if (p && p.catch) p.catch(() => {})
    } catch { /* 仅使用弹窗全屏 */ }
  }
}
function onMarkEsc(e) {
  if (e.key === 'Escape' && markVisible.value && markFullscreen.value) {
    markFullscreen.value = false
    e.stopPropagation()
    e.preventDefault()
  }
}
function onFullscreenChange() {
  // 浏览器原生全屏被退出（如按 ESC）时，同步退出弹窗全屏
  if (!document.fullscreenElement && markFullscreen.value) markFullscreen.value = false
}
watch(markVisible, v => {
  if (!v) {
    markFullscreen.value = false
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
  }
})
const markLoading = ref(false)
const markDeleting = ref(false)
const markRecapturing = ref(false)
const markData = ref(null)    // { normImage, pages, pageIdx, pageCount, pageWidth, pageHeight, cells, verdictMap }
const resultPageIdx = ref(0)
const currentResultPage = computed(() =>
  (result.value?.pages || []).find(p => p.pageIndex === resultPageIdx.value) || null)

const markMarks = computed(() => {
  const d = markData.value
  if (!d) return []
  const texts = { CORRECT: '✓', DONE: '✓', WRONG: '错', BLANK: '空', MULTI: '多涂', MANUAL: '待判', PART: '部分分' }
  const out = []
  for (const c of d.cells || []) {
    if ((c.page || 0) !== d.pageIdx) continue
    const v = d.verdictMap[c.paperItemId]
    if (!v) continue   // 明细缺该题（旧记录）不画框
    const ok = v === 'CORRECT' || v === 'DONE'
    const bx = c.box || {}
    out.push({
      paperItemId: String(c.paperItemId),
      qNo: c.qNo,
      verdict: v,
      text: texts[v] || v,
      ok,
      warn: v === 'MANUAL',
      left: ((bx.x || 0) / d.pageWidth) * 100,
      top: (((bx.y || 0) - d.pageIdx * d.pageHeight) / d.pageHeight) * 100,
      width: ((bx.w || 0) / d.pageWidth) * 100,
      height: ((bx.h || 0) / d.pageHeight) * 100,
    })
  }
  return out
})
const markSections = computed(() => {
  const d = markData.value
  if (!d) return []
  return (d.pages || []).find(p => p.pageIndex === d.pageIdx)?.sectionScores || []
})
const markSectionTotal = computed(() => {
  const rows = markSections.value
  return {
    got: rows.reduce((n, s) => n + Number(s.gotScore || 0), 0),
    full: rows.reduce((n, s) => n + Number(s.score || 0), 0),
  }
})
function markNormImage(d, pageIdx) {
  const p = (d.pages || []).find(x => x.pageIndex === pageIdx)
  return p?.normImage || `/api/grading/${d.gradeId}/page/${pageIdx}/norm`
}
function switchMarkPage(delta) {
  const d = markData.value
  if (!d) return
  const next = d.pageIdx + delta
  if (next < 0 || next >= d.pageCount) return
  markSelectedItemId.value = null
  d.pageIdx = next
}

// ---------- 点击原图题目区域：右侧展示切分放大图、学生答案、题干选项与参考答案 ----------
const markSelectedItemId = ref(null)
const markRefOpen = ref(false)        // 参考答案默认隐藏，点击按钮才展示
const markSideRef = ref(null)
watch(markSelectedItemId, () => {
  markRefOpen.value = false
  nextTick(() => {
    if (markSideRef.value) markSideRef.value.scrollTop = 0
  })
})
const markQuestionMap = ref({})       // 当前考试：paperItemId -> 题库题干/选项/答案/解析
const markQuestionLoading = ref(false)
const markQuestionCache = new Map()   // paperId -> map，避免切学生/重开弹窗重复请求
let markQuestionPid = null

/** 按试卷乱序重排（optionOrder）后的选项列表，字母与卷面一致 */
function paperOptionsOf(q) {
  if (!q || !q.optionsRaw) return []
  let list = []
  try { list = JSON.parse(q.optionsRaw || '[]') || [] } catch { list = [] }
  if (!Array.isArray(list)) return []
  const order = q.optionOrder
  if (order) {
    try {
      const arr = JSON.parse(order)
      if (Array.isArray(arr)) {
        list = arr.map((oi, i) => ({ ...(list[oi] || {}), key: String.fromCharCode(65 + i) }))
          .filter(o => o.content !== undefined)
      }
    } catch { /* 保持原序 */ }
  }
  return list
    .map((o, i) => ({
      key: String(o?.key || String.fromCharCode(65 + i)).trim(),
      content: String(o?.content ?? '').trim(),
    }))
    .filter(o => o.content)
}
/** 题库原始答案按选项乱序映射为卷面字母答案 */
function remapPaperAnswer(ans, optionOrder) {
  const s = String(ans ?? '').trim()
  if (!optionOrder || !/^[A-Ha-h]+$/.test(s)) return s
  try {
    const arr = JSON.parse(optionOrder)
    if (!Array.isArray(arr)) return s
    return s.toUpperCase().split('').map(c => {
      const idx = c.charCodeAt(0) - 65
      const p = arr.indexOf(idx)
      return p >= 0 ? String.fromCharCode(65 + p) : c
    }).join('')
  } catch { return s }
}
/** 判断题答案统一显示为 √/×（明细里 A=正确 B=错误，题库里可能是 √/×） */
function prettyJudgeAnswer(v) {
  const s = String(v || '').trim()
  if (!s) return ''
  const u = s.toUpperCase()
  if (u === 'A' || s === '√' || s === '对' || s === '正确') return '√（正确）'
  if (u === 'B' || s === '×' || u === 'X' || s === '错' || s === '错误') return '×（错误）'
  return s
}
function answerHasOption(ans, key) {
  const s = String(ans || '').toUpperCase().replace(/[^A-Z0-9]/g, '')
  const k = String(key || '').toUpperCase().replace(/[^A-Z0-9]/g, '')
  return !!k && s.includes(k)
}
function toggleMarkRef() {
  markRefOpen.value = !markRefOpen.value
  if (markRefOpen.value) {
    // 展开后把参考答案滚动到可见位置，课堂投屏时无需再手动下拉
    nextTick(() => {
      const el = markSideRef.value?.querySelector('.mark-ref-ans')
      if (el) el.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
    })
  }
}
function selectMarkRegion(m) {
  if (!m) return
  markSelectedItemId.value = String(m.paperItemId)
}

async function loadMarkQuestions(pid) {
  if (pid == null || pid === '') { markQuestionMap.value = {}; markQuestionLoading.value = false; return }
  const key = String(pid)
  if (markQuestionCache.has(key)) {
    markQuestionMap.value = markQuestionCache.get(key)
    markQuestionLoading.value = false
    return
  }
  markQuestionPid = key
  markQuestionLoading.value = true
  const d = await http.get(`/paper/${key}`).catch(() => null)
  if (markQuestionPid !== key) return
  markQuestionLoading.value = false
  if (!d || !Array.isArray(d.items)) { markQuestionMap.value = {}; return }
  const map = {}
  for (const row of d.items) {
    const it = row?.item || {}
    if (it.id == null) continue
    const q = row?.question || null
    map[String(it.id)] = {
      qType: it.qType || q?.qType || '',
      stem: String(q?.stem || '').trim(),
      optionsRaw: q?.options || '[]',
      optionOrder: it.optionOrder || null,
      answer: q?.answer || '',
      analysis: String(q?.analysis || '').trim(),
      paperCrop: row?.paperCrop || '',
    }
  }
  markQuestionCache.set(key, map)
  if (markQuestionPid === key) markQuestionMap.value = map
}

const markSelected = computed(() => {
  const d = markData.value
  const itemId = markSelectedItemId.value
  if (!d || itemId == null) return null
  const sid = String(itemId)
  const cell = (d.cells || []).find(c => String(c.paperItemId) === sid) || null
  const detail = (d.details || []).find(x => String(x.paperItemId) === sid) || null
  const q = markQuestionMap.value[sid] || null
  const qType = detail?.qType || q?.qType || ''
  const qNo = detail?.qNo != null ? detail.qNo : (cell?.qNo ?? '')
  const verdict = d.verdictMap[sid] || detail?.verdict || ''
  const options = qType === 'CHOICE' ? paperOptionsOf(q) : []
  const rawRef = String(detail?.standardAnswer || '').trim() || remapPaperAnswer(q?.answer, q?.optionOrder)
  const refText = qType === 'JUDGE'
    ? (prettyJudgeAnswer(rawRef || q?.answer || '') || '暂无参考答案')
    : (rawRef || '暂无参考答案')
  const rawStu = String(detail?.studentAnswer || '').trim()
  let stuText = rawStu
  let stuSub = ''
  let stuEmpty = false
  if (!rawStu) {
    stuEmpty = true
    stuText = '未识别到作答文字，请以切分放大图为准'
  } else if (qType === 'JUDGE') {
    stuText = prettyJudgeAnswer(rawStu)
  } else if (qType === 'CHOICE') {
    const key = rawStu.toUpperCase()
    stuText = key
    stuSub = options.find(o => o.key.toUpperCase() === key)?.content || ''
  }
  return {
    paperItemId: sid,
    qNo,
    qType,
    sectionName: detail?.sectionName || '',
    verdict,
    verdictText: verdictLabel(verdict),
    scoreText: `${detail?.gotScore ?? 0} / ${detail?.score ?? 0}`,
    cropUrl: detail?.cellCrop || `/api/grading/${d.gradeId}/cell/${sid}`,
    options,
    stem: q?.stem || '',
    paperCrop: q?.paperCrop || '',
    analysis: q?.analysis || '',
    refRaw: rawRef,
    refText,
    rawStu,
    stuText,
    stuSub,
    stuEmpty,
    stuLong: stuText.length > 16,
    fillsText: detail?.fills && Object.keys(detail.fills).length ? fillText(detail.fills) : '',
  }
})

// 本次考试（同一试卷）学生导航：按阅卷记录当前排序（默认考号升序）排列，忽略筛选条件覆盖全部学生
const markNavPaperId = ref(null)
const markCurrentRow = ref(null)
const markNavList = computed(() => {
  const pid = markNavPaperId.value
  if (!pid) return []
  const cur = markCurrentRow.value
  let rows = (records.value || []).filter(r => String(r.paperId) === String(pid))
  if (cur && !rows.some(r => String(r.id) === String(cur.id))) rows = [...rows, cur]
  return sortRecordsByMode(rows, recSort.value)
})
const markNavIndex = computed(() => {
  const gid = markData.value?.gradeId
  if (gid == null) return -1
  return markNavList.value.findIndex(r => String(r.id) === String(gid))
})
const markPaperTitle = computed(() =>
  markData.value?.paperId ? paperTitleOf(markData.value.paperId) : '')
function switchMarkStudent(delta) {
  if (markLoading.value) return
  const list = markNavList.value
  const idx = markNavIndex.value
  const next = idx + delta
  if (idx < 0 || next < 0 || next >= list.length) return
  const row = list[next]
  openMarkById(row.id, 0, `${row.studentName || '待确认'}（${row.studentNo || '考号未识别'}）`, { fromNav: true })
}
const markNavGradeId = computed(() =>
  markData.value?.gradeId != null ? String(markData.value.gradeId) : '')
function jumpMarkStudent(val) {
  if (markLoading.value || val == null || val === '') return
  const row = markNavList.value.find(r => String(r.id) === String(val))
  if (!row || String(row.id) === String(markData.value?.gradeId)) return
  openMarkById(row.id, 0, `${row.studentName || '待确认'}（${row.studentNo || '考号未识别'}）`, { fromNav: true })
}

async function openMarkById(gradeId, pageIndex = 0, label = '', opts = {}) {
  const fromNav = !!opts.fromNav
  const prevData = markData.value
  const keepItemId = fromNav ? markSelectedItemId.value : null
  markVisible.value = true
  markLoading.value = true
  if (!fromNav) {
    markData.value = null
    markNavPaperId.value = null
    markCurrentRow.value = null
    markSelectedItemId.value = null
  }
  try {
    let d = await http.get(`/grading/${gradeId}?withCellData=false`)
    // 旧记录没有校正图：自动补生成一次（读原图按布局重新透视校正，约 1~3 秒）
    if (!d.normImage) {
      try {
        await http.post(`/grading/${gradeId}/regen-norm`)
        d = await http.get(`/grading/${gradeId}?withCellData=false`)
      } catch {
        ElMessage.warning('校正图生成失败（旧记录可能缺少原图或答题卡模板），无法显示对错标记')
        if (fromNav) { markData.value = prevData } else { markVisible.value = false }
        return
      }
      if (!d.normImage) {
        ElMessage.warning('该记录没有原图，无法生成校正图')
        if (fromNav) { markData.value = prevData } else { markVisible.value = false }
        return
      }
    }
    // 标记按「当前得分」计算：满分别标，部分分标「部分分」，主观题未改分标「待判」
    const verdictMap = {}
    for (const x of d.details || []) {
      const g = Number(x.gotScore || 0)
      const s = Number(x.score || 0)
      let v = x.verdict
      if (s > 0 && g >= s) v = 'DONE'
      else if (s > 0 && g > 0) v = 'PART'
      verdictMap[x.paperItemId] = v
    }
    const pageCount = d.pageCount || 1
    const pages = d.pages || []
    const cells = d.cells || []
    const details = d.details || []
    let pageIdx = Math.max(0, Math.min(pageCount - 1, pageIndex || 0))
    let selId = null
    if (keepItemId != null) {
      // 切换学生时保留当前选中的题目并定位到该题所在页，便于对比同一题的作答
      const cell = cells.find(c => String(c.paperItemId) === String(keepItemId))
      if (cell) {
        selId = String(keepItemId)
        pageIdx = Math.max(0, Math.min(pageCount - 1, Number(cell.page) || 0))
      }
    }
    const pid = d.grade?.paperId || paperId.value
    markNavPaperId.value = pid != null ? String(pid) : null
    markCurrentRow.value = {
      id: gradeId,
      paperId: pid,
      studentNo: d.grade?.studentNo || '',
      studentName: d.grade?.studentName || '待确认',
      totalScore: d.grade?.totalScore,
    }
    markSelectedItemId.value = selId
    markRefOpen.value = false
    markData.value = {
      gradeId,
      normImage: markNormImage({ pages, gradeId }, pageIdx),
      pages,
      pageIdx,
      pageCount,
      pageWidth: d.pageWidth || 2480,
      pageHeight: d.pageHeight || 3508,
      cells,
      details,
      verdictMap,
      paperId: pid,
      name: label || `${d.grade?.studentName || '待确认'}（${d.grade?.studentNo || '考号未识别'}）`,
    }
    loadMarkQuestions(pid)
    // 预加载所有页校正图，翻页时已就绪，避免加载延迟看起来像没切换
    for (const p of pages) {
      const src = p?.normImage || `/api/grading/${gradeId}/page/${p.pageIndex}/norm`
      const im = new Image()
      im.src = src
    }
  } catch {
    if (fromNav) {
      markData.value = prevData
    } else {
      markVisible.value = false
    }
  } finally {
    markLoading.value = false
  }
}
function openMark(row) { openMarkById(row.id, 0, `${row.studentName || '待确认'}（${row.studentNo || '考号未识别'}）`) }

/** 在原图弹窗中删除该答题卡记录（含原图与选区截图） */
async function markDelete() {
  const d = markData.value
  if (!d) return
  try {
    await ElMessageBox.confirm(
      `确定删除答题卡「${d.name}」（记录 #${d.gradeId}）？原图与选区截图将一并删除，不可恢复。`,
      '删除答题卡', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch { return }
  markDeleting.value = true
  try {
    await http.delete(`/grading/${d.gradeId}`)
    ElMessage.success('已删除该答题卡')
    seenRecordIds?.delete(String(d.gradeId))
    markSelectedItemId.value = null
    markVisible.value = false
    loadRecords()
  } catch (e) { /* 拦截器提示 */ } finally { markDeleting.value = false }
}

/** 删除后重新采集：切到该记录的试卷，清空待选文件并打开手机拍照录入（也可在上方直接上传扫描件） */
async function markRecapture() {
  const d = markData.value
  if (!d) return
  try {
    await ElMessageBox.confirm(
      `将删除答题卡「${d.name}」（记录 #${d.gradeId}）并重新采集，原成绩一并清除，是否继续？`,
      '删除并重新采集', { type: 'warning', confirmButtonText: '删除并重新采集', cancelButtonText: '取消' })
  } catch { return }
  markRecapturing.value = true
  try {
    await http.delete(`/grading/${d.gradeId}`)
    seenRecordIds?.delete(String(d.gradeId))
    if (d.paperId && String(d.paperId) !== String(paperId.value)) {
      paperId.value = d.paperId
    }
    files.value = []
    file.value = null
    markSelectedItemId.value = null
    markVisible.value = false
    loadRecords()
    openMobile()
    ElMessage.success('已删除旧答题卡，请用手机拍照或在上方选择扫描件重新采集')
  } catch (e) { /* 拦截器提示 */ } finally { markRecapturing.value = false }
}

/** 得分框回车：焦点跳到下一题，并短暂显示下一题学生作答情况供打分参考 */
const scoreRefs = []
const saveBtnRef = ref(null)
const nextHint = ref(null)
const hintStyle = ref({ left: '50%', bottom: '16px', transform: 'translateX(-50%)' })
const cellOcr = ref('')      // 下一题作答区 OCR 识别出的学生答案
const ocrLoading = ref(false)
let hintTimer = null
let hintAt = -1
let ocrSeq = 0
const hintCropUrl = ref('')       // 下一题切分快照（预加载完成后再显示，避免空白）
const hintCropLoading = ref(false)
const hintCropFailed = ref(false)
let hintCropSeq = 0
function clearHintCrop() {
  hintCropSeq++
  hintCropUrl.value = ''
  hintCropLoading.value = false
  hintCropFailed.value = false
}
function loadHintCrop(d) {
  const seq = ++hintCropSeq
  hintCropUrl.value = ''
  hintCropFailed.value = false
  // 切图按 URL 按需加载（详情接口不再内联 base64），预加载完成后再显示避免空白
  const url = d?.cellCrop || (result.value?.gradeId && d?.paperItemId
    ? `/api/grading/${result.value.gradeId}/cell/${d.paperItemId}` : '')
  hintCropLoading.value = !!url
  if (!url) return
  const img = new Image()
  img.onload = () => {
    if (seq === hintCropSeq) {
      hintCropUrl.value = url
      hintCropLoading.value = false
    }
  }
  img.onerror = () => {
    if (seq === hintCropSeq) {
      hintCropLoading.value = false
      hintCropFailed.value = true
    }
  }
  img.src = url
}
/** 异步识别下一题作答区；用序号丢弃过期结果，避免快速回车时串题 */
async function loadCellOcr(d) {
  const seq = ++ocrSeq
  cellOcr.value = ''
  ocrLoading.value = false
  if (!result.value?.gradeId || !d?.paperItemId || !d.cellCrop) return
  // 快速截图模式不对主观题作答区/按需提示做 OCR，只保留完整截图供人工判分（考生信息仍已 OCR）
  if (result.value.mode === 'fast') return
  // 阅卷时已 OCR 过的主观题直接复用，不重复请求
  if (d.ocrAnswer || d.studentAnswer) {
    cellOcr.value = d.ocrAnswer || d.studentAnswer
    return
  }
  ocrLoading.value = true
  try {
    const r = await http.get(`/grading/${result.value.gradeId}/cell/${d.paperItemId}/ocr`)
    if (seq === ocrSeq) cellOcr.value = r?.text || ''
  } catch (e) {
    // OCR 不可用/超时时保持空，人工仍可看完整截图
  } finally {
    if (seq === ocrSeq) ocrLoading.value = false
  }
}
function setScoreRef(el, i) {
  if (el) scoreRefs[i] = el
  else delete scoreRefs[i]
}
/** 浮动条贴着当前焦点得分框：优先放下方，空间不够放上方；窗口滚动/缩放时重算 */
function placeHint(i) {
  const box = scoreRefs[i]?.$el?.getBoundingClientRect?.()
  if (!box) {
    hintStyle.value = { left: '50%', bottom: '16px', transform: 'translateX(-50%)' }
    return
  }
  const w = Math.min(640, window.innerWidth - 24)
  const h = 290
  const left = Math.max(12, Math.min(box.left - 40, window.innerWidth - w - 12))
  let top = box.bottom + 10
  if (top + h > window.innerHeight) {
    const above = box.top - h - 10
    top = above >= 10 ? above : Math.max(10, Math.min(window.innerHeight - h - 10, box.bottom + 10))
  }
  hintStyle.value = { left: left + 'px', top: top + 'px' }
}
function repositionHint() {
  if (nextHint.value) placeHint(hintAt)
}
function onScoreEnter(i) {
  const details = result.value?.details || []
  const next = details[i + 1]
  if (!next) {
    // 最后一题回车：焦点跳到「保存分数修改」按钮，再按回车即保存并自动跳下一份
    nextHint.value = null
    clearHintCrop()
    ElMessage.info('已是最后一题：回车保存分数并自动跳到下一份待改答卷')
    nextTick(() => {
      saveBtnRef.value?.$el?.focus?.()
    })
    return
  }
  hintAt = i + 1
  nextHint.value = next
  loadHintCrop(next)
  placeHint(hintAt)
  loadCellOcr(next)
  clearTimeout(hintTimer)
  hintTimer = setTimeout(() => { nextHint.value = null }, 6000)   // 留足看大图与 OCR 文字的时间
  nextTick(() => {
    const comp = scoreRefs[i + 1]
    const input = comp?.$el?.querySelector?.('input')
    if (comp?.focus) { try { comp.focus() } catch (e) { /* 老版本组件无 focus */ } }
    if (input) { input.focus(); input.select() }
    placeHint(hintAt)
  })
}
watch(result, () => {
  nextHint.value = null
  clearHintCrop()
  cellOcr.value = ''
  ocrLoading.value = false
  ocrSeq++
  clearTimeout(hintTimer)
})

// ---------- 调整重新识别 ----------
const recheckDlg = ref(false); const recheckLoading = ref(false); const recheckSaving = ref(false)
const recheckGradeId = ref(null); const recheckTitle = ref(''); const recheckRows = ref([])
const recheckChangedCount = computed(() => recheckRows.value.filter(r =>
  String(r.editAnswer || '').trim() !== String(r._origAnswer || '').trim()).length)
const isBubbleQ = row => row && (row.qType === 'CHOICE' || row.qType === 'JUDGE')
const fillText = fills => Object.entries(fills || {}).map(([k, v]) => `${k}:${v}`).join('  ')

async function openRecheck(row) {
  recheckGradeId.value = row.id
  recheckTitle.value = `${row.studentName || row.studentNo || '未填写姓名'}（记录 #${row.id}）`
  recheckRows.value = []
  recheckDlg.value = true
  recheckLoading.value = true
  try {
    const d = await http.get(`/grading/${row.id}`)
    recheckRows.value = (d.details || []).map(x => {
      const original = x.studentAnswer ?? ''
      return { ...x, _origAnswer: original, editAnswer: original || x.ocrAnswer || '', _ocrLoading: false }
    })
  } catch (e) {
    recheckDlg.value = false
  } finally {
    recheckLoading.value = false
  }
}

async function reocrRow(row) {
  if (!recheckGradeId.value || !row.paperItemId) return
  row._ocrLoading = true
  try {
    if (isBubbleQ(row)) {
      const r = await http.post(`/grading/${recheckGradeId.value}/recheck-bubble/${row.paperItemId}`)
      row.editAnswer = r.studentAnswer || ''
      row.studentAnswer = row.editAnswer
      row.fills = r.fills || {}
      row.verdict = r.verdict
      row.gotScore = r.gotScore
      row._origAnswer = row.editAnswer
      ElMessage.success(`已重识别涂点：${row.editAnswer || '未涂'}，得分 ${r.gotScore}`)
      await loadRecords()
      return
    }
    const r = await http.get(`/grading/${recheckGradeId.value}/cell/${row.paperItemId}/ocr`)
    const text = String(r?.text || '').trim()
    if (!text) {
      ElMessage.warning('未识别到文字，请对照右侧截图手动填写')
      return
    }
    row.editAnswer = text
    row.ocrAnswer = text
  } finally {
    row._ocrLoading = false
  }
}

async function saveRecheck() {
  const changed = recheckRows.value.filter(r =>
    String(r.editAnswer || '').trim() !== String(r._origAnswer || '').trim())
  if (!changed.length) {
    ElMessage.info('没有修改识别答案')
    return
  }
  recheckSaving.value = true
  try {
    const id = recheckGradeId.value
    await http.post(`/grading/${id}/recheck`, changed.map(r => ({
      paperItemId: r.paperItemId,
      studentAnswer: r.editAnswer || '',
      ocrAnswer: r.ocrAnswer || r.editAnswer || '',
    })))
    ElMessage.success('识别答案已更新并重新判分')
    recheckDlg.value = false
    await loadRecords()
    if (result.value?.gradeId === id) await viewRecord(id)
  } finally {
    recheckSaving.value = false
  }
}

/** 打开一条已保存的阅卷记录：结果已入库，可在此修改任意题得分 */
async function viewRecord(id) {
  try {
    const d = await http.get(`/grading/${id}`)
    const g = d.grade || {}
    const cnt = { CORRECT: 0, WRONG: 0, BLANK: 0, MULTI: 0 }
    for (const x of d.details || []) cnt[x.verdict] = (cnt[x.verdict] || 0) + 1
    result.value = {
      gradeId: g.id, mode: g.mode, paperId: g.paperId, studentNo: g.studentNo, studentName: g.studentName, className: g.className,
      nameCrop: d.nameCrop, classCrop: d.classCrop, idCrop: d.idCrop, infoCrop: d.infoCrop,
      objectiveScore: g.objectiveScore,
      totalScore: g.totalScore, fullScore: g.fullScore, status: g.status,
      correct: cnt.CORRECT, wrong: cnt.WRONG, blank: cnt.BLANK, multi: cnt.MULTI,
      details: d.details || [],
      pageCount: d.pageCount || g.pageCount || 1, pages: d.pages || [],
      pageIndex: d.pageIndex, scannedPages: d.scannedPages || [],
      nextPageIndex: d.nextPageIndex, needNextPage: d.needNextPage, sectionScores: d.sectionScores || [],
    }
    resultPageIdx.value = 0
    ensureStems(g.paperId)
    window.scrollTo({ top: 0, behavior: 'smooth' })
  } catch (e) { /* 拦截器已提示 */ }
}

/** 焦点跳到第一题得分框（自动载入下一份后从头继续改） */
function focusFirstScore() {
  nextTick(() => {
    const comp = scoreRefs[0]
    const input = comp?.$el?.querySelector?.('input')
    if (comp?.focus) { try { comp.focus() } catch (e) { /* 老版本组件无 focus */ } }
    if (input) { input.focus(); input.select() }
  })
}

/** 保存分数修改：全量提交，后端按明细重算客观/主观/总分；保存后自动载入下一份待改答卷（从头继续） */
async function saveScores() {
  if (savingScore.value || !result.value?.gradeId) return
  savingScore.value = true
  try {
    const items = (result.value.details || [])
      .map(d => ({ paperItemId: d.paperItemId, score: Number(d.gotScore) || 0 }))
    const g = await http.post(`/grading/${result.value.gradeId}/adjust`, items)
    result.value.status = 'CONFIRMED'
    result.value.objectiveScore = g.objectiveScore
    result.value.totalScore = g.totalScore
    ElMessage.success(`分数已保存：总分 ${g.totalScore} / ${g.fullScore}`)
    await loadRecords()
    // 自动跳到下一个待改（未确认）学生的答卷，跳过已确认的；筛选范围内找完为止
    const list = filteredRecords.value
    const i = list.findIndex(r => r.id === Number(result.value.gradeId))
    for (let j = i + 1; j < list.length; j++) {
      const r = list[j]
      if (r.status !== 'CONFIRMED') {
        await viewRecord(r.id)
        focusFirstScore()
        ElMessage.info(`已载入下一份待改答卷：${r.studentName || '姓名待确认'}（${r.studentNo || '考号未识别'}），焦点已在第一题`)
        return
      }
    }
    ElMessage.success('当前筛选范围内已没有待改的答卷')
  } finally {
    savingScore.value = false
  }
}

// ---------- 手机拍照录入 ----------
const mobileDlg = ref(false); const mobileUrl = ref(''); const mobileCount = ref(0)
const qrCanvas = ref(null)
let mobileTimer = null
let seenIds = null              // 首次轮询只记录基线，之后的新记录才实时展示
const isLocalHost = computed(() =>
  ['localhost', '127.0.0.1'].includes(location.hostname))

function openMobile() {
  mobileUrl.value = `${location.origin}/m/grade?paperId=${paperId.value}`
  mobileDlg.value = true
}

async function renderQr() {
  await nextTick()
  qrCanvas.value && QRCode.toCanvas(qrCanvas.value, mobileUrl.value, { width: 220, margin: 1 })
}

function startMobilePoll() {
  renderQr()
  seenIds = null
  mobileLastId = 0
  mobileCount.value = 0
  mobileTimer = setInterval(() => { if (!document.hidden) mobilePoll() }, 3000)
  mobilePoll()
}

function stopMobilePoll() {
  clearInterval(mobileTimer)
  mobileTimer = null
}

let mobileLastId = 0

/** 轮询本试卷阅卷记录（增量）：手机端每提交一张，这里立刻拉详情展示 */
async function mobilePoll() {
  if (!paperId.value) return
  try {
    const params = { paperId: paperId.value }
    if (seenIds !== null && mobileLastId) params.afterId = mobileLastId
    const list = await http.get('/grading/list', { params })
    if (!Array.isArray(list)) return
    if (seenIds === null) {
      seenIds = new Set(list.map(r => r.id))
      mobileLastId = Math.max(0, ...list.map(r => Number(r.id) || 0))
      mobileCount.value = seenIds.size
      return
    }
    if (!list.length) return
    mobileLastId = Math.max(mobileLastId, ...list.map(r => Number(r.id) || 0))
    const fresh = list.filter(r => !seenIds.has(r.id)).sort((a, b) => Number(a.id) - Number(b.id))
    for (const r of fresh) {
      seenIds.add(r.id)
      if (seenRecordIds) seenRecordIds.add(String(r.id))
      mobileCount.value = seenIds.size
      await showMobileResult(r.id)
    }
    if (fresh.length) await loadRecords()
  } catch (e) {}
}

/** 拉取新阅卷记录详情（手机提交或后台轮询发现），直接复用页面上的「阅卷结果」区展示 */
async function showMobileResult(id) {
  try {
    const d = await http.get(`/grading/${id}`)
    const g = d.grade || {}
    const cnt = { CORRECT: 0, WRONG: 0, BLANK: 0, MULTI: 0 }
    for (const x of d.details || []) cnt[x.verdict] = (cnt[x.verdict] || 0) + 1
    result.value = {
      gradeId: g.id, mode: g.mode, paperId: g.paperId, studentNo: g.studentNo, studentName: g.studentName, className: g.className,
      nameCrop: d.nameCrop, classCrop: d.classCrop, idCrop: d.idCrop, infoCrop: d.infoCrop,
      objectiveScore: g.objectiveScore, status: g.status,
      totalScore: g.totalScore, fullScore: g.fullScore,
      correct: cnt.CORRECT, wrong: cnt.WRONG, blank: cnt.BLANK, multi: cnt.MULTI,
      details: d.details || [],
      pageCount: d.pageCount || g.pageCount || 1, pages: d.pages || [],
      pageIndex: d.pageIndex, scannedPages: d.scannedPages || [],
      nextPageIndex: d.nextPageIndex, needNextPage: d.needNextPage, sectionScores: d.sectionScores || [],
    }
    resultPageIdx.value = 0
    ensureStems(g.paperId)
    ElMessage.success(`📱 新答题卡已出分：考号 ${g.studentNo || '未识别'}，总分 ${g.totalScore} / ${g.fullScore}`)
  } catch (e) {}
}

async function doGrade() {
  grading.value = true
  const list = (files.value.length ? files.value : [file.value]).filter(Boolean)
  if (!list.length) { grading.value = false; return }
  const multi = sheetPageCount.value > 1
  // 多页答题卡：按选择顺序逐页识别，显式传入 pageIndex 套用对应页模板，
  // 同一学生的后续页传 mergeInto 合并到同一条阅卷记录；页收齐后下一张自动新建。
  // 单页答题卡：每张单独新建记录，绝不传 mergeInto，避免下一位学生被合并到上一位记录。
  let current = null
  let last = null
  let pageCursor = multi ? Math.min(scanPageIdx.value, sheetPageCount.value - 1) : 0
  let processed = 0
  try {
    for (const f of list) {
      const uploadFile = await compressImage(f, 2400, 0.9).catch(() => f)
      const fd = new FormData()
      fd.append('file', uploadFile)
      let url = `/grading/grade?paperId=${paperId.value}&mode=${gradeMode.value}`
      if (multi) {
        if (current?.gradeId != null && current.needNextPage) {
          url += `&mergeInto=${current.gradeId}&pageIndex=${current.nextPageIndex ?? pageCursor}`
        } else {
          if (current != null) pageCursor = scanPageIdx.value
          url += `&pageIndex=${pageCursor}`
        }
      } else {
        url += '&pageIndex=0'
      }
      current = await http.post(url, fd, { headers: { 'Content-Type': 'multipart/form-data' } })
      last = current
      processed++
      if (multi) pageCursor = Math.min(pageCursor + 1, sheetPageCount.value - 1)
    }
    result.value = last
    resultPageIdx.value = 0
    if (!multi && list.length > 1) {
      ElMessage.success(`阅卷完成：共 ${list.length} 张单页答题卡，已分别生成独立记录`)
    } else {
      ElMessage.success(list.length > 1 ? `阅卷完成（共 ${list.length} 页，${last.details?.length ?? 0} 题）` : '阅卷完成')
    }
    if (multi && last?.needNextPage) {
      ElMessage.warning(`请继续扫描该生第 ${(last.nextPageIndex ?? 0) + 1} 页（共 ${last.pageCount} 页）`)
    }
    // 本机刚出的分不再由轮询重复弹出
    if (result.value?.gradeId != null && seenRecordIds) {
      seenRecordIds.add(String(result.value.gradeId))
    }
    loadRecords()
  } finally {
    // 已上传成功的文件清空，避免再次点击「开始阅卷」重复上传/重复合并
    if (processed > 0) clearPickedFiles()
    grading.value = false
  }
}

/** 多页答题卡：为当前阅卷记录继续扫描下一页 */
async function onNextPageFile(f) {
  const raw = f?.raw
  if (!raw || !result.value?.gradeId) return
  grading.value = true
  try {
    const uploadFile = await compressImage(raw, 2400, 0.9).catch(() => raw)
    const fd = new FormData()
    fd.append('file', uploadFile)
    const nextIdx = result.value.nextPageIndex ?? 0
    const url = `/grading/grade?paperId=${paperId.value}&mode=${gradeMode.value}` +
      `&mergeInto=${result.value.gradeId}&pageIndex=${nextIdx}`
    const r = await http.post(url, fd, { headers: { 'Content-Type': 'multipart/form-data' } })
    result.value = r
    resultPageIdx.value = nextIdx
    if (r.needNextPage) {
      ElMessage.warning(`已收第 ${nextIdx + 1} 页，请继续扫描第 ${(r.nextPageIndex ?? 0) + 1} 页`)
    } else {
      ElMessage.success(`该生 ${r.pageCount} 页答题卡已全部扫描完成`)
    }
    if (r.gradeId != null && seenRecordIds) seenRecordIds.add(String(r.gradeId))
    loadRecords()
  } catch (e) { /* 拦截器提示 */ } finally { grading.value = false }
}

async function confirmScore() {
  const manual = (result.value.details || []).filter(d => d.verdict === 'MANUAL')
    .map(d => ({ paperItemId: d.paperItemId, score: d.gotScore }))
  await http.post(`/grading/${result.value.gradeId}/adjust`, manual)
  ElMessage.success('分数已确认')
  loadRecords()
}

// ---------- 阅卷记录删除 / 批量删除 ----------
const recTableRef = ref(null)
const recSel = ref([])

async function delRecord(row) {
  try {
    await ElMessageBox.confirm(
      `确定删除记录 #${row.id}（考号 ${row.studentNo || '未识别'}）？原图与选区截图将一并删除`,
      '删除确认', { type: 'warning' })
  } catch (e) { return }
  try {
    await http.delete(`/grading/${row.id}`)
    ElMessage.success('已删除')
    seenRecordIds?.delete(String(row.id))
    loadRecords()
  } catch (e) { /* 拦截器已提示 */ }
}

async function delRecordsBatch() {
  const ids = recSel.value.map(r => r.id)
  if (!ids.length) return
  try {
    await ElMessageBox.confirm(`确定删除选中的 ${ids.length} 条阅卷记录？原图与选区截图将一并删除`, '批量删除确认', { type: 'warning' })
  } catch (e) { return }
  try {
    const r = await http.post('/grading/batch-delete', { ids })
    ElMessage.success(`已删除 ${r.deleted ?? ids.length} 条记录`)
    ids.forEach(id => seenRecordIds?.delete(String(id)))
    recTableRef.value?.clearSelection()
    loadRecords()
  } catch (e) { /* 拦截器已提示 */ }
}

let seenRecordIds = null   // 已展示过的记录，用于发现新记录（含手机提交）后自动弹出结果
let lastMaxRecordId = 0
let pollTick = 0

async function loadRecords() {
  const list = await http.get('/grading/list').catch(() => [])
  lastMaxRecordId = Math.max(0, ...(list || []).map(r => Number(r.id) || 0))
  // 按 id 合并：本地改了考号但还没确认的行，轮询时保留本地值，避免被服务器旧值打回
  const old = new Map((records.value || []).map(r => [r.id, r]))
  records.value = (list || []).map(s => {
    const local = old.get(s.id)
    return local && dirtyInfoIds.has(s.id)
      ? { ...s, studentNo: local.studentNo, studentName: local.studentName, className: local.className }
      : s
  })
  // 班级下拉选项随记录动态更新（筛选框保留用户已选值）
  // 首次只记基线；之后每发现一条新记录就自动展示到「阅卷结果」区
  if (seenRecordIds === null) {
    seenRecordIds = new Set((list || []).map(r => String(r.id)))
    return
  }
  const fresh = (list || [])
    .filter(r => !seenRecordIds.has(String(r.id)))
    .sort((a, b) => Number(a.id) - Number(b.id))
  for (const r of fresh) {
    seenRecordIds.add(String(r.id))
    await showMobileResult(r.id)
  }
}

/** 轮询刷新：仅拉取 id 大于上次最大值的增量记录；约每分钟做一次全量刷新兜底同步其他端修改 */
async function pollRecords() {
  if (++pollTick % 12 === 0) {
    await loadRecords()
    return
  }
  const params = lastMaxRecordId ? { afterId: lastMaxRecordId } : {}
  const list = await http.get('/grading/list', { params }).catch(() => [])
  if (!Array.isArray(list) || !list.length) return
  lastMaxRecordId = Math.max(lastMaxRecordId, ...list.map(r => Number(r.id) || 0))
  const existing = new Set((records.value || []).map(r => String(r.id)))
  const freshRows = list.filter(r => !existing.has(String(r.id)))
  if (freshRows.length) {
    records.value = [...freshRows, ...(records.value || [])]
  }
  if (seenRecordIds === null) {
    seenRecordIds = new Set((records.value || []).map(r => String(r.id)))
    return
  }
  const fresh = list
    .filter(r => !seenRecordIds.has(String(r.id)))
    .sort((a, b) => Number(a.id) - Number(b.id))
  for (const r of fresh) {
    seenRecordIds.add(String(r.id))
    await showMobileResult(r.id)
  }
}

/** 补录/更正 学号、班级、姓名（失焦即保存；三者一致则阅卷统计自动合并）。返回保存后的记录 */
async function saveInfo(row) {
  const id = row.id
  dirtyInfoIds.add(id)
  try {
    const gs = await http.post(`/grading/${id}/info`, {
      studentNo: row.studentNo || '',
      className: row.className || '',
      studentName: row.studentName || '',
    })
    if (gs) {
      // 轮询可能已替换行对象，必须按 id 重新定位再写回
      const target = records.value.find(r => r.id === id)
      if (target) {
        target.studentNo = gs.studentNo ?? target.studentNo
        target.className = gs.className ?? target.className
        target.studentName = gs.studentName ?? target.studentName
      }
    }
    return gs
  } catch (e) { return null } finally { dirtyInfoIds.delete(id) }
}

// ---------- 考号修正联动 ----------
const noInputRefs = {}
function setNoRef(id, el) {
  if (el) noInputRefs[id] = el
  else delete noInputRefs[id]
}

function focusNo(id) {
  const el = noInputRefs[id]
  if (!el) return
  el.focus?.()
  const input = el.$el?.querySelector?.('input')
  input?.focus?.()
  input?.select?.()
}

/**
 * 考号框回车：保存（后端按考号查考生库回填姓名/班级，查不到则清空）→
 * 焦点与光标跳到下一个学生的考号框（全选便于直接输入）。
 * 考号截图已常驻显示在考号列中，直接对照核对，无需额外提示。
 */
async function fixNo(row) {
  // 焦点先行：回车瞬间跳到下一个考号框（本地操作零延迟），保存请求后台异步进行
  const list = filteredRecords.value
  const i = list.findIndex(x => x.id === row.id)
  const next = i >= 0 ? list[i + 1] : null
  if (next) {
    focusNo(next.id)
  }
  saveInfo(row)
}

// ---------- 导出 ----------
const exporting = ref(false)
const exportingImgs = ref(false)

async function exportExcel() {
  exporting.value = true
  try {
    const XLSX = await import('xlsx')
    const rows = filteredRecords.value.map((r, i) => [
      i + 1, (r.createTime || '').replace('T', ' ').slice(0, 19),
      r.className || '', r.studentName || '', r.studentNo || '',
      Number(r.objectiveScore) || 0, Number(r.subjectiveScore) || 0,
      Number(r.totalScore) || 0, Number(r.fullScore) || 0,
      r.status === 'CONFIRMED' ? '已确认' : '自动判分',
    ])
    const ws = XLSX.utils.aoa_to_sheet([[
      '序号', '时间', '班级', '姓名', '学号/考号', '客观题', '主观题', '总分', '满分', '状态',
    ], ...rows])
    ws['!cols'] = [{ wch: 5 }, { wch: 20 }, { wch: 10 }, { wch: 10 }, { wch: 12 },
                   { wch: 8 }, { wch: 8 }, { wch: 8 }, { wch: 8 }, { wch: 10 }]
    const wb = XLSX.utils.book_new()
    XLSX.utils.book_append_sheet(wb, ws, '阅卷记录')
    const d = new Date(); const p = n => String(n).padStart(2, '0')
    XLSX.writeFile(wb, `阅卷记录-${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}.xlsx`)
  } finally {
    exporting.value = false
  }
}

async function exportImages() {
  exportingImgs.value = true
  try {
    const JSZip = (await import('jszip')).default
    const zip = new JSZip()
    let n = 0
    for (const r of filteredRecords.value) {
      try {
        const res = await fetch(`/api/grading/${r.id}/image`)
        if (!res.ok) continue
        const blob = await res.blob()
        const name = [r.className, r.studentName && r.studentName !== '待确认' ? r.studentName : '',
                      r.studentNo || `ID${r.id}`].filter(Boolean).join('-')
        zip.file(`${name}.jpg`, blob)
        n++
      } catch (e) { /* 单张失败跳过 */ }
    }
    if (!n) { ElMessage.warning('没有可导出的答题卡原图（旧记录未保存原图）'); return }
    const blob = await zip.generateAsync({ type: 'blob' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `答题卡原图-${n}张.zip`
    a.click()
    URL.revokeObjectURL(url)
    ElMessage.success(`已导出 ${n} 张答题卡原图`)
  } finally {
    exportingImgs.value = false
  }
}

let recTimer = null

/** 试卷下拉与「答题卡」页保持一致：只列已生成答题卡的试卷 */
async function loadPapers() {
  const [all, sheets] = await Promise.all([
    http.get('/paper/list').catch(() => []),
    http.get('/answer-sheet/list?size=1000').catch(() => ({ records: [] })),
  ])
  const ids = new Set((sheets?.records || []).map(s => String(s.paperId)))
  papers.value = (all || []).filter(p => ids.has(String(p.id)))
  if (paperId.value && !papers.value.some(p => String(p.id) === String(paperId.value))) {
    paperId.value = null
  }
}

onMounted(async () => {
  await loadPapers()
  if (route.query.paperId) paperId.value = Number(route.query.paperId)
  loadRecords()
  window.addEventListener('resize', onNarrowResize)
  window.addEventListener('scroll', repositionHint, true)   // 捕获所有滚动容器，提示条跟随焦点行
  window.addEventListener('resize', repositionHint)
  window.addEventListener('keydown', onMarkEsc, true)
  document.addEventListener('fullscreenchange', onFullscreenChange)
  // 阅卷记录常驻自动刷新：手机拍照提交后，即使二维码弹窗已关闭也能看到新记录
  recTimer = setInterval(() => { if (!mobileDlg.value && !document.hidden) pollRecords() }, 5000)
})

onBeforeUnmount(() => {
  stopMobilePoll()
  clearInterval(recTimer)
  clearTimeout(hintTimer)
  window.removeEventListener('resize', onNarrowResize)
  window.removeEventListener('scroll', repositionHint, true)
  window.removeEventListener('resize', repositionHint)
  window.removeEventListener('keydown', onMarkEsc, true)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
})
</script>

<style scoped>
.rec-group-row, .rec-group-row :deep(td.el-table__cell) { background: #f0f6ff !important; }
.rec-group-head {
  display: flex; align-items: center; gap: 10px; min-width: 0;
  cursor: pointer; color: #303133; font-weight: 600;
}
.rec-group-head b { color: #409eff; white-space: nowrap; }
.rec-group-arrow { color: #909399; width: 12px; }
.rec-group-meta { color: #909399; font-size: 12px; font-weight: 400; }
.mobile-qr-box { text-align: center; }
.mobile-qr { margin: 0 auto; display: block; }
.mobile-hint { font-size: 12px; color: #909399; line-height: 1.7; margin-top: 10px; text-align: left; }
.mobile-stat { margin-top: 10px; font-size: 13px; color: #67c23a; font-weight: 600; }
/* 回车跳到下一题时短暂出现的作答参考条：fixed 跟随焦点行，滚动窗口也始终可见 */
.next-hint {
  position: fixed; z-index: 3000; width: fit-content; max-width: calc(100vw - 24px);
  max-height: calc(100vh - 20px); overflow: auto;
  display: flex; flex-direction: column; gap: 8px;
  padding: 8px 12px; font-size: 13px; color: #409eff;
  background: #ecf5ff; border: 1px solid #b3d8ff; border-radius: 6px;
  box-shadow: 0 6px 18px rgba(64, 158, 255, .25);
}
.hint-head { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.stu-ans { display: inline-block; max-width: 118px; vertical-align: middle; font-size: 12px; line-height: 1.4; white-space: pre-wrap; word-break: break-all; }
.next-hint .hint-ans { font-size: 17px; color: #303133; }
.hint-body { display: flex; gap: 12px; align-items: flex-start; }
/* 完整显示作答区截图（不裁切，按原比例缩放），点击可放大 */
.hint-img {
  width: 360px; max-width: 60vw; max-height: 260px; min-height: 80px;
  border: 1px solid #d9ecff; border-radius: 4px; background: #fff; cursor: zoom-in;
}
.hint-img-hint {
  display: flex; align-items: center; justify-content: center;
  color: #909399; font-size: 12px; cursor: default;
}
.hint-ocr { width: 210px; max-height: 260px; overflow: auto; background: #fff; border-radius: 4px; padding: 6px 8px; }

/* 原图对错标记 */
.mark-stem { margin-bottom: 8px; padding: 6px 10px; background: #f5f7fa; border-left: 3px solid #409EFF; border-radius: 4px; font-size: 13px; line-height: 1.6; }
/* 考号不在考生表时的警示样式 */
.stu-warn :deep(.el-input__inner) { color: #E6A23C; font-weight: 600; }
.mark-wrap { min-height: 200px; }
.mark-img-box { position: relative; display: inline-block; max-width: 100%; font-size: 0; }
.mark-img { max-width: 100%; max-height: 72vh; display: block; border: 1px solid #eee; border-radius: 4px; }
.mark-box {
  position: absolute; border: 2px solid #F56C6C; background: rgba(245, 108, 108, .12);
  border-radius: 3px; pointer-events: auto; cursor: pointer;
  transition: box-shadow .15s, background .15s;
}
.mark-box:hover { box-shadow: 0 0 0 2px rgba(64, 158, 255, .55); z-index: 2; }
.mark-box.mark-warn { border-color: #E6A23C; background: rgba(230, 162, 60, .12); }
.mark-box.mark-ok { border-color: #67C23A; border-width: 1px; background: rgba(103, 194, 58, .06); }
.mark-box.mark-active, .mark-box.mark-active.mark-ok, .mark-box.mark-active.mark-warn {
  border-color: #409EFF; border-width: 2px; background: rgba(64, 158, 255, .16);
  box-shadow: 0 0 0 3px rgba(64, 158, 255, .35); z-index: 3;
}
.mark-tag {
  position: absolute; top: 0; left: 0; transform: translateY(-100%);
  background: #F56C6C; color: #fff; font-size: 12px; line-height: 1;
  padding: 3px 6px; border-radius: 3px 3px 0 0; font-weight: 600;
}
.mark-box.mark-warn .mark-tag { background: #E6A23C; }
.mark-box.mark-ok .mark-tag { background: #67C23A; }
.mark-box.mark-active .mark-tag { background: #409EFF; }
.mark-legend { margin-top: 10px; display: flex; gap: 18px; align-items: center; font-size: 13px; flex-wrap: wrap; }
.mark-legend-item { display: inline-flex; align-items: center; gap: 5px; }
.mark-dot { width: 12px; height: 12px; border-radius: 3px; display: inline-block; }
.mark-dot.ok { background: rgba(103, 194, 58, .2); border: 2px solid #67C23A; }
.mark-dot.wrong { background: rgba(245, 108, 108, .3); border: 2px solid #F56C6C; }
.mark-dot.warn { background: rgba(230, 162, 60, .3); border: 2px solid #E6A23C; }
.hint-ocr-title { font-weight: 600; color: #303133; margin-bottom: 4px; }
.hint-ocr-text { color: #606266; font-size: 13px; line-height: 1.6; white-space: pre-wrap; word-break: break-all; }

/* 多页答题卡：阅卷结果逐页导航 */
.page-nav { margin-top: 12px; padding: 10px 12px; background: #f8fafc; border: 1px solid #ebeef5; border-radius: 6px; }
.page-nav-head { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; margin-bottom: 8px; }
.page-nav-list { display: flex; gap: 10px; flex-wrap: wrap; }
.page-nav-item { display: flex; flex-direction: column; align-items: center; gap: 4px; padding: 4px; border: 2px solid transparent; border-radius: 6px; cursor: pointer; font-size: 12px; color: #606266; }
.page-nav-item.active { border-color: #409EFF; background: #ecf5ff; }
.page-nav-thumb { width: 62px; height: 84px; background: #fff; border: 1px solid #dcdfe6; border-radius: 3px; cursor: zoom-in; }
.page-nav-scores { margin-top: 8px; display: flex; gap: 6px; align-items: center; flex-wrap: wrap; font-size: 12px; color: #606266; }

/* 阅卷记录：每个学生多页缩略图 */
.rec-pages { display: flex; gap: 3px; flex-wrap: wrap; }
.rec-page-item { position: relative; cursor: zoom-in; }
.rec-page-thumb { width: 38px; height: 50px; border-radius: 3px; border: 1px solid #ebeef5; }
.rec-page-no { position: absolute; right: 0; bottom: 0; background: #409EFF; color: #fff; font-size: 10px; line-height: 1; padding: 1px 3px; border-radius: 2px; }

/* 原图弹窗：学生导航 + 页导航 + 各大题得分 */
.mark-student-nav {
  display: flex; gap: 10px; align-items: center; flex-wrap: wrap;
  margin-bottom: 10px; padding: 8px 10px; background: #f5f9ff;
  border: 1px solid #d9ecff; border-radius: 6px;
}
.mark-student-pos { font-size: 13px; color: #303133; font-weight: 600; min-width: 110px; text-align: center; }
.mark-student-exam { font-size: 12px; color: #909399; }
.mark-student-jump { display: inline-flex; align-items: center; gap: 6px; }
.mark-jump-label { font-size: 12px; color: #909399; }
.mark-student-select { width: 230px; }
.mark-fullscreen-btn { margin-left: auto; }
.mark-page-nav { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 10px; }
.mark-body { display: flex; gap: 16px; align-items: flex-start; }
.mark-img-area { flex: 1 1 auto; min-width: 0; display: flex; justify-content: center; }
.mark-sections { min-width: 190px; background: #f8fafc; border: 1px solid #ebeef5; border-radius: 6px; padding: 10px 12px; }
.mark-sections-title { font-weight: 600; font-size: 13px; margin-bottom: 8px; color: #303133; }
.mark-section-row, .mark-section-total { display: flex; justify-content: space-between; gap: 16px; font-size: 13px; padding: 4px 0; border-bottom: 1px dashed #ebeef5; }
.mark-section-row span, .mark-section-total span { color: #606266; }
.mark-section-row b { color: #409EFF; }
.mark-section-total { margin-top: 4px; border-bottom: none; font-weight: 600; }
.mark-section-total b { color: #67C23A; }

/* 原图弹窗右侧：题干选项 + 学生作答切图/答案 + 参考答案（默认隐藏），课堂投屏放大展示 */
.mark-side {
  flex: 0 0 600px; max-width: 52%; max-height: 72vh; overflow-y: auto;
  display: flex; flex-direction: column; gap: 12px; padding-right: 4px;
}
.mark-side .mark-sections { min-width: 0; flex: none; }
.mark-qpanel { background: #fff; border: 1px solid #d9ecff; border-radius: 6px; padding: 14px 16px; }
.mark-qpanel :deep(.el-tag) { font-size: 14px; height: 28px; padding: 0 10px; }
.mark-qpanel-head {
  display: flex; justify-content: space-between; align-items: center;
  gap: 10px; flex-wrap: wrap; margin-bottom: 10px;
}
.mark-qpanel-title { display: flex; align-items: center; gap: 8px; font-size: 18px; color: #303133; }
.mark-qpanel-title b { font-size: 18px; }
.mark-qpanel-sub { font-size: 14px; color: #909399; }
.mark-qpanel-score { display: flex; align-items: center; gap: 8px; font-size: 16px; color: #303133; }
.mark-qpanel-score b { color: #409EFF; }
.mark-qpanel-score :deep(.el-button) { font-size: 15px; }
.mark-qpanel-label { font-size: 14px; font-weight: 600; color: #909399; margin: 14px 0 6px; }
.mark-qpanel-head .mark-qpanel-label, .mark-qpanel-label:first-child { margin-top: 0; }
.mark-qpanel-tip { font-size: 12px; font-weight: 400; color: #c0c4cc; margin-left: 6px; }
.mark-qcrop {
  display: block; width: 100%; height: auto; background: #fafafa;
  border: 1px solid #dcdfe6; border-radius: 6px; cursor: zoom-in;
}
.mark-qcrop :deep(.el-image__inner) { display: block; width: 100%; height: auto; }
.mark-paper-crop {
  display: block; width: 100%; height: auto; background: #fafafa;
  border: 1px solid #dcdfe6; border-radius: 6px; cursor: zoom-in; margin-bottom: 8px;
}
.mark-paper-crop :deep(.el-image__inner) { display: block; width: 100%; height: auto; }
.mark-qcrop-err {
  display: flex; align-items: center; justify-content: center;
  padding: 36px 12px; color: #909399; font-size: 15px; background: #fafafa;
}
.mark-stu-ans {
  font-size: 40px; font-weight: 700; color: #409EFF; line-height: 1.35;
  white-space: pre-wrap; word-break: break-word;
  background: #f5f9ff; border: 1px solid #d9ecff; border-radius: 6px; padding: 10px 14px;
}
.mark-stu-ans.is-long { font-size: 21px; line-height: 1.75; }
.mark-stu-ans.is-empty { font-size: 16px; font-weight: 400; color: #909399; }
.mark-stu-ans-sub { font-size: 20px; font-weight: 400; color: #606266; margin-left: 10px; }
.mark-qpanel-extra { margin-top: 6px; font-size: 14px; color: #909399; word-break: break-all; }
.mark-stem-text {
  font-size: 19px; line-height: 1.8; color: #303133;
  white-space: pre-wrap; word-break: break-word;
}
.mark-analysis { font-size: 18px; color: #606266; }
.mark-qpanel-empty {
  font-size: 14px; color: #909399; background: #f5f7fa;
  border-radius: 4px; padding: 8px 10px; line-height: 1.6;
}
.mark-options { margin-top: 8px; display: flex; flex-direction: column; gap: 6px; }
.mark-option {
  display: flex; align-items: flex-start; gap: 8px;
  padding: 8px 10px; border-radius: 6px; border: 1px solid transparent;
  font-size: 19px; line-height: 1.65; color: #303133;
}
.mark-option.is-correct { background: #f0f9eb; border-color: #c2e7b0; }
.mark-option.is-picked-ok { background: #f0f9eb; border-color: #67C23A; }
.mark-option.is-picked-wrong { background: #fef0f0; border-color: #fbc4c4; }
.mark-option-key { flex: none; min-width: 24px; font-size: 20px; font-weight: 700; color: #409EFF; }
.mark-option.is-picked-wrong .mark-option-key { color: #F56C6C; }
.mark-option-content { flex: 1 1 auto; min-width: 0; word-break: break-word; }
.mark-option-tags { flex: none; display: flex; gap: 4px; flex-wrap: wrap; align-items: center; }
.mark-ref-head {
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap;
  margin-top: 14px; padding-top: 12px; border-top: 1px dashed #ebeef5;
}
.mark-ref-head .mark-qpanel-label { margin: 0; font-size: 15px; color: #606266; }
.mark-ref-btn { font-size: 15px; height: 36px; padding: 0 18px; }
.mark-ref-ans {
  margin-top: 8px;
  font-size: 21px; font-weight: 600; color: #67C23A; line-height: 1.8;
  white-space: pre-wrap; word-break: break-word;
  background: #f0f9eb; border: 1px solid #e1f3d8; border-radius: 6px; padding: 10px 12px;
}
.mark-qpanel-hint {
  text-align: center; padding: 28px 16px; background: #f8fafc;
  border: 1px dashed #dcdfe6;
}
.mark-qpanel-hint-title { font-size: 17px; color: #606266; font-weight: 600; }
.mark-qpanel-hint-sub { font-size: 14px; color: #909399; margin-top: 8px; line-height: 1.6; }
/* 全屏模式下放大原图与右侧讲解区，充分利用屏幕高度且不出现外层滚动 */
.mark-wrap-full .mark-img { max-height: calc(100vh - 210px); }
.mark-wrap-full .mark-side { max-height: calc(100vh - 210px); }
.mark-wrap-full .mark-legend { display: none; }
@media (max-width: 1100px) {
  .mark-body { flex-wrap: wrap; }
  .mark-side { flex: 1 1 100%; max-width: none; max-height: none; }
}
</style>
