// SPDX-License-Identifier: AGPL-3.0-or-later
package ltd.cdmi.hivemind.simulator.multidock;

import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.cdmi.hivemind.simulator.config.LiveConfigStore;
import ltd.cdmi.hivemind.simulator.config.MqttProperties;
import ltd.cdmi.hivemind.simulator.config.RuntimeConfig;
import ltd.cdmi.hivemind.simulator.config.SimulatorProperties;
import ltd.cdmi.hivemind.simulator.device.osd.Dock1OsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.Dock2OsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.Dock3OsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.M30DroneOsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.M3DDroneOsdBuilder;
import ltd.cdmi.hivemind.simulator.device.osd.M4DDroneOsdBuilder;
import ltd.cdmi.hivemind.simulator.diagnostic.CoverageRecorder;
import ltd.cdmi.hivemind.simulator.mqtt.DockTopicSchema;
import ltd.cdmi.hivemind.simulator.web.MultiDockController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 多机场模拟与地图选点核心单元测试。
 */
class MultiDockManagerTest {

    @TempDir
    Path tempDir;

    private MultiDockManager manager;
    private MultiDockController controller;
    private RuntimeConfig mainRuntimeConfig;
    private Path storePath;

    private SimulatorProperties testProps() {
        return new SimulatorProperties(
                new SimulatorProperties.Location(30.670815, 104.071523, 500.0),
                new SimulatorProperties.Log(500),
                new SimulatorProperties.Live(false, "ffmpeg", "", "video-on-demand"),
                new SimulatorProperties.Media("", false, 0, false, 0),
                null,
                null,
                null,
                new SimulatorProperties.Thing("1.2.3"),
                new SimulatorProperties.Sn(false)
        );
    }

    private MqttProperties testMqttProps() {
        return new MqttProperties("127.0.0.1", 1883, "admin", "secret", "dock-sim-", "monitor-");
    }

    private MultiDockManager createManager(Path file) {
        MultiDockStore store = new MultiDockStore(file);
        LiveConfigStore mainStore = Mockito.mock(LiveConfigStore.class);
        Mockito.when(mainStore.load()).thenReturn(null);
        mainRuntimeConfig = new RuntimeConfig(testMqttProps(), testProps(), mainStore);
        mainRuntimeConfig.setOrganizationId("org-main");
        mainRuntimeConfig.setDeviceBindingCode("bind-main");

        MultiDockManager mgr = new MultiDockManager(
                store,
                testMqttProps(),
                testProps(),
                mainRuntimeConfig,
                new ObjectMapper(),
                new DockTopicSchema(),
                Mockito.mock(CoverageRecorder.class),
                List.of(new Dock1OsdBuilder(), new Dock2OsdBuilder(), new Dock3OsdBuilder()),
                List.of(new M30DroneOsdBuilder(), new M3DDroneOsdBuilder(), new M4DDroneOsdBuilder())
        );
        mgr.init();
        return mgr;
    }

    @BeforeEach
    void setUp() {
        storePath = tempDir.resolve("multi-docks.json");
        manager = createManager(storePath);
        controller = new MultiDockController(manager);
    }

    @AfterEach
    void tearDown() {
        if (manager != null) {
            manager.destroy();
        }
    }

    @Test
    @DisplayName("地图单点新增机场：自动生成不冲突唯一 SN 并正确关联机型与坐标")
    void createDockGeneratesUniqueSnAndPersistsCoordinates() {
        Map<String, Object> res = controller.createDock(Map.of(
                "name", "高新南区1号",
                "dockType", "DOCK3",
                "droneType", "M4TD",
                "latitude", 30.551234,
                "longitude", 104.065432,
                "height", 486.5
        ));
        assertEquals(true, res.get("success"));
        @SuppressWarnings("unchecked")
        Map<String, Object> dock = (Map<String, Object>) res.get("dock");
        assertEquals("高新南区1号", dock.get("name"));
        assertEquals("DOCK3", dock.get("dockType"));
        assertEquals("M4TD", dock.get("droneType"));
        assertEquals(30.551234, (Double) dock.get("latitude"), 1e-6);
        assertEquals(104.065432, (Double) dock.get("longitude"), 1e-6);
        assertEquals(486.5, (Double) dock.get("height"), 1e-3);

        String dockSn = String.valueOf(dock.get("dockSn"));
        String droneSn = String.valueOf(dock.get("droneSn"));
        assertNotEquals(mainRuntimeConfig.getDockSn(), dockSn, "多机场 SN 不应与单机默认 SN 冲突");
        assertNotEquals(mainRuntimeConfig.getDroneSn(), droneSn);
    }

    @Test
    @DisplayName("参数与 SN 冲突校验：非法经纬度或重复自定义 SN 返回明确拒绝原因")
    void createDockRejectsInvalidCoordsAndDuplicateSn() {
        Map<String, Object> badLat = controller.createDock(Map.of(
                "latitude", 95.0,
                "longitude", 104.0
        ));
        assertEquals(false, badLat.get("success"));

        Map<String, Object> first = controller.createDock(Map.of(
                "dockSn", "CUSTOM_DOCK_01",
                "droneSn", "CUSTOM_DRONE_01",
                "latitude", 30.60,
                "longitude", 104.05
        ));
        assertEquals(true, first.get("success"));

        Map<String, Object> dup = controller.createDock(Map.of(
                "dockSn", "CUSTOM_DOCK_01",
                "latitude", 30.61,
                "longitude", 104.06
        ));
        assertEquals(false, dup.get("success"));
        assertTrue(String.valueOf(dup.get("message")).contains("冲突"));
    }

