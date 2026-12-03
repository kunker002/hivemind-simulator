// SPDX-License-Identifier: AGPL-3.0-or-later
package ltd.cdmi.hivemind.simulator.media;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * “指令字幕流”画面渲染器：纯黑背景 + 白色文字，逐行显示接收到的指令（最新在底部，满屏向上滚动）。
 * <p>使用 Java2D 在内存中绘制 BGR24 帧，通过 stdin 管道喂给 ffmpeg（{@code -f rawvideo -pix_fmt bgr24}），
 * 不依赖 ffmpeg 的 drawtext/libfreetype 编译选项，也无需任何视频文件，Windows/Linux/Docker 一致。</p>
 */
public class CommandScreenRenderer {

    private static final Logger log = LoggerFactory.getLogger(CommandScreenRenderer.class);

    public static final int WIDTH = 1280;
    public static final int HEIGHT = 720;
    private static final int MARGIN = 24;
    private static final int FONT_SIZE = 20;
    private static final DateTimeFormatter CLOCK_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 优先使用含中文字形的等宽/无衬线字体，均不可用时回退 Java 逻辑字体 Monospaced */
    private static final List<String> FONT_CANDIDATES = List.of(
            "Sarasa Mono SC", "Noto Sans Mono CJK SC", "WenQuanYi Zen Hei Mono", "WenQuanYi Micro Hei Mono",
            "Microsoft YaHei Mono", "NSimSun", "Microsoft YaHei", "SimHei",
            "Noto Sans CJK SC", "WenQuanYi Micro Hei", "PingFang SC", "DejaVu Sans Mono");

    private static volatile Font cachedFont;

    private final String title;
    private final BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_3BYTE_BGR);
    private volatile boolean renderFailedLogged = false;

    public CommandScreenRenderer(String title) {
        this.title = title == null ? "" : title;
    }

    /**
     * 渲染一帧并返回 BGR24 字节（长度 = WIDTH * HEIGHT * 3）。
     *
     * @param lines      指令行（正序：旧 → 新）
     * @param totalCount 累计接收指令数（显示在标题栏）
     */
    public synchronized byte[] renderFrame(List<String> lines, long totalCount) {
        renderToImage(lines, totalCount);
        byte[] data = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        return Arrays.copyOf(data, data.length);
    }

    /** 渲染一帧并返回图像副本（供 REST 预览 PNG）。 */
    public synchronized BufferedImage renderImage(List<String> lines, long totalCount) {
        renderToImage(lines, totalCount);
        BufferedImage copy = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_3BYTE_BGR);
        copy.setData(image.getRaster());
        return copy;
    }

    private void renderToImage(List<String> lines, long totalCount) {
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, WIDTH, HEIGHT);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.setFont(resolveFont());
            FontMetrics fm = g.getFontMetrics();
            int lineH = fm.getHeight() + 4;
            int textW = WIDTH - MARGIN * 2;

            // 标题栏：设备/流标识 + 累计条数 + 时钟（时钟每秒变化，确保画面持续刷新）
            String header = (title.isEmpty() ? "" : title + "   ") + "接收指令 " + totalCount + " 条   "
                    + LocalDateTime.now().format(CLOCK_FMT);
            int y = MARGIN + fm.getAscent();
            g.drawString(clip(header, fm, textW), MARGIN, y);
            int sepY = y + fm.getDescent() + 8;
            g.fillRect(MARGIN, sepY, textW, 1);

            int top = sepY + 12;
            int rows = Math.max(1, (HEIGHT - top - MARGIN) / lineH);
            List<String> wrapped = new ArrayList<>();
            List<String> src = lines == null ? List.of() : lines;
            // 只需包装尾部足够填满屏幕的行
            for (int i = src.size() - 1; i >= 0 && wrapped.size() < rows; i--) {
                List<String> parts = wrap(src.get(i), fm, textW);
                for (int j = parts.size() - 1; j >= 0 && wrapped.size() < rows; j--) {
                    wrapped.add(0, parts.get(j));
                }
            }
            if (wrapped.isEmpty()) {
                wrapped.add("等待平台下发指令…");
            }
            int baseline = top + fm.getAscent();
            for (String row : wrapped) {
                g.drawString(row, MARGIN, baseline);
                baseline += lineH;
            }
        } catch (Throwable t) {
            // 字体子系统异常（如精简容器缺少 fontconfig）：保持黑屏不中断推流，仅记录一次
            if (!renderFailedLogged) {
                renderFailedLogged = true;
                log.warn("指令字幕流文字渲染失败（推送纯黑画面）: {}", t.toString());
            }
        } finally {
            g.dispose();
        }
    }

    /** 按像素宽度折行（逐字符，兼容中英文）。 */
    static List<String> wrap(String text, FontMetrics fm, int maxWidth) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            out.add("");
            return out;
        }
        StringBuilder cur = new StringBuilder();
        int curW = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int w = fm.charWidth(cp);
            if (curW + w > maxWidth && cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
                cur.append("    ");
                curW = fm.stringWidth("    ");
            }
            cur.appendCodePoint(cp);
            curW += w;
            i += Character.charCount(cp);
        }
        out.add(cur.toString());
        return out;
    }

    private static String clip(String text, FontMetrics fm, int maxWidth) {
        if (fm.stringWidth(text) <= maxWidth) return text;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (fm.stringWidth(sb.toString() + text.charAt(i) + "…") > maxWidth) break;
            sb.append(text.charAt(i));
        }
        return sb + "…";
    }

    /** 选择可显示中文的字体（结果缓存）。 */
    static Font resolveFont() {
        Font f = cachedFont;
        if (f != null) return f;
        Font chosen = null;
        try {
            Set<String> available = new HashSet<>(Arrays.asList(
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
            for (String name : FONT_CANDIDATES) {
                if (available.contains(name)) {
                    Font candidate = new Font(name, Font.PLAIN, FONT_SIZE);
                    if (candidate.canDisplay('指')) {
                        chosen = candidate;
                        break;
                    }
                    if (chosen == null && "DejaVu Sans Mono".equals(name)) {
                        chosen = candidate;
                    }
                }
            }
        } catch (Throwable t) {
            log.warn("枚举系统字体失败，使用 Monospaced: {}", t.toString());
        }
        if (chosen == null || !chosen.canDisplay('指')) {
            Font mono = new Font(Font.MONOSPACED, Font.PLAIN, FONT_SIZE);
            if (chosen == null || mono.canDisplay('指')) {
                chosen = mono;
            }
        }
        cachedFont = chosen;
        log.info("指令字幕流字体: {}", chosen.getFontName());
        return chosen;
    }
}
