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

package ltd.cdmi.hivemind.simulator.multidock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.cdmi.dji.cloudapi.sdk.model.DockModel;
import ltd.cdmi.dji.cloudapi.sdk.model.DroneModel;
import ltd.cdmi.dji.cloudapi.sdk.protocol.method.ServiceMethod;
import ltd.cdmi.hivemind.simulator.config.LiveConfigStore;
import ltd.cdmi.hivemind.simulator.config.MqttProperties;
import ltd.cdmi.hivemind.simulator.config.RuntimeConfig;
import ltd.cdmi.hivemind.simulator.config.SimulatorProperties;
import ltd.cdmi.hivemind.simulator.device.DeviceMode;
import ltd.cdmi.hivemind.simulator.device.DeviceState;
import ltd.cdmi.hivemind.simulator.device.DockOnlineService;
import ltd.cdmi.hivemind.simulator.device.osd.DockOsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.DroneOsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.OsdContext;
import ltd.cdmi.hivemind.simulator.diagnostic.CoverageRecorder;
import ltd.cdmi.hivemind.simulator.diagnostic.DiagnosticCode;
import ltd.cdmi.hivemind.simulator.diagnostic.DiagnosticLogRecorder;
import ltd.cdmi.hivemind.simulator.diagnostic.MessageLogStore;
import ltd.cdmi.hivemind.simulator.handler.LiveStreamSimulator;
import ltd.cdmi.hivemind.simulator.media.CommandFeed;
import ltd.cdmi.hivemind.simulator.media.FfmpegWhipPusher;
import ltd.cdmi.hivemind.simulator.diagnostic.ProtocolValidator;
import ltd.cdmi.hivemind.simulator.handler.FlightCommandSimulator;
import ltd.cdmi.hivemind.simulator.handler.PropertySetHandler;
import ltd.cdmi.hivemind.simulator.handler.RemoteDebugSimulator;
import ltd.cdmi.hivemind.simulator.handler.WaylineTaskSimulator;
import ltd.cdmi.hivemind.simulator.mqtt.DockTopicSchema;
import ltd.cdmi.hivemind.simulator.mqtt.MqttClientManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 单台虚拟机场运行时实例（包含独立的 MQTT 客户端、设备状态、注册上下线与核心指令模拟器）。
 * <p>直接组合复用 {@link DockOnlineService}、{@link FlightCommandSimulator}、
 * {@link WaylineTaskSimulator}、{@link RemoteDebugSimulator}、{@link PropertySetHandler}，
 * 保证多机场模式下的 DJI Cloud API 协议行为与单机模式同源一致。</p>
 */
public class VirtualDockInstance {

    private static final Logger log = LoggerFactory.getLogger(VirtualDockInstance.class);

    private static final Set<String> WAYLINE_METHODS = Set.of(
            ServiceMethod.FLIGHTTASK_PREPARE.methodName(), ServiceMethod.FLIGHTTASK_EXECUTE.methodName(),
            ServiceMethod.FLIGHTTASK_PAUSE.methodName(), ServiceMethod.FLIGHTTASK_RECOVERY.methodName(),
            ServiceMethod.FLIGHTTASK_UNDO.methodName(), ServiceMethod.FLIGHTTASK_STOP.methodName(),
            ServiceMethod.RETURN_HOME.methodName(), ServiceMethod.RETURN_HOME_CANCEL.methodName(),
            ServiceMethod.RETURN_SPECIFIC_HOME.methodName(), ServiceMethod.FLIGHT_SETUP_ABORT.methodName()
    );

    private static final Set<String> FLY_METHODS = Set.of(
            ServiceMethod.FLY_TO_POINT.methodName(), ServiceMethod.FLY_TO_POINT_STOP.methodName(),
            ServiceMethod.FLY_TO_POINT_UPDATE.methodName(), ServiceMethod.TAKEOFF_TO_POINT.methodName(),
            ServiceMethod.FLIGHT_AUTHORITY_GRAB.methodName(), ServiceMethod.PAYLOAD_AUTHORITY_GRAB.methodName(),
            ServiceMethod.POI_MODE_ENTER.methodName(), ServiceMethod.POI_MODE_EXIT.methodName(),
            ServiceMethod.POI_CIRCLE_SPEED_SET.methodName()
    );