    @Test
    @DisplayName("区域批量阵型布点：支持三代机型混合轮询且全部 SN 互不重复")
    void batchCreateMixedGridGeneratesDistinctDocks() {
        Map<String, Object> res = controller.batchCreate(Map.of(
                "latitude", 31.2304,
                "longitude", 121.4737,
                "height", 12.0,
                "count", 6,
                "layout", "GRID",
                "spacingMeters", 500.0,
                "dockType", "MIXED",
                "namePrefix", "浦东机场"
        ));
        assertEquals(true, res.get("success"));
        assertEquals(6, res.get("createdCount"));

        List<Map<String, Object>> docks = manager.listDockSummaries();
        assertEquals(6, docks.size());

        Set<String> allSns = new HashSet<>();
        Set<String> dockModels = new HashSet<>();
        for (Map<String, Object> d : docks) {
            assertTrue(allSns.add(String.valueOf(d.get("dockSn"))));
            assertTrue(allSns.add(String.valueOf(d.get("droneSn"))));
            dockModels.add(String.valueOf(d.get("dockType")));
        }
        assertEquals(Set.of("DOCK1", "DOCK2", "DOCK3"), dockModels);
    }

    @Test
    @DisplayName("拖拽/重选机场位置与飞行联动：在舱同步更新飞机坐标，飞行中保持飞机独立坐标")
    void relocateSyncsDroneWhenInDockAndPreservesWhenFlying() {
        VirtualDockInstance inst = manager.createDock("测试机场", "DOCK3", "M4TD", null, null, 30.67, 104.07, 500.0);
        String id = inst.getId();

        // 在舱状态下修改机场位置 → 无人机位置同步跟随
        controller.updateDock(id, Map.of("latitude", 30.68, "longitude", 104.08, "height", 510.0));
        assertEquals(30.68, inst.getState().getDroneLatitude(), 1e-6);
        assertEquals(104.08, inst.getState().getDroneLongitude(), 1e-6);
        assertEquals(510.0, inst.getState().getDroneElevation(), 1e-3);

        // 起飞并执行地图指点飞行 → 出舱状态下移动机场不覆盖正在飞行的无人机坐标
        controller.localTakeoff(id, Map.of("height", 40.0));
        assertFalse(inst.getState().isDroneInDock());
        assertTrue(inst.getState().isDroneActivated());
        assertEquals(40.0, inst.getState().getDroneHeight(), 1e-3);

        controller.localFlyTo(id, Map.of("latitude", 30.70, "longitude", 104.10, "height", 60.0, "speed", 15));
        assertEquals(17, inst.getState().getDroneModeCode());

        controller.updateDock(id, Map.of("latitude", 30.69, "longitude", 104.09, "height", 515.0));
        assertNotEquals(30.69, inst.getState().getDroneLatitude(), 1e-4, "飞行中不应强行重置无人机坐标到机场新位置");

        // 一键返航归舱 → 归位到最新机场坐标并关盖充电
        controller.localReturnHome(id);
        assertTrue(inst.getState().isDroneInDock());
        assertEquals(30.69, inst.getState().getDroneLatitude(), 1e-6);
        assertEquals(104.09, inst.getState().getDroneLongitude(), 1e-6);
        assertEquals(0.0, inst.getState().getDroneHeight(), 1e-3);
    }

    @Test
    @DisplayName("持久化恢复：重启 MultiDockManager 后完整恢复集群配置与机场列表")
    void persistenceRestoresClusterConfigAndDocksAcrossRestart() {
        controller.updateConfig(Map.of(
                "mqtt_host", "10.0.0.88",
                "mqtt_port", 1884,
                "organization_id", "org-fleet",
                "device_binding_code", "code-999"
        ));
        VirtualDockInstance d1 = manager.createDock("北站机场", "DOCK2", "M3TD", null, null, 30.701, 104.081, 495.0);
        String savedSn = d1.getRuntimeConfig().getDockSn();
        manager.destroy();

        // 模拟应用重启，从同一文件加载
        manager = createManager(storePath);
        controller = new MultiDockController(manager);

        Map<String, Object> cfg = controller.getConfig();
        assertEquals("10.0.0.88", cfg.get("mqtt_host"));
        assertEquals(1884, cfg.get("mqtt_port"));
        assertEquals("org-fleet", cfg.get("organization_id"));
        assertEquals("code-999", cfg.get("device_binding_code"));

        List<Map<String, Object>> restored = manager.listDockSummaries();
        assertEquals(1, restored.size());
        assertEquals("北站机场", restored.get(0).get("name"));
        assertEquals("DOCK2", restored.get(0).get("dockType"));
        assertEquals("M3TD", restored.get(0).get("droneType"));
        assertEquals(savedSn, restored.get(0).get("dockSn"));
    }
}
