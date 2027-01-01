<template>
  <div v-if="modelValue" class="pf-overlay">
    <div class="pf-head">
      <span class="pf-title">{{ title }}</span>
      <button class="pf-close" type="button" @click="close">✕ 关闭</button>
    </div>

    <!-- 实时相机：周期检测四角定位点，锁定后拍摄即自动透视校正 -->
    <div v-if="stage === 'camera'" class="pf-body">
      <div class="pf-cam">
        <video ref="videoEl" autoplay playsinline muted></video>
        <div class="pf-cam-frame" :class="{ locked: !!markers && !edgeWarn, edge: edgeWarn }" :style="camFrameStyle">
          <span class="pf-corner tl"></span><span class="pf-corner tr"></span>
          <span class="pf-corner bl"></span><span class="pf-corner br"></span>
          <span class="pf-mid h"></span><span class="pf-mid v"></span>
        </div>
        <!-- 四点动态跟踪：绿点 + 连线四边形，所见即所得 -->
        <svg v-if="markerPoly" class="pf-quad" viewBox="0 0 100 100" preserveAspectRatio="none">
          <polygon :points="markerPoly" />
        </svg>
        <span v-for="(p, i) in markerDots" :key="i" class="pf-dot" :style="{ left: p.x + '%', top: p.y + '%' }"></span>
        <div class="pf-cam-hint" :class="{ locked: !!markers && !edgeWarn, edge: edgeWarn }">
          {{ edgeWarn ? '⚠️ 定位点贴着画面边缘，继续拍会把缺失部分放大，请后退让整张卡连同四角完整入镜'
             : autoStable ? '✓ 四角已跟踪到位，正在自动裁切…'
             : markers ? `✓ 绿点跟踪四角定位点（已稳定 ${stableCount}/${stableNeed}），稍后自动裁切`
             : hint }}
        </div>
      </div>
    </div>

    <!-- 系统相机降级：HTTP 内网等无法使用网页摄像头时，拍完仍自动按点位裁切 -->
    <div v-else-if="stage === 'fallback'" class="pf-body pf-fallback">
      <div class="pf-guide">
        <div class="pf-guide-frame" :style="{ aspectRatio: String(aspect) }">
          <span class="pf-corner tl"></span><span class="pf-corner tr"></span>
          <span class="pf-corner bl"></span><span class="pf-corner br"></span>
        </div>
      </div>
      <div class="pf-hint">{{ hint }}</div>
      <div class="pf-note">
        <template v-if="!isSecureContext">
          当前通过 HTTP 访问，浏览器禁止网页调用摄像头，所以看不到实时取景线框。
          <b>请在手机浏览器地址栏改用 https://{{ locationHost }}:8443 打开本系统</b>（自签证书，提示不安全时点「高级 → 继续访问」），
          再进入拍照即可看到绿色线框与水平参考线。也可以先用系统相机拍下整页，系统仍会自动识别四角定位点并校正裁切。
        </template>
        <template v-else>
          当前浏览器不支持网页实时取景。用系统相机拍下整页后，
          系统会自动识别四角定位点并校正裁切，无需手动拖框。
        </template>
      </div>
    </div>

    <!-- 裁切后确认：先看结果再决定是否进入识别队列 -->
    <div v-else-if="stage === 'confirm'" class="pf-body pf-adjust">
      <div ref="stageEl" class="pf-stage" :style="stageStyle">
        <img :src="photoUrl" class="pf-photo" alt="裁切结果预览" draggable="false" />
      </div>
      <div class="pf-status ok">✓ 已按四角定位点校正裁切，请确认四角完整后使用</div>
    </div>

    <!-- 自动处理 / 未识别到点位 -->
    <div v-else class="pf-body pf-adjust">
      <div ref="stageEl" class="pf-stage" :style="stageStyle">
        <img :src="photoUrl" class="pf-photo" alt="照片" draggable="false" />
        <div class="pf-fixed-frame">
          <span class="pf-corner tl"></span><span class="pf-corner tr"></span>
          <span class="pf-corner bl"></span><span class="pf-corner br"></span>
        </div>
      </div>
      <div v-if="stage === 'processing'" class="pf-status">⏳ 正在按四角定位点自动校正并裁切…</div>
      <template v-else>
        <div class="pf-warn">{{ cropError || '⚠️ 未识别到四角定位点，请让整张答题卡完整进入线框、避免反光和遮挡后重拍' }}</div>
        <div v-if="qualityWarn" class="pf-warn">⚠️ {{ qualityWarn }}</div>
        <div class="pf-hint">也可直接使用整图（不做校正），但识别准确率可能下降。</div>
      </template>
    </div>

    <div class="pf-bar">
      <template v-if="stage === 'camera'">
        <button class="pf-btn primary" type="button" :disabled="requireMarkers && (!markers || edgeWarn)" @click="captureFrame">📸 立即裁切</button>
        <button v-if="autoEnabled && requireMarkers" class="pf-btn" type="button" @click="autoEnabled = false">暂停自动</button>
        <button v-else-if="requireMarkers" class="pf-btn" type="button" @click="resumeAuto">恢复自动跟踪</button>
        <button class="pf-btn" type="button" @click="toFallback">改用系统相机</button>
      </template>
      <template v-else-if="stage === 'fallback'">
        <button class="pf-btn primary" type="button" @click="openSystemCamera">📷 拍照（自动裁切）</button>
        <button class="pf-btn" type="button" @click="openAlbum">从相册选择</button>
      </template>
      <template v-else-if="stage === 'confirm'">
        <button class="pf-btn primary" type="button" @click="confirmCropped">✓ 确认使用并排队</button>
        <button class="pf-btn" type="button" @click="resetCapture">重拍</button>
        <button class="pf-btn" type="button" @click="useWhole">使用整图</button>
      </template>
      <template v-else-if="stage === 'processing'">
        <button class="pf-btn" type="button" @click="close">取消</button>
      </template>
      <template v-else>
        <button class="pf-btn primary" type="button" @click="resetCapture">重拍</button>
        <button class="pf-btn" type="button" @click="retryAuto">重新检测</button>
        <button class="pf-btn" type="button" @click="useWhole">使用整图</button>
      </template>
    </div>

    <input ref="camInput" type="file" accept="image/*" capture="environment" hidden @change="onFilePicked" />
    <input ref="albumInput" type="file" accept="image/*" hidden @change="onFilePicked" />
  </div>
