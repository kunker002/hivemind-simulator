// SPDX-License-Identifier: AGPL-3.0-or-later
package ltd.cdmi.hivemind.simulator.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * 接收指令文本流：收集 MQTT 下行（平台 → 设备）指令，格式化为一行一行的文本，
 * 供“指令字幕流”（黑底白字直播画面）实时渲染。
 * <p>只收录指令通道：{@code services} / {@code property/set} / {@code drc/down}，
 * 以及平台对设备请求的应答 {@code requests_reply}；忽略 {@code events_reply}/{@code status_reply}
 * 等纯确认消息与 DRC 心跳（heart_beat），避免刷屏。</p>
 * <p>线程安全，有界保留最近 {@value #MAX_LINES} 行。单机场为 Spring Bean；多机场每个虚拟机场各自 new 一个。</p>
 */
@Component
public class CommandFeed {

    /** 最多保留行数（画面一屏约 20~30 行，多留一些供 REST 查询） */
    public static final int MAX_LINES = 200;
    /** 单行 data 摘要最大字符数（超长截断，避免一条指令占满整屏） */
    static final int MAX_DATA_CHARS = 160;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> IGNORED_METHODS = Set.of("heart_beat");

    private final Deque<String> lines = new ArrayDeque<>();
    private volatile long version = 0;
    private volatile long totalCount = 0;

    /**
     * 处理一条 MQTT 消息：若为下行指令则格式化后追加。
     *
     * @param direction "recv" / "send"
     * @param topic     MQTT topic
     * @param payload   消息体（JSON）
     */
    public void onMessage(String direction, String topic, String payload) {
        if (!"recv".equals(direction) || topic == null) {
            return;
        }
        String channel = channelOf(topic);
        if (channel == null) {
            return;
        }
        String line = format(channel, payload);
        if (line != null) {
            append(line);
        }
    }

    /** 直接追加一行文本（测试 / 手动注入）。 */
    public void append(String line) {
        synchronized (lines) {
            lines.addLast(line);
            while (lines.size() > MAX_LINES) {
                lines.pollFirst();
            }
            totalCount++;
            version++;
        }
    }

    /** 返回最近 {@code limit} 行（正序：旧 → 新）。 */
    public List<String> latest(int limit) {
        synchronized (lines) {
            List<String> all = new ArrayList<>(lines);
            int from = Math.max(0, all.size() - Math.max(0, limit));
            return new ArrayList<>(all.subList(from, all.size()));
        }
    }

    /** 清空。 */
    public void clear() {
        synchronized (lines) {
            lines.clear();
            version++;
        }
    }

    /** 内容版本号（每次变化 +1，渲染端据此判断是否需要重绘）。 */
    public long version() {
        return version;
    }

    /** 累计接收指令条数（含已淘汰）。 */
    public long totalCount() {
        return totalCount;
    }

    /**
     * 根据 topic 判断指令通道，非指令通道返回 null。
     */
    static String channelOf(String topic) {
        if (topic.endsWith("/services")) return "services";
        if (topic.endsWith("/property/set")) return "property/set";
        if (topic.endsWith("/drc/down")) return "drc";
        if (topic.endsWith("/requests_reply")) return "requests_reply";
        return null;
    }

    /**
     * 格式化为一行：{@code HH:mm:ss.SSS [通道] method data摘要}。
     * payload 非 JSON 时按原文截断显示。
     */
    static String format(String channel, String payload) {
        String time = LocalTime.now().format(TIME_FMT);
        String method = "";
        String data = "";
        try {
            JsonNode node = MAPPER.readTree(payload == null ? "" : payload);
            if (node != null && node.isObject()) {
                method = node.path("method").asText("");
                JsonNode d = node.get("data");
                if (d != null && !d.isNull() && !(d.isObject() && d.isEmpty())) {
                    data = d.toString();
                }
            } else {
                data = payload == null ? "" : payload;
            }
        } catch (Exception e) {
            data = payload == null ? "" : payload;
        }
        if (IGNORED_METHODS.contains(method)) {
            return null;
        }
        if (method.isEmpty()) {
            method = "property/set".equals(channel) ? "property_set" : "-";
        }
        data = data.replace('\n', ' ').replace('\r', ' ');
        if (data.length() > MAX_DATA_CHARS) {
            data = data.substring(0, MAX_DATA_CHARS) + "…";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(time).append(" [").append(channel).append("] ").append(method);
        if (!data.isEmpty()) {
            sb.append("  ").append(data);
        }
        return sb.toString();
    }
}
