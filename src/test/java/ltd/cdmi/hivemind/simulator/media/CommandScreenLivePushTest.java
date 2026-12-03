// SPDX-License-Identifier: AGPL-3.0-or-later
package ltd.cdmi.hivemind.simulator.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.cdmi.hivemind.simulator.config.LiveConfigStore;
import ltd.cdmi.hivemind.simulator.config.MqttProperties;
import ltd.cdmi.hivemind.simulator.config.RuntimeConfig;
import ltd.cdmi.hivemind.simulator.config.SimulatorProperties;
import ltd.cdmi.hivemind.simulator.diagnostic.DiagnosticLogRecorder;
import ltd.cdmi.hivemind.simulator.handler.DrcCommandHandler;
import ltd.cdmi.hivemind.simulator.handler.LiveStreamSimulator;
import ltd.cdmi.hivemind.simulator.handler.ServiceCommandHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.awt.image.BufferedImage;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("指令字幕流（黑底白字接收命令推流）测试")
class CommandScreenLivePushTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("CommandFeed 仅收录下行指令并按行格式化，忽略 send 与 heart_beat")
    void commandFeedFiltersAndFormats() {
        CommandFeed feed = new CommandFeed();
        assertEquals(0, feed.version());
        assertEquals(0, feed.totalCount());

        // send 方向与非指令通道应被忽略
        feed.onMessage("send", "thing/product/SN001/services_reply", "{\"method\":\"live_start_push\"}");
        feed.onMessage("recv", "thing/product/SN001/events_reply", "{\"method\":\"flighttask_progress\"}");
        feed.onMessage("recv", "thing/product/SN001/drc/down", "{\"method\":\"heart_beat\",\"data\":{\"seq\":1}}");
        assertEquals(0, feed.totalCount());

        // 下行指令应被收录
        feed.onMessage("recv", "thing/product/SN001/services",
                "{\"method\":\"flighttask_prepare\",\"data\":{\"flight_id\":\"f-1\"}}");
        feed.onMessage("recv", "thing/product/SN001/property/set",
                "{\"data\":{\"night_lights_state\":1}}");
        feed.onMessage("recv", "thing/product/SN001/drc/down",
                "{\"method\":\"stick_control\",\"data\":{\"roll\":1024}}");

        assertEquals(3, feed.totalCount());
        assertEquals(3, feed.version());
        List<String> lines = feed.latest(10);
        assertEquals(3, lines.size());
        assertTrue(lines.get(0).contains("[services] flighttask_prepare"));
        assertTrue(lines.get(0).contains("\"flight_id\":\"f-1\""));
        assertTrue(lines.get(1).contains("[property/set] property_set"));
        assertTrue(lines.get(2).contains("[drc] stick_control"));

        feed.clear();
        assertTrue(feed.latest(10).isEmpty());
        assertEquals(4, feed.version());
    }

    @Test
    @DisplayName("CommandScreenRenderer 渲染纯黑背景 + 白色文字帧")
    void rendererProducesBlackBgAndWhiteText() {
        CommandScreenRenderer renderer = new CommandScreenRenderer("SN: 8UUXN123 | video_id: cam-0");
        List<String> lines = List.of(
                "12:00:01.000 [services] live_start_push  {\"url\":\"rtmp://127.0.0.1:1935/live/test\"}",
                "12:00:02.500 [services] takeoff_to_point  {\"target_height\":50}"
        );
        byte[] bgr = renderer.renderFrame(lines, 2);
        assertEquals(CommandScreenRenderer.WIDTH * CommandScreenRenderer.HEIGHT * 3, bgr.length);

        BufferedImage img = renderer.renderImage(lines, 2);
        // 角落像素为纯黑背景 (#000000)
        assertEquals(0xFF000000, img.getRGB(0, 0), "左上角背景应为纯黑");
        assertEquals(0xFF000000, img.getRGB(CommandScreenRenderer.WIDTH - 1, CommandScreenRenderer.HEIGHT - 1),
                "右下角背景应为纯黑");

        // 画面中存在高亮度白色文字像素
        int brightPixels = 0;
        for (int y = 0; y < CommandScreenRenderer.HEIGHT; y += 2) {
            for (int x = 0; x < CommandScreenRenderer.WIDTH; x += 2) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (r > 200 && g > 200 && b > 200) {
                    brightPixels++;
                }
            }
        }
        assertTrue(brightPixels > 100, "应渲染出清晰的白色文字像素，实际亮像素数=" + brightPixels);
    }

    @Test
    @DisplayName("buildCommandScreenCommand 构建 rawvideo bgr24 stdin 到 flv/whip 的 FFmpeg 命令")
    void buildCommandScreenCommandForRtmpAndWhip() {
        List<String> rtmpCmd = FfmpegWhipPusher.buildCommandScreenCommand(
                "ffmpeg", "rtmp://127.0.0.1:1935/live/test", FfmpegWhipPusher.URL_TYPE_RTMP);
        assertTrue(rtmpCmd.contains("rawvideo"));
        assertTrue(rtmpCmd.contains("bgr24"));
        assertTrue(rtmpCmd.contains("pipe:0"));
        assertEquals("flv", rtmpCmd.get(rtmpCmd.size() - 2));
        assertEquals("rtmp://127.0.0.1:1935/live/test", rtmpCmd.get(rtmpCmd.size() - 1));

        List<String> whipCmd = FfmpegWhipPusher.buildCommandScreenCommand(
                "ffmpeg", "http://127.0.0.1:1985/rtc/v1/whip/?app=live&stream=s1", FfmpegWhipPusher.URL_TYPE_WEBRTC);
        assertEquals("whip", whipCmd.get(whipCmd.size() - 2));
    }

    @Test
    @DisplayName("LiveStreamSimulator 按 sourceMode 在指令字幕流与视频文件间切换")
    void liveStreamSimulatorSelectsCommandScreenByMode() throws Exception {
        LiveConfigStore store = Mockito.mock(LiveConfigStore.class);
        MqttProperties mqttProps = new MqttProperties("127.0.0.1", 1883, "", "", "", "");
        SimulatorProperties simProps = new SimulatorProperties(
                null, null, new SimulatorProperties.Live(true, "ffmpeg", "", null),
                null, null, null, null, null, null);
        RuntimeConfig runtimeConfig = new RuntimeConfig(mqttProps, simProps, store);

        FfmpegWhipPusher mockPusher = Mockito.mock(FfmpegWhipPusher.class);
        Mockito.when(mockPusher.isPushAvailable(FfmpegWhipPusher.URL_TYPE_RTMP)).thenReturn(true);
        Mockito.when(mockPusher.startCommandScreenPush(Mockito.anyString(), Mockito.anyString(),
                Mockito.eq(FfmpegWhipPusher.URL_TYPE_RTMP), Mockito.any(), Mockito.anyString()))
                .thenReturn(true);
        Mockito.when(mockPusher.startPush(Mockito.anyString(), Mockito.anyString(),
                Mockito.anyString(), Mockito.eq(FfmpegWhipPusher.URL_TYPE_RTMP)))
                .thenReturn(false);

        CommandFeed feed = new CommandFeed();
        LiveStreamSimulator simulator = new LiveStreamSimulator(
                Mockito.mock(ServiceCommandHandler.class),
                Mockito.mock(DrcCommandHandler.class),
                runtimeConfig, mockPusher, new DiagnosticLogRecorder(), feed);

        var startReq = MAPPER.readTree("""
                {"url_type":1,"url":"rtmp://127.0.0.1:1935/live/cmd","video_id":"SN/165-0-7/normal-0","video_quality":2}
                """);

        // 1. 默认 auto 模式且无视频目录 -> 自动走指令字幕流
        Map<String, Object> resAuto = simulator.handle("live_start_push", startReq);
        assertEquals(0, resAuto.get("result"));
        Mockito.verify(mockPusher, Mockito.times(1)).startCommandScreenPush(
                Mockito.eq("SN/165-0-7/normal-0"),
                Mockito.eq("rtmp://127.0.0.1:1935/live/cmd"),
                Mockito.eq(FfmpegWhipPusher.URL_TYPE_RTMP),
                Mockito.same(feed),
                Mockito.anyString());

        // 2. command 模式 -> 始终走指令字幕流
        runtimeConfig.setLiveSourceMode(RuntimeConfig.LIVE_SOURCE_COMMAND);
        Map<String, Object> resCmd = simulator.handle("live_start_push", startReq);
        assertEquals(0, resCmd.get("result"));
        Mockito.verify(mockPusher, Mockito.times(2)).startCommandScreenPush(
                Mockito.anyString(), Mockito.anyString(),
                Mockito.eq(FfmpegWhipPusher.URL_TYPE_RTMP), Mockito.same(feed), Mockito.anyString());

        // 3. video 模式且无视频文件 -> 走 startPush（返回 false -> 513013）
        runtimeConfig.setLiveSourceMode(RuntimeConfig.LIVE_SOURCE_VIDEO);
        Map<String, Object> resVideo = simulator.handle("live_start_push", startReq);
        assertEquals(513013, resVideo.get("result"));
        Mockito.verify(mockPusher, Mockito.times(1)).startPush(
                Mockito.eq("SN/165-0-7/normal-0"),
                Mockito.eq("rtmp://127.0.0.1:1935/live/cmd"),
                Mockito.eq(""),
                Mockito.eq(FfmpegWhipPusher.URL_TYPE_RTMP));
    }

    @Test
    @DisplayName("本机 FFmpeg 可将指令字幕流 BGR24 帧编码封装为 FLV 文件")
    void realFfmpegEncodesCommandScreenToFlv(@TempDir Path tempDir) throws Exception {
        // 仅在本机安装了 ffmpeg 时运行端到端编码验证
        Process check;
        try {
            check = new ProcessBuilder("ffmpeg", "-version").start();
            if (!check.waitFor(5, TimeUnit.SECONDS) || check.exitValue() != 0) {
                return;
            }
        } catch (Exception e) {
            return;
        }

        Path outFlv = tempDir.resolve("command-screen.flv");
        List<String> cmd = FfmpegWhipPusher.buildCommandScreenCommand(
                "ffmpeg", outFlv.toAbsolutePath().toString(), FfmpegWhipPusher.URL_TYPE_RTMP);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process proc = pb.start();

        CommandScreenRenderer renderer = new CommandScreenRenderer("TEST-DOCK");
        byte[] frame = renderer.renderFrame(List.of("12:00:00.000 [services] return_home  {}"), 1);
        try (OutputStream os = proc.getOutputStream()) {
            for (int i = 0; i < 5; i++) {
                os.write(frame);
            }
            os.flush();
        }
        String output = new String(proc.getInputStream().readAllBytes());
        assertTrue(proc.waitFor(15, TimeUnit.SECONDS), "ffmpeg 应在 15s 内完成编码");
        assertEquals(0, proc.exitValue(), "ffmpeg 编码失败: " + output);
        assertTrue(Files.exists(outFlv) && Files.size(outFlv) > 1024,
                "输出 FLV 视频流文件应存在且非空，size=" + (Files.exists(outFlv) ? Files.size(outFlv) : 0));
    }
}