</template>

<script setup>
import { ref, computed, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  title: { type: String, default: '拍照' },
  hint: { type: String, default: '请将整张页面放入线框内，四角定位点不要被遮挡，尽量正对、避免倾斜和反光' },
  // 取景框宽高比，A4 竖版约 0.707
  aspect: { type: Number, default: 0.707 },
  // false 表示没有定位点也自动使用整图（拍照传卷等普通试卷场景）
  requireMarkers: { type: Boolean, default: true },
  // true 表示四角绿点稳定跟踪到位后自动按跟踪点裁切（无需手动点拍摄）
  autoCrop: { type: Boolean, default: true },
})
const emit = defineEmits(['update:modelValue', 'confirm'])

const stage = ref('fallback')           // camera | fallback | processing | failed
const isSecureContext = typeof window !== 'undefined' && window.isSecureContext
const locationHost = typeof window !== 'undefined' ? window.location.hostname : ''
const videoEl = ref(null)
const stageEl = ref(null)
const camInput = ref(null)
const albumInput = ref(null)
const photoUrl = ref(null)
const photoFile = ref(null)
const croppedFile = ref(null)
const croppedUrl = ref(null)
const photoSize = ref(null)
const camFrameStyle = ref({})
const stagePx = ref({ w: 320, h: 452 })
const qualityWarn = ref('')
const edgeWarn = ref(false)   // 定位点贴边：继续校正只会放大已裁掉的部分
const cropError = ref('')     // 自动裁切失败的具体原因
const markers = ref(null)       // 当前检测到的 4 个绿点（帧内像素坐标）
const markerDots = ref([])      // 绿点显示位置（百分比）
const markerPoly = ref('')      // 四点连线四边形（SVG polygon points）
const autoEnabled = ref(props.autoCrop)
const stableCount = ref(0)      // 连续稳定检测到四点的次数
const autoStable = ref(false)   // 已跟踪到位，正在自动裁切
const stableNeed = 3            // 连续 N 次稳定即自动裁切
let lastPts = null
let lastFrameBlob = null
let cropInFlight = false

let stream = null
let cameraSeq = 0
let detectTimer = null
let detecting = false

const visible = computed({
  get: () => props.modelValue,
  set: v => emit('update:modelValue', v),
})
const stageStyle = computed(() => ({
  width: `${stagePx.value.w}px`,
  height: `${stagePx.value.h}px`,
}))

