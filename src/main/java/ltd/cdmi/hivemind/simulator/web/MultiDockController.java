// SPDX-License-Identifier: AGPL-3.0-or-later
package ltd.cdmi.hivemind.simulator.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import ltd.cdmi.hivemind.simulator.multidock.MultiDockManager;
import ltd.cdmi.hivemind.simulator.multidock.MultiDockStore;
import ltd.cdmi.hivemind.simulator.multidock.VirtualDockInstance;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 多机场模拟与地图布点 REST API。
 */
@Tag(name = "多机场模拟", description = "多机场实例管理、地图选点/阵型批量布点、并发注册上下线与单机飞行控制")
@RestController
@RequestMapping("/api/multi-docks")
public class MultiDockController {

    private final MultiDockManager manager;

    public MultiDockController(MultiDockManager manager) {
        this.manager = manager;
    }

    // ==================== 集群连接配置 ====================

    @GetMapping("/config")
    public Map<String, Object> getConfig() {
        return toSafeConfigMap(manager.getClusterConfig());
    }

    @PutMapping("/config")
    public Map<String, Object> updateConfig(@RequestBody Map<String, Object> body) {
        MultiDockStore.ClusterConfig updated = manager.updateClusterConfig(body != null ? body : Map.of());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("config", toSafeConfigMap(updated));
        return res;
    }

    @PostMapping("/config/sync-from-main")
    public Map<String, Object> syncFromMain() {
        MultiDockStore.ClusterConfig synced = manager.syncClusterFromMain();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("config", toSafeConfigMap(synced));
        return res;
    }

    private static Map<String, Object> toSafeConfigMap(MultiDockStore.ClusterConfig c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mqtt_host", c.mqttHost() != null ? c.mqttHost() : "");
        m.put("mqtt_port", c.mqttPort());
        m.put("mqtt_username", c.mqttUsername() != null ? c.mqttUsername() : "");
        m.put("mqtt_password", "");
        m.put("has_password", c.mqttPassword() != null && !c.mqttPassword().isEmpty());
        m.put("organization_id", c.organizationId() != null ? c.organizationId() : "");
        m.put("device_binding_code", c.deviceBindingCode() != null ? c.deviceBindingCode() : "");
        m.put("app_license", c.appLicense() != null ? c.appLicense() : "");
        m.put("thing_version", c.thingVersion() != null ? c.thingVersion() : "1.2.3");
        return m;
    }

    // ==================== 机场增删改查与地图布点 ====================

    @GetMapping
    public Map<String, Object> listDocks() {
        List<Map<String, Object>> docks = manager.listDockSummaries();
        long onlineCount = docks.stream().filter(d -> Boolean.TRUE.equals(d.get("online"))).count();
        long flyingCount = docks.stream().filter(d -> !Boolean.TRUE.equals(d.get("droneInDock"))).count();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("total", docks.size());
        res.put("onlineCount", onlineCount);
        res.put("flyingCount", flyingCount);
        res.put("docks", docks);
        return res;
    }

    @PostMapping
    public Map<String, Object> createDock(@RequestBody Map<String, Object> body) {
        Map<String, Object> res = new LinkedHashMap<>();
        if (body == null || !(body.get("latitude") instanceof Number latNum) || !(body.get("longitude") instanceof Number lngNum)) {
            res.put("success", false);
            res.put("message", "纬度(latitude)与经度(longitude)必须为数字");
            return res;
        }
        double height = body.get("height") instanceof Number hNum ? hNum.doubleValue() : 50.0;
        String name = body.get("name") != null ? String.valueOf(body.get("name")) : null;
        String dockType = body.get("dockType") != null ? String.valueOf(body.get("dockType")) : null;
        String droneType = body.get("droneType") != null ? String.valueOf(body.get("droneType")) : null;
        String dockSn = body.get("dockSn") != null ? String.valueOf(body.get("dockSn")) : null;
        String droneSn = body.get("droneSn") != null ? String.valueOf(body.get("droneSn")) : null;

        try {
            VirtualDockInstance inst = manager.createDock(
                    name, dockType, droneType, dockSn, droneSn,
                    latNum.doubleValue(), lngNum.doubleValue(), height
            );
            res.put("success", true);
            res.put("dock", inst.toSummaryMap());
            return res;
        } catch (IllegalArgumentException | IllegalStateException e) {
            res.put("success", false);
            res.put("message", e.getMessage());
            return res;
        }
    }

