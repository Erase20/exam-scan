package com.examscan.modules.grading.service;

import lombok.extern.slf4j.Slf4j;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 答题卡透视校正（纯 Java 实现，无原生依赖）
 *
 * 扫描/拍照的答题卡常有旋转与梯形变形，按模板坐标直接取涂点会错位。
 * 做法：
 *  1. 在图像上找四个角的实心方块定位标记（连通域 + 面积/长宽比过滤）
 *  2. 求单应矩阵（4 点 -> 4 点，解 8 元线性方程组）
 *  3. 逆向映射每个目标像素，双线性插值采样，输出标准尺寸图像
 *
 * 找不到 4 个标记时退化为"等比缩放 + 居中"，保证流程不中断。
 */
@Slf4j
public class PerspectiveCorrector {

    /** 四边缩放一致性惩罚系数：同一张卡的四条边应处于近似相同的缩放场 */
    private static final double EDGE_SCALE_PENALTY = 2.0;

    /** 目标图中定位标记的中心坐标（与模板一致） */
    public static BufferedImage normalize(BufferedImage src, int pageW, int pageH, Map<?, ?> layout) {
        src = trimToSinglePage(src, pageW, pageH);
        try {
            double[][] tgt = targetMarkerCenters(layout, pageW, pageH);
            double[][] srcPts = findMarkerCenters(src, pageW, pageH);
            if (srcPts != null) {
                // 相机端已按四角裁切成标准页时不再施加第二次单应变换：
                // 检测噪声（1~3px）会被放大成轻微剪切，且再 warp 一次纯属重复重采样。
                if (alreadyNormalized(srcPts, tgt, src.getWidth(), src.getHeight(), pageW, pageH)) {
                    log.info("已是标准校正页，跳过二次透视校正");
                    return scaleFit(src, pageW, pageH);
                }
                double[] h = solveHomography(srcPts, tgt);
                if (h != null) {
                    BufferedImage out = warp(src, pageW, pageH, h);
                    if (out != null) {
                        log.info("透视校正成功");
                        return out;
                    }
                }
            }
        } catch (Throwable e) {
            log.warn("透视校正异常，降级为等比缩放: {}", e.getMessage());
        }
        return scaleFit(src, pageW, pageH);
    }

    /** 四角是否已落在「目标模板按比例缩放到本图」的标准位置（容差 1.5% 短边） */
    private static boolean alreadyNormalized(double[][] srcPts, double[][] tgt,
                                             int sw, int sh, int pageW, int pageH) {
        double tol = Math.max(6, Math.min(sw, sh) * 0.015);
        for (int k = 0; k < 4; k++) {
            double ex = tgt[k][0] * sw / (double) pageW;
            double ey = tgt[k][1] * sh / (double) pageH;
            if (Math.abs(srcPts[k][0] - ex) > tol || Math.abs(srcPts[k][1] - ey) > tol) {
                return false;
            }
        }
        return true;
    }

    /**
     * 手机拍照自动裁切：只有找到四个定位标记才做透视校正并输出标准页面。
     * 与 normalize() 的区别是找不到点位时返回 null（让前端提示重拍），
     * 不会退化成「等比缩放」冒充自动裁切。
     */
    public static BufferedImage autoCorrect(BufferedImage src, int pageW, int pageH) {
        BufferedImage page = trimToSinglePage(src, pageW, pageH);
        double[][] pts = findMarkerCenters(page, pageW, pageH);
        if (pts == null) {
            log.info("自动裁切：未找到四角定位标记");
            return null;
        }
        double[][] tgt = targetMarkerCenters(Map.of(), pageW, pageH);
        double[] h = solveHomography(pts, tgt);
        return h == null ? null : warp(page, pageW, pageH, h);
    }

    /** 实时取景用：只返回 TL/TR/BL/BR 四点（原图像素坐标），未找到返回 null */
    public static double[][] detectMarkers(BufferedImage src, int pageW, int pageH) {
        return findMarkerCenters(trimToSinglePage(src, pageW, pageH), pageW, pageH);
    }

    /**
     * 按前端实时跟踪到的四角坐标直接透视校正（不再重新检测定位点）：
     * 保证「绿点跟踪到的位置 = 最终裁切用的位置」，所见即所得，消除二次检测带来的裁切偏差。
     * pts 顺序须为 TL, TR, BL, BR（原图像素坐标）。点不构成合法凸四边形时返回 null。
     */
    public static BufferedImage cropByPoints(BufferedImage src, double[][] pts, int pageW, int pageH) {
        if (src == null || pts == null || pts.length != 4) return null;
        for (double[] p : pts) {
            if (p == null || p.length < 2 || !Double.isFinite(p[0]) || !Double.isFinite(p[1])) return null;
        }
        // 几何校验：凸四边形 + 内角合理（沿用严格判据，防止异常点拉出扭曲图）
        double[] tl = {pts[0][0], pts[0][1], 1};
        double[] tr = {pts[1][0], pts[1][1], 1};
        double[] bl = {pts[2][0], pts[2][1], 1};
        double[] br = {pts[3][0], pts[3][1], 1};
        double c1 = cross(tl, tr, br), c2 = cross(tr, br, bl),
                c3 = cross(br, bl, tl), c4 = cross(bl, tl, tr);
        boolean convex = (c1 > 0 && c2 > 0 && c3 > 0 && c4 > 0) || (c1 < 0 && c2 < 0 && c3 < 0 && c4 < 0);
        if (!convex) return null;
        if (!angleOk(tr, tl, bl) || !angleOk(tl, tr, br)
                || !angleOk(bl, br, tl) || !angleOk(br, bl, tr)) return null;
        double[][] tgt = targetMarkerCenters(Map.of(), pageW, pageH);
        double[] h = solveHomography(pts, tgt);
        if (h == null) return null;
        return warp(src, pageW, pageH, h);
    }