/** 绿框必须贴合 video 实际显示区域（object-fit:contain 会有留白），否则用户以为拍全了，角标其实被画面边缘切掉 */
function updateCamFrame() {
  const v = videoEl.value
  if (!v || !v.videoWidth || !v.clientWidth) {
    camFrameStyle.value = {}
    return
  }
  const cw = v.clientWidth, ch = v.clientHeight
  const s = Math.min(cw / v.videoWidth, ch / v.videoHeight)
  const dw = v.videoWidth * s, dh = v.videoHeight * s
  const ox = (cw - dw) / 2, oy = (ch - dh) / 2
  let h = dh * 0.9
  let w = h * props.aspect
  if (w > dw * 0.9) { w = dw * 0.9; h = w / props.aspect }
  camFrameStyle.value = {
    left: `${Math.round(ox + (dw - w) / 2)}px`,
    top: `${Math.round(oy + (dh - h) / 2)}px`,
    width: `${Math.round(w)}px`,
    height: `${Math.round(h)}px`,
    transform: 'none',
    maxWidth: 'none',
  }
}

function close() { visible.value = false }

function stopStream() {
  stream?.getTracks().forEach(t => t.stop())
  stream = null
}
function stopDetect() {
  if (detectTimer) clearTimeout(detectTimer)
  detectTimer = null
  detecting = false
}

function cleanup() {
  cameraSeq++
  stopDetect()
  stopStream()
  if (croppedUrl.value) URL.revokeObjectURL(croppedUrl.value)
  if (photoUrl.value && photoUrl.value !== croppedUrl.value) URL.revokeObjectURL(photoUrl.value)
  photoUrl.value = null
  photoFile.value = null
  croppedFile.value = null
  croppedUrl.value = null
  photoSize.value = null
  camFrameStyle.value = {}
  qualityWarn.value = ''
  edgeWarn.value = false
  cropError.value = ''
  resetTracking()
  stage.value = 'fallback'
}

function resetTracking() {
  markers.value = null
  markerDots.value = []
  markerPoly.value = ''
  stableCount.value = 0
  autoStable.value = false
  lastPts = null
  lastFrameBlob = null
  cropInFlight = false
}

watch(() => props.modelValue, async v => {
  if (v) {
    cleanup()
    await openCamera()
  } else {
    cleanup()
  }
})

/** 优先用网页相机实时取景；HTTP 内网/无权限时自动降级为系统相机 */
async function openCamera() {
  const seq = ++cameraSeq
  if (!navigator.mediaDevices?.getUserMedia) {
    stage.value = 'fallback'
    return
  }
  try {
    // 权限弹窗一直不响应时不能让用户卡住，4 秒后直接降级为系统相机
    const s = await Promise.race([
      navigator.mediaDevices.getUserMedia({
        audio: false,
        video: { facingMode: { ideal: 'environment' }, width: { ideal: 1920 }, height: { ideal: 2560 } },
      }),
      new Promise((_, reject) => setTimeout(() => reject(new Error('相机启动超时')), 4000)),
    ])
    if (seq !== cameraSeq) {
      s.getTracks().forEach(t => t.stop())
      return
    }
    stream = s
    stage.value = 'camera'
    await nextTick()
    if (videoEl.value) {
      videoEl.value.srcObject = stream
      await videoEl.value.play().catch(() => {})
      updateCamFrame()
    }
    startDetect()
  } catch (e) {
    if (seq !== cameraSeq) return
    stopStream()
    stage.value = 'fallback'
  }
}

/** 实时取景时周期检测四角定位点，线框上打点显示锁定状态 */
function scheduleDetect(delay) {
  if (detectTimer) clearTimeout(detectTimer)
  if (stage.value !== 'camera' || cropInFlight) { detectTimer = null; return }
  detectTimer = setTimeout(() => { doDetect() }, delay)
}

function startDetect() {
  stopDetect()
  scheduleDetect(0)
}

/** 四点相对上一帧是否稳定（归一化位移 < 1.5%，容忍手轻微抖动） */
function ptsStable(pts, prev) {
  if (!prev || prev.length !== pts.length) return false
  for (let i = 0; i < pts.length; i++) {
    if (Math.hypot(pts[i].x - prev[i].x, pts[i].y - prev[i].y) > 18) return false
  }
  return true
}

