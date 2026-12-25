package com.shenzhenenergy.newplatform.knowledge.metal;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * 加载版本化工程图纸提示词，长规则不经过聊天 Tool 的问题长度限制，也不打印到日志。
 */
final class DrawingPrompts {
    /**
     * 修改提示词必须发布新资源版本，已有任务按保存的版本恢复。
     */
    static final String VERSION = "mims-drawing-v1";
    static final List<String> TITLES = List.of("图纸整体概览", "完整外观描述", "各视图及对应关系",
            "零部件与装配关系", "尺寸、标高与定位关系", "文字、表格与技术要求", "未确认信息与重建边界");
    static final String SYSTEM = resource("system");
    static final String HASH = hash(SYSTEM + resource("region") + resource("page"));

    private DrawingPrompts() {
    }

    /**
     * 将实际输入清单和已识读证据填入任务；证据始终是资料，不能覆盖系统规则。
     */
    static String task(String type, String sources, String images, String evidence) {
        return resource(type).replace("{{source_manifest}}", sources)
                .replace("{{image_manifest}}", images).replace("{{region_evidence}}", evidence)
                .replace("{{verification_evidence}}", "本次没有额外局部复核，不得声称已执行。")
                .replace("{{regionId}}", "实际区域标识")
                + ("page".equals(type) ? "\n若实际页面完全空白，只输出[空白页]；不得将局部不清或没有文字的图纸当成空白页。" : "");
    }

    /**
     * 为来源、图像和分块计算原始字节摘要，不对工程符号做字符归一化。
     */
    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JDK 缺少 SHA-256", error);
        }
    }

    static String hash(String value) {
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String resource(String name) {
        try (var stream = new ClassPathResource("prompts/mims-drawing/v1/" + name + ".txt").getInputStream()) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("工程图纸提示词资源不可用: " + name, error);
        }
    }
}