    /**
     * 实时取景预览：与正式裁切共用完全一致的严格参数。
     * 曾为「更容易锁定」放宽低阈值/候选门限，但实测会把卷面涂点/页码块误锁为四角
     * （绿点看似到位、按点裁切后仍歪斜），且低阈值轮候选爆炸导致定位慢 10 倍。
     * 真正让缩略帧能锁定的修复是 targetMatchRatio 的源图坐标越界判断，
     * 严格参数在 700/1200/3072px 均能准确锁定真四角，故预览与正式统一。
     */
    public static double[][] detectMarkersPreview(BufferedImage src, int pageW, int pageH) {
        return detectMarkers(src, pageW, pageH);
    }

    /**
     * 多页拼接长图（整卷导出）只保留顶部一页，避免跨页定位标记导致整体错位。
     * 注意：竖拍单页照片（上下留背景）比例也会超限，不能只看比例——
     * 只有存在「整行连续纯白的分页缝隙」时才判定为多页并裁剪；
     * 裁掉的是页间空白，第一页内容与角标完整保留。
     */
    private static BufferedImage trimToSinglePage(BufferedImage src, int pageW, int pageH) {
        double srcRatio = src.getHeight() / (double) src.getWidth();
        double pageRatio = pageH / (double) pageW;
        if (srcRatio <= pageRatio * 1.25) {
            return src;
        }
        int w = src.getWidth(), h = src.getHeight();
        int step = Math.max(1, h / 800);
        int rows = h / step;
        int xStride = Math.max(1, w / 120);
        double[] white = new double[rows];
        for (int r = 0; r < rows; r++) {
            int y = r * step;
            int cnt = 0, total = 0;
            for (int x = 0; x < w; x += xStride) {
                int rgb = src.getRGB(x, y);
                int g = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                total++;
                if (g > 215) {
                    cnt++;
                }
            }
            white[r] = cnt / (double) total;
        }
        int need = Math.max(6, rows / 150);   // 连续纯白行数达到页高的一定量才算分页缝隙
        int run = 0, cut = -1;
        for (int r = 0; r < rows; r++) {
            if (white[r] > 0.96) {
                run++;
                if (run >= need) {
                    cut = (r - run + 1) * step;
                    break;
                }
            } else {
                run = 0;
            }
        }
        if (cut > h * 0.3 && cut < h * 0.92) {
            log.info("检测到多页拼接长图，裁剪至第一页: {} -> {}", h, cut);
            return src.getSubimage(0, 0, w, cut);
        }
        log.info("长图但无分页缝隙（竖拍单页照片），不做裁剪");
        return src;
    }

    private static double[][] targetMarkerCenters(Map<?, ?> layout, int pageW, int pageH) {
        List<?> markers = (List<?>) layout.get("markers");
        double[][] t = new double[4][2];
        if (markers != null && markers.size() >= 4) {
            for (int i = 0; i < 4; i++) {
                Map<?, ?> m = (Map<?, ?>) markers.get(i);
                t[i][0] = num(m.get("x"), 0) + num(m.get("size"), 60) / 2.0;
                t[i][1] = num(m.get("y"), 0) + num(m.get("size"), 60) / 2.0;
            }
        } else {
            t = new double[][]{{170, 170}, {pageW - 170, 170}, {170, pageH - 170}, {pageW - 170, pageH - 170}};
        }
        return t;
    }