async function doDetect() {
  if (detecting || cropInFlight || stage.value !== 'camera') return
  const v = videoEl.value
  if (!v || !v.videoWidth || document.hidden) { scheduleDetect(600); return }
  updateCamFrame()
  detecting = true
  let ok = false
  let found = false
  try {
    // 900px 仍在后端严格参数实测可稳定锁定的 700/1200/3072px 区间内，
    // 相比 1200px 少约 44% 像素，移动端实时检测编码与上传开销明显下降。
    const scale = Math.min(1, 900 / Math.max(v.videoWidth, v.videoHeight))
    const c = document.createElement('canvas')
    c.width = Math.max(1, Math.round(v.videoWidth * scale))
    c.height = Math.max(1, Math.round(v.videoHeight * scale))
    c.getContext('2d').drawImage(v, 0, 0, c.width, c.height)
    const blob = await new Promise(r => c.toBlob(r, 'image/jpeg', 0.78))
    if (!blob) return
    lastFrameBlob = blob
    const fd = new FormData()
    fd.append('file', blob, 'frame.jpg')
    const resp = await fetch('/api/camera/detect', { method: 'POST', body: fd })
    if (!resp.ok) throw new Error('detect failed')
    const j = await resp.json()
    ok = true
    const edge = !!j?.data?.edge
    edgeWarn.value = edge
    const pts = j?.data?.found && !edge ? j.data.points : null
    markers.value = pts
    if (pts && pts.length === 4) {
      found = true
      // 绿点/连线映射到 video 实际显示区域（object-fit: contain 含留白偏移）
      const cw = v.clientWidth || v.videoWidth
      const ch = v.clientHeight || v.videoHeight
      const s = Math.min(cw / c.width, ch / c.height)
      const dw = c.width * s, dh = c.height * s
      const ox = (cw - dw) / 2, oy = (ch - dh) / 2
      markerDots.value = pts.map(p => ({
        x: ((ox + (p.x / c.width) * dw) / cw) * 100,
        y: ((oy + (p.y / c.height) * dh) / ch) * 100,
      }))
      markerPoly.value = markerDots.value.map(p => `${p.x},${p.y}`).join(' ')
      // 连续稳定计数：四角绿点稳定到位后按这四点自动裁切（所见即所得）
      stableCount.value = ptsStable(pts, lastPts) ? stableCount.value + 1 : 1
      lastPts = pts
      if (props.requireMarkers && autoEnabled.value && stableCount.value >= stableNeed) {
        autoCropFromTracked(blob, pts)
      }
    } else {
      markerDots.value = []
      markerPoly.value = ''
      stableCount.value = 0
      lastPts = null
      lastFrameBlob = null
    }
  } catch (e) {
    edgeWarn.value = false
    markers.value = null
    markerDots.value = []
    markerPoly.value = ''
    stableCount.value = 0
    lastPts = null
    lastFrameBlob = null
  } finally {
    detecting = false
    // 自适应节奏：已锁定点位时稍慢、搜索时较慢、失败时退避，页面不可见时不空转
    if (stage.value === 'camera' && !cropInFlight) {
      scheduleDetect(!ok || document.hidden ? 1200 : (found ? 800 : 600))
    }
  }
}

/**
 * 按跟踪到的四角绿点直接裁切：把当前检测帧与这四点一起发后端，
 * 后端不再重新检测，直接用这四点做透视校正，所见即所得，解决二次检测导致的裁切不准。
 */
async function autoCropFromTracked(blob, pts) {
  if (cropInFlight) return
  cropInFlight = true
  autoStable.value = true
  stopDetect()
  stopStream()
  if (photoUrl.value) URL.revokeObjectURL(photoUrl.value)
  photoFile.value = new File([blob], `tracked-${Date.now()}.jpg`, { type: 'image/jpeg' })
  photoUrl.value = URL.createObjectURL(photoFile.value)
  stage.value = 'processing'
  try {
    const fd = new FormData()
    fd.append('file', photoFile.value, 'frame.jpg')
    fd.append('points', pts.map(p => `${p.x},${p.y}`).join(';'))
    const resp = await fetch('/api/camera/crop-points', { method: 'POST', body: fd })
    cropError.value = ''
    let cropped = null
    if (resp.ok) {
      const b = await resp.blob()
      if (b && b.size) cropped = new File([b], `auto-crop-${Date.now()}.jpg`, { type: 'image/jpeg' })
    } else {
      try { cropError.value = (await resp.json())?.message || '' } catch { /* 保留通用提示 */ }
    }
    if (cropped) {
      showConfirm(cropped)
      return
    }
  } catch (e) { /* 网络异常按下面兜底 */ }
  stage.value = 'failed'
}

