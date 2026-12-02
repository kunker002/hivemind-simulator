// Copyright (C) 2026 CDMI
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU Affero General Public License as
// published by the Free Software Foundation, either version 3 of the
// License, or (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
// GNU Affero General Public License for more details.
//
// You should have received a copy of the GNU Affero General Public License
// along with this program. If not, see <https://www.gnu.org/licenses/>.

package ltd.cdmi.hivemind.simulator.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.cdmi.dji.cloudapi.sdk.model.DockModel;
import ltd.cdmi.dji.cloudapi.sdk.model.DroneModel;
import ltd.cdmi.dji.cloudapi.sdk.model.RcModel;
import ltd.cdmi.hivemind.simulator.config.LiveConfigStore;
import ltd.cdmi.hivemind.simulator.config.MqttProperties;
import ltd.cdmi.hivemind.simulator.config.RuntimeConfig;
import ltd.cdmi.hivemind.simulator.config.SimulatorProperties;
import ltd.cdmi.hivemind.simulator.device.DeviceMode;
import ltd.cdmi.hivemind.simulator.device.DeviceSimulator;
import ltd.cdmi.hivemind.simulator.device.DeviceState;
import ltd.cdmi.hivemind.simulator.device.DockOnlineService;
import ltd.cdmi.hivemind.simulator.device.PilotOnlineService;
import ltd.cdmi.hivemind.simulator.device.osd.Dock3OsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.M4DDroneOsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.RcPlusOsdBuilder;
import ltd.cdmi.hivemind.simulator.diagnostic.CoverageRecorder;
import ltd.cdmi.hivemind.simulator.diagnostic.DiagnosticCode;
import ltd.cdmi.hivemind.simulator.diagnostic.DiagnosticLogRecorder;
import ltd.cdmi.hivemind.simulator.mqtt.DockTopicSchema;
import ltd.cdmi.hivemind.simulator.mqtt.DrcConnectionManager;
import ltd.cdmi.hivemind.simulator.mqtt.MonitorService;
import ltd.cdmi.hivemind.simulator.mqtt.MqttClientManager;
import ltd.cdmi.hivemind.simulator.web.SimulatorController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

/**
 * 模拟手动飞行闭环与修复验证测试。
 * <p>覆盖：偏航双精度积分不截断、高度地面下限保护、速度/mode_code/control_mode 联动、
 * 停流超时自动回平、强降/急停闭环、自动飞行接管中断、Pilot 上线不在舱、
 * DRC 周期遥测走专用连接与高频推送、以及本地手动飞行 REST 端点。</p>
 */
class ManualFlightClosureTest {

    private static final long SECOND_NANOS = 1_000_000_000L;

    private SimulatorProperties testProps() {
        return new SimulatorProperties(
                new SimulatorProperties.Location(30.67, 104.07, 500.0),
                new SimulatorProperties.Log(2000),
                new SimulatorProperties.Live(false, "", "", null),
                new SimulatorProperties.Media("", false, 0, false, 0),
                null, null, null, null, null);
    }

    private RuntimeConfig runtimeConfig() {
        RuntimeConfig rc = new RuntimeConfig(
                new MqttProperties("127.0.0.1", 1883, "user", "pass", "sim-", "mon-"),
                testProps(),
                new LiveConfigStore());
        rc.setDockType(DockModel.DOCK3);
        return rc;
    }

    private DeviceState flyingState() {
        DeviceState state = new DeviceState();
        state.setOnline(true);
        state.setDroneActivated(true);
        state.setDroneInDock(false);
        state.setDroneLatitude(30.67);
        state.setDroneLongitude(104.07);
        state.setDroneHeight(50.0);
        state.setDroneElevation(550.0);
        state.setAttitudeYaw(0.0);
        return state;
    }

    private DrcCommandHandler createHandler(DeviceState state, RuntimeConfig rc,
                                            FlightCommandSimulator flightSim) {
        MqttClientManager mqtt = mock(MqttClientManager.class);
        DockTopicSchema schema = new DockTopicSchema();
        AiSimulator aiSimulator = new AiSimulator(mqtt, rc, schema);
        DrcCommandHandler handler = new DrcCommandHandler(
                testProps(), mqtt, new ObjectMapper(), state,
                mock(DiagnosticLogRecorder.class), mock(CoverageRecorder.class),
                rc, schema, aiSimulator, mock(DrcConnectionManager.class));
        if (flightSim != null) {
            handler.setFlightCommandSimulator(flightSim);
        }
        handler.init();
        return handler;
    }

