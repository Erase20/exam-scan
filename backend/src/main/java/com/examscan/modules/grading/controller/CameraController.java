package com.examscan.modules.grading.controller;

import com.examscan.common.R;
import com.examscan.modules.grading.service.ExifImageReader;
import com.examscan.modules.grading.service.PerspectiveCorrector;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 手机拍照取景辅助：按答题卡四角定位标记自动透视校正/裁切。
 * 复用阅卷时的 PerspectiveCorrector，保证相机端与判分端坐标一致。
 */
@RestController
@RequestMapping("/api/camera")
public class CameraController {

    private static final int PAGE_W = 2480;
    private static final int PAGE_H = 3508;
    /** 定位点离画面边缘小于 4% 时视为取景不完整：再校正只会把缺掉的部分放大 */
    private static final double EDGE_MARGIN_RATIO = 0.04;

    /**
     * 自动裁切：找到四个定位点则输出拉正后的标准 A4 页面（image/jpeg）；
     * 找不到返回 422，前端据此提示重拍，绝不静默返回未裁切的原图。
     * 无论成败都存输入原图（保留最近 10 张）用于真实样本诊断。
     */
    @PostMapping("/auto-crop")
    public ResponseEntity<?> autoCrop(@RequestParam("file") MultipartFile file) {
        BufferedImage img = read(file);
        if (img == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "无法读取图片"));
        }
        saveArchive(file, true);
        // 先判断点位是否贴边：贴边说明角标已被画面切掉，继续透视校正只会把缺失部分放大
        double[][] pts = null;
        try {
            pts = PerspectiveCorrector.detectMarkers(img, PAGE_W, PAGE_H);
        } catch (Exception e) {
            pts = null;
        }
        if (pts == null) {
            return ResponseEntity.status(422).body(Map.of("message", "未识别到四角定位点，请后退让整张卡完整入镜后重拍"));
        }
        if (tooCloseToEdge(pts, img.getWidth(), img.getHeight())) {
            return ResponseEntity.status(422).body(Map.of("message", "定位点贴着画面边缘，继续裁切会把缺失部分放大，请后退让四角完整入镜后重拍"));
        }
        BufferedImage out;
        try {
            out = PerspectiveCorrector.autoCorrect(img, PAGE_W, PAGE_H);
        } catch (Exception e) {
            return ResponseEntity.status(422).body(Map.of("message", "定位点校正失败: " + e.getMessage()));
        }
        if (out == null) {
            return ResponseEntity.status(422).body(Map.of("message", "未识别到四角定位点"));
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(out, "jpg", bos);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .header("X-Auto-Crop", "markers")
                    .body(bos.toByteArray());
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("message", "图片编码失败"));
        }
    }

    /**
     * 按前端跟踪到的四角坐标直接裁切（所见即所得，不重新检测定位点）。
     * points 格式：TLx,TLy;TRx,TRy;BLx,BLy;BRx,BRy（相对 file 原图像素）。
     */
    @PostMapping("/crop-points")
    public ResponseEntity<?> cropPoints(@RequestParam("file") MultipartFile file,
                                        @RequestParam("points") String points) {
        BufferedImage img = read(file);
        if (img == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "无法读取图片"));
        }
        double[][] pts;
        try {
            String[] quads = points.split(";");
            if (quads.length != 4) throw new IllegalArgumentException("需要 4 个点");
            pts = new double[4][2];
            for (int i = 0; i < 4; i++) {
                String[] xy = quads[i].split(",");
                pts[i][0] = Double.parseDouble(xy[0].trim());
                pts[i][1] = Double.parseDouble(xy[1].trim());
            }
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("message", "定位点坐标格式错误"));
        }
        if (tooCloseToEdge(pts, img.getWidth(), img.getHeight())) {
            return ResponseEntity.status(422).body(Map.of("message", "定位点贴边，请后退让四角完整入镜后重拍"));
        }
        BufferedImage out;
        try {
            out = PerspectiveCorrector.cropByPoints(img, pts, PAGE_W, PAGE_H);
        } catch (Exception e) {
            return ResponseEntity.status(422).body(Map.of("message", "按定位点校正失败: " + e.getMessage()));
        }
        if (out == null) {
            return ResponseEntity.status(422).body(Map.of("message", "四角定位点不合法，请重新对准后重试"));
        }
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            ImageIO.write(out, "jpg", bos);
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_JPEG)
                    .header("X-Auto-Crop", "points")
                    .body(bos.toByteArray());
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("message", "图片编码失败"));
        }
    }

    /** 实时取景：只检测四角定位点，用于相机界面显示「已锁定点位」状态 */
    @PostMapping("/detect")
    public R<Map<String, Object>> detect(@RequestParam("file") MultipartFile file) {
        BufferedImage img = read(file);
        if (img == null) {
            return R.ok(Map.of("found", false, "points", List.of()));
        }
        double[][] pts;
        try {
            pts = PerspectiveCorrector.detectMarkersPreview(img, PAGE_W, PAGE_H);
        } catch (Exception e) {
            pts = null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (pts == null) {
            out.put("found", false);
            out.put("points", List.of());
            return R.ok(out);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (double[] p : pts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("x", p[0]);
            m.put("y", p[1]);
            list.add(m);
        }
        boolean edge = tooCloseToEdge(pts, img.getWidth(), img.getHeight());
        out.put("found", !edge);
        out.put("edge", edge);
        out.put("points", edge ? List.of() : list);
        out.put("message", edge ? "定位点贴着画面边缘，请后退让整张卡完整入镜" : "");
        out.put("width", img.getWidth());
        out.put("height", img.getHeight());
        return R.ok(out);
    }

    /** 定位点贴边即视为取景不完整，不再进入放大式透视校正 */
    private static boolean tooCloseToEdge(double[][] pts, int w, int h) {
        double mx = w * EDGE_MARGIN_RATIO, my = h * EDGE_MARGIN_RATIO;
        for (double[] p : pts) {
            if (p == null || p.length < 2) return true;
            if (p[0] < mx || p[0] > w - mx || p[1] < my || p[1] > h - my) return true;
        }
        return false;
    }

    private BufferedImage read(MultipartFile file) {
        try {
            // 走 EXIF 修正读取：手机竖拍照片横向存储，不转正则四角方位全错
            return ExifImageReader.read(file.getBytes());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 把输入原图存档（保留最近 10 张），用于离线复现与算法诊断，
     * 避免没有真实样本只能盲调参数。
     */
    private void saveArchive(MultipartFile file, boolean ok) {
        try {
            java.nio.file.Path dir = java.nio.file.Paths.get("logs", "marker-fail");
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Path out = dir.resolve((ok ? "ok-" : "fail-") + System.currentTimeMillis() + ".jpg");
            java.nio.file.Files.write(out, file.getBytes());
            List<java.nio.file.Path> all = new ArrayList<>(java.nio.file.Files.list(dir).sorted().toList());
            for (int i = 0; i < all.size() - 10; i++) {
                java.nio.file.Files.deleteIfExists(all.get(i));
            }
        } catch (Exception ignored) {
        }
    }
}