    private final String id;
    private volatile String name;
    private volatile boolean registered;
    private volatile boolean connecting;
    private volatile String lastError = "";

    private final MqttProperties mqttProps;
    private final SimulatorProperties instanceProps;
    private final ObjectMapper objectMapper;
    private final DockTopicSchema dockTopicSchema;
    private final CoverageRecorder coverageRecorder;

    private volatile RuntimeConfig runtimeConfig;
    private volatile DeviceState state;
    private volatile DiagnosticLogRecorder diagnosticRecorder;
    private volatile MqttClientManager mqtt;
    private volatile DockOnlineService onlineService;
    private volatile FlightCommandSimulator flightCommandSimulator;
    private volatile WaylineTaskSimulator waylineTaskSimulator;
    private volatile RemoteDebugSimulator remoteDebugSimulator;
    private volatile PropertySetHandler propertySetHandler;

    /** 跟踪上次 OSD 周期飞行器激活态，用于在异步激活/休眠时自动补推 update_topo 与 drone state */
    private volatile boolean lastSyncedDroneActivated = false;

    public VirtualDockInstance(MultiDockStore.DockRecord record,
                               MultiDockStore.ClusterConfig clusterConfig,
                               MqttProperties mqttProps,
                               SimulatorProperties baseProps,
                               ObjectMapper objectMapper,
                               DockTopicSchema dockTopicSchema,
                               CoverageRecorder coverageRecorder) {
        this.id = record.id();
        this.name = record.name();
        this.registered = record.registered();
        this.mqttProps = mqttProps;
        this.objectMapper = objectMapper;
        this.dockTopicSchema = dockTopicSchema;
        this.coverageRecorder = coverageRecorder;
        this.instanceProps = new SimulatorProperties(
                new SimulatorProperties.Location(record.latitude(), record.longitude(), record.height()),
                new SimulatorProperties.Log(300),
                baseProps.live(),
                baseProps.media(),
                baseProps.hivemind(),
                baseProps.mop(),
                baseProps.map(),
                baseProps.thing(),
                new SimulatorProperties.Sn(true)
        );
        buildStack(
                DockModel.valueOf(record.dockType()),
                DroneModel.valueOf(record.droneType()),
                record.dockSn(),
                record.droneSn(),
                record.latitude(),
                record.longitude(),
                record.height(),
                clusterConfig
        );
    }

