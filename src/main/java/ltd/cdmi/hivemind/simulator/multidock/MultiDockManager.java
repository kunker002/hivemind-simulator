// SPDX-License-Identifier: AGPL-3.0-or-later
package ltd.cdmi.hivemind.simulator.multidock;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import ltd.cdmi.dji.cloudapi.sdk.model.DockModel;
import ltd.cdmi.dji.cloudapi.sdk.model.DroneModel;
import ltd.cdmi.hivemind.simulator.config.MqttProperties;
import ltd.cdmi.hivemind.simulator.config.RuntimeConfig;
import ltd.cdmi.hivemind.simulator.config.SimulatorProperties;
import ltd.cdmi.hivemind.simulator.config.SnGenerator;
import ltd.cdmi.hivemind.simulator.device.DockOnlineService;
import ltd.cdmi.hivemind.simulator.device.osd.DockOsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.DroneOsdBuilder;
import ltd.cdmi.hivemind.simulator.diagnostic.CoverageRecorder;
import ltd.cdmi.hivemind.simulator.mqtt.DockTopicSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 多机场集群模拟管理器：维护多台虚拟机场实例、统一 0.5Hz OSD 遥测调度、地图阵型布点与并发上下线。
 */
@Service
public class MultiDockManager {

    private static final Logger log = LoggerFactory.getLogger(MultiDockManager.class);
    private static final long OSD_INTERVAL_SECONDS = 2;
    private static final double METERS_PER_DEGREE_LAT = 111320.0;
    private static final Pattern SN_PATTERN = Pattern.compile("[0-9A-Za-z_-]{1,32}");

    private static final Map<DockModel, List<DroneModel>> COMPATIBLE_DRONES = Map.of(
            DockModel.DOCK1, List.of(DroneModel.M30, DroneModel.M30T),
            DockModel.DOCK2, List.of(DroneModel.M3D, DroneModel.M3TD),
            DockModel.DOCK3, List.of(DroneModel.M4D, DroneModel.M4TD)
    );

    private final MultiDockStore store;
    private final MqttProperties mqttProps;
    private final SimulatorProperties props;
    private final RuntimeConfig mainRuntimeConfig;
    private final ObjectMapper objectMapper;
    private final DockTopicSchema dockTopicSchema;
    private final CoverageRecorder coverageRecorder;
    private final List<DockOsdBuilder> dockBuilders;
    private final List<DroneOsdBuilder> droneBuilders;
    private volatile ltd.cdmi.hivemind.simulator.media.FfmpegWhipPusher ffmpegPusher;

    private final Map<String, VirtualDockInstance> instances = Collections.synchronizedMap(new LinkedHashMap<>());
    private volatile MultiDockStore.ClusterConfig clusterConfig;

    private ScheduledExecutorService osdScheduler;
    private ExecutorService batchExecutor;