function toFallback() {
  stopDetect()
  stopStream()
  stage.value = 'fallback'
}

function openSystemCamera() { camInput.value?.click() }
function openAlbum() { albumInput.value?.click() }

function captureFrame() {
  const v = videoEl.value
  if (!v || !v.videoWidth) return
  if (props.requireMarkers && !markers.value) return
  // 手动点「立即裁切」时同样优先按已跟踪的绿点裁切，保证所见即所得
  if (props.requireMarkers && lastFrameBlob && lastPts && lastPts.length === 4) {
    autoCropFromTracked(lastFrameBlob, lastPts)
    return
  }
  // 直接按上传目标尺寸（长边 2000px、质量 0.85）编码，省掉提交前的二次解码压缩，上传更快
  const maxSide = 2000
  const scale = Math.min(1, maxSide / Math.max(v.videoWidth, v.videoHeight))
  const c = document.createElement('canvas')
  c.width = Math.round(v.videoWidth * scale)
  c.height = Math.round(v.videoHeight * scale)
  c.getContext('2d').drawImage(v, 0, 0, c.width, c.height)
  c.toBlob(b => {
    if (b) usePhoto(new File([b], `camera-${Date.now()}.jpg`, { type: 'image/jpeg' }))
  }, 'image/jpeg', 0.85)
}

async function onFilePicked(e) {
  const file = e.target.files?.[0]
  e.target.value = ''
  if (!file) return
  // 相册/系统相机的照片常带 EXIF 方向标记（竖拍横存储），后端不解析 EXIF——
  // 先在前端转正再上传，避免四角定位因方向错误而倾斜
  try {
    const bmp = await createImageBitmap(file, { imageOrientation: 'from-image' })
    // 后端自动裁切会统一输出 A4 标准页，原图无需保留 4000px+ 全分辨率：
    // 转正时顺带限制长边 2400px、质量 0.85，避免手机端大图二次编码卡顿与上传慢
    const scale = Math.min(1, 2400 / Math.max(bmp.width, bmp.height))
    const c = document.createElement('canvas')
    c.width = Math.max(1, Math.round(bmp.width * scale))
    c.height = Math.max(1, Math.round(bmp.height * scale))
    c.getContext('2d').drawImage(bmp, 0, 0, c.width, c.height)
    bmp.close?.()
    const blob = await new Promise(res => c.toBlob(res, 'image/jpeg', 0.85))
    usePhoto(blob ? new File([blob], file.name || `photo-${Date.now()}.jpg`, { type: 'image/jpeg' }) : file)
  } catch (err) {
    usePhoto(file) // createImageBitmap 不支持时退回原图
  }
}

/** 按屏幕可用空间等比缩放预览区 */
function fitStage(w, h) {
  const ca = w / h
  const maxW = Math.max(160, window.innerWidth - 16)
  const maxH = Math.max(180, window.innerHeight - 210)
  let sw = Math.min(maxW, maxH * ca)
  let sh = sw / ca
  if (sh > maxH) { sh = maxH; sw = sh * ca }
  stagePx.value = { w: Math.round(sw), h: Math.round(sh) }
}
function onResize() {
  if (photoSize.value) fitStage(photoSize.value.w, photoSize.value.h)
  updateCamFrame()
}
onMounted(() => window.addEventListener('resize', onResize))

/** 亮度/对比度粗检，仅在未识别到点位时用于提示重拍 */
function checkQuality(img) {
  try {
    const c = document.createElement('canvas')
    c.width = 64; c.height = 64
    const ctx = c.getContext('2d')
    ctx.drawImage(img, 0, 0, 64, 64)
    const d = ctx.getImageData(0, 0, 64, 64).data
    let sum = 0, sum2 = 0
    const n = 64 * 64
    for (let i = 0; i < d.length; i += 4) {
      const g = (d[i] + d[i + 1] + d[i + 2]) / 3
      sum += g; sum2 += g * g
    }
    const mean = sum / n
    const variance = sum2 / n - mean * mean
    const msgs = []
    if (mean < 55) msgs.push('画面偏暗')
    if (mean > 210) msgs.push('画面过亮或有反光')
    if (variance < 100) msgs.push('画面对比度偏低，可能模糊')
    qualityWarn.value = msgs.length ? `${msgs.join('、')}，建议在光线充足处重拍` : ''
  } catch (e) {
    qualityWarn.value = ''
  }
}