    /**
     * 在源图中找四个定位方块中心，顺序固定为：左上、右上、左下、右下。
     *
     * 加强版（修复"定位不准/倾斜"）：
     *  1. 阈值不再固定 110——按 Otsu 自适应计算（光照不均/纸张发灰时黑方块不再碎裂粘连）；
     *  2. 每个角保留多个候选（卷面上其它黑色方块——页码块、题号块等——会冒充定位点），
     *     按"靠近该角 + 尺寸一致"枚举组合并做几何校验（凸四边形、边长接近、内角合理），
     *     选第一个通过校验的组合，避免单一极值候选被干扰块顶掉。
     */
    private static double[][] findMarkerCenters(BufferedImage img, int pageW, int pageH) {
        int w = img.getWidth(), h = img.getHeight();
        // 降采样加速（每 2 像素取 1）
        int step = Math.max(1, Math.min(w, h) / 1200);
        int sw = w / step, sh = h / step;
        int[] gray = new int[sw * sh];
        int[] hist = new int[256];
        for (int y = 0; y < sh; y++) {
            for (int x = 0; x < sw; x++) {
                int rgb = img.getRGB(x * step, y * step);
                int g = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                gray[y * sw + x] = g;
                hist[g]++;
            }
        }
        // 阈值扫描序列：真实手机照片（JPEG 压缩 + 发灰纸张 + 阴影）里 marker
        // 灰度跨度很大——阈值 110 时 marker 碎裂、阈值过高时阴影粘连，因此
        // 扫描 110~170 中段 + Otsu。准确率不靠"先到先得"：全部轮次的合格组合
        // 统一收集评分，最终取总分最高的组合（目标验证强度 + 几何规整度）。
        int otsuT = otsu(hist, sw * sh);
        int[] thresholds = unique(new int[]{110, 120, 130, 140, 150, 160, 170, otsuT, otsuT - 25, otsuT + 25});
        for (int threshold : thresholds) {
            List<double[]> cand = collectCandidates(gray, threshold, sw, sh, step);
            if (cand.size() < 4) {
                log.info("定位标记不足（{} 个, 阈值 {}）", cand.size(), threshold);
                continue;
            }
            // 验证时的暗判定线用图自身 Otsu 阈值：印刷不清晰的 marker 灰度偏浅
            // （150~190），固定 g<140 会把"正确的四角组合"误杀。
            List<ScoredQuad> quads = pickQuad(cand, img, pageW, pageH, Math.min(otsuT, 170));
            if (quads.isEmpty()) {
                continue;
            }
            // 轮内择优、低阈值轮优先：低阈值下干扰块最少、marker 核心最实，
            // 实测真样本 T=110 即唯一真组合；高阈值轮干扰粘连产生的组合
            // 分数会反超真组合，不可跨轮盲比。低轮失败自然降级到下一轮。
            quads.sort((x, y) -> Double.compare(y.score(), x.score()));
            ScoredQuad best = quads.get(0);
            log.info("定位成功(阈值 {}, 评分 {}): TL({},{}), TR({},{}), BL({},{}), BR({},{})",
                    threshold, String.format("%.2f", best.score()),
                    (int) best.pts()[0][0], (int) best.pts()[0][1],
                    (int) best.pts()[1][0], (int) best.pts()[1][1],
                    (int) best.pts()[2][0], (int) best.pts()[2][1],
                    (int) best.pts()[3][0], (int) best.pts()[3][1]);
            return best.pts();
        }
        log.info("所有阈值轮次均未定位成功");
        return null;
    }

