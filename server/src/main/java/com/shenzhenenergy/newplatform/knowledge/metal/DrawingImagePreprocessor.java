package com.shenzhenenergy.newplatform.knowledge.metal;

import com.shenzhenenergy.newplatform.core.ApiException;
import com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParser.Region;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 从原 PDF 或图片逐区域渲染，不构造整张工程大图的高 DPI 位图。
 */
final class DrawingImagePreprocessor {

    private static int dimension(double size) throws IOException {
        if (!Double.isFinite(size) || size <= 0 || size > Integer.MAX_VALUE / 2.0) {
            throw new IOException("页面尺寸超出渲染器范围");
        }
        return Math.max(1, (int) Math.ceil(size));
    }

    private static AffineTransform transform(int orientation, int width, int height) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, width, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, width, height);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, height);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, height, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, height, width);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, width);
            default -> new AffineTransform();
        };
    }

    /**
     * 读取 JPEG EXIF 方向，不修改原字节；缺失或损坏的 EXIF 按原像素方向处理。
     */
    private static int jpegOrientation(byte[] bytes) {
        if (bytes.length < 4 || (bytes[0] & 255) != 255 || (bytes[1] & 255) != 216) return 1;
        try {
            for (int offset = 2; offset + 4 < bytes.length; ) {
                if ((bytes[offset] & 255) != 255) break;
                int marker = bytes[offset + 1] & 255;
                if (marker == 218 || marker == 217) break;
                int length = ((bytes[offset + 2] & 255) << 8) | (bytes[offset + 3] & 255);
                int end = offset + 2 + length;
                if (length < 2 || end > bytes.length) break;
                int start = offset + 4;
                if (marker == 225 && start + 14 <= end && bytes[start] == 'E' && bytes[start + 1] == 'x'
                        && bytes[start + 2] == 'i' && bytes[start + 3] == 'f') {
                    int tiff = start + 6;
                    var buffer = java.nio.ByteBuffer.wrap(bytes, tiff, end - tiff).slice();
                    buffer.order(bytes[tiff] == 'I' ? java.nio.ByteOrder.LITTLE_ENDIAN : java.nio.ByteOrder.BIG_ENDIAN);
                    int directory = buffer.getInt(4);
                    int entries = Short.toUnsignedInt(buffer.getShort(directory));
                    for (int index = 0; index < entries; index++) {
                        int entry = directory + 2 + index * 12;
                        if (Short.toUnsignedInt(buffer.getShort(entry)) == 0x0112) {
                            int value = Short.toUnsignedInt(buffer.getShort(entry + 8));
                            return value >= 1 && value <= 8 ? value : 1;
                        }
                    }
                }
                offset = end;
            }
        } catch (IndexOutOfBoundsException | IllegalArgumentException ignored) {
            // EXIF 是辅助元信息，损坏时保留原件可见像素，不据此伪造旋转结果。
        }
        return 1;
    }

    /**
     * 打开单份已读取原件；返回的读取器由识图任务在完成、失败或取消时关闭。
     */
    public Reader open(byte[] bytes, String fileName, MetalDrawingParser.Rendering settings) throws IOException {
        return new Reader(bytes, fileName, settings);
    }

    /**
     * 实际发送给模型的 PNG，包含原页区域及字节摘要，不接受模型提供的 URL。
     */
    public record Image(Region region, byte[] bytes, String sha256) {
    }

    /**
     * 单附件资源范围；多页 PDF/多帧图片保留原序号，渲染图片按需生成。
     */
    public static final class Reader implements AutoCloseable {
        private final MetalDrawingParser.Rendering settings;
        private final PDDocument pdf;
        private final RegionPdfRenderer renderer;
        private final ImageReader images;
        private final MemoryCacheImageInputStream input;
        private final int orientation;
        private final int count;

        private Reader(byte[] bytes, String fileName, MetalDrawingParser.Rendering settings) throws IOException {
            this.settings = settings;
            boolean isPdf = fileName.toLowerCase(Locale.ROOT).endsWith(".pdf")
                    || (bytes.length >= 5 && new String(bytes, 0, 5, java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-"));
            if (isPdf) {
                pdf = Loader.loadPDF(bytes);
                renderer = new RegionPdfRenderer(pdf);
                images = null;
                input = null;
                orientation = 1;
                count = pdf.getNumberOfPages();
            } else {
                pdf = null;
                renderer = null;
                input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes));
                var readers = ImageIO.getImageReaders(input);
                if (!readers.hasNext()) {
                    input.close();
                    throw new ApiException(422, "UNSUPPORTED_METAL_FORMAT",
                            "当前附件不是支持的 PDF/图片，其他格式需接入转换服务: " + fileName);
                }
                images = readers.next();
                try {
                    images.setInput(input, false, true);
                    count = images.getNumImages(true);
                    orientation = jpegOrientation(bytes);
                } catch (IOException | RuntimeException error) {
                    images.dispose();
                    input.close();
                    throw error;
                }
            }
        }

        /**
         * 返回实际页面/帧数量；不以预算限制静默跳过后续页。
         */
        public int pageCount() {
            return count;
        }

        /**
         * 返回一页完整区域清单；覆盖原页边缘，区域交叠用于小字及节点复核。
         */
        public List<Region> regions(int pageNumber) throws IOException {
            double[] size = size(pageNumber);
            double scale = pdf == null ? 1 : settings.regionDpi() / 72.0;
            int width = dimension(size[0] * scale);
            int height = dimension(size[1] * scale);
            int edge = settings.regionMaxEdge();
            int step = Math.max(1, (int) Math.round(edge * (1 - settings.overlapRatio())));
            List<Region> result = new ArrayList<>();
            for (int y = 0; y < height; y += Math.min(step, height - y)) {
                for (int x = 0; x < width; x += Math.min(step, width - x)) {
                    int w = Math.min(edge, width - x);
                    int h = Math.min(edge, height - y);
                    result.add(new Region("P" + pageNumber + "-R" + (result.size() + 1), pageNumber,
                            x / (double) width, y / (double) height, w / (double) width, h / (double) height,
                            x, y, w, h));
                    if (x + w == width) break;
                }
                if (y + Math.min(edge, height - y) == height) break;
            }
            return List.copyOf(result);
        }

        /**
         * 渲染全页概览，仅承担布局和整体形状识读，不假定能够看清全部小字。
         */
        public Image overview(int pageNumber) throws IOException {
            double[] size = size(pageNumber);
            double scale = Math.min(1, settings.overviewMaxEdge() / Math.max(size[0], size[1]));
            if (pdf != null) scale = Math.min(settings.regionDpi() / 72.0,
                    settings.overviewMaxEdge() / Math.max(size[0], size[1]));
            int width = dimension(size[0] * scale);
            int height = dimension(size[1] * scale);
            Region region = new Region("P" + pageNumber + "-OVERVIEW", pageNumber, 0, 0, 1, 1, 0, 0, width, height);
            if (pdf != null) return encoded(region, renderPdf(pageNumber, region, scale));
            // 原图先按解码器采样，再精确缩到声明的概览尺寸；避免清单分辨率大于实际输入像素。
            BufferedImage sampled = readImage(pageNumber, null, Math.max(1, (int) Math.floor(1 / scale)));
            BufferedImage overview = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = overview.createGraphics();
            try {
                graphics.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                graphics.drawImage(sampled, 0, 0, width, height, null);
            } finally {
                graphics.dispose();
                sampled.flush();
            }
            return encoded(region, overview);
        }

        /**
         * 从原件高分辨率区域直接读取；不会放大概览图充当新的识读细节。
         */
        public Image render(Region region) throws IOException {
            BufferedImage image;
            if (pdf != null) {
                image = renderPdf(region.pageNumber(), region, settings.regionDpi() / 72.0);
            } else {
                int rawWidth = images.getWidth(region.pageNumber() - 1);
                int rawHeight = images.getHeight(region.pageNumber() - 1);
                try {
                    var inverse = transform(orientation, rawWidth, rawHeight).createInverse();
                    Rectangle crop = inverse.createTransformedShape(new Rectangle2D.Double(region.pixelX(),
                            region.pixelY(), region.pixelWidth(), region.pixelHeight())).getBounds();
                    crop = crop.intersection(new Rectangle(0, 0, rawWidth, rawHeight));
                    image = readImage(region.pageNumber(), crop, 1);
                } catch (java.awt.geom.NoninvertibleTransformException error) {
                    throw new IOException("图片方向变换不可逆", error);
                }
            }
            return encoded(region, image);
        }

        private double[] size(int pageNumber) throws IOException {
            if (pdf != null) {
                var page = pdf.getPage(pageNumber - 1);
                var box = page.getCropBox();
                return page.getRotation() % 180 == 0 ? new double[]{box.getWidth(), box.getHeight()}
                        : new double[]{box.getHeight(), box.getWidth()};
            }
            int width = images.getWidth(pageNumber - 1);
            int height = images.getHeight(pageNumber - 1);
            return orientation >= 5 ? new double[]{height, width} : new double[]{width, height};
        }

        private BufferedImage renderPdf(int pageNumber, Region region, double scale) throws IOException {
            BufferedImage image = new BufferedImage(region.pixelWidth(), region.pixelHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = image.createGraphics();
            try {
                // PDFBox 会自行 clearRect，必须同时指定白色 background，避免把白纸清成黑底。
                graphics.setBackground(Color.WHITE);
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
                graphics.translate(-region.pixelX(), -region.pixelY());
                renderer.renderRegion(pageNumber - 1, graphics, (float) scale, region.pixelWidth(), region.pixelHeight());
            } finally {
                graphics.dispose();
            }
            return image;
        }

        private BufferedImage readImage(int pageNumber, Rectangle crop, int subsampling) throws IOException {
            var parameters = images.getDefaultReadParam();
            if (crop != null) parameters.setSourceRegion(crop);
            parameters.setSourceSubsampling(subsampling, subsampling, 0, 0);
            BufferedImage raw = images.read(pageNumber - 1, parameters);
            int width = orientation >= 5 ? raw.getHeight() : raw.getWidth();
            int height = orientation >= 5 ? raw.getWidth() : raw.getHeight();
            BufferedImage normalized = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = normalized.createGraphics();
            try {
                graphics.setColor(Color.WHITE);
                graphics.fillRect(0, 0, width, height);
                graphics.drawImage(raw, transform(orientation, raw.getWidth(), raw.getHeight()), null);
            } finally {
                graphics.dispose();
                raw.flush();
            }
            return normalized;
        }

        private Image encoded(Region region, BufferedImage image) throws IOException {
            try (ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                if (!ImageIO.write(image, "png", bytes)) throw new IOException("PNG 编码器不可用");
                byte[] value = bytes.toByteArray();
                return new Image(region, value, DrawingPrompts.hash(value));
            } finally {
                image.flush();
            }
        }

        /**
         * 结束当前附件资源，失败或取消同样关闭 PDF 和解码器。
         */
        @Override
        public void close() throws IOException {
            if (pdf != null) pdf.close();
            if (images != null) images.dispose();
            if (input != null) input.close();
        }
    }
}