    /**
     * 构建（或离线重建）当前虚拟机场的完整协议栈。
     */
    private synchronized void buildStack(DockModel dockModel, DroneModel droneModel,
                                         String dockSn, String droneSn,
                                         double lat, double lng, double height,
                                         MultiDockStore.ClusterConfig cluster) {
        shutdownSchedulers();

        LiveConfigStore.LiveConfig initialSnap = new LiveConfigStore.LiveConfig(
                false, "ffmpeg", "", "",
                lat, lng, height,
                "", "", "", "",
                dockModel.name(), droneModel.name(), dockSn, droneSn,
                null, null
        );
        LiveConfigStore memoryConfigStore = new LiveConfigStore() {
            @Override
            public LiveConfig load() {
                return initialSnap;
            }
            @Override
            public void save(boolean realPushEnabled, String ffmpegPath, String videoDir, String mediaDir,
                             double locationLatitude, double locationLongitude, double locationHeight,
                             String pilotHttpBaseUrl, String pilotHttpToken, String pilotWsUrl, String pilotWsToken,
                             String dt, String drt, String ds, String drs,
                             String dockSnOverride, String droneSnOverride) {
                // 多机场配置由 MultiDockStore 统一持久化，不写单机 live-config.json
            }
            @Override
            public String loadSourceMode() {
                // 虚拟机场无视频目录，直播固定推“指令字幕流”（黑底白字逐行显示本机场接收的指令）
                return RuntimeConfig.LIVE_SOURCE_COMMAND;
            }
            @Override
            public void saveSourceMode(String mode) {
                // 不写全局 live-source-mode.txt
            }
        };

        RuntimeConfig rc = new RuntimeConfig(mqttProps, instanceProps, memoryConfigStore);
        rc.setDeviceMode(DeviceMode.DOCK);
        rc.setLocationLatitude(lat);
        rc.setLocationLongitude(lng);
        rc.setLocationHeight(height);
        applyClusterConfig(rc, cluster);

        DeviceState st = new DeviceState();
        st.setDroneLatitude(lat);
        st.setDroneLongitude(lng);
        st.setDroneElevation(height);
        st.setDroneHeight(0.0);
        st.setDroneInDock(true);
        st.setDroneActivated(false);

        DiagnosticLogRecorder diag = new DiagnosticLogRecorder();
        MessageLogStore memoryLogStore = new MessageLogStore(objectMapper) {
            @Override
            public synchronized void append(String direction, String topic, String method, String payload, long timestamp) {
                // 多机场消息保留在 MqttClientManager 内存环形缓冲（300 条），避免并发写单机磁盘日志
            }
        };

        MqttClientManager mqttMgr = new MqttClientManager(mqttProps, instanceProps, objectMapper, rc, dockTopicSchema, memoryLogStore);
        DockOnlineService onlineSvc = new DockOnlineService(instanceProps, mqttMgr, st, objectMapper, rc, diag, dockTopicSchema);
        FlightCommandSimulator flightSim = new FlightCommandSimulator(instanceProps, mqttMgr, st, rc, diag, dockTopicSchema);
        WaylineTaskSimulator waylineSim = new WaylineTaskSimulator(instanceProps, mqttMgr, st, objectMapper, null, null, rc, diag, dockTopicSchema);
        RemoteDebugSimulator debugSim = new RemoteDebugSimulator(mqttMgr, st, rc, dockTopicSchema);
        PropertySetHandler propHandler = new PropertySetHandler(instanceProps, mqttMgr, st, objectMapper, diag, coverageRecorder, rc, dockTopicSchema);
        propHandler.init();

        String servicesTopic = dockTopicSchema.topic(dockTopicSchema.services(), rc.getDockSn());
        mqttMgr.addListener(servicesTopic, this::handleServiceMessage);

        this.runtimeConfig = rc;
        this.state = st;
        this.diagnosticRecorder = diag;
        this.mqtt = mqttMgr;
        this.onlineService = onlineSvc;
        this.flightCommandSimulator = flightSim;
        this.waylineTaskSimulator = waylineSim;
        this.remoteDebugSimulator = debugSim;
        this.propertySetHandler = propHandler;
        this.lastSyncedDroneActivated = false;
        mqttMgr.setCommandFeed(commandFeed);
        rebuildLiveSimulator();
    }

    public void applyClusterConfig(MultiDockStore.ClusterConfig cluster) {
        if (cluster != null && runtimeConfig != null) {
            applyClusterConfig(runtimeConfig, cluster);
        }
    }

    private static void applyClusterConfig(RuntimeConfig rc, MultiDockStore.ClusterConfig cluster) {
        if (cluster == null) return;
        if (cluster.mqttHost() != null && !cluster.mqttHost().isBlank()) {
            rc.setMqttHost(cluster.mqttHost().trim());
        }
        if (cluster.mqttPort() > 0) {
            rc.setMqttPort(cluster.mqttPort());
        }
        if (cluster.mqttUsername() != null) {
            rc.setMqttUsername(cluster.mqttUsername().trim());
        }
        if (cluster.mqttPassword() != null) {
            rc.setMqttPassword(cluster.mqttPassword());
        }
        rc.setOrganizationId(cluster.organizationId() != null ? cluster.organizationId().trim() : "");
        rc.setDeviceBindingCode(cluster.deviceBindingCode() != null ? cluster.deviceBindingCode().trim() : "");
        rc.setAppLicense(cluster.appLicense() != null ? cluster.appLicense().trim() : "");
        if (cluster.thingVersion() != null && !cluster.thingVersion().isBlank()) {
            rc.setThingVersion(cluster.thingVersion().trim());
        }
    }