/** 调用后端按四角定位点自动透视校正，返回可直接上传的 JPEG */
async function autoCrop(file) {
  const fd = new FormData()
  fd.append('file', file, file.name || 'photo.jpg')
  const resp = await fetch('/api/camera/auto-crop', { method: 'POST', body: fd })
  cropError.value = ''
  if (!resp.ok) {
    try {
      const j = await resp.json()
      cropError.value = j?.message || ''
    } catch (e) { /* 非 JSON 错误保留通用提示 */ }
    return null
  }
  const blob = await resp.blob()
  if (!blob || !blob.size) return null
  return new File([blob], `auto-crop-${Date.now()}.jpg`, { type: 'image/jpeg' })
}

/** 拍照/选图后全自动处理：成功直接回传，不出现任何手动裁切界面 */
async function usePhoto(file) {
  stopDetect()
  stopStream()
  if (photoUrl.value) URL.revokeObjectURL(photoUrl.value)
  photoUrl.value = URL.createObjectURL(file)
  photoFile.value = file
  const img = new Image()
  img.onload = async () => {
    photoSize.value = { w: img.naturalWidth, h: img.naturalHeight }
    fitStage(img.naturalWidth, img.naturalHeight)
    checkQuality(img)
    stage.value = 'processing'
    try {
      const cropped = await autoCrop(file)
      if (cropped) {
        showConfirm(cropped)
        return
      }
    } catch (e) { /* 网络异常按下面兜底 */ }
    if (!props.requireMarkers) {
      emit('confirm', file)   // 普通试卷没有定位点，自动使用整图
      close()
      return
    }
    stage.value = 'failed'
  }
  img.onerror = () => { stage.value = 'failed' }
  img.src = photoUrl.value
}

/** 裁切成功后先看预览，用户点「确认使用」才进入识别队列 */
function showConfirm(file) {
  if (croppedUrl.value) URL.revokeObjectURL(croppedUrl.value)
  if (photoUrl.value && photoUrl.value !== croppedUrl.value) URL.revokeObjectURL(photoUrl.value)
  croppedFile.value = file
  croppedUrl.value = URL.createObjectURL(file)
  photoUrl.value = croppedUrl.value
  const img = new Image()
  img.onload = () => {
    photoSize.value = { w: img.naturalWidth, h: img.naturalHeight }
    fitStage(img.naturalWidth, img.naturalHeight)
    stage.value = 'confirm'
  }
  img.onerror = () => {
    photoSize.value = null
    stage.value = 'confirm'
  }
  img.src = photoUrl.value
}

function confirmCropped() {
  if (croppedFile.value) emit('confirm', croppedFile.value)
  close()
}

function retryAuto() {
  if (photoFile.value) usePhoto(photoFile.value)
}

function useWhole() {
  if (photoFile.value) emit('confirm', photoFile.value)
  close()
}

function resetCapture() {
  if (croppedUrl.value) URL.revokeObjectURL(croppedUrl.value)
  if (photoUrl.value && photoUrl.value !== croppedUrl.value) URL.revokeObjectURL(photoUrl.value)
  photoUrl.value = null
  photoFile.value = null
  croppedFile.value = null
  croppedUrl.value = null
  photoSize.value = null
  qualityWarn.value = ''
  edgeWarn.value = false
  cropError.value = ''
  resetTracking()
  autoEnabled.value = props.autoCrop
  openCamera()
}

function resumeAuto() {
  resetTracking()
  autoEnabled.value = true
  if (stage.value === 'camera') startDetect()
}

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
  cleanup()
})
</script>

