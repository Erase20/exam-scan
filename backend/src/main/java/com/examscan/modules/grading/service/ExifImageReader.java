package com.examscan.modules.grading.service;

import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;

/**
 * 手机拍照图片读取（含 EXIF 方向修正）。
 *
 * 手机竖拍的照片通常「横向存储 + EXIF Orientation 标记」，浏览器显示时会自动转正，
 * 但 ImageIO.read() 不应用 EXIF——后端拿到的是旋转 90° 的横图，
 * 四角定位标记的方位全错，透视矫正必然严重倾斜或检测失败。
 *
 * 本类按 JPEG APP1/Exif 的 Orientation 标签把像素转到正确方向后再返回。
 * 非 JPEG（PNG 等）或无方向标记的图片原样返回。
 */
@Slf4j
public final class ExifImageReader {

    private ExifImageReader() {
    }

    /** 读取图片并按 EXIF 方向转正（读取失败返回 null） */
    public static BufferedImage read(byte[] data) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
            if (img == null) {
                return null;
            }
            int ori = orientationOf(data);
            return switch (ori) {
                case 2 -> flip(img, true);
                case 3 -> rotate(img, 180);
                case 4 -> flip(img, false);
                case 5 -> flip(rotate(img, 90), true);
                case 6 -> rotate(img, 90);
                case 7 -> flip(rotate(img, 270), true);
                case 8 -> rotate(img, 270);
                default -> img;
            };
        } catch (Exception e) {
            log.warn("图片读取失败: {}", e.getMessage());
            return null;
        }
    }

    /** 解析 JPEG EXIF Orientation（1~8），无标记或非 JPEG 返回 1 */
    static int orientationOf(byte[] d) {
        try {
            if (d == null || d.length < 12 || (d[0] & 0xFF) != 0xFF || (d[1] & 0xFF) != 0xD8) {
                return 1; // 非 JPEG
            }
            int i = 2;
            while (i + 4 <= d.length) {
                int m1 = d[i] & 0xFF;
                if (m1 != 0xFF) {
                    break;
                }
                int marker = d[i + 1] & 0xFF;
                if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                    i += 2; // 独立标记无长度
                    continue;
                }
                if (marker == 0xD8 || marker == 0xD9 || marker == 0xDA) {
                    break; // SOS 之后是压缩数据，EXIF 不在其后
                }
                int len = ((d[i + 2] & 0xFF) << 8) | (d[i + 3] & 0xFF);
                if (len < 2) {
                    break;
                }
                if (marker == 0xE1 && i + 10 <= d.length
                        && d[i + 4] == 'E' && d[i + 5] == 'x' && d[i + 6] == 'i'
                        && d[i + 7] == 'f' && d[i + 8] == 0 && d[i + 9] == 0) {
                    return parseTiff(d, i + 10, i + 2 + len);
                }
                i += 2 + len;
            }
        } catch (Throwable e) {
            log.debug("EXIF 解析异常，按无方向处理: {}", e.getMessage());
        }
        return 1;
    }

    /** 解析 TIFF IFD0 的 Orientation (tag 0x0112) */
    private static int parseTiff(byte[] d, int tiffStart, int limit) {
        if (tiffStart + 8 > limit) {
            return 1;
        }
        boolean le = (d[tiffStart] & 0xFF) == 0x49 && (d[tiffStart + 1] & 0xFF) == 0x49;
        long ifdOff = uint(d, tiffStart + 4, 4, le);
        int ifd = tiffStart + (int) ifdOff;
        if (ifdOff < 0 || ifd < tiffStart || ifd + 2 > limit) {
            return 1;
        }
        int count = (int) uint(d, ifd, 2, le);
        for (int e = 0; e < count; e++) {
            int off = ifd + 2 + e * 12;
            if (off + 12 > limit) {
                break;
            }
            int tag = (int) uint(d, off, 2, le);
            if (tag == 0x0112) {
                int type = (int) uint(d, off + 2, 2, le);
                int v = (int) uint(d, off + 8, type == 4 ? 4 : 2, le);
                if (v >= 1 && v <= 8) {
                    return v;
                }
            }
        }
        return 1;
    }

    private static long uint(byte[] d, int off, int len, boolean le) {
        long v = 0;
        for (int k = 0; k < len; k++) {
            int idx = off + (le ? k : len - 1 - k);
            if (idx < 0 || idx >= d.length) {
                return 0;
            }
            v = (v << 8) | (d[idx] & 0xFFL);
        }
        return v;
    }

    private static BufferedImage rotate(BufferedImage src, int deg) {
        BufferedImage out;
        if (deg == 180) {
            out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        } else {
            out = new BufferedImage(src.getHeight(), src.getWidth(), BufferedImage.TYPE_INT_RGB);
        }
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.rotate(Math.toRadians(deg), out.getWidth() / 2.0, out.getHeight() / 2.0);
        g.drawImage(src, (out.getWidth() - src.getWidth()) / 2, (out.getHeight() - src.getHeight()) / 2, null);
        g.dispose();
        return out;
    }

    private static BufferedImage flip(BufferedImage src, boolean horizontal) {
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        if (horizontal) {
            g.drawImage(src, src.getWidth(), 0, -src.getWidth(), src.getHeight(), null);
        } else {
            g.drawImage(src, 0, src.getHeight(), src.getWidth(), -src.getHeight(), null);
        }
        g.dispose();
        return out;
    }
}
