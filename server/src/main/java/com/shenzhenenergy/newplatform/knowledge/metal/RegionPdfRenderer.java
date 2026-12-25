package com.shenzhenenergy.newplatform.knowledge.metal;

import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.PDImage;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.rendering.PageDrawer;
import org.apache.pdfbox.rendering.PageDrawerParameters;
import org.apache.pdfbox.util.Matrix;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * 普通 JPEG 扫描 PDF 按源像素区域解码；复杂遮罩/图层交给 PDFBox 保持原有显示语义。
 */
final class RegionPdfRenderer extends PDFRenderer {
    private Rectangle canvas;

    RegionPdfRenderer(PDDocument document) {
        super(document);
        // 概览图也允许解码器采样，不能先把整张600DPI扫描图解码后再缩小。
        setSubsamplingAllowed(true);
    }

    /**
     * 单读取器顺序渲染，显式保存设备画布边界，避免 PDF 内部 clip 覆盖 tile 区域。
     */
    void renderRegion(int page, Graphics2D graphics, float scale, int width, int height) throws IOException {
        canvas = new Rectangle(0, 0, width, height);
        renderPageToGraphics(page, graphics, scale, scale);
    }

    /**
     * 为本次概览或裁片安装带独立设备边界的绘制器。
     */
    @Override
    protected PageDrawer createPageDrawer(PageDrawerParameters parameters) throws IOException {
        return new RegionDrawer(parameters, canvas);
    }

    /**
     * 保留原生文字、矢量、混合与裁剪绘制，仅缩小普通 DCT 扫描图的输入栅格。
     */
    private static final class RegionDrawer extends PageDrawer {
        private final Rectangle canvas;
        private Graphics2D pageGraphics;

        private RegionDrawer(PageDrawerParameters parameters, Rectangle canvas) throws IOException {
            super(parameters);
            this.canvas = canvas;
        }

        /**
         * 记录主画布身份；透明组、图案及软遮罩的离屏画布均不能套用外层 tile 坐标。
         */
        @Override
        public void drawPage(Graphics2D graphics, PDRectangle cropBox) throws IOException {
            pageGraphics = graphics;
            try {
                super.drawPage(graphics, cropBox);
            } finally {
                pageGraphics = null;
            }
        }

        /**
         * JPEG 无遮罩、无隐藏图层时才使用 ROI；其余类型仍由原生路径完整解释。
         */
        @Override
        public void drawImage(PDImage image) throws IOException {
            if (canvas == null || getGraphics() != pageGraphics || !(image instanceof PDImageXObject object)
                    || !COSName.DCT_DECODE.equals(object.getCOSObject().getDictionaryObject(COSName.FILTER))
                    || image.isStencil() || object.getCOSObject().containsKey(COSName.MASK)
                    || object.getCOSObject().containsKey(COSName.SMASK) || object.getOptionalContent() != null) {
                super.drawImage(image);
                return;
            }
            Matrix original = getGraphicsState().getCurrentTransformationMatrix();
            int width = image.getWidth();
            int height = image.getHeight();
            AffineTransform pixelToDevice = getGraphics().getTransform();
            pixelToDevice.concatenate(original.createAffineTransform());
            pixelToDevice.concatenate(new AffineTransform(1.0 / width, 0, 0, -1.0 / height, 0, 1));
            Rectangle crop;
            try {
                crop = pixelToDevice.createInverse().createTransformedShape(canvas).getBounds();
            } catch (NoninvertibleTransformException ignored) {
                super.drawImage(image);
                return;
            }
            int sample = Math.max(1, getSubsampling(image, original.createAffineTransform()));
            crop.grow(sample * 2, sample * 2);
            crop = crop.intersection(new Rectangle(0, 0, width, height));
            if (crop.isEmpty()) return;
            // 与整页采样网格对齐并保留插值边缘，避免裁片边界的细线缺失或接缝。
            int x = crop.x / sample * sample;
            int y = crop.y / sample * sample;
            crop = new Rectangle(x, y, Math.min(width, ((crop.x + crop.width + sample - 1) / sample) * sample) - x,
                    Math.min(height, ((crop.y + crop.height + sample - 1) / sample) * sample) - y);
            if (crop.width == width && crop.height == height) {
                super.drawImage(image);
                return;
            }
            PDImage region = regionImage(image, crop);
            AffineTransform placement = original.createAffineTransform();
            placement.translate(crop.x / (double) width, 1 - (crop.y + crop.height) / (double) height);
            placement.scale(crop.width / (double) width, crop.height / (double) height);
            getGraphicsState().setCurrentTransformationMatrix(new Matrix(placement));
            try {
                super.drawImage(region);
            } finally {
                getGraphicsState().setCurrentTransformationMatrix(original);
            }
        }

        private PDImage regionImage(PDImage original, Rectangle crop) {
            // PDFBox 的绘制/颜色/混合逻辑继续使用 super，仅代理尺寸和真实区域解码；不复制其渲染实现。
            return (PDImage) Proxy.newProxyInstance(PDImage.class.getClassLoader(), new Class<?>[]{PDImage.class}, (proxy, method, args) -> {
                if ("getWidth".equals(method.getName())) return crop.width;
                if ("getHeight".equals(method.getName())) return crop.height;
                if ("getImage".equals(method.getName())) {
                    int sample = args == null || args.length == 0 ? 1 : (Integer) args[1];
                    Rectangle requested = args == null || args.length == 0 ? null : (Rectangle) args[0];
                    Rectangle source = requested == null ? crop : new Rectangle(crop.x + requested.x, crop.y + requested.y,
                            requested.width, requested.height).intersection(crop);
                    return original.getImage(source, sample);
                }
                try {
                    return method.invoke(original, args);
                } catch (InvocationTargetException error) {
                    throw error.getCause();
                }
            });
        }
    }
}
