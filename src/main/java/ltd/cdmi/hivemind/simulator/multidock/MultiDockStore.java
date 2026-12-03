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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import ltd.cdmi.hivemind.simulator.config.LiveConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 多机场模拟持久化存储。
 * <p>将集群级 MQTT/注册配置与多台虚拟机场列表持久化到 {@code multi-docks.json}，
 * 目录解析规则与 {@link LiveConfigStore} 完全一致（环境变量 → 系统属性 → {@code ~/.hivemind-simulator}）。</p>
 */
@Component
public class MultiDockStore {

    private static final Logger log = LoggerFactory.getLogger(MultiDockStore.class);
    public static final String CONFIG_FILE = "multi-docks.json";

    private final Path configPath;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public MultiDockStore() {
        this(resolveDefaultPath());
    }

    public MultiDockStore(Path configPath) {
        this.configPath = configPath;
        log.info("多机场配置持久化路径: {}", configPath.toAbsolutePath());
    }

    private static Path resolveDefaultPath() {
        String dir = System.getenv(LiveConfigStore.ENV_CONFIG_DIR);
        if (dir != null && !dir.isBlank()) {
            return Path.of(dir, CONFIG_FILE);
        }
        dir = System.getProperty(LiveConfigStore.PROP_CONFIG_DIR);
        if (dir != null && !dir.isBlank()) {
            return Path.of(dir, CONFIG_FILE);
        }
        return Path.of(System.getProperty("user.home"), ".hivemind-simulator", CONFIG_FILE);
    }

    /** 集群共享连接与注册配置 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClusterConfig(
            String mqttHost,
            int mqttPort,
            String mqttUsername,
            String mqttPassword,
            String organizationId,
            String deviceBindingCode,
            String appLicense,
            String thingVersion
    ) {}

    /** 单台虚拟机场持久化记录 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DockRecord(
            String id,
            String name,
            String dockType,
            String droneType,
            String dockSn,
            String droneSn,
            double latitude,
            double longitude,
            double height,
            boolean registered
    ) {}

    /** 完整持久化快照 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MultiDockSnapshot(
            ClusterConfig cluster,
            List<DockRecord> docks
    ) {}

    public synchronized MultiDockSnapshot load() {
        if (!Files.exists(configPath)) {
            return null;
        }
        try {
            String json = Files.readString(configPath, StandardCharsets.UTF_8);
            return mapper.readValue(json, MultiDockSnapshot.class);
        } catch (IOException e) {
            log.warn("加载多机场配置失败，将使用默认空列表: {} - {}", configPath, e.getMessage());
            return null;
        }
    }

    public synchronized void save(ClusterConfig cluster, List<DockRecord> docks) {
        try {
            if (configPath.getParent() != null) {
                Files.createDirectories(configPath.getParent());
            }
            MultiDockSnapshot snapshot = new MultiDockSnapshot(cluster, docks != null ? docks : List.of());
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(snapshot);
            Files.writeString(configPath, json, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("保存多机场配置失败: {} - {}", configPath, e.getMessage());
        }
    }
}