    public MultiDockManager(MultiDockStore store,
                            MqttProperties mqttProps,
                            SimulatorProperties props,
                            RuntimeConfig mainRuntimeConfig,
                            ObjectMapper objectMapper,
                            DockTopicSchema dockTopicSchema,
                            CoverageRecorder coverageRecorder,
                            List<DockOsdBuilder> dockBuilders,
                            List<DroneOsdBuilder> droneBuilders) {
        this.store = store;
        this.mqttProps = mqttProps;
        this.props = props;
        this.mainRuntimeConfig = mainRuntimeConfig;
        this.objectMapper = objectMapper;
        this.dockTopicSchema = dockTopicSchema;
        this.coverageRecorder = coverageRecorder;
        this.dockBuilders = dockBuilders;
        this.droneBuilders = droneBuilders;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFfmpegPusher(ltd.cdmi.hivemind.simulator.media.FfmpegWhipPusher ffmpegPusher) {
        this.ffmpegPusher = ffmpegPusher;
        synchronized (instances) {
            for (VirtualDockInstance inst : instances.values()) {
                inst.setLivePusher(ffmpegPusher);
            }
        }
    }

    @PostConstruct
    public void init() {
        MultiDockStore.MultiDockSnapshot saved = store.load();
        if (saved != null && saved.cluster() != null) {
            this.clusterConfig = saved.cluster();
        } else {
            this.clusterConfig = buildDefaultClusterConfig();
        }

        if (saved != null && saved.docks() != null) {
            for (MultiDockStore.DockRecord rec : saved.docks()) {
                try {
                    VirtualDockInstance inst = new VirtualDockInstance(
                            rec, clusterConfig, mqttProps, props, objectMapper, dockTopicSchema, coverageRecorder);
                    if (ffmpegPusher != null) {
                        inst.setLivePusher(ffmpegPusher);
                    }
                    instances.put(inst.getId(), inst);
                } catch (Exception e) {
                    log.warn("恢复多机场实例失败 id={}, name={}: {}", rec.id(), rec.name(), e.getMessage());
                }
            }
        }

        batchExecutor = Executors.newVirtualThreadPerTaskExecutor();
        osdScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "multi-dock-osd-scheduler");
            t.setDaemon(true);
            return t;
        });
        osdScheduler.scheduleAtFixedRate(this::tickAllOsd, OSD_INTERVAL_SECONDS, OSD_INTERVAL_SECONDS, TimeUnit.SECONDS);
        log.info("多机场管理器已启动，当前管理 {} 台机场", instances.size());
    }

    @PreDestroy
    public void destroy() {
        if (osdScheduler != null) {
            osdScheduler.shutdownNow();
        }
        List<VirtualDockInstance> copy;
        synchronized (instances) {
            copy = new ArrayList<>(instances.values());
        }
        for (VirtualDockInstance inst : copy) {
            inst.destroy();
        }
        if (batchExecutor != null) {
            batchExecutor.shutdownNow();
        }
    }

    private MultiDockStore.ClusterConfig buildDefaultClusterConfig() {
        return new MultiDockStore.ClusterConfig(
                mainRuntimeConfig.getMqttHost(),
                mainRuntimeConfig.getMqttPort(),
                mainRuntimeConfig.getMqttUsername(),
                mainRuntimeConfig.getMqttPassword(),
                mainRuntimeConfig.getOrganizationId(),
                mainRuntimeConfig.getDeviceBindingCode(),
                mainRuntimeConfig.getAppLicense(),
                mainRuntimeConfig.getThingVersion()
        );
    }

    private void tickAllOsd() {
        List<VirtualDockInstance> snapshot;
        synchronized (instances) {
            snapshot = new ArrayList<>(instances.values());
        }
        for (VirtualDockInstance inst : snapshot) {
            try {
                inst.publishOsd(dockBuilders, droneBuilders);
            } catch (Throwable t) {
                log.error("[多机场 {}] OSD 周期异常: {}", inst.getName(), t.getMessage());
            }
        }
    }

    public synchronized void persist() {
        List<MultiDockStore.DockRecord> records = new ArrayList<>();
        synchronized (instances) {
            for (VirtualDockInstance inst : instances.values()) {
                records.add(inst.toRecord());
            }
        }
        store.save(clusterConfig, records);
    }

    public MultiDockStore.ClusterConfig getClusterConfig() {
        return clusterConfig;
    }

    public synchronized MultiDockStore.ClusterConfig updateClusterConfig(Map<String, Object> body) {
        MultiDockStore.ClusterConfig cur = this.clusterConfig;
        String host = body.containsKey("mqtt_host") && body.get("mqtt_host") != null && !String.valueOf(body.get("mqtt_host")).isBlank()
                ? String.valueOf(body.get("mqtt_host")).trim() : cur.mqttHost();
        int port = cur.mqttPort();
        if (body.containsKey("mqtt_port") && body.get("mqtt_port") != null) {
            if (body.get("mqtt_port") instanceof Number n) {
                port = n.intValue();
            } else {
                try { port = Integer.parseInt(String.valueOf(body.get("mqtt_port")).trim()); } catch (NumberFormatException ignored) {}
            }
        }
        String username = body.containsKey("mqtt_username") && body.get("mqtt_username") != null
                ? String.valueOf(body.get("mqtt_username")).trim() : cur.mqttUsername();
        String password = cur.mqttPassword();
        if (Boolean.TRUE.equals(body.get("clear_password"))) {
            password = "";
        } else if (body.containsKey("mqtt_password") && body.get("mqtt_password") != null
                && !String.valueOf(body.get("mqtt_password")).isEmpty()) {
            password = String.valueOf(body.get("mqtt_password"));
        }
        String orgId = body.containsKey("organization_id")
                ? (body.get("organization_id") == null ? "" : String.valueOf(body.get("organization_id")).trim())
                : cur.organizationId();
        String bindCode = body.containsKey("device_binding_code")
                ? (body.get("device_binding_code") == null ? "" : String.valueOf(body.get("device_binding_code")).trim())
                : cur.deviceBindingCode();
        String license = body.containsKey("app_license")
                ? (body.get("app_license") == null ? "" : String.valueOf(body.get("app_license")).trim())
                : cur.appLicense();
        String thingVer = body.containsKey("thing_version") && body.get("thing_version") != null
                && !String.valueOf(body.get("thing_version")).isBlank()
                ? String.valueOf(body.get("thing_version")).trim() : cur.thingVersion();

        this.clusterConfig = new MultiDockStore.ClusterConfig(host, port, username, password, orgId, bindCode, license, thingVer);
        synchronized (instances) {
            for (VirtualDockInstance inst : instances.values()) {
                inst.applyClusterConfig(this.clusterConfig);
            }
        }
        persist();
        return this.clusterConfig;
    }

    public synchronized MultiDockStore.ClusterConfig syncClusterFromMain() {
        this.clusterConfig = buildDefaultClusterConfig();
        synchronized (instances) {
            for (VirtualDockInstance inst : instances.values()) {
                inst.applyClusterConfig(this.clusterConfig);
            }
        }
        persist();
        return this.clusterConfig;
    }

    public List<Map<String, Object>> listDockSummaries() {
        List<Map<String, Object>> list = new ArrayList<>();
        synchronized (instances) {
            for (VirtualDockInstance inst : instances.values()) {
                list.add(inst.toSummaryMap());
            }
        }
        return list;
    }

    public VirtualDockInstance getInstance(String id) {
        return instances.get(id);
    }

    public synchronized VirtualDockInstance createDock(String name,
                                                       String dockTypeStr,
                                                       String droneTypeStr,
                                                       String customDockSn,
                                                       String customDroneSn,
                                                       double latitude,
                                                       double longitude,
                                                       double height) {
        validateCoordinates(latitude, longitude);
        DockModel dockModel = parseDockModel(dockTypeStr);
        DroneModel droneModel = resolveCompatibleDrone(dockModel, droneTypeStr);

        String dockSn = resolveDockSn(dockModel, customDockSn, null);
        String droneSn = resolveDroneSn(droneModel, customDroneSn, null);
        String resolvedName = (name != null && !name.isBlank()) ? name.trim() : nextDefaultName("机场");

        String id = "dock-" + UUID.randomUUID().toString().substring(0, 8);
        MultiDockStore.DockRecord record = new MultiDockStore.DockRecord(
                id, resolvedName, dockModel.name(), droneModel.name(),
                dockSn, droneSn, latitude, longitude, height, false
        );
        VirtualDockInstance inst = new VirtualDockInstance(
                record, clusterConfig, mqttProps, props, objectMapper, dockTopicSchema, coverageRecorder);
        if (ffmpegPusher != null) {
            inst.setLivePusher(ffmpegPusher);
        }
        instances.put(id, inst);
        persist();
        log.info("新增虚拟机场: id={}, name={}, model={}+{}, dockSn={}, loc=({},{},{})",
                id, resolvedName, dockModel, droneModel, dockSn, latitude, longitude, height);
        return inst;
    }

    public synchronized List<Map<String, Object>> batchCreateDocks(double centerLat,
                                                                   double centerLng,
                                                                   double baseHeight,
                                                                   int count,
                                                                   String layout,
                                                                   double spacingMeters,
                                                                   String dockTypeMode,
                                                                   String namePrefix) {
        validateCoordinates(centerLat, centerLng);
        int validCount = Math.max(1, Math.min(50, count));
        double spacing = Math.max(20.0, Math.min(50000.0, spacingMeters));
        String prefix = (namePrefix != null && !namePrefix.isBlank()) ? namePrefix.trim() : "机场";
        String mode = layout != null ? layout.trim().toUpperCase() : "GRID";
        boolean mixedModels = "MIXED".equalsIgnoreCase(dockTypeMode);
        DockModel fixedDockModel = mixedModels ? DockModel.DOCK3 : parseDockModel(dockTypeMode);
        DockModel[] cycleModels = {DockModel.DOCK3, DockModel.DOCK2, DockModel.DOCK1};

        double metersPerDegLng = Math.max(1000.0, METERS_PER_DEGREE_LAT * Math.cos(Math.toRadians(centerLat)));
        int cols = (int) Math.ceil(Math.sqrt(validCount));
        int rows = (int) Math.ceil((double) validCount / cols);

        List<Map<String, Object>> created = new ArrayList<>(validCount);
        for (int i = 0; i < validCount; i++) {
            double dNorth = 0.0;
            double dEast = 0.0;
            if ("RING".equals(mode)) {
                if (validCount > 1) {
                    double angle = 2.0 * Math.PI * i / validCount;
                    dNorth = Math.cos(angle) * spacing;
                    dEast = Math.sin(angle) * spacing;
                }
            } else if ("LINE".equals(mode)) {
                double offsetIndex = i - (validCount - 1) / 2.0;
                dEast = offsetIndex * spacing;
            } else {
                int r = i / cols;
                int c = i % cols;
                dNorth = ((rows - 1) / 2.0 - r) * spacing;
                dEast = (c - (cols - 1) / 2.0) * spacing;
            }

            double lat = Math.round(clampLat(centerLat + dNorth / METERS_PER_DEGREE_LAT) * 1_000_000.0) / 1_000_000.0;
            double lng = Math.round(clampLng(centerLng + dEast / metersPerDegLng) * 1_000_000.0) / 1_000_000.0;

            DockModel dockModel = mixedModels ? cycleModels[i % cycleModels.length] : fixedDockModel;
            DroneModel droneModel = defaultDroneFor(dockModel);
            String dockName = nextDefaultName(prefix);
            String dockSn = resolveDockSn(dockModel, null, null);
            String droneSn = resolveDroneSn(droneModel, null, null);
            String id = "dock-" + UUID.randomUUID().toString().substring(0, 8);

            MultiDockStore.DockRecord record = new MultiDockStore.DockRecord(
                    id, dockName, dockModel.name(), droneModel.name(),
                    dockSn, droneSn, lat, lng, baseHeight, false
            );
            VirtualDockInstance inst = new VirtualDockInstance(
                    record, clusterConfig, mqttProps, props, objectMapper, dockTopicSchema, coverageRecorder);
            if (ffmpegPusher != null) {
                inst.setLivePusher(ffmpegPusher);
            }
            instances.put(id, inst);
            created.add(inst.toSummaryMap());
        }
        persist();
        log.info("批量布点完成: 新增 {} 台机场, 阵型={}, 间距={}m", validCount, mode, spacing);
        return created;
    }

    public synchronized VirtualDockInstance updateDock(String id, Map<String, Object> body) {
        VirtualDockInstance inst = instances.get(id);
        if (inst == null) {
            throw new IllegalArgumentException("未找到指定的机场实例: " + id);
        }

        if (body.containsKey("name") && body.get("name") != null && !String.valueOf(body.get("name")).isBlank()) {
            inst.setName(String.valueOf(body.get("name")).trim());
        }

        boolean identityRequested = body.containsKey("dockType") || body.containsKey("droneType")
                || body.containsKey("dockSn") || body.containsKey("droneSn");
        if (identityRequested) {
            DockModel curDock = inst.getRuntimeConfig().getDockType();
            DroneModel curDrone = inst.getRuntimeConfig().getDroneType();
            String curDockSn = inst.getRuntimeConfig().getDockSn();
            String curDroneSn = inst.getRuntimeConfig().getDroneSn();

            DockModel targetDock = body.containsKey("dockType") && body.get("dockType") != null
                    ? parseDockModel(String.valueOf(body.get("dockType"))) : curDock;
            DroneModel targetDrone = body.containsKey("droneType") && body.get("droneType") != null
                    ? resolveCompatibleDrone(targetDock, String.valueOf(body.get("droneType")))
                    : resolveCompatibleDrone(targetDock, curDrone.name());

            String reqDockSn = body.containsKey("dockSn") && body.get("dockSn") != null
                    ? String.valueOf(body.get("dockSn")).trim() : (targetDock == curDock ? curDockSn : "");
            String reqDroneSn = body.containsKey("droneSn") && body.get("droneSn") != null
                    ? String.valueOf(body.get("droneSn")).trim() : (targetDrone == curDrone ? curDroneSn : "");

            String resolvedDockSn = reqDockSn.isEmpty() ? resolveDockSn(targetDock, null, id) : resolveDockSn(targetDock, reqDockSn, id);
            String resolvedDroneSn = reqDroneSn.isEmpty() ? resolveDroneSn(targetDrone, null, id) : resolveDroneSn(targetDrone, reqDroneSn, id);

            boolean actuallyChanged = targetDock != curDock || targetDrone != curDrone
                    || !resolvedDockSn.equals(curDockSn) || !resolvedDroneSn.equals(curDroneSn);
            if (actuallyChanged) {
                inst.updateIdentityWhenOffline(targetDock, targetDrone, resolvedDockSn, resolvedDroneSn, clusterConfig);
            }
        }

        if (body.containsKey("latitude") || body.containsKey("longitude") || body.containsKey("height")) {
            double lat = body.get("latitude") instanceof Number n ? n.doubleValue() : inst.getRuntimeConfig().getLocationLatitude();
            double lng = body.get("longitude") instanceof Number n ? n.doubleValue() : inst.getRuntimeConfig().getLocationLongitude();
            double height = body.get("height") instanceof Number n ? n.doubleValue() : inst.getRuntimeConfig().getLocationHeight();
            validateCoordinates(lat, lng);
            inst.updateLocation(lat, lng, height);
        }

        if (body.get("batteryPercent") instanceof Number n) {
            inst.getState().setBatteryPercent(Math.max(0, Math.min(100, n.intValue())));
        }
        if (body.get("windSpeed") instanceof Number n) {
            inst.getState().setWindSpeed(Math.max(0.0, n.doubleValue()));
        }
        if (body.get("rainfall") instanceof Number n) {
            inst.getState().setRainfall(Math.max(0, Math.min(3, n.intValue())));
        }
        if (body.get("dockTemperature") instanceof Number n) {
            inst.getState().setDockTemperature(n.doubleValue());
        }

        persist();
        return inst;
    }

    public synchronized boolean deleteDock(String id) {
        VirtualDockInstance inst = instances.remove(id);
        if (inst == null) {
            return false;
        }
        inst.destroy();
        persist();
        log.info("已删除虚拟机场: id={}, name={}", id, inst.getName());
        return true;
    }

    public synchronized int clearAllDocks() {
        List<VirtualDockInstance> all;
        synchronized (instances) {
            all = new ArrayList<>(instances.values());
            instances.clear();
        }
        for (VirtualDockInstance inst : all) {
            inst.destroy();
        }
        persist();
        return all.size();
    }

    public Map<String, Object> onlineSingle(String id, boolean skipRegister) {
        VirtualDockInstance inst = instances.get(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        DockOnlineService.OnlineResult res = inst.goOnline(clusterConfig, skipRegister);
        if (res.success()) {
            persist();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", res.success());
        out.put("code", res.code());
        if (res.step() != null) out.put("step", res.step());
        if (!res.success()) {
            out.put("message", (res.step() != null ? res.step() + "失败: " : "上线失败: ") + res.code());
        }
        out.put("dock", inst.toSummaryMap());
        return out;
    }

    public Map<String, Object> offlineSingle(String id) {
        VirtualDockInstance inst = instances.get(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        inst.goOffline();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("dock", inst.toSummaryMap());
        return out;
    }

    public Map<String, Object> batchOnline(List<String> targetIds, boolean skipRegister) {
        List<VirtualDockInstance> targets = selectTargets(targetIds);
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>(targets.size());
        for (VirtualDockInstance inst : targets) {
            futures.add(CompletableFuture.supplyAsync(() -> {
                DockOnlineService.OnlineResult r = inst.goOnline(clusterConfig, skipRegister);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", inst.getId());
                item.put("name", inst.getName());
                item.put("success", r.success());
                item.put("code", r.code());
                if (r.step() != null) item.put("step", r.step());
                return item;
            }, batchExecutor));
        }

        int successCount = 0;
        List<Map<String, Object>> details = new ArrayList<>(targets.size());
        for (CompletableFuture<Map<String, Object>> f : futures) {
            Map<String, Object> item = f.join();
            if (Boolean.TRUE.equals(item.get("success"))) {
                successCount++;
            }
            details.add(item);
        }
        if (successCount > 0) {
            persist();
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", successCount == targets.size());
        out.put("total", targets.size());
        out.put("succeeded", successCount);
        out.put("failed", targets.size() - successCount);
        out.put("results", details);
        out.put("docks", listDockSummaries());
        return out;
    }

    public Map<String, Object> batchOffline(List<String> targetIds) {
        List<VirtualDockInstance> targets = selectTargets(targetIds);
        List<CompletableFuture<Void>> futures = new ArrayList<>(targets.size());
        for (VirtualDockInstance inst : targets) {
            futures.add(CompletableFuture.runAsync(inst::goOffline, batchExecutor));
        }
        for (CompletableFuture<Void> f : futures) {
            f.join();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("total", targets.size());
        out.put("docks", listDockSummaries());
        return out;
    }

    public void resendAllTopo() {
        List<VirtualDockInstance> snapshot;
        synchronized (instances) {
            snapshot = new ArrayList<>(instances.values());
        }
        for (VirtualDockInstance inst : snapshot) {
            inst.resendTopoIfOnline();
        }
    }

    private List<VirtualDockInstance> selectTargets(List<String> targetIds) {
        synchronized (instances) {
            if (targetIds == null || targetIds.isEmpty()) {
                return new ArrayList<>(instances.values());
            }
            Set<String> idSet = Set.copyOf(targetIds);
            List<VirtualDockInstance> list = new ArrayList<>();
            for (VirtualDockInstance inst : instances.values()) {
                if (idSet.contains(inst.getId())) {
                    list.add(inst);
                }
            }
            return list;
        }
    }

    private static void validateCoordinates(double lat, double lng) {
        if (Double.isNaN(lat) || Double.isInfinite(lat) || lat < -90.0 || lat > 90.0) {
            throw new IllegalArgumentException("纬度范围应为 -90 ~ 90");
        }
        if (Double.isNaN(lng) || Double.isInfinite(lng) || lng < -180.0 || lng > 180.0) {
            throw new IllegalArgumentException("经度范围应为 -180 ~ 180");
        }
    }

    private static double clampLat(double lat) {
        return Math.max(-85.0, Math.min(85.0, lat));
    }

    private static double clampLng(double lng) {
        while (lng > 180.0) lng -= 360.0;
        while (lng < -180.0) lng += 360.0;
        return lng;
    }

    private static DockModel parseDockModel(String dockTypeStr) {
        if (dockTypeStr == null || dockTypeStr.isBlank()) {
            return DockModel.DOCK3;
        }
        try {
            return DockModel.valueOf(dockTypeStr.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的机场型号: " + dockTypeStr);
        }
    }

    private static DroneModel defaultDroneFor(DockModel dockModel) {
        return switch (dockModel) {
            case DOCK1 -> DroneModel.M30T;
            case DOCK2 -> DroneModel.M3TD;
            case DOCK3 -> DroneModel.M4TD;
        };
    }

    private static DroneModel resolveCompatibleDrone(DockModel dockModel, String droneTypeStr) {
        List<DroneModel> allowed = COMPATIBLE_DRONES.getOrDefault(dockModel, List.of(DroneModel.M4TD));
        if (droneTypeStr == null || droneTypeStr.isBlank()) {
            return defaultDroneFor(dockModel);
        }
        DroneModel parsed;
        try {
            parsed = DroneModel.valueOf(droneTypeStr.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不支持的飞行器型号: " + droneTypeStr);
        }
        if (!allowed.contains(parsed)) {
            return defaultDroneFor(dockModel);
        }
        return parsed;
    }

    private String resolveDockSn(DockModel dockModel, String customSn, String excludeId) {
        if (customSn != null && !customSn.isBlank()) {
            String trimmed = customSn.trim();
            if (!SN_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException("机场 SN 格式非法（仅限字母/数字/下划线/中划线，长度 1~32）: " + trimmed);
            }
            if (isSnUsed(trimmed, excludeId)) {
                throw new IllegalArgumentException("机场 SN 已存在冲突: " + trimmed);
            }
            return trimmed;
        }
        for (int i = 0; i < 20; i++) {
            String candidate = SnGenerator.uniqueFor(dockModel);
            if (!isSnUsed(candidate, excludeId)) {
                return candidate;
            }
        }
        return SnGenerator.uniqueFor(dockModel);
    }

    private String resolveDroneSn(DroneModel droneModel, String customSn, String excludeId) {
        if (customSn != null && !customSn.isBlank()) {
            String trimmed = customSn.trim();
            if (!SN_PATTERN.matcher(trimmed).matches()) {
                throw new IllegalArgumentException("飞行器 SN 格式非法（仅限字母/数字/下划线/中划线，长度 1~32）: " + trimmed);
            }
            if (isSnUsed(trimmed, excludeId)) {
                throw new IllegalArgumentException("飞行器 SN 已存在冲突: " + trimmed);
            }
            return trimmed;
        }
        for (int i = 0; i < 20; i++) {
            String candidate = SnGenerator.uniqueFor(droneModel);
            if (!isSnUsed(candidate, excludeId)) {
                return candidate;
            }
        }
        return SnGenerator.uniqueFor(droneModel);
    }

    private boolean isSnUsed(String sn, String excludeId) {
        if (sn.equals(mainRuntimeConfig.getDockSn()) || sn.equals(mainRuntimeConfig.getDroneSn())) {
            return true;
        }
        synchronized (instances) {
            for (VirtualDockInstance inst : instances.values()) {
                if (inst.getId().equals(excludeId)) continue;
                if (sn.equals(inst.getRuntimeConfig().getDockSn()) || sn.equals(inst.getRuntimeConfig().getDroneSn())) {
                    return true;
                }
            }
        }
        return false;
    }

    private String nextDefaultName(String prefix) {
        int seq = instances.size() + 1;
        while (true) {
            String candidate = String.format("%s-%02d", prefix, seq);
            boolean exists = false;
            synchronized (instances) {
                for (VirtualDockInstance inst : instances.values()) {
                    if (candidate.equals(inst.getName())) {
                        exists = true;
                        break;
                    }
                }
            }
            if (!exists) {
                return candidate;
            }
            seq++;
        }
    }
}