    /**
     * 处理平台下发的 services 指令并回复 services_reply。
     */
    private void handleServiceMessage(String topic, String payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            String method = node.path("method").asText();
            String tid = node.path("tid").asText();
            String bid = node.path("bid").asText();
            JsonNode data = node.path("data");

            DiagnosticCode fieldError = ProtocolValidator.validateFields(node);
            if (fieldError != null) {
                diagnosticRecorder.record(fieldError, method, "services 消息字段校验失败");
            }
            if (coverageRecorder != null) {
                coverageRecorder.record(runtimeConfig.getMqttHost() + ":" + runtimeConfig.getMqttPort(), method);
            }

            Map<String, Object> output;
            try {
                output = routeServiceCommand(method, data, bid);
            } catch (Exception e) {
                DiagnosticCode code = ProtocolValidator.classifyException(e);
                diagnosticRecorder.record(code, method, "命令处理异常: " + e.getMessage());
                output = Map.of("result", 1);
            }
            publishServiceReply(method, tid, bid, output);
        } catch (Exception e) {
            log.error("[多机场 {}] 处理 services 消息异常: {}", name, e.getMessage(), e);
        }
    }

    private Map<String, Object> routeServiceCommand(String method, JsonNode data, String bid) {
        if (WAYLINE_METHODS.contains(method)) {
            return waylineTaskSimulator.handleWaylineCommand(method, data, bid);
        }
        if (FLY_METHODS.contains(method)) {
            return flightCommandSimulator.handle(method, data, bid);
        }
        if (RemoteDebugSimulator.isRemoteDebugMethod(method)) {
            return remoteDebugSimulator.handle(method, data, bid);
        }
        LiveStreamSimulator live = this.liveSimulator;
        if (live != null && method != null && method.startsWith("live_")) {
            return live.handle(method, data);
        }
        // 其余扩展指令在多机场核心闭环模式下返回 result=0 占位，避免平台超时报错
        return Map.of("result", 0);
    }

    // ==================== 直播：指令字幕流 ====================

    /** 本虚拟机场接收指令文本流（跨 buildStack 重建保留，黑底白字直播画面数据源） */
    private final CommandFeed commandFeed = new CommandFeed();
    /** 全局 FFmpeg 推流器（与单机场共用 FFmpeg 配置；按 video_id 区分进程，video_id 含 SN 天然唯一） */
    private volatile FfmpegWhipPusher livePusher;
    private volatile LiveStreamSimulator liveSimulator;

    /** 注入全局推流器并（重新）构建本机场直播模拟器。 */
    public synchronized void setLivePusher(FfmpegWhipPusher pusher) {
        stopLiveStreams();
        this.livePusher = pusher;
        rebuildLiveSimulator();
    }

    private void rebuildLiveSimulator() {
        FfmpegWhipPusher pusher = this.livePusher;
        if (pusher == null || runtimeConfig == null) {
            this.liveSimulator = null;
            return;
        }
        // commandHandler/drcCommandHandler 传 null：不调用 init()，由本类 routeServiceCommand 直接路由 live_* 指令
        this.liveSimulator = new LiveStreamSimulator(null, null, runtimeConfig, pusher, diagnosticRecorder, commandFeed);
    }

    private void stopLiveStreams() {
        LiveStreamSimulator live = this.liveSimulator;
        if (live != null) {
            try {
                live.stopOwnStreams();
            } catch (Exception e) {
                log.debug("[多机场 {}] 停止直播推流异常: {}", name, e.getMessage());
            }
        }
    }

    public CommandFeed getCommandFeed() { return commandFeed; }

    public LiveStreamSimulator getLiveSimulator() { return liveSimulator; }

    private void publishServiceReply(String method, String tid, String bid, Map<String, Object> output) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("result", output.getOrDefault("result", 0));
        if (output.containsKey("output")) {
            data.put("output", output.get("output"));
        }
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("tid", tid);
        reply.put("bid", bid);
        reply.put("timestamp", System.currentTimeMillis());
        reply.put("gateway", runtimeConfig.getDockSn());
        reply.put("method", method);
        reply.put("data", data);
        String replyTopic = dockTopicSchema.topic(dockTopicSchema.servicesReply(), runtimeConfig.getDockSn());
        mqtt.publishJson(replyTopic, reply);
    }

    /**
     * 0.5Hz 周期发布机场与飞行器 OSD 遥测。
     */
    public void publishOsd(List<DockOsdBuilder> dockBuilders, List<DroneOsdBuilder> droneBuilders) {
        if (!state.isOnline() || !mqtt.isConnected()) {
            return;
        }
        // 检测飞行器激活态跃迁，自动补推 update_topo + drone state
        boolean currentActivated = state.isDroneActivated();
        if (currentActivated != lastSyncedDroneActivated) {
            lastSyncedDroneActivated = currentActivated;
            try {
                if (currentActivated) {
                    onlineService.resendTopo();
                    onlineService.publishDroneState();
                } else {
                    onlineService.publishDroneSleepTopo();
                }
            } catch (Throwable t) {
                log.warn("[多机场 {}] 同步飞行器拓扑/状态异常: {}", name, t.getMessage());
            }
        }

        OsdContext ctx = new OsdContext(state, instanceProps, runtimeConfig);
        String dockSn = runtimeConfig.getDockSn();
        try {
            DockOsdBuilder dockBuilder = selectDockBuilder(dockBuilders, runtimeConfig.getDockType());
            String dockOsdTopic = dockTopicSchema.topic(dockTopicSchema.osd(), dockSn);
            for (Map<String, Object> part : dockBuilder.buildDockOsd(ctx)) {
                mqtt.publishJson(dockOsdTopic, wrapOsd(part, dockSn));
            }
        } catch (Throwable t) {
            log.error("[多机场 {}] 机场 OSD 上报异常: {}", name, t.getMessage());
        }

        if (state.isDroneActivated()) {
            try {
                DroneOsdBuilder droneBuilder = selectDroneBuilder(droneBuilders, runtimeConfig.getDroneType());
                String droneOsdTopic = dockTopicSchema.topic(dockTopicSchema.osd(), runtimeConfig.getDroneSn());
                mqtt.publishJson(droneOsdTopic, wrapOsd(droneBuilder.buildDroneOsd(ctx), dockSn));
            } catch (Throwable t) {
                log.error("[多机场 {}] 飞行器 OSD 上报异常: {}", name, t.getMessage());
            }
        }
    }

    private static DockOsdBuilder selectDockBuilder(List<DockOsdBuilder> builders, DockModel dockType) {
        for (DockOsdBuilder b : builders) {
            if (b.supports(dockType)) return b;
        }
        return builders.get(0);
    }

    private static DroneOsdBuilder selectDroneBuilder(List<DroneOsdBuilder> builders, DroneModel droneType) {
        for (DroneOsdBuilder b : builders) {
            if (b.supports(droneType)) return b;
        }
        return builders.get(0);
    }

    private static Map<String, Object> wrapOsd(Map<String, Object> data, String gatewaySn) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("tid", UUID.randomUUID().toString());
        envelope.put("bid", UUID.randomUUID().toString());
        envelope.put("timestamp", System.currentTimeMillis());
        envelope.put("gateway", gatewaySn);
        envelope.put("data", data);
        return envelope;
    }

    // ==================== 上下线与飞行控制 ====================

    public synchronized DockOnlineService.OnlineResult goOnline(MultiDockStore.ClusterConfig cluster, boolean skipRegister) {
        if (state.isOnline() && mqtt.isConnected()) {
            lastError = "";
            return DockOnlineService.OnlineResult.ok();
        }
        connecting = true;
        try {
            applyClusterConfig(cluster);
            state.setPowered(true);
            DiagnosticCode connErr = mqtt.reconnect();
            if (connErr != null) {
                lastError = connErr.description() + " (" + connErr.code() + ")";
                return DockOnlineService.OnlineResult.fail(connErr, DockOnlineService.OnlineResult.STEP_MQTT);
            }
            DockOnlineService.OnlineResult res = (skipRegister && registered)
                    ? onlineService.onlineOnly()
                    : onlineService.online();
            if (res.success()) {
                registered = true;
                lastError = "";
                lastSyncedDroneActivated = state.isDroneActivated();
            } else {
                mqtt.disconnect();
                lastError = (res.step() != null ? res.step() + "失败: " : "上线失败: ") + res.code();
            }
            return res;
        } finally {
            connecting = false;
        }
    }

    public synchronized void goOffline() {
        if (flightCommandSimulator != null) {
            flightCommandSimulator.interruptForManualTakeover();
        }
        if (waylineTaskSimulator != null) {
            waylineTaskSimulator.stopAllTasks();
        }
        if (state.isOnline()) {
            onlineService.offline();
        }
        stopLiveStreams();
        mqtt.disconnect();
        state.setPowered(false);
        state.setDroneActivated(false);
        state.setDroneInDock(true);
        state.setCoverOpen(false);
        state.setPutterExpanded(false);
        state.setDockModeCode(0);
        state.setDroneModeCode(0);
        state.setDroneChargeState(2);
        state.setDroneLatitude(runtimeConfig.getLocationLatitude());
        state.setDroneLongitude(runtimeConfig.getLocationLongitude());
        state.setDroneHeight(0.0);
        state.setDroneElevation(runtimeConfig.getLocationHeight());
        state.setHorizontalSpeed(0.0);
        state.setVerticalSpeed(0.0);
        lastSyncedDroneActivated = false;
        lastError = "";
    }

    public synchronized void updateLocation(double latitude, double longitude, double height) {
        runtimeConfig.setLocationLatitude(latitude);
        runtimeConfig.setLocationLongitude(longitude);
        runtimeConfig.setLocationHeight(height);
        if (state.isDroneInDock()) {
            state.setDroneLatitude(latitude);
            state.setDroneLongitude(longitude);
            state.setDroneElevation(height);
            state.setDroneHeight(0.0);
        }
    }

    public synchronized void updateIdentityWhenOffline(DockModel dockModel, DroneModel droneModel,
                                                       String dockSn, String droneSn,
                                                       MultiDockStore.ClusterConfig cluster) {
        if (state.isOnline()) {
            throw new IllegalStateException("设备在线时不可修改机型或 SN，请先下线");
        }
        boolean snChanged = !dockSn.equals(runtimeConfig.getDockSn()) || !droneSn.equals(runtimeConfig.getDroneSn());
        buildStack(dockModel, droneModel, dockSn, droneSn,
                runtimeConfig.getLocationLatitude(),
                runtimeConfig.getLocationLongitude(),
                runtimeConfig.getLocationHeight(),
                cluster);
        if (snChanged) {
            this.registered = false;
        }
    }

    /** 本地一键起飞（自动激活飞行器、开盖并悬停至指定高度） */
    public synchronized void localTakeoff(double targetHeightMeters) {
        double h = Math.max(2.0, Math.min(300.0, targetHeightMeters));
        flightCommandSimulator.interruptForManualTakeover();
        waylineTaskSimulator.stopAllTasks();

        boolean wasActivated = state.isDroneActivated();
        state.setDroneActivated(true);
        state.setDroneInDock(false);
        state.setCoverOpen(true);
        state.setDroneChargeState(0);
        if (state.getDroneLatitude() == 0.0 && state.getDroneLongitude() == 0.0) {
            state.setDroneLatitude(runtimeConfig.getLocationLatitude());
            state.setDroneLongitude(runtimeConfig.getLocationLongitude());
        }
        double newHeight = Math.max(state.getDroneHeight(), h);
        state.setDroneHeight(newHeight);
        state.setDroneElevation(runtimeConfig.getLocationHeight() + newHeight);
        state.setDroneModeCode(3); // 空中悬停 / 手动飞行

        if (!wasActivated && state.isOnline() && mqtt.isConnected()) {
            lastSyncedDroneActivated = true;
            onlineService.resendTopo();
            onlineService.publishDroneState();
        }
    }

    /** 本地地图指点飞行（若在舱内则自动起飞后匀速飞向目标点） */
    public synchronized void localFlyTo(double targetLat, double targetLng, double relativeHeightMeters, int speedMps) {
        double relH = Math.max(5.0, Math.min(500.0, relativeHeightMeters));
        waylineTaskSimulator.stopAllTasks();

        boolean wasActivated = state.isDroneActivated();
        if (state.isDroneInDock() || !wasActivated) {
            state.setDroneActivated(true);
            state.setDroneInDock(false);
            state.setCoverOpen(true);
            state.setDroneChargeState(0);
            if (state.getDroneHeight() < 5.0) {
                state.setDroneHeight(Math.min(relH, 20.0));
                state.setDroneElevation(runtimeConfig.getLocationHeight() + state.getDroneHeight());
            }
            if (!wasActivated && state.isOnline() && mqtt.isConnected()) {
                lastSyncedDroneActivated = true;
                onlineService.resendTopo();
                onlineService.publishDroneState();
            }
        }
        double targetElevation = runtimeConfig.getLocationHeight() + relH;
        flightCommandSimulator.startLocalFlyTo(targetLat, targetLng, targetElevation, speedMps);
    }

    /** 本地一键返航归舱 */
    public synchronized void localReturnHome() {
        flightCommandSimulator.interruptForManualTakeover();
        waylineTaskSimulator.stopAllTasks();
        state.setDroneLatitude(runtimeConfig.getLocationLatitude());
        state.setDroneLongitude(runtimeConfig.getLocationLongitude());
        state.setDroneHeight(0.0);
        state.setDroneElevation(runtimeConfig.getLocationHeight());
        state.setHorizontalSpeed(0.0);
        state.setVerticalSpeed(0.0);
        state.setDroneModeCode(0);
        state.setDockModeCode(0);
        state.setDroneInDock(true);
        state.setCoverOpen(false);
        state.setPutterExpanded(false);
        state.setDroneChargeState(1);
    }

    public void resendTopoIfOnline() {
        if (state.isOnline() && mqtt.isConnected()) {
            onlineService.resendTopo();
        }
    }

    public synchronized void destroy() {
        try {
            if (state != null && state.isOnline()) {
                onlineService.offline();
            }
        } catch (Exception ignored) {}
        if (mqtt != null) {
            mqtt.destroy();
        }
        shutdownSchedulers();
    }

    private void shutdownSchedulers() {
        stopLiveStreams();
        if (flightCommandSimulator != null) {
            flightCommandSimulator.destroy();
        }
        if (waylineTaskSimulator != null) {
            waylineTaskSimulator.destroy();
        }
        if (remoteDebugSimulator != null) {
            remoteDebugSimulator.destroy();
        }
    }

    // ==================== 访问器与快照导出 ====================

    public String getId() { return id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public boolean isRegistered() { return registered; }
    public void setRegistered(boolean registered) { this.registered = registered; }
    public RuntimeConfig getRuntimeConfig() { return runtimeConfig; }
    public DeviceState getState() { return state; }
    public MqttClientManager getMqtt() { return mqtt; }
    public DiagnosticLogRecorder getDiagnosticRecorder() { return diagnosticRecorder; }

    public MultiDockStore.DockRecord toRecord() {
        return new MultiDockStore.DockRecord(
                id,
                name,
                runtimeConfig.getDockType().name(),
                runtimeConfig.getDroneType().name(),
                runtimeConfig.getDockSn(),
                runtimeConfig.getDroneSn(),
                runtimeConfig.getLocationLatitude(),
                runtimeConfig.getLocationLongitude(),
                runtimeConfig.getLocationHeight(),
                registered
        );
    }

    public Map<String, Object> toSummaryMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("dockType", runtimeConfig.getDockType().name());
        m.put("droneType", runtimeConfig.getDroneType().name());
        m.put("dockModelKey", runtimeConfig.getDockType().modelKey());
        m.put("droneModelKey", runtimeConfig.getDroneType().modelKey());
        m.put("dockSn", runtimeConfig.getDockSn());
        m.put("droneSn", runtimeConfig.getDroneSn());
        m.put("registered", registered);

        m.put("latitude", runtimeConfig.getLocationLatitude());
        m.put("longitude", runtimeConfig.getLocationLongitude());
        m.put("height", runtimeConfig.getLocationHeight());

        m.put("powered", state.isPowered());
        m.put("mqttConnected", mqtt.isConnected());
        m.put("online", state.isOnline());
        m.put("connecting", connecting);
        m.put("lastError", lastError);

        m.put("dockModeCode", state.getDockModeCode());
        m.put("coverOpen", state.isCoverOpen());
        m.put("droneInDock", state.isDroneInDock());
        m.put("droneActivated", state.isDroneActivated());
        m.put("droneChargeState", state.getDroneChargeState());
        m.put("dockTemperature", state.getDockTemperature());
        m.put("windSpeed", state.getWindSpeed());
        m.put("rainfall", state.getRainfall());

        m.put("droneModeCode", state.getDroneModeCode());
        m.put("batteryPercent", state.getBatteryPercent());
        m.put("droneLatitude", state.getDroneLatitude());
        m.put("droneLongitude", state.getDroneLongitude());
        m.put("droneHeight", state.getDroneHeight());
        m.put("droneElevation", state.getDroneElevation());
        m.put("heading", state.getAttitudeYaw());
        m.put("horizontalSpeed", state.getHorizontalSpeed());
        m.put("verticalSpeed", state.getVerticalSpeed());
        return m;
    }
}