    /** 按阈值二值化后提取方块候选（连通域 BFS + 形状过滤），坐标为原图像素 */
    private static List<double[]> collectCandidates(int[] gray, int threshold, int sw, int sh, int step) {
        boolean[] dark = new boolean[sw * sh];
        for (int i = 0; i < dark.length; i++) {
            dark[i] = gray[i] < threshold;
        }
        // 连通域标记（BFS）
        int[] labels = new int[sw * sh];
        List<int[]> boxes = new ArrayList<>(); // x,y,w,h,area
        int label = 0;
        int[] queue = new int[sw * sh];
        for (int i = 0; i < sw * sh; i++) {
            if (!dark[i] || labels[i] != 0) {
                continue;
            }
            label++;
            int qh = 0, qt = 0;
            queue[qt++] = i;
            labels[i] = label;
            int minX = sw, minY = sh, maxX = 0, maxY = 0, cnt = 0;
            while (qh < qt) {
                int cur = queue[qh++];
                int cx = cur % sw, cy = cur / sw;
                cnt++;
                if (cx < minX) minX = cx;
                if (cx > maxX) maxX = cx;
                if (cy < minY) minY = cy;
                if (cy > maxY) maxY = cy;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = cx + dx, ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= sw || ny >= sh) {
                            continue;
                        }
                        int ni = ny * sw + nx;
                        if (dark[ni] && labels[ni] == 0) {
                            labels[ni] = label;
                            queue[qt++] = ni;
                        }
                    }
                }
            }
            boxes.add(new int[]{minX, minY, maxX - minX + 1, maxY - minY + 1, cnt});
        }

        double imgArea = (double) sw * sh;
        List<double[]> cand = new ArrayList<>(); // cx,cy,size(原图px)
        for (int[] b : boxes) {
            double bw = b[2], bh = b[3];
            double area = bw * bh;
            double ratio = bw / Math.max(1, bh);
            double fill = b[4] / Math.max(1, area);
            // 实心方块：长宽比接近 1，填充率较高，面积占比合理。
            // fill 0.52、bw 6：印刷不清晰的 marker 边缘断续/发虚，与阴影粘连时
            // 填充率会掉到 0.5x；实时取景 700px 小帧里 marker 仅 ~17px。
            // 过严会漏检真定位点，误检由几何校验+目标验证+评分择优兜底。
            if (area / imgArea > 0.00008 && area / imgArea < 0.06
                    && ratio > 0.5 && ratio < 2.0 && fill > 0.52 && bw >= 6 && bh >= 6) {
                cand.add(new double[]{(b[0] + bw / 2.0) * step, (b[1] + bh / 2.0) * step, (bw + bh) / 2.0 * step});
            }
        }
        return cand;
    }

    /** 通过全部校验的候选组合及其评分（评分越高越可能是真定位） */
    private record ScoredQuad(double score, double[][] pts) {
    }

    /**
     * 每角取前 4 个候选，枚举全部组合，返回所有通过「几何校验 + 四角黑方块验证」的组合及其评分。
     * 不取"第一个通过"而是全量收集——准确率靠最终择优保证：
     * 四角暗比例、几何规整度、四边缩放一致性共同决定，避免密集涂点区抬高低质量组合。
     */
    private static List<ScoredQuad> pickQuad(List<double[]> cand, BufferedImage img, int pageW, int pageH, int darkLine) {
        List<ScoredQuad> out = new ArrayList<>();
        double[][] tgt = targetMarkerCenters(Map.of(), pageW, pageH);
        // 角部象限先验：定位点印在页面四角，拍进照片后必然落在对应角落区域
        //（容忍页面在画面中略偏，取 0.45~0.55 的宽松象限边界）。
        // 卷面内部的页码块/涂卡块群可能拼出几何合法的"斜四边形"骗过其它校验，
        // 但永远不可能整体落进四角象限——此先验直接击杀这类冒充组合。
        double iw = img.getWidth(), ih = img.getHeight();
        List<double[]> cTL = topBy(cand, p -> p[0] + p[1], true,
                p -> p[0] < iw * 0.55 && p[1] < ih * 0.55);
        List<double[]> cTR = topBy(cand, p -> p[0] - p[1], false,
                p -> p[0] > iw * 0.45 && p[1] < ih * 0.55);
        List<double[]> cBL = topBy(cand, p -> p[0] - p[1], true,
                p -> p[0] < iw * 0.55 && p[1] > ih * 0.45);
        List<double[]> cBR = topBy(cand, p -> p[0] + p[1], false,
                p -> p[0] > iw * 0.45 && p[1] > ih * 0.45);
        int n = 4;
        for (int a = 0; a < n; a++) {
            for (int b = 0; b < n; b++) {
                for (int c = 0; c < n; c++) {
                    for (int d = 0; d < n; d++) {
                        if (a >= cTL.size() || b >= cTR.size() || c >= cBL.size() || d >= cBR.size()) {
                            continue;
                        }
                        double[] tl = cTL.get(a), tr = cTR.get(b), bl = cBL.get(c), br = cBR.get(d);
                        if (!quadOk(tl, tr, bl, br)) {
                            continue;
                        }
                        // 边长缩放比一致性：真透视拍摄下四条边相对模板对应边的
                        // 缩放系数接近（同一缩放场，近远差 ~1.2）；干扰组合的比例
                        // 杂乱无章（实测 0.47~1.01）。强判据，专杀"部分真点+部分干扰"。
                        double topE = dist(tl, tr), bottomE = dist(bl, br);
                        double leftE = dist(tl, bl), rightE = dist(tr, br);
                        double s1 = topE / (pageW - 340.0), s2 = bottomE / (pageW - 340.0);
                        double s3 = leftE / (pageH - 340.0), s4 = rightE / (pageH - 340.0);
                        double sMin = Math.min(Math.min(s1, s2), Math.min(s3, s4));
                        double sMax = Math.max(Math.max(s1, s2), Math.max(s3, s4));
                        if (sMin <= 0.05 || sMax / sMin > 1.4) {
                            continue;
                        }
                        double[][] srcPts = new double[][]{center(tl), center(tr), center(bl), center(br)};
                        double[] sizes = new double[]{tl[2], tr[2], bl[2], br[2]};
                        double ratio = targetMatchRatio(img, srcPts, tgt, sizes, darkLine);
                        if (ratio < 0) {
                            continue; // 模板四角位置无对应黑方块：冒充组合，排除
                        }
                        // 质心精修：淡印/断续 marker 的连通域中心有偏差，用局部暗像
                        // 素加权质心替代，提升定位精度；精修后再验证，取更高分点
                        double[][] ref = refineCenters(img, srcPts, sizes, darkLine);
                        double ratioRef = targetMatchRatio(img, ref, tgt, sizes, darkLine);
                        // 四边缩放一致性作为软惩罚而非硬门槛：大角度真透视四边本来就不等长，
                        // 硬收紧会误杀；但「部分真角+部分卷面涂点块」拼出的四边形远近差明显更大
                        //（真实样本真组合 ~1.01，伪组合 1.26~1.36），惩罚足以扭转评分倒置。
                        double score = Math.max(ratio, ratioRef >= 0 ? ratioRef : ratio)
                                + regularness(tl, tr, bl, br)
                                - EDGE_SCALE_PENALTY * (sMax / sMin - 1.0);
                        out.add(new ScoredQuad(score, ratioRef >= 0 && ratioRef > ratio ? ref : srcPts));
                    }
                }
            }
        }
        return out;
    }

    /**
     * 质心精修（亚像素级）：在候选点附近窗口内按图片自身暗判定线计算暗像素
     * 加权质心（越暗权重越高，淡印边缘噪声权重低）。印刷不清晰时 marker 的
     * 连通域往往边缘断续、bbox 中心偏移 1~3px——直接拉正就是肉眼可见的倾斜，
     * 质心精修能把这种偏差消掉。质心跑出窗口则保持原点。
     */
    private static double[][] refineCenters(BufferedImage img, double[][] pts, double[] sizes, int darkLine) {
        int sw = img.getWidth(), sh = img.getHeight();
        double[][] out = new double[4][2];
        for (int k = 0; k < 4; k++) {
            double cx = pts[k][0], cy = pts[k][1];
            double r = Math.max(8, sizes[k] * 0.9); // 半窗 ≈ marker 半径
            int iStep = Math.max(1, (int) r / 10);
            double sx = 0, sy = 0, wsum = 0;
            int cnt = 0, total = 0;
            for (int dy = (int) -r; dy <= (int) r; dy += iStep) {
                for (int dx = (int) -r; dx <= (int) r; dx += iStep) {
                    int x = (int) cx + dx, y = (int) cy + dy;
                    if (x < 0 || y < 0 || x >= sw || y >= sh) {
                        continue;
                    }
                    total++;
                    int rgb = img.getRGB(x, y);
                    int g = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                    if (g < darkLine) {
                        double w = Math.max(1, darkLine - g);
                        sx += x * w;
                        sy += y * w;
                        wsum += w;
                        cnt++;
                    }
                }
            }
            if (wsum > 0 && cnt * 3 >= total) {
                double nx = sx / wsum, ny = sy / wsum;
                if (Math.abs(nx - cx) <= r && Math.abs(ny - cy) <= r) {
                    cx = nx;
                    cy = ny;
                }
            }
            out[k][0] = cx;
            out[k][1] = cy;
        }
        return out;
    }

    /**
     * 四角黑方块验证（返回四角平均暗比例，-1 表示不合格）：按 4 点解单应矩阵，
     * 确认变换有效后，在源图各候选点周围按「该方块自身尺寸」开窗统计暗比例。
     *
     * 尺度无关是关键：旧版在目标坐标系用固定 ±130px 窗口反投影采样，窗口大小随
     * 组合缩放系数变化——由标题字块/涂点拼出的「小四边形」窗口更小、又落在涂写
     * 密集区，暗比例反而比真四角高约 2 倍（实测 0.188 vs 0.079），再乘 2 权重
     * 就会压过真四角更优的几何规整度，导致按伪四点拉正出歪斜页。
     * 现在窗口半径取检测到的方块尺寸（源图像素），跨拍摄距离/缩放可直接比较：
     * 实心方块居中时约占 25%，空白角 <1%。打印"适应页面"的缩放由 H 自动还原，
     * 不影响判分精度。
     */
    private static double targetMatchRatio(BufferedImage img, double[][] srcPts, double[][] tgt,
                                           double[] sizes, int darkLine) {
        double[] h = solveHomography(srcPts, tgt);
        if (h == null) {
            return -1;
        }
        double[] inv = invert3x3(new double[][]{
                {h[0], h[1], h[2]}, {h[3], h[4], h[5]}, {h[6], h[7], h[8]}});
        if (inv == null) {
            return -1;
        }
        int sw = img.getWidth(), sh = img.getHeight();
        int[] tmp = new int[sw];
        double sum = 0;
        for (int k = 0; k < tgt.length; k++) {
            double[] t = tgt[k];
            // 目标坐标（2480×3508）须经 inv 映射到源图坐标再判越界；不能拿目标坐标
            // 直接与 sw/sh 比较，否则预览取景帧缩小后（如 900×1200）四角全越界而
            // total=0，实时取景永远无法锁定四角。
            double denom = inv[6] * t[0] + inv[7] * t[1] + inv[8];
            if (Math.abs(denom) < 1e-10) {
                return -1;
            }
            double mx = (inv[0] * t[0] + inv[1] * t[1] + inv[2]) / denom;
            double my = (inv[3] * t[0] + inv[4] * t[1] + inv[5]) / denom;
            if (mx < 0 || my < 0 || mx >= sw || my >= sh) {
                return -1;
            }
            // 源图空间 11×11 稀疏采样，窗口半径随候选方块尺寸变化，保持与旧版同量级开销
            double r = Math.max(8, sizes[k]);
            double step = r / 5.0;
            int dark = 0, total = 0;
            for (int iy = -5; iy <= 5; iy++) {
                for (int ix = -5; ix <= 5; ix++) {
                    double sx = srcPts[k][0] + ix * step, sy = srcPts[k][1] + iy * step;
                    if (sx < 0 || sy < 0 || sx >= sw - 1 || sy >= sh - 1) {
                        continue;
                    }
                    int rgb = sampleBilinear(img, sx, sy, tmp);
                    int g = (((rgb >> 16) & 0xFF) * 299 + ((rgb >> 8) & 0xFF) * 587 + (rgb & 0xFF) * 114) / 1000;
                    total++;
                    if (g < darkLine) {
                        dark++;
                    }
                }
            }
            if (total == 0) {
                return -1;
            }
            double ratio = dark / (double) total;
            if (ratio < 0.02) {
                return -1; // 该角落没有实心黑方块：冒充组合
            }
            sum += ratio;
        }
        return sum / tgt.length;
    }

    /** 四边形规整度 0~1：内角越接近 90°、边长/尺寸越一致，越像同一模板的四角 */
    private static double regularness(double[] tl, double[] tr, double[] bl, double[] br) {
        double dev = (angleDev(tr, tl, bl) + angleDev(tl, tr, br)
                + angleDev(bl, br, tl) + angleDev(br, bl, tr)) / 4.0;
        double angScore = 1 - Math.min(1, dev / 50);
        double top = dist(tl, tr), bottom = dist(bl, br);
        double left = dist(tl, bl), right = dist(tr, br);
        double eMin = Math.min(Math.min(top, bottom), Math.min(left, right));
        double eMax = Math.max(Math.max(top, bottom), Math.max(left, right));
        double edgeScore = eMin <= 0 ? 0 : 1 - Math.min(1, (eMax / eMin - 1) / 2.2);
        double sTl = tl[2], sTr = tr[2], sBl = bl[2], sBr = br[2];
        double sMin = Math.min(Math.min(sTl, sTr), Math.min(sBl, sBr));
        double sMax = Math.max(Math.max(sTl, sTr), Math.max(sBl, sBr));
        double sizeScore = sMin <= 0 ? 0 : 1 - Math.min(1, (sMax / sMin - 1) / 2.5);
        return (angScore + edgeScore + sizeScore) / 3.0;
    }

    private static double[] center(double[] p) {
        return new double[]{p[0] * 1.0, p[1] * 1.0};
    }

    private static String comboName(int a, int b, int c, int d) {
        return "tl" + a + "/tr" + b + "/bl" + c + "/br" + d;
    }

    /** 按 scoreKey 排序取前 4（asc=true 升序），仅保留通过 pred 象限校验的候选 */
    private static List<double[]> topBy(List<double[]> cand, java.util.function.ToDoubleFunction<double[]> key,
                                        boolean asc, java.util.function.Predicate<double[]> pred) {
        List<double[]> copy = new ArrayList<>();
        for (double[] p : cand) {
            if (pred.test(p)) {
                copy.add(p);
            }
        }
        copy.sort((p, q) -> {
            double d = key.applyAsDouble(p) - key.applyAsDouble(q);
            return asc ? Double.compare(d, 0) : Double.compare(-d, 0);
        });
        return copy.size() > 4 ? copy.subList(0, 4) : copy;
    }

    /** 阈值候选去重（保持顺序） */
    private static int[] unique(int[] arr) {
        return Arrays.stream(arr).distinct().toArray();
    }

    /**
     * 四点几何校验：定位方块尺寸接近、构成凸四边形、边长接近、内角合理。
     * 容差按真实手持拍摄标定：近距离俯拍时近角/远角方块视觉尺寸可差 3 倍以上，
     * 手机与纸面夹角较大（接近平视）时四边形内角可偏到 140°——
     * 校验只需排除"页码块冒充定位点/阴影混入"这类组合，不可过严否则误杀真定位点。
     */
    private static boolean quadOk(double[] tl, double[] tr, double[] bl, double[] br) {
        // 1. 尺寸一致性（原图 px）——真定位点来自同一模板，手持拍摄近远差 +
        // 淡印粘连导致的 bbox 偏大，容忍 4.5 倍
        double sTl = tl[2], sTr = tr[2], sBl = bl[2], sBr = br[2];
        double sMin = Math.min(Math.min(sTl, sTr), Math.min(sBl, sBr));
        double sMax = Math.max(Math.max(sTl, sTr), Math.max(sBl, sBr));
        if (sMin <= 0 || sMax / sMin > 4.5) {
            return false;
        }
        // 2. 凸四边形（TL→TR→BR→BL 叉积同号）
        double c1 = cross(tl, tr, br), c2 = cross(tr, br, bl),
                c3 = cross(br, bl, tl), c4 = cross(bl, tl, tr);
        boolean allPos = c1 > 0 && c2 > 0 && c3 > 0 && c4 > 0;
        boolean allNeg = c1 < 0 && c2 < 0 && c3 < 0 && c4 < 0;
        if (!allPos && !allNeg) {
            return false;
        }
        // 3. 边长接近（透视容忍 3.2 倍）
        double top = dist(tl, tr), bottom = dist(bl, br);
        double left = dist(tl, bl), right = dist(tr, br);
        double eMin = Math.min(Math.min(top, bottom), Math.min(left, right));
        double eMax = Math.max(Math.max(top, bottom), Math.max(left, right));
        if (eMin <= 0 || eMax / eMin > 3.2) {
            return false;
        }
        // 4. 内角在 40°~140°（强透视拍摄的内角偏移容忍）
        // 注意顶点-邻点配对：TL 角的邻点是 TR 和 BL，不可混入对角点 BR！
        return angleOk(tr, tl, bl)   // TL 角：v=tl, 邻点 tr/bl
                && angleOk(tl, tr, br)   // TR 角：v=tr, 邻点 tl/br
                && angleOk(bl, br, tl)   // BR 角：v=br, 邻点 bl/tl
                && angleOk(br, bl, tr);  // BL 角：v=bl, 邻点 br/tr
    }

    private static double cross(double[] o, double[] p, double[] q) {
        return (p[0] - o[0]) * (q[1] - o[1]) - (p[1] - o[1]) * (q[0] - o[0]);
    }

    private static double dist(double[] p, double[] q) {
        return Math.hypot(p[0] - q[0], p[1] - q[1]);
    }

    /** 顶点 v 处的内角（p→v→q）是否在 40°~140° */
    private static boolean angleOk(double[] p, double[] v, double[] q) {
        return angleDev(p, v, q) < 50;
    }

    /** 顶点 v 处内角与 90° 的偏差（度） */
    private static double angleDev(double[] p, double[] v, double[] q) {
        double a1 = Math.atan2(p[1] - v[1], p[0] - v[0]);
        double a2 = Math.atan2(q[1] - v[1], q[0] - v[0]);
        double deg = Math.toDegrees(Math.abs(a1 - a2));
        if (deg > 180) {
            deg = 360 - deg;
        }
        return Math.abs(90 - deg);
    }

    /** Otsu 大津法自动阈值（类间方差最大） */
    private static int otsu(int[] hist, int total) {
        double sum = 0;
        for (int i = 0; i < 256; i++) {
            sum += (double) i * hist[i];
        }
        double sumB = 0;
        int wB = 0;
        double maxVar = -1;
        int best = 110;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) {
                continue;
            }
            int wF = total - wB;
            if (wF == 0) {
                break;
            }
            sumB += (double) t * hist[t];
            double mB = sumB / wB;
            double mF = (sum - sumB) / wF;
            double var = wB * (double) wF * (mB - mF) * (mB - mF);
            if (var > maxVar) {
                maxVar = var;
                best = t;
            }
        }
        return best;
    }

    /**
     * 读取单页图顶部的机器可读页码标识，返回 0-based 页码；读取失败返回 -1。
     * 标识为二进制方块（见 AnswerSheetService.drawPageCode），位于每页顶部中央。
     */
    public static int detectPage(BufferedImage src, Map<?, ?> layout) {
        if (layout == null) {
            return -1;
        }
        Map<?, ?> pc = (Map<?, ?>) layout.get("pageCode");
        if (pc == null) {
            return -1;
        }
        int bits = ((Number) pc.get("bits")).intValue();
        int size = ((Number) pc.get("size")).intValue();
        int gap = ((Number) pc.get("gap")).intValue();
        int x0 = ((Number) pc.get("x")).intValue();
        int y0 = ((Number) pc.get("y")).intValue();
        int value = 0;
        int sampled = 0;
        for (int i = 0; i < bits; i++) {
            int cx = x0 + i * (size + gap) + size / 2;
            int cy = y0 + size / 2;
            if (cx < 0 || cy < 0 || cx >= src.getWidth() || cy >= src.getHeight()) {
                return -1;
            }
            int dark = 0, total = 0;
            for (int dx = -size / 4; dx <= size / 4; dx += 2) {
                for (int dy = -size / 4; dy <= size / 4; dy += 2) {
                    int xx = cx + dx, yy = cy + dy;
                    if (xx < 0 || yy < 0 || xx >= src.getWidth() || yy >= src.getHeight()) {
                        continue;
                    }
                    int rgb = src.getRGB(xx, yy) & 0xFFFFFF;
                    int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                    if ((r + g + b) / 3 < 128) {
                        dark++;
                    }
                    total++;
                }
            }
            if (total == 0) {
                return -1;
            }
            boolean on = (dark * 1.0 / total) > 0.4;
            sampled++;
            value = (value << 1) | (on ? 1 : 0);
        }
        if (sampled != bits) {
            return -1;
        }
        return value - 1; // 转回 0-based 页码
    }

    /**
     * 求解单应矩阵 H，使 dst = H * src（齐次坐标）
     * 展开后得到 8 元线性方程组，用高斯消元求解
     */
    private static double[] solveHomography(double[][] src, double[][] dst) {
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double x = src[i][0], y = src[i][1];
            double u = dst[i][0], v = dst[i][1];
            a[i * 2] = new double[]{x, y, 1, 0, 0, 0, -u * x, -u * y, u};
            a[i * 2 + 1] = new double[]{0, 0, 0, x, y, 1, -v * x, -v * y, v};
        }
        // 高斯消元
        for (int col = 0; col < 8; col++) {
            int piv = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(a[r][col]) > Math.abs(a[piv][col])) {
                    piv = r;
                }
            }
            if (Math.abs(a[piv][col]) < 1e-10) {
                return null;
            }
            double[] tmp = a[col];
            a[col] = a[piv];
            a[piv] = tmp;
            double div = a[col][col];
            for (int c = col; c <= 8; c++) {
                a[col][c] /= div;
            }
            for (int r = 0; r < 8; r++) {
                if (r == col) {
                    continue;
                }
                double f = a[r][col];
                if (Math.abs(f) < 1e-12) {
                    continue;
                }
                for (int c = col; c <= 8; c++) {
                    a[r][c] -= f * a[col][c];
                }
            }
        }
        double[] h = new double[9];
        for (int i = 0; i < 8; i++) {
            h[i] = a[i][8];
        }
        h[8] = 1.0;
        return h;
    }

    /** 逆映射 + 双线性插值 */
    private static BufferedImage warp(BufferedImage src, int pageW, int pageH, double[] h) {
        try {
            double[] inv = invert3x3(new double[][]{
                    {h[0], h[1], h[2]},
                    {h[3], h[4], h[5]},
                    {h[6], h[7], h[8]}});
            if (inv == null) {
                return null;
            }
            BufferedImage out = new BufferedImage(pageW, pageH, BufferedImage.TYPE_INT_RGB);
            int sw = src.getWidth(), sh = src.getHeight();
            // 把源图像素一次性读进 int[]：避免 1260 万目标像素 × 4 次 getRGB() 的
            // 边界检查/方法调用开销（实测透视校正占单卡耗时一半以上）
            int[] srcPx = new int[sw * sh];
            for (int y = 0; y < sh; y++) {
                src.getRGB(0, y, sw, 1, srcPx, y * sw, sw);
            }
            int[] outRow = new int[pageW];
            for (int y = 0; y < pageH; y++) {
                for (int x = 0; x < pageW; x++) {
                    double denom = inv[6] * x + inv[7] * y + inv[8];
                    if (Math.abs(denom) < 1e-10) {
                        outRow[x] = 0xFFFFFF;
                        continue;
                    }
                    double sx = (inv[0] * x + inv[1] * y + inv[2]) / denom;
                    double sy = (inv[3] * x + inv[4] * y + inv[5]) / denom;
                    outRow[x] = sampleBilinearFast(srcPx, sw, sh, sx, sy);
                }
                out.setRGB(0, y, pageW, 1, outRow, 0, pageW);
            }
            return out;
        } catch (Throwable e) {
            log.warn("图像变换失败: {}", e.getMessage());
            return null;
        }
    }

    /** 直接从 int[] 取像素的双线性采样，权重用 0~256 整数，全程无浮点乘法 */
    private static int sampleBilinearFast(int[] px, int sw, int sh, double sx, double sy) {
        if (sx < 0 || sy < 0 || sx >= sw - 1 || sy >= sh - 1) {
            return 0xFFFFFF;
        }
        int x0 = (int) sx, y0 = (int) sy;
        int fx = (int) ((sx - x0) * 256), fy = (int) ((sy - y0) * 256);
        int i00 = y0 * sw + x0;
        int p00 = px[i00], p10 = px[i00 + 1], p01 = px[i00 + sw], p11 = px[i00 + sw + 1];
        int r00 = (p00 >> 16) & 0xFF, r10 = (p10 >> 16) & 0xFF, r01 = (p01 >> 16) & 0xFF, r11 = (p11 >> 16) & 0xFF;
        int g00 = (p00 >> 8) & 0xFF, g10 = (p10 >> 8) & 0xFF, g01 = (p01 >> 8) & 0xFF, g11 = (p11 >> 8) & 0xFF;
        int b00 = p00 & 0xFF, b10 = p10 & 0xFF, b01 = p01 & 0xFF, b11 = p11 & 0xFF;
        int w00 = (256 - fx) * (256 - fy) >> 8, w10 = fx * (256 - fy) >> 8;
        int w01 = (256 - fx) * fy >> 8, w11 = 256 - w00 - w10 - w01;
        return ((r00 * w00 + r10 * w10 + r01 * w01 + r11 * w11) >> 8) << 16
                | ((g00 * w00 + g10 * w10 + g01 * w01 + g11 * w11) >> 8) << 8
                | ((b00 * w00 + b10 * w10 + b01 * w01 + b11 * w11) >> 8);
    }

    private static int sampleBilinear(BufferedImage src, double sx, double sy, int[] tmp) {
        if (sx < 0 || sy < 0 || sx >= src.getWidth() - 1 || sy >= src.getHeight() - 1) {
            return 0xFFFFFF;
        }
        int x0 = (int) sx, y0 = (int) sy;
        double fx = sx - x0, fy = sy - y0;
        int p00 = src.getRGB(x0, y0);
        int p10 = src.getRGB(x0 + 1, y0);
        int p01 = src.getRGB(x0, y0 + 1);
        int p11 = src.getRGB(x0 + 1, y0 + 1);
        int r = (int) (chan(p00, 16) * (1 - fx) * (1 - fy) + chan(p10, 16) * fx * (1 - fy)
                + chan(p01, 16) * (1 - fx) * fy + chan(p11, 16) * fx * fy);
        int g = (int) (chan(p00, 8) * (1 - fx) * (1 - fy) + chan(p10, 8) * fx * (1 - fy)
                + chan(p01, 8) * (1 - fx) * fy + chan(p11, 8) * fx * fy);
        int b = (int) (chan(p00, 0) * (1 - fx) * (1 - fy) + chan(p10, 0) * fx * (1 - fy)
                + chan(p01, 0) * (1 - fx) * fy + chan(p11, 0) * fx * fy);
        return (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
    }

    private static int chan(int rgb, int shift) {
        return (rgb >> shift) & 0xFF;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static double[] invert3x3(double[][] m) {
        double det = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
                - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
                + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
        if (Math.abs(det) < 1e-12) {
            return null;
        }
        double invDet = 1.0 / det;
        double[] r = new double[9];
        r[0] = (m[1][1] * m[2][2] - m[1][2] * m[2][1]) * invDet;
        r[1] = (m[0][2] * m[2][1] - m[0][1] * m[2][2]) * invDet;
        r[2] = (m[0][1] * m[1][2] - m[0][2] * m[1][1]) * invDet;
        r[3] = (m[1][2] * m[2][0] - m[1][0] * m[2][2]) * invDet;
        r[4] = (m[0][0] * m[2][2] - m[0][2] * m[2][0]) * invDet;
        r[5] = (m[0][2] * m[1][0] - m[0][0] * m[1][2]) * invDet;
        r[6] = (m[1][0] * m[2][1] - m[1][1] * m[2][0]) * invDet;
        r[7] = (m[0][1] * m[2][0] - m[0][0] * m[2][1]) * invDet;
        r[8] = (m[0][0] * m[1][1] - m[0][1] * m[1][0]) * invDet;
        return r;
    }

    public static BufferedImage scaleFit(BufferedImage src, int pageW, int pageH) {
        BufferedImage out = new BufferedImage(pageW, pageH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, pageW, pageH);
        double scale = Math.min(pageW / (double) src.getWidth(), pageH / (double) src.getHeight());
        int w = (int) (src.getWidth() * scale);
        int h = (int) (src.getHeight() * scale);
        g.drawImage(src, (pageW - w) / 2, (pageH - h) / 2, w, h, null);
        g.dispose();
        return out;
    }

    private static int num(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }
}