    @DisplayName("偏航双精度积分：10Hz 轻推偏航杆不因强转 long 截断卡死，逆时针正确回绕到 359.x")
    @Test
    void yawIntegrationPreservesFractionalDegreesAndWrapsCounterClockwise() {
        DeviceState state = flyingState();
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), null);

        // 10Hz（dt=0.1s），轻推 15% 杆量（1024 + 99 = 1123 → 0.15 × 60°/s × 0.1s = 0.9°/帧）
        handler.integrateStick(SECOND_NANOS, 1024, 1024, 1024, 1123);
        handler.integrateStick(SECOND_NANOS + 100_000_000L, 1024, 1024, 1024, 1123);
        assertEquals(0.9, state.getAttitudeYaw(), 1e-6, "单步 0.9° 不应被截断为 0");

        // 逆时针轻推（1024 - 99 = 925 → -0.9°/帧），两步后回到 359.1°
        handler.integrateStick(SECOND_NANOS + 200_000_000L, 1024, 1024, 1024, 925);
        handler.integrateStick(SECOND_NANOS + 300_000_000L, 1024, 1024, 1024, 925);
        assertEquals(359.1, state.getAttitudeYaw(), 1e-6, "逆时针跨 0° 应平滑回绕到 359.1°");
        handler.destroy();
    }

    @DisplayName("高度地面下限保护：下拉油门触地停在 0m，不会钻入地下，垂直速度归零")
    @Test
    void throttleDownClampsAtGroundLevel() {
        DeviceState state = flyingState();
        state.setDroneHeight(1.0);
        state.setDroneElevation(501.0);
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), null);

        handler.integrateStick(SECOND_NANOS, 1024, 1024, 364, 1024);
        // dt=0.5s，下降期望 -2.5m，但初始高度仅 1.0m → 应停在 0.0m / elevation=500.0
        handler.integrateStick(SECOND_NANOS + 500_000_000L, 1024, 1024, 364, 1024);

        assertEquals(0.0, state.getDroneHeight(), 1e-9, "相对高度不应低于 0m");
        assertEquals(500.0, state.getDroneElevation(), 1e-9, "椭球高应停在起飞点海拔 500m");
        assertEquals(0.0, state.getVerticalSpeed(), 1e-9, "触地继续下拉时垂直速度应归零");
        handler.destroy();
    }

    @DisplayName("打杆同步更新速度、mode_code=3（手动飞行）并在停流超时后自动回平")
    @Test
    void stickUpdatesVelocityModeCodeAndAutoLevelsOnTimeout() throws Exception {
        DeviceState state = flyingState();
        state.setDroneModeCode(5);
        FlightCommandSimulator flightSim = mock(FlightCommandSimulator.class);
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), flightSim);

        handler.integrateStick(SECOND_NANOS, 1024, 1684, 1684, 1024);
        assertEquals(3, state.getDroneModeCode(), "打杆应切入 mode_code=3（手动飞行）");
        assertEquals(10.0, state.getHorizontalSpeed(), 1e-6, "满杆前推水平速度应为 10m/s");
        assertEquals(10.0, state.getSpeedX(), 1e-6, "机头朝北时 speed_x 应为 10m/s");
        assertEquals(0.0, state.getSpeedY(), 1e-6, "机头朝北纯前推时 speed_y 应为 0");
        assertEquals(5.0, state.getVerticalSpeed(), 1e-6, "满杆上升垂直速度应为 5m/s");
        assertEquals(-15.0, state.getAttitudePitch(), 1e-6);
        verify(flightSim, atLeastOnce()).interruptForManualTakeover();

        // 等待停流超时（600ms）后应自动回平姿态与归零速度
        Thread.sleep(750);
        assertEquals(0.0, state.getAttitudePitch(), 1e-9, "停流超时后俯仰角应自动回平");
        assertEquals(0.0, state.getAttitudeRoll(), 1e-9, "停流超时后横滚角应自动回平");
        assertEquals(0.0, state.getHorizontalSpeed(), 1e-9, "停流超时后水平速度应归零");
        assertEquals(0.0, state.getVerticalSpeed(), 1e-9, "停流超时后垂直速度应归零");
        handler.destroy();
    }

    @DisplayName("强制降落闭环：进入降落状态、屏蔽打杆、逐步降落至 0m 并切回待机")
    @Test
    void forceLandingDescendsToGroundAndIgnoresStick() throws Exception {
        DeviceState state = flyingState();
        state.setDroneHeight(2.5);
        state.setDroneElevation(502.5);
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), null);

        Method handleDrc = DrcCommandHandler.class.getDeclaredMethod("handleDrcCommand", String.class, String.class);
        handleDrc.setAccessible(true);
        handleDrc.invoke(handler, "thing/product/test/drc/down",
                "{\"method\":\"drc_force_landing\",\"data\":{},\"seq\":1}");

        assertEquals(12, state.getDroneModeCode(), "强制降落应立即设置 mode_code=12");
        assertTrue(handler.isLandingActive(), "强制降落应启动降落过程");

        // 降落期间打杆应被忽略
        double latBefore = state.getDroneLatitude();
        handler.integrateStick(SECOND_NANOS, 1024, 1684, 1684, 1024);
        handler.integrateStick(SECOND_NANOS + 500_000_000L, 1024, 1684, 1684, 1024);
        assertEquals(latBefore, state.getDroneLatitude(), 1e-9, "强制降落期间不应响应水平杆量");

        // 手动推进两步降落（每次 1.5m）：2.5 → 1.0 → 0.0
        handler.advanceLandingStep();
        assertEquals(1.0, state.getDroneHeight(), 1e-6);
        assertEquals(12, state.getDroneModeCode());

        handler.advanceLandingStep();
        assertEquals(0.0, state.getDroneHeight(), 1e-9);
        assertEquals(500.0, state.getDroneElevation(), 1e-9);
        assertEquals(0, state.getDroneModeCode(), "落地后应恢复待机 mode_code=0");
        assertFalse(handler.isLandingActive());
        handler.destroy();
    }

    @DisplayName("急停指令中断降落与自动飞行，复位姿态与速度并置 mode_code=0")
    @Test
    void emergencyStopInterruptsFlightAndResetsState() throws Exception {
        DeviceState state = flyingState();
        FlightCommandSimulator flightSim = mock(FlightCommandSimulator.class);
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), flightSim);
        handler.startLanding(12);
        assertTrue(handler.isLandingActive());

        Method handleDrc = DrcCommandHandler.class.getDeclaredMethod("handleDrcCommand", String.class, String.class);
        handleDrc.setAccessible(true);
        handleDrc.invoke(handler, "thing/product/test/drc/down",
                "{\"method\":\"drone_emergency_stop\",\"data\":{},\"seq\":2}");

        assertFalse(handler.isLandingActive(), "急停应终止降落过程");
        assertEquals(0, state.getDroneModeCode());
        assertEquals(0.0, state.getHorizontalSpeed(), 1e-9);
        assertEquals(0.0, state.getVerticalSpeed(), 1e-9);
        verify(flightSim, atLeastOnce()).interruptForManualTakeover();
        handler.destroy();
    }

    @DisplayName("Pilot 模式上线将 droneInDock 置为 false，使 stick_control 正常生效")
    @Test
    void pilotOnlineSetsDroneNotInDock() {
        MqttClientManager mqtt = mock(MqttClientManager.class);
        when(mqtt.isConnected()).thenReturn(true);
        DeviceState state = new DeviceState();
        assertTrue(state.isDroneInDock(), "初始默认 droneInDock=true");

        RuntimeConfig rc = runtimeConfig();
        rc.setDeviceMode(DeviceMode.PILOT);
        rc.setControllerType(RcModel.RC_PLUS_2);
        rc.setDroneType(DroneModel.M4E);

        PilotOnlineService pilotOnline = new PilotOnlineService(
                mqtt, state, new ObjectMapper(), rc,
                mock(DiagnosticLogRecorder.class), Collections.emptyList(),
                mock(MapElementSimulator.class), mock(SituationAwarenessSimulator.class)) {
            // 让 sendUpdateTopo 不阻塞等待 reply（通过直接触发状态检查或短超时）
        };

        // 模拟 status_reply 立即到达完成 update_topo
        doAnswer(inv -> {
            Object payload = inv.getArgument(1);
            JsonNode node = new ObjectMapper().valueToTree(payload);
            String tid = node.path("tid").asText();
            Method handleReply = PilotOnlineService.class.getDeclaredMethod("handleReply", String.class, String.class);
            handleReply.setAccessible(true);
            handleReply.invoke(pilotOnline, "thing/product/rc/status_reply",
                    "{\"tid\":\"" + tid + "\",\"method\":\"update_topo\",\"data\":{\"result\":0}}");
            return null;
        }).when(mqtt).publishJson(contains("/status"), any());

        DockOnlineService.OnlineResult res = pilotOnline.online();
        assertTrue(res.success());
        assertTrue(state.isDroneActivated());
        assertFalse(state.isDroneInDock(), "Pilot 模式上线后 droneInDock 必须为 false");
    }

    @DisplayName("DRC 周期遥测与高频 osd_info_push 优先通过 DrcConnectionManager 专用连接发布")
    @Test
    void drcTelemetryRoutesViaDedicatedDrcConnectionAndSupportsHighFrequency() {
        MqttClientManager mqtt = mock(MqttClientManager.class);
        DrcConnectionManager drcConnections = mock(DrcConnectionManager.class);
        when(drcConnections.isActive()).thenReturn(true);

        DeviceState state = flyingState();
        state.setDrcState(2);
        state.setDrcOsdFrequency(5);
        state.setDrcHsiFrequency(2);

        RuntimeConfig rc = runtimeConfig();
        DockTopicSchema schema = new DockTopicSchema();
        DeviceSimulator simulator = new DeviceSimulator(
                testProps(), mqtt, state, new ObjectMapper(), rc,
                List.of(new Dock3OsdBuilder()), List.of(new M4DDroneOsdBuilder()), List.of(new RcPlusOsdBuilder()),
                mock(DiagnosticLogRecorder.class), schema, new AiSimulator(mqtt, rc, schema));
        simulator.setDrcConnections(drcConnections);

        // 1. 常规 publishOsd() 推送的 DRC 事件走 drcConnections.publishUp 而非主连接 mqtt.publishJson
        simulator.publishOsd();
        verify(drcConnections, atLeastOnce()).publishUp(contains("/drc/up"), anyString());
        verify(mqtt, never()).publishJson(contains("/drc/up"), any());

        // 2. 高频 tickHighFreqDrc() 推送 osd_info_push 和 hsi_info_push
        clearInvocations(drcConnections);
        simulator.tickHighFreqDrc();
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(drcConnections, times(2)).publishUp(contains("/drc/up"), payloadCaptor.capture());
        List<String> payloads = payloadCaptor.getAllValues();
        assertTrue(payloads.stream().anyMatch(p -> p.contains("\"osd_info_push\"")), "应高频推送 osd_info_push");
        assertTrue(payloads.stream().anyMatch(p -> p.contains("\"hsi_info_push\"")), "应高频推送 hsi_info_push");
    }

    @DisplayName("AuthFlowHandler 进入/退出 DRC 维护 frequency、controlMode 并复位杆量状态")
    @Test
    void authFlowUpdatesFrequenciesControlModeAndResetsStickOnExit() throws Exception {
        ObjectMapper om = new ObjectMapper();
        DeviceState state = flyingState();
        RuntimeConfig rc = runtimeConfig();
        DrcCommandHandler drcHandler = createHandler(state, rc, null);
        AuthFlowHandler authHandler = new AuthFlowHandler(
                mock(MqttClientManager.class), state, rc,
                mock(DiagnosticLogRecorder.class), new DockTopicSchema(),
                mock(DrcConnectionManager.class));
        authHandler.setDrcCommandHandler(drcHandler);

        JsonNode enterData = om.readTree("""
                {"hsi_frequency":3,"osd_frequency":10}
                """);
        authHandler.handle("drc_mode_enter", enterData, "bid-1");
        assertEquals(1, state.getControlMode());
        assertEquals(10, state.getDrcOsdFrequency());
        assertEquals(3, state.getDrcHsiFrequency());

        drcHandler.integrateStick(SECOND_NANOS, 1024, 1684, 1024, 1024);
        assertEquals(-15.0, state.getAttitudePitch(), 1e-6);

        authHandler.handle("drc_mode_exit", om.nullNode(), "bid-2");
        assertEquals(0, state.getControlMode());
        assertEquals(0, state.getDrcOsdFrequency());
        assertEquals(0, state.getDrcHsiFrequency());
        assertEquals(0.0, state.getAttitudePitch(), 1e-9, "退出 DRC 后姿态角应复位");
        assertEquals(0.0, state.getHorizontalSpeed(), 1e-9, "退出 DRC 后速度应复位");
        drcHandler.destroy();
    }

    @DisplayName("本地手动飞行 REST 接口闭环：手动起飞 → 摇杆飞行 → 降落 → 一键归舱")
    @Test
    void localManualFlightEndpointsWorkEndToEnd() {
        DeviceState state = new DeviceState();
        RuntimeConfig rc = runtimeConfig();
        DrcCommandHandler drcHandler = createHandler(state, rc, null);
        SimulatorController controller = new SimulatorController(
                mock(DockOnlineService.class), mock(PilotOnlineService.class),
                state, mock(MqttClientManager.class), mock(WaylineTaskSimulator.class),
                mock(LiveStreamSimulator.class), mock(MediaUploadSimulator.class),
                mock(HmsSimulator.class), mock(AirSenseSimulator.class),
                mock(FlightAreaSimulator.class), mock(UnlockLicenseSimulator.class),
                mock(PsdkSimulator.class), mock(EsdkSimulator.class),
                mock(RemoteLogSimulator.class), mock(OtaSimulator.class),
                mock(FlightCommandSimulator.class), null, null, null, null,
                rc, testProps(), mock(DiagnosticLogRecorder.class),
                mock(CoverageRecorder.class), new ObjectMapper(),
                mock(MapElementSimulator.class), mock(SituationAwarenessSimulator.class),
                mock(PilotHttpSimulator.class), null, mock(DrcConnectionManager.class));
        controller.setDrcCommandHandler(drcHandler);

        // 未起飞（在舱）时摇杆被拒绝
        Map<String, Object> blocked = controller.manualStick(Map.of("roll", 1024, "pitch", 1684, "throttle", 1024, "yaw", 1024));
        assertEquals(false, blocked.get("success"));

        // 手动起飞
        Map<String, Object> takeoffRes = controller.manualTakeoff(Map.of("height", 20));
        assertEquals(true, takeoffRes.get("success"));
        assertTrue(state.isDroneActivated());
        assertFalse(state.isDroneInDock());
        assertEquals(20.0, state.getDroneHeight(), 1e-6);
        assertEquals(3, state.getDroneModeCode());

        // 摇杆飞行
        Map<String, Object> stickRes = controller.manualStick(Map.of("roll", 1024, "pitch", 1684, "throttle", 1024, "yaw", 1024));
        assertEquals(true, stickRes.get("success"));
        assertEquals(-15.0, state.getAttitudePitch(), 1e-6);

        // 原地降落
        Map<String, Object> landRes = controller.manualLand();
        assertEquals(true, landRes.get("success"));
        assertTrue(drcHandler.isLandingActive());

        // 一键归舱
        Map<String, Object> dockRes = controller.manualReturnDock();
        assertEquals(true, dockRes.get("success"));
        assertTrue(state.isDroneInDock());
        assertEquals(0.0, state.getDroneHeight(), 1e-9);
        assertEquals(0, state.getDroneModeCode());
        drcHandler.destroy();
    }

    @DisplayName("监控器 sendDrcCommand 发布标准 DRC 报文 {method, data, seq} 到 thing/product/{sn}/drc/down")
    @Test
    void monitorServiceSendDrcCommandPublishesToDrcDown() throws Exception {
        ObjectMapper om = new ObjectMapper();
        MonitorService monitorService = new MonitorService(
                om, testProps(),
                new MqttProperties("127.0.0.1", 1883, "u", "p", "sim-", "mon-"),
                new DockTopicSchema());
        ltd.cdmi.hivemind.simulator.mqtt.MonitorMqttClient mockClient =
                mock(ltd.cdmi.hivemind.simulator.mqtt.MonitorMqttClient.class);
        when(mockClient.isConnected()).thenReturn(true);
        var f = MonitorService.class.getDeclaredField("mqttClient");
        f.setAccessible(true);
        f.set(monitorService, mockClient);

        int seq = monitorService.sendDrcCommand("DOCK3-SN", "stick_control",
                Map.of("roll", 1024, "pitch", 1420, "throttle", 1024, "yaw", 1024));
        assertTrue(seq >= 1);

        ArgumentCaptor<String> topicCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(mockClient).publish(topicCaptor.capture(), payloadCaptor.capture());
        assertEquals("thing/product/DOCK3-SN/drc/down", topicCaptor.getValue());
        JsonNode node = om.readTree(payloadCaptor.getValue());
        assertEquals("stick_control", node.path("method").asText());
        assertEquals(seq, node.path("seq").asInt());
        assertEquals(1420, node.path("data").path("pitch").asInt());
    }

    @DisplayName("drone_control 键控积分：首帧推进、5Hz 连续积分、航向投影、限幅与地面下限保护")
    @Test
    void droneControlIntegratesVelocityHeadingClampsAndFloor() {
        DeviceState state = flyingState();
        state.setDroneHeight(10.0);
        state.setDroneElevation(510.0);
        state.setAttitudeYaw(0.0);
        double initLat = state.getDroneLatitude();
        double initLng = state.getDroneLongitude();
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), null);

        // 1. 首帧非零输入（x=5m/s 向北，h=2m/s 上升）默认按 0.2s 推进（兼容单次点按）
        handler.integrateDroneControl(SECOND_NANOS, 0, 5.0, 0.0, 2.0, 0.0);
        assertTrue(state.getDroneLatitude() > initLat, "首帧前进应向北移动");
        assertEquals(initLng, state.getDroneLongitude(), 1e-9, "heading=0 仅前进不应产生经度偏移");
        assertEquals(10.4, state.getDroneHeight(), 1e-6, "首帧 0.2s * 2m/s 应上升 0.4m");
        assertEquals(5.0, state.getSpeedX(), 1e-6);
        assertEquals(0.0, state.getSpeedY(), 1e-6);
        assertEquals(5.0, state.getHorizontalSpeed(), 1e-6);
        assertEquals(2.0, state.getVerticalSpeed(), 1e-6);
        assertEquals(3, state.getDroneModeCode(), "键控飞行应进入手动飞行模式 mode_code=3");

        // 2. 连续 5Hz（200ms）：顺时针旋转 90°/s（w=120 超限被钳位到 90°/s → 0.2s 转 18°）+ 向右 y=20 超限被钳位到 17m/s
        handler.integrateDroneControl(SECOND_NANOS + 200_000_000L, 1, 0.0, 20.0, 0.0, 120.0);
        assertEquals(18.0, state.getAttitudeYaw(), 1e-6, "w 应被钳位至 90°/s，0.2s 后航向 18°");
        assertEquals(17.0, state.getHorizontalSpeed(), 1e-6, "y 应被钳位至 17m/s");
        assertTrue(state.getDroneLongitude() > initLng, "向右移动应向东偏移");

        // 3. 地面下限保护：高度 0.5m 时以 h=-10（钳位 -4m/s）下降 0.5s，不得钻入地下
        state.setDroneHeight(0.5);
        state.setDroneElevation(500.5);
        handler.integrateDroneControl(SECOND_NANOS + 700_000_000L, 0, 0.0, 0.0, -10.0, 0.0);
        assertEquals(0.0, state.getDroneHeight(), 1e-9, "drone_control 下降不得低于 0m");
        assertEquals(500.0, state.getDroneElevation(), 1e-6);
        assertEquals(0.0, state.getVerticalSpeed(), 1e-9, "触地后垂直速度应归零");

        // 4. 全零悬停帧立即回平姿态与速度
        handler.integrateDroneControl(SECOND_NANOS + 900_000_000L, 0, 0.0, 0.0, 0.0, 0.0);
        assertEquals(0.0, state.getAttitudePitch(), 1e-9);
        assertEquals(0.0, state.getAttitudeRoll(), 1e-9);
        assertEquals(0.0, state.getHorizontalSpeed(), 1e-9);
        drcHandlerDestroySafe(handler);
    }

    @DisplayName("drone_control 协议入口：Dock2 兼容驱动位置并仅记录一次 P-9，Dock1 不记 P-9，均不回包")
    @Test
    void droneControlWorksOnDock1AndDock2WithOneTimeDeprecationDiagnostic() throws Exception {
        // Dock2：兼容驱动位置 + 仅记录一次 P-9 + 成功不回包
        MqttClientManager mqtt2 = mock(MqttClientManager.class);
        DiagnosticLogRecorder diag2 = mock(DiagnosticLogRecorder.class);
        DeviceState state2 = flyingState();
        double initLat2 = state2.getDroneLatitude();
        RuntimeConfig rc2 = runtimeConfig();
        rc2.setDockType(DockModel.DOCK2);
        DockTopicSchema schema = new DockTopicSchema();
        DrcCommandHandler handler2 = new DrcCommandHandler(
                testProps(), mqtt2, new ObjectMapper(), state2, diag2,
                mock(CoverageRecorder.class), rc2, schema,
                new AiSimulator(mqtt2, rc2, schema), mock(DrcConnectionManager.class));
        handler2.init();

        Method handleDrcCommand = DrcCommandHandler.class.getDeclaredMethod("handleDrcCommand", String.class, String.class);
        handleDrcCommand.setAccessible(true);
        String msg0 = "{\"method\":\"drone_control\",\"data\":{\"seq\":0,\"x\":6.0,\"y\":0.0,\"h\":1.0,\"w\":0.0}}";
        String msg1 = "{\"method\":\"drone_control\",\"data\":{\"seq\":1,\"x\":6.0,\"y\":0.0,\"h\":1.0,\"w\":0.0}}";
        handleDrcCommand.invoke(handler2, "thing/product/dock-sn/drc/down", msg0);
        handleDrcCommand.invoke(handler2, "thing/product/dock-sn/drc/down", msg1);

        assertTrue(state2.getDroneLatitude() > initLat2, "Dock2 收到 drone_control 也应兼容驱动位置");
        verify(diag2, times(1)).record(eq(DiagnosticCode.PLATFORM_DEPRECATED_API_CALLED), eq("drone_control"), anyString());
        verify(mqtt2, never()).publishJson(contains("/drc/up"), any());
        handler2.destroy();

        // Dock1：驱动位置且不记录 P-9
        MqttClientManager mqtt1 = mock(MqttClientManager.class);
        DiagnosticLogRecorder diag1 = mock(DiagnosticLogRecorder.class);
        DeviceState state1 = flyingState();
        double initLat1 = state1.getDroneLatitude();
        RuntimeConfig rc1 = runtimeConfig();
        rc1.setDockType(DockModel.DOCK1);
        DrcCommandHandler handler1 = new DrcCommandHandler(
                testProps(), mqtt1, new ObjectMapper(), state1, diag1,
                mock(CoverageRecorder.class), rc1, schema,
                new AiSimulator(mqtt1, rc1, schema), mock(DrcConnectionManager.class));
        handler1.init();

        handleDrcCommand.invoke(handler1, "thing/product/dock-sn/drc/down", msg0);
        assertTrue(state1.getDroneLatitude() > initLat1, "Dock1 收到 drone_control 应正常驱动位置");
        verify(diag1, never()).record(eq(DiagnosticCode.PLATFORM_DEPRECATED_API_CALLED), anyString(), anyString());
        verify(mqtt1, never()).publishJson(contains("/drc/up"), any());
        handler1.destroy();
    }

    @DisplayName("drone_control 在舱忽略且在空中操控时中断自动指令飞行")
    @Test
    void droneControlRespectsInDockAndInterruptsAutoFlight() {
        FlightCommandSimulator flightSim = mock(FlightCommandSimulator.class);
        DeviceState state = flyingState();
        state.setDroneInDock(true);
        double initLat = state.getDroneLatitude();
        DrcCommandHandler handler = createHandler(state, runtimeConfig(), flightSim);

        // 在舱忽略
        handler.integrateDroneControl(SECOND_NANOS, 0, 5.0, 0.0, 2.0, 10.0);
        assertEquals(initLat, state.getDroneLatitude(), 1e-9, "在舱时 drone_control 不应移动");
        verify(flightSim, never()).interruptForManualTakeover();

        // 出舱后主动键控应中断正在进行的 flyto/一键起飞
        state.setDroneInDock(false);
        handler.integrateDroneControl(SECOND_NANOS + 200_000_000L, 0, 5.0, 0.0, 0.0, 0.0);
        verify(flightSim, atLeastOnce()).interruptForManualTakeover();
        assertTrue(state.getDroneLatitude() > initLat);
        handler.destroy();
    }

    @DisplayName("指令飞行 mode_code 流转：takeoff_to_point(4→17→3) 与 fly_to_point_stop(3)，不再误报航线飞行(5)")
    @Test
    void liveFlightTakeoffAndFlyToStopUseCorrectModeCodes() throws Exception {
        ObjectMapper om = new ObjectMapper();
        MqttClientManager mqtt = mock(MqttClientManager.class);
        when(mqtt.isConnected()).thenReturn(true);
        DeviceState state = new DeviceState();
        state.setOnline(true);
        state.setDroneInDock(true);
        state.setDroneLatitude(30.67);
        state.setDroneLongitude(104.07);
        state.setDroneElevation(500.0);
        RuntimeConfig rc = runtimeConfig();
        FlightCommandSimulator flightSim = new FlightCommandSimulator(
                testProps(), mqtt, state, rc, mock(DiagnosticLogRecorder.class), new DockTopicSchema());

        // 1. fly_to_point_stop 悬停应切入 mode_code=3（手动飞行/空中悬停），绝非 5（航线飞行）
        state.setCurrentFlyToId("fly-stop-test");
        flightSim.handleFlyToPointStop("bid-stop");
        assertEquals(3, state.getDroneModeCode(), "fly_to_point_stop 后应进入悬停 mode_code=3");

        // 2. takeoff_to_point：task_ready(4 + 机场作业/开舱) → wayline_progress(17 指令飞行) → task_finish(3 悬停)
        String takeoffJson = """
                {
                  "flight_id": "FLIGHT-MODE-CHECK",
                  "target_latitude": 30.671,
                  "target_longitude": 104.07,
                  "target_height": 530,
                  "security_takeoff_height": 20,
                  "rth_altitude": 50,
                  "rth_mode": 1,
                  "rc_lost_action": 1,
                  "max_speed": 10
                }
                """;
        flightSim.handleTakeoffToPoint(om.readTree(takeoffJson), "bid-takeoff");

        Thread.sleep(2500);
        assertEquals(4, state.getDroneModeCode(), "task_ready 阶段应为 4（自动起飞）");
        assertEquals(4, state.getDockModeCode(), "一键起飞期间机场应为 4（作业中）");
        assertTrue(state.isCoverOpen(), "一键起飞期间机场舱盖应打开");

        Thread.sleep(2000);
        assertEquals(17, state.getDroneModeCode(), "wayline_progress 阶段应为 17（指令飞行），非 5（航线飞行）");

        Thread.sleep(4500);
        assertEquals(3, state.getDroneModeCode(), "takeoff_to_point 完成后应为 3（手动飞行/空中悬停），供平台悬停节点验收");
        flightSim.destroy();
    }

    @DisplayName("return_home_cancel 取消返航后 mode_code 从 9（自动返航）切回 3（空中悬停）")
    @Test
    void returnHomeCancelTransitionsModeCodeToHover() throws Exception {
        ObjectMapper om = new ObjectMapper();
        DeviceState state = flyingState();
        state.setDroneModeCode(9);
        WaylineTaskSimulator waylineSim = new WaylineTaskSimulator(
                testProps(), mock(MqttClientManager.class), state, om,
                mock(ServiceCommandHandler.class), mock(MediaUploadSimulator.class),
                runtimeConfig(), mock(DiagnosticLogRecorder.class), new DockTopicSchema());
        Method handleCmd = WaylineTaskSimulator.class.getDeclaredMethod("handleWaylineCommand", String.class, JsonNode.class, String.class);
        handleCmd.setAccessible(true);

        handleCmd.invoke(waylineSim, "return_home_cancel", om.nullNode(), "bid-rth-cancel");
        assertEquals(3, state.getDroneModeCode(), "取消返航后应切回空中悬停 mode_code=3");
        waylineSim.destroy();
    }

    private void drcHandlerDestroySafe(DrcCommandHandler handler) {
        handler.destroy();
    }
}