    @PostMapping("/batch-create")
    public Map<String, Object> batchCreate(@RequestBody Map<String, Object> body) {
        Map<String, Object> res = new LinkedHashMap<>();
        if (body == null || !(body.get("latitude") instanceof Number latNum) || !(body.get("longitude") instanceof Number lngNum)) {
            res.put("success", false);
            res.put("message", "中心点纬度(latitude)与经度(longitude)必须为数字");
            return res;
        }
        double height = body.get("height") instanceof Number n ? n.doubleValue() : 50.0;
        int count = body.get("count") instanceof Number n ? n.intValue() : 4;
        String layout = body.get("layout") != null ? String.valueOf(body.get("layout")) : "GRID";
        double spacing = body.get("spacingMeters") instanceof Number n ? n.doubleValue() : 500.0;
        String dockType = body.get("dockType") != null ? String.valueOf(body.get("dockType")) : "DOCK3";
        String namePrefix = body.get("namePrefix") != null ? String.valueOf(body.get("namePrefix")) : "机场";

        try {
            List<Map<String, Object>> created = manager.batchCreateDocks(
                    latNum.doubleValue(), lngNum.doubleValue(), height,
                    count, layout, spacing, dockType, namePrefix
            );
            res.put("success", true);
            res.put("createdCount", created.size());
            res.put("created", created);
            res.put("docks", manager.listDockSummaries());
            return res;
        } catch (IllegalArgumentException e) {
            res.put("success", false);
            res.put("message", e.getMessage());
            return res;
        }
    }

    @PutMapping("/{id}")
    public Map<String, Object> updateDock(@PathVariable String id, @RequestBody Map<String, Object> body) {
        Map<String, Object> res = new LinkedHashMap<>();
        try {
            VirtualDockInstance inst = manager.updateDock(id, body != null ? body : Map.of());
            res.put("success", true);
            res.put("dock", inst.toSummaryMap());
            return res;
        } catch (IllegalArgumentException | IllegalStateException e) {
            res.put("success", false);
            res.put("message", e.getMessage());
            return res;
        }
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> deleteDock(@PathVariable String id) {
        boolean removed = manager.deleteDock(id);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", removed);
        if (!removed) {
            res.put("message", "未找到机场实例: " + id);
        }
        return res;
    }

    @DeleteMapping
    public Map<String, Object> clearAll() {
        int removedCount = manager.clearAllDocks();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("removedCount", removedCount);
        return res;
    }

    // ==================== 上下线与批量操作 ====================

    @PostMapping("/{id}/online")
    public Map<String, Object> online(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        boolean skipRegister = body != null && Boolean.parseBoolean(String.valueOf(body.getOrDefault("skip_register", false)));
        return manager.onlineSingle(id, skipRegister);
    }

    @PostMapping("/{id}/offline")
    public Map<String, Object> offline(@PathVariable String id) {
        return manager.offlineSingle(id);
    }

    @PostMapping("/batch-online")
    public Map<String, Object> batchOnline(@RequestBody(required = false) Map<String, Object> body) {
        boolean skipRegister = body != null && Boolean.parseBoolean(String.valueOf(body.getOrDefault("skip_register", false)));
        List<String> ids = extractStringList(body != null ? body.get("ids") : null);
        return manager.batchOnline(ids, skipRegister);
    }

    @PostMapping("/batch-offline")
    public Map<String, Object> batchOffline(@RequestBody(required = false) Map<String, Object> body) {
        List<String> ids = extractStringList(body != null ? body.get("ids") : null);
        return manager.batchOffline(ids);
    }

    // ==================== 地图可视化飞行控制与报文检视 ====================

    @PostMapping("/{id}/takeoff")
    public Map<String, Object> localTakeoff(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        VirtualDockInstance inst = manager.getInstance(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        double height = (body != null && body.get("height") instanceof Number n) ? n.doubleValue() : 35.0;
        inst.localTakeoff(height);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("dock", inst.toSummaryMap());
        return res;
    }

    @PostMapping("/{id}/fly-to")
    public Map<String, Object> localFlyTo(@PathVariable String id, @RequestBody Map<String, Object> body) {
        VirtualDockInstance inst = manager.getInstance(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        if (body == null || !(body.get("latitude") instanceof Number latNum) || !(body.get("longitude") instanceof Number lngNum)) {
            return Map.of("success", false, "message", "目标点纬度与经度必须为数字");
        }
        double height = body.get("height") instanceof Number n ? n.doubleValue() : 50.0;
        int speed = body.get("speed") instanceof Number n ? n.intValue() : 12;
        inst.localFlyTo(latNum.doubleValue(), lngNum.doubleValue(), height, speed);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("dock", inst.toSummaryMap());
        return res;
    }

    @PostMapping("/{id}/return-home")
    public Map<String, Object> localReturnHome(@PathVariable String id) {
        VirtualDockInstance inst = manager.getInstance(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        inst.localReturnHome();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("dock", inst.toSummaryMap());
        return res;
    }

    @GetMapping("/{id}/logs")
    public Map<String, Object> getInstanceLogs(@PathVariable String id) {
        VirtualDockInstance inst = manager.getInstance(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("success", true);
        res.put("messages", inst.getMqtt().getLogs());
        res.put("diagnostics", inst.getDiagnosticRecorder().getLogs());
        return res;
    }

    @DeleteMapping("/{id}/logs")
    public Map<String, Object> clearInstanceLogs(@PathVariable String id) {
        VirtualDockInstance inst = manager.getInstance(id);
        if (inst == null) {
            return Map.of("success", false, "message", "未找到机场实例: " + id);
        }
        inst.getMqtt().clearLogs();
        inst.getDiagnosticRecorder().clear();
        return Map.of("success", true);
    }

    private static List<String> extractStringList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                out.add(String.valueOf(item).trim());
            }
        }
        return out;
    }
}