<style scoped>
.pf-overlay {
  position: fixed; inset: 0; z-index: 3000; background: #000; color: #fff;
  display: flex; flex-direction: column;
}
.pf-head {
  flex-shrink: 0; display: flex; align-items: center; justify-content: space-between;
  padding: 10px 14px; font-size: 15px; background: rgba(0, 0, 0, .85);
}
.pf-title { font-weight: 600; }
.pf-close, .pf-btn {
  border: 0; border-radius: 8px; font-size: 14px; font-family: inherit; cursor: pointer;
  background: rgba(255, 255, 255, .16); color: #fff; padding: 9px 14px;
}
.pf-body { flex: 1; min-height: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; overflow: hidden; }
.pf-cam { position: relative; width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; }
.pf-cam video { width: 100%; height: 100%; object-fit: contain; }
.pf-cam-frame {
  position: absolute; left: 50%; top: 50%; transform: translate(-50%, -50%);
  height: 82%; max-width: 86%; border: 1px solid rgba(255, 255, 255, .7);
  box-shadow: 0 0 0 9999px rgba(0, 0, 0, .45);
}
.pf-cam-frame.locked { border-color: #4cd964; }
.pf-cam-frame.edge { border-color: #f5a623; }
.pf-cam-hint, .pf-hint {
  position: absolute; bottom: 10px; left: 10px; right: 10px; text-align: center;
  font-size: 12px; line-height: 1.6; color: #fff; text-shadow: 0 1px 3px #000;
}
.pf-cam-hint.locked { color: #4cd964; font-weight: 600; }
.pf-cam-hint.edge { color: #ffd591; font-weight: 600; }
.pf-dot {
  position: absolute; width: 14px; height: 14px; margin: -7px 0 0 -7px;
  border-radius: 50%; background: #4cd964; box-shadow: 0 0 0 2px #fff, 0 0 8px rgba(76, 217, 100, .9);
  z-index: 2;
}
.pf-quad {
  position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; z-index: 1;
}
.pf-quad polygon {
  fill: rgba(76, 217, 100, .08); stroke: #4cd964; stroke-width: .35;
  stroke-dasharray: 1.2 .8;
}
.pf-fallback { position: relative; padding: 12px; }
.pf-hint { position: static; margin-top: 10px; text-shadow: none; }
.pf-guide { width: 100%; flex: 1; min-height: 180px; display: flex; align-items: center; justify-content: center; }
.pf-guide-frame {
  position: relative; height: 74%; max-width: 80%; border: 2px dashed rgba(255, 255, 255, .85);
  border-radius: 4px; background: rgba(255, 255, 255, .05);
}
.pf-note { font-size: 12px; line-height: 1.7; color: #d0d0d0; margin-top: 6px; text-align: center; }
.pf-corner { position: absolute; width: 26px; height: 26px; border: 3px solid #4cd964; }
/* 水平/垂直参考虚线：辅助对准答题卡的水平位置 */
.pf-mid { position: absolute; background: rgba(76, 217, 100, .55); }
.pf-mid.h { left: 6%; right: 6%; top: 50%; height: 1px; background-image: linear-gradient(rgba(76,217,100,.75) 50%, transparent 50%); background-size: 100% 6px; height: 6px; background-color: transparent; }
.pf-mid.v { top: 6%; bottom: 6%; left: 50%; width: 6px; background-image: linear-gradient(90deg, rgba(76,217,100,.75) 50%, transparent 50%); background-size: 6px 100%; background-color: transparent; }
.pf-corner.tl { left: -3px; top: -3px; border-right: 0; border-bottom: 0; }
.pf-corner.tr { right: -3px; top: -3px; border-left: 0; border-bottom: 0; }
.pf-corner.bl { left: -3px; bottom: -3px; border-right: 0; border-top: 0; }
.pf-corner.br { right: -3px; bottom: -3px; border-left: 0; border-top: 0; }
.pf-adjust { position: relative; padding: 8px 8px 0; }
.pf-stage { position: relative; background: #111; margin: 0 auto; overflow: hidden; }
.pf-photo { display: block; width: 100%; height: 100%; }
.pf-fixed-frame {
  position: absolute; left: 7.5%; top: 5%; width: 85%; height: 90%;
  border: 1px dashed rgba(255, 255, 255, .55); pointer-events: none;
}
.pf-status { font-size: 13px; color: #4cd964; margin-top: 10px; text-align: center; }
.pf-warn { font-size: 12px; color: #ffd591; background: rgba(250, 140, 22, .18); padding: 6px 8px; border-radius: 6px; margin-top: 6px; }
.pf-adjust .pf-hint { color: #ddd; }
.pf-bar {
  flex-shrink: 0; display: flex; gap: 8px; flex-wrap: wrap; justify-content: center;
  padding: 10px; background: rgba(0, 0, 0, .9);
}
.pf-btn.primary { background: #409eff; font-weight: 600; }
.pf-btn:disabled { opacity: .42; cursor: not-allowed; }
.pf-status.ok { color: #4cd964; font-weight: 600; }
</style>
