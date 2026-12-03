/**
 * 多机场集群模拟与地图选点面板组件（window.MultiDockPanel）
 * - 支持免 Key 开箱即用地图（高德街道 / 高德卫星 / OSM 标准底图，自动转换 GCJ-02 ↔ WGS-84）
 * - 支持 4 种地图选点交互：单次选点新增、连续点选快速布点、区域阵型批量布点、机场重选点/拖拽移位、地图指点飞行
 * - 支持单台/批量并发注册上线、快速上线、下线，实时展示所有机场状态与无人机飞行轨迹
 */
window.MultiDockPanel = {
    name: 'MultiDockPanel',
    props: {
        active: { type: Boolean, default: false },
        amapKey: { type: String, default: '' },
        amapSecurityCode: { type: String, default: '' }
    },
    emits: ['stats-change'],
    setup(props, { emit }) {
        const { ref, reactive, computed, watch, onMounted, onUnmounted, nextTick } = Vue;

        const docks = ref([]);
        const statusFilter = ref('all'); // all | online | offline | flying
        const keyword = ref('');
        const selectedDockId = ref('');
        const batchLoading = ref(false);
        const loadingDockIds = reactive({});

        // 地图实例与图层状态
        const baseLayerKey = ref(localStorage.getItem('multiDockBaseLayer') || 'amap_vec');
        const allowMarkerDrag = ref(true);
        const mapSearchQuery = ref('');
        const cursorWgs = reactive({ lat: null, lng: null });

        // 地图交互模式: '' | 'add_single' | 'add_continuous' | 'relocate' | 'fly_to' | 'batch_center'
        const pickMode = ref('');
        const relocateTargetId = ref('');
        const flyToTargetId = ref('');
        const flyToConfig = reactive({ height: 50, speed: 12 });
        const rapidPreset = reactive({ dockType: 'DOCK3', droneType: 'M4TD' });

        let mapInstance = null;
        let currentTileLayer = null;
        const dockMarkers = new Map();     // id -> L.Marker
        const droneMarkers = new Map();    // id -> L.Marker
        const droneTrails = new Map();     // id -> Array<[wgsLat, wgsLng]>
        const dronePolylines = new Map();  // id -> L.Polyline
        const tetherLines = new Map();     // id -> L.Polyline (机场到无人机的虚线连接)

        // 机场型号与飞行器映射
        const dockTypeOptions = [
            { value: 'DOCK3', label: 'Dock 3' },
            { value: 'DOCK2', label: 'Dock 2' },
            { value: 'DOCK1', label: 'Dock 1' }
        ];
        const droneOptionsMap = {
            DOCK1: [{ value: 'M30T', label: 'M30T' }, { value: 'M30', label: 'M30' }],
            DOCK2: [{ value: 'M3TD', label: 'M3TD' }, { value: 'M3D', label: 'M3D' }],
            DOCK3: [{ value: 'M4TD', label: 'M4TD' }, { value: 'M4D', label: 'M4D' }]
        };
        const rapidDroneOptions = computed(() => droneOptionsMap[rapidPreset.dockType] || []);

        function onRapidDockChange() {
            const list = droneOptionsMap[rapidPreset.dockType] || [];
            if (!list.some(o => o.value === rapidPreset.droneType)) {
                rapidPreset.droneType = list.length ? list[0].value : 'M4TD';
            }
        }

        // 集群配置弹窗
        const showClusterConfigDialog = ref(false);
        const savingClusterConfig = ref(false);
        const clusterConfig = reactive({
            mqtt_host: '127.0.0.1',
            mqtt_port: 1883,
            mqtt_username: '',
            mqtt_password: '',
            has_password: false,
            organization_id: '',
            device_binding_code: '',
            app_license: '',
            thing_version: '1.2.3'
        });

        // 新增/编辑单台机场弹窗
        const showDockDialog = ref(false);
        const savingDock = ref(false);
        const editingDockId = ref('');
        const dockForm = reactive({
            name: '',
            dockType: 'DOCK3',
            droneType: 'M4TD',
            dockSn: '',
            droneSn: '',
            latitude: 30.670815,
            longitude: 104.071523,
            height: 500.0,
            batteryPercent: 100,
            windSpeed: 3.0,
            rainfall: 0,
            online: false
        });
        const formDroneOptions = computed(() => droneOptionsMap[dockForm.dockType] || []);

        function onFormDockTypeChange() {
            const list = droneOptionsMap[dockForm.dockType] || [];
            if (!list.some(o => o.value === dockForm.droneType)) {
                dockForm.droneType = list.length ? list[0].value : 'M4TD';
            }
            if (!editingDockId.value) {
                dockForm.dockSn = '';
                dockForm.droneSn = '';
            }
        }

        // 区域批量布点弹窗
        const showBatchDialog = ref(false);
        const creatingBatch = ref(false);
        const batchForm = reactive({
            latitude: 30.670815,
            longitude: 104.071523,
            height: 500.0,
            count: 4,
            layout: 'GRID',
            spacingMeters: 600,
            dockType: 'DOCK3',
            namePrefix: '机场'
        });

        // 单机报文与诊断日志抽屉
        const showLogDrawer = ref(false);
        const logDrawerDock = ref(null);
        const logTab = ref('messages');
        const instanceMessages = ref([]);
        const instanceDiagnostics = ref([]);
        const msgDirectionFilter = ref('all');
        const msgKeyword = ref('');
        const expandedMsgIndex = ref(-1);

        // 统计指标
        const totalCount = computed(() => docks.value.length);
        const onlineCount = computed(() => docks.value.filter(d => d.online).length);
        const flyingCount = computed(() => docks.value.filter(d => !d.droneInDock).length);

        const filteredDocks = computed(() => {
            const kw = keyword.value.trim().toLowerCase();
            return docks.value.filter(d => {
                if (statusFilter.value === 'online' && !d.online) return false;
                if (statusFilter.value === 'offline' && d.online) return false;
                if (statusFilter.value === 'flying' && d.droneInDock) return false;
                if (kw) {
                    const hay = `${d.name} ${d.dockSn} ${d.droneSn} ${d.dockType} ${d.droneType}`.toLowerCase();
                    if (!hay.includes(kw)) return false;
                }
                return true;
            });
        });

        const selectedDock = computed(() => docks.value.find(d => d.id === selectedDockId.value) || null);

        const filteredInstanceMessages = computed(() => {
            const kw = msgKeyword.value.trim().toLowerCase();
            return instanceMessages.value.filter(m => {
                if (msgDirectionFilter.value !== 'all' && m.direction !== msgDirectionFilter.value) return false;
                if (kw) {
                    const s = `${m.method || ''} ${m.topic || ''} ${m.payload || ''}`.toLowerCase();
                    if (!s.includes(kw)) return false;
                }
                return true;
            }).slice().reverse();
        });

        const pickBannerText = computed(() => {
            if (pickMode.value === 'add_single') {
                return '地图选点新增：请在地图上点击目标位置放置新机场（自动获取海拔）';
            }
            if (pickMode.value === 'add_continuous') {
                return `连续布点模式（${rapidPreset.dockType} + ${rapidPreset.droneType}）：每次点击地图即创建一台机场`;
            }
            if (pickMode.value === 'relocate') {
                const target = docks.value.find(d => d.id === relocateTargetId.value);
                return `重选位置：请点击地图设置「${target ? target.name : '机场'}」的新坐标`;
            }
            if (pickMode.value === 'fly_to') {
                const target = docks.value.find(d => d.id === flyToTargetId.value);
                return `地图指点飞行：请点击地图任意目标点，「${target ? target.name : '机场'}」无人机将以 ${flyToConfig.speed}m/s 飞往该处（高度 ${flyToConfig.height}m）`;
            }
            if (pickMode.value === 'batch_center') {
                return '区域批量布点：请在地图上点击选择阵型中心点';
            }
            return '';
        });

        // ==================== API 请求封装 ====================

        async function apiJson(url, options) {
            try {
                const resp = await fetch(url, {
                    headers: { 'Content-Type': 'application/json' },
                    ...options
                });
                return await resp.json();
            } catch (e) {
                console.error('MultiDock API 请求异常:', url, e);
                return null;
            }
        }

        async function loadClusterConfig() {
            const data = await apiJson('/api/multi-docks/config');
            if (data) {
                clusterConfig.mqtt_host = data.mqtt_host || '127.0.0.1';
                clusterConfig.mqtt_port = data.mqtt_port || 1883;
                clusterConfig.mqtt_username = data.mqtt_username || '';
                clusterConfig.mqtt_password = '';
                clusterConfig.has_password = !!data.has_password;
                clusterConfig.organization_id = data.organization_id || '';
                clusterConfig.device_binding_code = data.device_binding_code || '';
                clusterConfig.app_license = data.app_license || '';
                clusterConfig.thing_version = data.thing_version || '1.2.3';
            }
        }

        async function saveClusterConfig() {
            savingClusterConfig.value = true;
            try {
                const payload = {
                    mqtt_host: clusterConfig.mqtt_host,
                    mqtt_port: clusterConfig.mqtt_port,
                    mqtt_username: clusterConfig.mqtt_username,
                    organization_id: clusterConfig.organization_id,
                    device_binding_code: clusterConfig.device_binding_code,
                    app_license: clusterConfig.app_license,
                    thing_version: clusterConfig.thing_version
                };
                if (clusterConfig.mqtt_password) {
                    payload.mqtt_password = clusterConfig.mqtt_password;
                }
                const res = await apiJson('/api/multi-docks/config', {
                    method: 'PUT',
                    body: JSON.stringify(payload)
                });
                if (res && res.success) {
                    await loadClusterConfig();
                    showClusterConfigDialog.value = false;
                    ElementPlus.ElMessage.success('集群连接配置已保存');
                } else {
                    ElementPlus.ElMessage.error((res && res.message) || '保存失败');
                }
            } finally {
                savingClusterConfig.value = false;
            }
        }

        async function syncFromMainConfig() {
            const res = await apiJson('/api/multi-docks/config/sync-from-main', { method: 'POST' });
            if (res && res.success) {
                await loadClusterConfig();
                ElementPlus.ElMessage.success('已同步单机控制台的 MQTT 与组织绑定配置');
            }
        }

        let initialFitDone = false;
        async function refreshDocks() {
            const res = await apiJson('/api/multi-docks');
            if (!res || !Array.isArray(res.docks)) return;
            docks.value = res.docks;
            emit('stats-change', {
                total: res.total || 0,
                online: res.onlineCount || 0,
                flying: res.flyingCount || 0
            });
            if (selectedDockId.value && !docks.value.some(d => d.id === selectedDockId.value)) {
                selectedDockId.value = docks.value.length ? docks.value[0].id : '';
            } else if (!selectedDockId.value && docks.value.length > 0) {
                selectedDockId.value = docks.value[0].id;
            }
            syncMarkersToMap();
            if (!initialFitDone && mapInstance && docks.value.length > 0) {
                initialFitDone = true;
                fitAllDocks();
            }
        }

        // ==================== Leaflet 地图初始化与渲染 ====================

        function initMapIfNeeded() {
            if (mapInstance || !window.L || !window.MapUtils) return;
            const container = document.getElementById('multiDockMapContainer');
            if (!container) return;

            const defaultWgs = docks.value.length > 0
                ? [docks.value[0].latitude, docks.value[0].longitude]
                : [30.670815, 104.071523];
            const centerDisp = window.MapUtils.toDisplayLatLng(defaultWgs[0], defaultWgs[1], baseLayerKey.value);

            mapInstance = L.map(container, {
                center: centerDisp,
                zoom: 13,
                zoomControl: false
            });
            L.control.zoom({ position: 'bottomright' }).addTo(mapInstance);

            currentTileLayer = window.MapUtils.createTileLayer(baseLayerKey.value);
            currentTileLayer.addTo(mapInstance);

            mapInstance.on('mousemove', (e) => {
                const [wLat, wLng] = window.MapUtils.toWgs84LatLng(e.latlng.lat, e.latlng.lng, baseLayerKey.value);
                cursorWgs.lat = wLat;
                cursorWgs.lng = wLng;
            });

            mapInstance.on('click', onMapClick);

            syncMarkersToMap();
            if (docks.value.length > 0) {
                initialFitDone = true;
                fitAllDocks();
            }
        }

        function switchBaseLayer(newKey) {
            baseLayerKey.value = newKey;
            localStorage.setItem('multiDockBaseLayer', newKey);
            if (!mapInstance) return;
            const mapCenter = mapInstance.getCenter();
            // 先用旧图层反算当前视野中心 WGS-84，再切换到新图层对应显示坐标，确保切图不跳位
            const prevKey = currentTileLayer && currentTileLayer._hmsKey ? currentTileLayer._hmsKey : newKey;
            const [wLat, wLng] = window.MapUtils.toWgs84LatLng(mapCenter.lat, mapCenter.lng, prevKey);

            if (currentTileLayer) {
                mapInstance.removeLayer(currentTileLayer);
            }
            currentTileLayer = window.MapUtils.createTileLayer(newKey);
            currentTileLayer._hmsKey = newKey;
            currentTileLayer.addTo(mapInstance);

            const nextCenter = window.MapUtils.toDisplayLatLng(wLat, wLng, newKey);
            mapInstance.setView(nextCenter, mapInstance.getZoom(), { animate: false });
            syncMarkersToMap();
        }

        function updateMapCursor() {
            const el = document.getElementById('multiDockMapContainer');
            if (!el) return;
            el.style.cursor = pickMode.value ? 'crosshair' : '';
        }

        watch(pickMode, () => {
            updateMapCursor();
            syncMarkersToMap();
        });

        watch(allowMarkerDrag, () => {
            syncMarkersToMap();
        });

        watch(() => props.active, (val) => {
            if (val) {
                nextTick(() => {
                    initMapIfNeeded();
                    if (mapInstance) {
                        mapInstance.invalidateSize();
                    }
                    refreshDocks();
                });
            }
        });

        function buildDockPopupHtml(d) {
            const statusText = d.online ? '在线' : '离线';
            const statusColor = d.online ? '#10b981' : '#64748b';
            const droneStateText = getDroneModeText(d);
            return `
                <div style="min-width:220px;font-size:12px;line-height:1.6;color:#0f172a;">
                    <div style="display:flex;justify-content:space-between;align-items:center;border-bottom:1px solid #e2e8f0;padding-bottom:4px;margin-bottom:6px;">
                        <strong style="font-size:13px;">${d.name}</strong>
                        <span style="color:${statusColor};font-weight:600;">● ${statusText}</span>
                    </div>
                    <div>机型：<span style="font-family:monospace;">${d.dockType} + ${d.droneType}</span></div>
                    <div>机场 SN：<span style="font-family:monospace;color:#475569;">${d.dockSn}</span></div>
                    <div>飞机 SN：<span style="font-family:monospace;color:#475569;">${d.droneSn}</span></div>
                    <div>坐标：<span style="font-family:monospace;">${d.latitude.toFixed(6)}, ${d.longitude.toFixed(6)}</span> (${d.height.toFixed(1)}m)</div>
                    <div>飞行器：<span>${droneStateText}</span> · 电量 <strong>${d.batteryPercent}%</strong></div>
                    ${!d.droneInDock ? `<div>飞行高度：${d.droneHeight.toFixed(1)}m · 速度 ${d.horizontalSpeed.toFixed(1)}m/s</div>` : ''}
                </div>
            `;
        }

        function syncMarkersToMap() {
            if (!mapInstance || !window.MapUtils) return;
            const activeIds = new Set(docks.value.map(d => d.id));

            // 清理已删除机场的图层
            for (const [id, marker] of dockMarkers.entries()) {
                if (!activeIds.has(id)) {
                    mapInstance.removeLayer(marker);
                    dockMarkers.delete(id);
                }
            }
            for (const [id, marker] of droneMarkers.entries()) {
                if (!activeIds.has(id)) {
                    mapInstance.removeLayer(marker);
                    droneMarkers.delete(id);
                }
            }
            for (const [id, line] of dronePolylines.entries()) {
                if (!activeIds.has(id)) {
                    mapInstance.removeLayer(line);
                    dronePolylines.delete(id);
                    droneTrails.delete(id);
                }
            }
            for (const [id, tether] of tetherLines.entries()) {
                if (!activeIds.has(id)) {
                    mapInstance.removeLayer(tether);
                    tetherLines.delete(id);
                }
            }

            const draggableNow = allowMarkerDrag.value && !pickMode.value;

            for (const d of docks.value) {
                const dispDock = window.MapUtils.toDisplayLatLng(d.latitude, d.longitude, baseLayerKey.value);
                const isSelected = d.id === selectedDockId.value;
                const isWorking = !d.droneInDock || d.coverOpen || d.dockModeCode === 4;
                const icon = window.MapUtils.createDockIcon({
                    label: d.name,
                    subLabel: d.dockType.replace('DOCK', 'D'),
                    online: d.online,
                    working: isWorking,
                    selected: isSelected
                });

                let marker = dockMarkers.get(d.id);
                if (!marker) {
                    marker = L.marker(dispDock, { icon, draggable: draggableNow, zIndexOffset: isSelected ? 600 : 100 });
                    marker.on('click', (ev) => {
                        if (pickMode.value) return; // 选点模式下交给地图容器统一响应
                        L.DomEvent.stopPropagation(ev);
                        selectedDockId.value = d.id;
                        syncMarkersToMap();
                        marker.bindPopup(buildDockPopupHtml(d)).openPopup();
                    });
                    marker.on('dragend', async (ev) => {
                        const pos = ev.target.getLatLng();
                        const [wLat, wLng] = window.MapUtils.toWgs84LatLng(pos.lat, pos.lng, baseLayerKey.value);
                        const elev = await window.MapUtils.fetchElevation(wLat, wLng);
                        const body = { latitude: wLat, longitude: wLng, height: elev !== null ? elev : d.height };
                        const res = await apiJson(`/api/multi-docks/${d.id}`, {
                            method: 'PUT',
                            body: JSON.stringify(body)
                        });
                        if (res && res.success) {
                            ElementPlus.ElMessage.success(`${d.name} 位置已更新 (${wLat.toFixed(5)}, ${wLng.toFixed(5)})`);
                            await refreshDocks();
                        }
                    });
                    marker.addTo(mapInstance);
                    dockMarkers.set(d.id, marker);
                } else {
                    marker.setLatLng(dispDock);
                    marker.setIcon(icon);
                    marker.setZIndexOffset(isSelected ? 600 : 100);
                    if (marker.dragging) {
                        if (draggableNow) marker.dragging.enable();
                        else marker.dragging.disable();
                    }
                    if (marker.isPopupOpen()) {
                        marker.setPopupContent(buildDockPopupHtml(d));
                    }
                }

                // 无人机图层与轨迹线（出舱激活飞行时显示）
                if (d.droneActivated && !d.droneInDock) {
                    const dispDrone = window.MapUtils.toDisplayLatLng(d.droneLatitude, d.droneLongitude, baseLayerKey.value);
                    const dIcon = window.MapUtils.createDroneIcon({
                        label: d.name,
                        heading: d.heading,
                        height: d.droneHeight
                    });
                    let dMarker = droneMarkers.get(d.id);
                    if (!dMarker) {
                        dMarker = L.marker(dispDrone, { icon: dIcon, zIndexOffset: 900 });
                        dMarker.on('click', () => {
                            if (!pickMode.value) selectedDockId.value = d.id;
                        });
                        dMarker.addTo(mapInstance);
                        droneMarkers.set(d.id, dMarker);
                    } else {
                        dMarker.setLatLng(dispDrone);
                        dMarker.setIcon(dIcon);
                    }

                    // 记录 WGS-84 轨迹并投影绘制
                    let trail = droneTrails.get(d.id);
                    if (!trail) {
                        trail = [[d.latitude, d.longitude]];
                        droneTrails.set(d.id, trail);
                    }
                    const lastPt = trail[trail.length - 1];
                    if (!lastPt || Math.abs(lastPt[0] - d.droneLatitude) > 1e-7 || Math.abs(lastPt[1] - d.droneLongitude) > 1e-7) {
                        trail.push([d.droneLatitude, d.droneLongitude]);
                        if (trail.length > 300) trail.shift();
                    }
                    const dispPath = trail.map(p => window.MapUtils.toDisplayLatLng(p[0], p[1], baseLayerKey.value));
                    let poly = dronePolylines.get(d.id);
                    if (!poly) {
                        poly = L.polyline(dispPath, {
                            color: '#ef4444',
                            weight: 2.5,
                            opacity: 0.85
                        }).addTo(mapInstance);
                        dronePolylines.set(d.id, poly);
                    } else {
                        poly.setLatLngs(dispPath);
                    }

                    // 机场到无人机的连线
                    let tether = tetherLines.get(d.id);
                    if (!tether) {
                        tether = L.polyline([dispDock, dispDrone], {
                            color: '#0ea5e9',
                            weight: 1.5,
                            dashArray: '5, 5',
                            opacity: 0.65
                        }).addTo(mapInstance);
                        tetherLines.set(d.id, tether);
                    } else {
                        tether.setLatLngs([dispDock, dispDrone]);
                    }
                } else {
                    // 在舱或休眠：移除飞机图标与轨迹
                    if (droneMarkers.has(d.id)) {
                        mapInstance.removeLayer(droneMarkers.get(d.id));
                        droneMarkers.delete(d.id);
                    }
                    if (dronePolylines.has(d.id)) {
                        mapInstance.removeLayer(dronePolylines.get(d.id));
                        dronePolylines.delete(d.id);
                        droneTrails.delete(d.id);
                    }
                    if (tetherLines.has(d.id)) {
                        mapInstance.removeLayer(tetherLines.get(d.id));
                        tetherLines.delete(d.id);
                    }
                }
            }
        }

        // ==================== 地图点击选点核心分发 ====================

        async function onMapClick(e) {
            if (!pickMode.value) return;
            const [wLat, wLng] = window.MapUtils.toWgs84LatLng(e.latlng.lat, e.latlng.lng, baseLayerKey.value);

            if (pickMode.value === 'add_single') {
                pickMode.value = '';
                openCreateDialogAt(wLat, wLng);
                const elev = await window.MapUtils.fetchElevation(wLat, wLng);
                if (elev !== null) dockForm.height = elev;
                return;
            }

            if (pickMode.value === 'add_continuous') {
                const elev = await window.MapUtils.fetchElevation(wLat, wLng);
                const res = await apiJson('/api/multi-docks', {
                    method: 'POST',
                    body: JSON.stringify({
                        dockType: rapidPreset.dockType,
                        droneType: rapidPreset.droneType,
                        latitude: wLat,
                        longitude: wLng,
                        height: elev !== null ? elev : 50.0
                    })
                });
                if (res && res.success && res.dock) {
                    selectedDockId.value = res.dock.id;
                    ElementPlus.ElMessage.success(`已布点 ${res.dock.name} (${res.dock.dockSn})`);
                    await refreshDocks();
                } else {
                    ElementPlus.ElMessage.error((res && res.message) || '创建机场失败');
                }
                return;
            }

            if (pickMode.value === 'relocate') {
                const targetId = relocateTargetId.value;
                pickMode.value = '';
                relocateTargetId.value = '';
                if (!targetId) return;
                const target = docks.value.find(d => d.id === targetId);
                const elev = await window.MapUtils.fetchElevation(wLat, wLng);
                const res = await apiJson(`/api/multi-docks/${targetId}`, {
                    method: 'PUT',
                    body: JSON.stringify({
                        latitude: wLat,
                        longitude: wLng,
                        height: elev !== null ? elev : (target ? target.height : 50.0)
                    })
                });
                if (res && res.success) {
                    ElementPlus.ElMessage.success(`已更新「${res.dock.name}」位置`);
                    await refreshDocks();
                } else {
                    ElementPlus.ElMessage.error((res && res.message) || '更新位置失败');
                }
                return;
            }

            if (pickMode.value === 'fly_to') {
                const targetId = flyToTargetId.value;
                pickMode.value = '';
                flyToTargetId.value = '';
                if (!targetId) return;
                const res = await apiJson(`/api/multi-docks/${targetId}/fly-to`, {
                    method: 'POST',
                    body: JSON.stringify({
                        latitude: wLat,
                        longitude: wLng,
                        height: flyToConfig.height,
                        speed: flyToConfig.speed
                    })
                });
                if (res && res.success) {
                    ElementPlus.ElMessage.success(`「${res.dock.name}」无人机开始飞向目标点`);
                    await refreshDocks();
                } else {
                    ElementPlus.ElMessage.error((res && res.message) || '指点飞行启动失败');
                }
                return;
            }

            if (pickMode.value === 'batch_center') {
                pickMode.value = '';
                batchForm.latitude = wLat;
                batchForm.longitude = wLng;
                showBatchDialog.value = true;
                const elev = await window.MapUtils.fetchElevation(wLat, wLng);
                if (elev !== null) batchForm.height = elev;
                return;
            }
        }

        function cancelPickMode() {
            pickMode.value = '';
            relocateTargetId.value = '';
            flyToTargetId.value = '';
        }

        function startSinglePickAdd() {
            pickMode.value = pickMode.value === 'add_single' ? '' : 'add_single';
        }

        function toggleContinuousAdd() {
            pickMode.value = pickMode.value === 'add_continuous' ? '' : 'add_continuous';
        }

        function startRelocateDock(dock) {
            selectedDockId.value = dock.id;
            relocateTargetId.value = dock.id;
            pickMode.value = 'relocate';
            focusDock(dock, false);
        }

        function startFlyToPick(dock) {
            selectedDockId.value = dock.id;
            flyToTargetId.value = dock.id;
            pickMode.value = 'fly_to';
            focusDock(dock, false);
        }

        function pickBatchCenterOnMap() {
            showBatchDialog.value = false;
            pickMode.value = 'batch_center';
        }

        // ==================== 地图视野与搜索 ====================

        function focusDock(dock, openPopup = true) {
            selectedDockId.value = dock.id;
            syncMarkersToMap();
            if (!mapInstance) return;
            const disp = window.MapUtils.toDisplayLatLng(dock.latitude, dock.longitude, baseLayerKey.value);
            mapInstance.setView(disp, Math.max(mapInstance.getZoom(), 15), { animate: true });
            if (openPopup) {
                const m = dockMarkers.get(dock.id);
                if (m) m.bindPopup(buildDockPopupHtml(dock)).openPopup();
            }
        }

        function fitAllDocks() {
            if (!mapInstance || docks.value.length === 0) return;
            const pts = [];
            for (const d of docks.value) {
                pts.push(window.MapUtils.toDisplayLatLng(d.latitude, d.longitude, baseLayerKey.value));
                if (d.droneActivated && !d.droneInDock) {
                    pts.push(window.MapUtils.toDisplayLatLng(d.droneLatitude, d.droneLongitude, baseLayerKey.value));
                }
            }
            if (pts.length === 1) {
                mapInstance.setView(pts[0], 15);
            } else {
                mapInstance.fitBounds(L.latLngBounds(pts), { padding: [48, 48], maxZoom: 16 });
            }
        }

        function fetchPlaceSuggestions(queryString, cb) {
            window.MapUtils.searchPlaces(queryString, props.amapKey, props.amapSecurityCode)
                .then(items => cb(items))
                .catch(() => cb([]));
        }

        function onPlaceSelect(item) {
            if (!item || !mapInstance) return;
            const disp = window.MapUtils.toDisplayLatLng(item.lat, item.lng, baseLayerKey.value);
            mapInstance.setView(disp, 15, { animate: true });
        }

        // ==================== 新增 / 编辑 / 批量布点弹窗逻辑 ====================

        function getMapCenterWgs() {
            if (!mapInstance) return [30.670815, 104.071523];
            const c = mapInstance.getCenter();
            return window.MapUtils.toWgs84LatLng(c.lat, c.lng, baseLayerKey.value);
        }

        function openCreateDialogAt(lat, lng) {
            editingDockId.value = '';
            dockForm.name = '';
            dockForm.dockType = rapidPreset.dockType || 'DOCK3';
            dockForm.droneType = rapidPreset.droneType || 'M4TD';
            dockForm.dockSn = '';
            dockForm.droneSn = '';
            dockForm.latitude = lat;
            dockForm.longitude = lng;
            dockForm.height = 50.0;
            dockForm.batteryPercent = 100;
            dockForm.windSpeed = 3.0;
            dockForm.rainfall = 0;
            dockForm.online = false;
            showDockDialog.value = true;
        }

        async function openCreateDialogFromCenter() {
            const [lat, lng] = getMapCenterWgs();
            openCreateDialogAt(lat, lng);
            const elev = await window.MapUtils.fetchElevation(lat, lng);
            if (elev !== null) dockForm.height = elev;
        }

        function openEditDockDialog(dock) {
            editingDockId.value = dock.id;
            dockForm.name = dock.name;
            dockForm.dockType = dock.dockType;
            dockForm.droneType = dock.droneType;
            dockForm.dockSn = dock.dockSn;
            dockForm.droneSn = dock.droneSn;
            dockForm.latitude = dock.latitude;
            dockForm.longitude = dock.longitude;
            dockForm.height = dock.height;
            dockForm.batteryPercent = dock.batteryPercent;
            dockForm.windSpeed = dock.windSpeed;
            dockForm.rainfall = dock.rainfall;
            dockForm.online = dock.online;
            showDockDialog.value = true;
        }

        async function queryDialogElevation() {
            const elev = await window.MapUtils.fetchElevation(dockForm.latitude, dockForm.longitude);
            if (elev !== null) {
                dockForm.height = elev;
                ElementPlus.ElMessage.success(`已获取海拔 ${elev}m`);
            } else {
                ElementPlus.ElMessage.warning('海拔查询暂无返回，请手动输入');
            }
        }

        function pickForDockDialog() {
            showDockDialog.value = false;
            if (editingDockId.value) {
                relocateTargetId.value = editingDockId.value;
                pickMode.value = 'relocate';
            } else {
                pickMode.value = 'add_single';
            }
        }

        async function submitDockForm() {
            savingDock.value = true;
            try {
                if (!editingDockId.value) {
                    const res = await apiJson('/api/multi-docks', {
                        method: 'POST',
                        body: JSON.stringify({
                            name: dockForm.name,
                            dockType: dockForm.dockType,
                            droneType: dockForm.droneType,
                            dockSn: dockForm.dockSn,
                            droneSn: dockForm.droneSn,
                            latitude: dockForm.latitude,
                            longitude: dockForm.longitude,
                            height: dockForm.height
                        })
                    });
                    if (res && res.success) {
                        showDockDialog.value = false;
                        selectedDockId.value = res.dock.id;
                        ElementPlus.ElMessage.success(`已创建 ${res.dock.name}`);
                        await refreshDocks();
                        focusDock(res.dock, false);
                    } else {
                        ElementPlus.ElMessage.error((res && res.message) || '创建失败');
                    }
                } else {
                    const payload = {
                        name: dockForm.name,
                        latitude: dockForm.latitude,
                        longitude: dockForm.longitude,
                        height: dockForm.height,
                        batteryPercent: dockForm.batteryPercent,
                        windSpeed: dockForm.windSpeed,
                        rainfall: dockForm.rainfall
                    };
                    if (!dockForm.online) {
                        payload.dockType = dockForm.dockType;
                        payload.droneType = dockForm.droneType;
                        payload.dockSn = dockForm.dockSn;
                        payload.droneSn = dockForm.droneSn;
                    }
                    const res = await apiJson(`/api/multi-docks/${editingDockId.value}`, {
                        method: 'PUT',
                        body: JSON.stringify(payload)
                    });
                    if (res && res.success) {
                        showDockDialog.value = false;
                        ElementPlus.ElMessage.success('机场配置已保存');
                        await refreshDocks();
                    } else {
                        ElementPlus.ElMessage.error((res && res.message) || '保存失败');
                    }
                }
            } finally {
                savingDock.value = false;
            }
        }

        async function openBatchDialog() {
            const [lat, lng] = getMapCenterWgs();
            batchForm.latitude = lat;
            batchForm.longitude = lng;
            showBatchDialog.value = true;
            const elev = await window.MapUtils.fetchElevation(lat, lng);
            if (elev !== null) batchForm.height = elev;
        }

        function fillBatchCenterFromMap() {
            const [lat, lng] = getMapCenterWgs();
            batchForm.latitude = lat;
            batchForm.longitude = lng;
        }

        async function submitBatchCreate() {
            creatingBatch.value = true;
            try {
                const res = await apiJson('/api/multi-docks/batch-create', {
                    method: 'POST',
                    body: JSON.stringify(batchForm)
                });
                if (res && res.success) {
                    showBatchDialog.value = false;
                    ElementPlus.ElMessage.success(`已批量生成 ${res.createdCount} 台机场`);
                    await refreshDocks();
                    nextTick(() => fitAllDocks());
                } else {
                    ElementPlus.ElMessage.error((res && res.message) || '批量生成失败');
                }
            } finally {
                creatingBatch.value = false;
            }
        }

        // ==================== 单台 / 批量控制动作 ====================

        async function goOnlineDock(dock, skipRegister = false) {
            loadingDockIds[dock.id] = true;
            try {
                const res = await apiJson(`/api/multi-docks/${dock.id}/online`, {
                    method: 'POST',
                    body: JSON.stringify({ skip_register: skipRegister })
                });
                await refreshDocks();
                if (res && res.success) {
                    ElementPlus.ElMessage.success(`${dock.name} 已上线`);
                } else {
                    ElementPlus.ElMessage.error(`${dock.name} ${(res && res.message) || '上线失败'}`);
                }
            } finally {
                loadingDockIds[dock.id] = false;
            }
        }

        async function goOfflineDock(dock) {
            loadingDockIds[dock.id] = true;
            try {
                const res = await apiJson(`/api/multi-docks/${dock.id}/offline`, { method: 'POST' });
                await refreshDocks();
                if (res && res.success) {
                    ElementPlus.ElMessage.info(`${dock.name} 已下线`);
                }
            } finally {
                loadingDockIds[dock.id] = false;
            }
        }

        async function batchOnlineAll(skipRegister = false) {
            if (docks.value.length === 0) return;
            batchLoading.value = true;
            try {
                const res = await apiJson('/api/multi-docks/batch-online', {
                    method: 'POST',
                    body: JSON.stringify({ skip_register: skipRegister })
                });
                await refreshDocks();
                if (res) {
                    if (res.failed === 0) {
                        ElementPlus.ElMessage.success(`全部 ${res.succeeded} 台机场上线成功`);
                    } else {
                        ElementPlus.ElMessage.warning(`批量上线完成：成功 ${res.succeeded} 台，失败 ${res.failed} 台（请检查集群连接配置）`);
                    }
                }
            } finally {
                batchLoading.value = false;
            }
        }

        async function batchOfflineAll() {
            if (docks.value.length === 0) return;
            batchLoading.value = true;
            try {
                await apiJson('/api/multi-docks/batch-offline', {
                    method: 'POST',
                    body: JSON.stringify({})
                });
                await refreshDocks();
                ElementPlus.ElMessage.info('全部机场已下线');
            } finally {
                batchLoading.value = false;
            }
        }

        async function takeoffDock(dock) {
            const res = await apiJson(`/api/multi-docks/${dock.id}/takeoff`, {
                method: 'POST',
                body: JSON.stringify({ height: flyToConfig.height })
            });
            if (res && res.success) {
                ElementPlus.ElMessage.success(`${dock.name} 飞行器已起飞悬停`);
                await refreshDocks();
            }
        }

        async function returnHomeDock(dock) {
            const res = await apiJson(`/api/multi-docks/${dock.id}/return-home`, { method: 'POST' });
            if (res && res.success) {
                ElementPlus.ElMessage.success(`${dock.name} 飞行器已返航归舱`);
                await refreshDocks();
            }
        }

        async function removeDock(dock) {
            try {
                await ElementPlus.ElMessageBox.confirm(
                    `确定删除「${dock.name}」（${dock.dockSn}）吗？${dock.online ? '在线设备将自动下线并断开 MQTT。' : ''}`,
                    '删除机场',
                    { confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning' }
                );
            } catch (_) {
                return;
            }
            const res = await apiJson(`/api/multi-docks/${dock.id}`, { method: 'DELETE' });
            if (res && res.success) {
                ElementPlus.ElMessage.success(`已删除 ${dock.name}`);
                await refreshDocks();
            }
        }

        async function clearAllConfirm() {
            if (docks.value.length === 0) return;
            try {
                await ElementPlus.ElMessageBox.confirm(
                    `确定清空全部 ${docks.value.length} 台模拟机场吗？所有在线连接将自动安全下线。`,
                    '清空全部机场',
                    { confirmButtonText: '确定清空', cancelButtonText: '取消', type: 'warning' }
                );
            } catch (_) {
                return;
            }
            const res = await apiJson('/api/multi-docks', { method: 'DELETE' });
            if (res && res.success) {
                ElementPlus.ElMessage.success(`已清空 ${res.removedCount} 台机场`);
                await refreshDocks();
            }
        }

        // ==================== 单机报文抽屉与辅助函数 ====================

        async function openLogsDrawer(dock) {
            logDrawerDock.value = dock;
            expandedMsgIndex.value = -1;
            showLogDrawer.value = true;
            await loadInstanceLogs();
        }

        async function loadInstanceLogs() {
            if (!showLogDrawer.value || !logDrawerDock.value) return;
            const res = await apiJson(`/api/multi-docks/${logDrawerDock.value.id}/logs`);
            if (res && res.success) {
                instanceMessages.value = res.messages || [];
                instanceDiagnostics.value = res.diagnostics || [];
            }
        }

        async function clearInstanceLogs() {
            if (!logDrawerDock.value) return;
            await apiJson(`/api/multi-docks/${logDrawerDock.value.id}/logs`, { method: 'DELETE' });
            instanceMessages.value = [];
            instanceDiagnostics.value = [];
        }

        function formatJsonPretty(raw) {
            try {
                return JSON.stringify(JSON.parse(raw), null, 2);
            } catch (_) {
                return raw;
            }
        }

        function copyText(text, label = 'SN') {
            if (!text) return;
            navigator.clipboard?.writeText(text).then(() => {
                ElementPlus.ElMessage.success(`${label} 已复制: ${text}`);
            }).catch(() => {});
        }

        function getDroneModeText(d) {
            if (!d.droneActivated && d.droneInDock) return '舱内休眠';
            if (d.droneInDock) return '在舱待命';
            const map = {
                0: '地面待机', 1: '起飞准备', 2: '准备完毕', 3: '空中悬停',
                4: '自动起飞', 5: '航线飞行', 9: '自动返航', 10: '自动降落',
                11: '强制降落', 12: '降落中', 16: '虚拟摇杆', 17: '指令飞行'
            };
            return map[d.droneModeCode] || `飞行中(${d.droneModeCode})`;
        }

        // 键盘 Esc 快捷退出选点模式 & 轮询刷新
        function onKeyDown(e) {
            if (e.key === 'Escape' && pickMode.value) {
                cancelPickMode();
            }
        }

        let pollTimer = null;
        onMounted(async () => {
            window.addEventListener('keydown', onKeyDown);
            await loadClusterConfig();
            await refreshDocks();
            if (props.active) {
                nextTick(() => initMapIfNeeded());
            }
            pollTimer = setInterval(() => {
                refreshDocks();
                if (showLogDrawer.value) {
                    loadInstanceLogs();
                }
            }, 1500);
        });

        onUnmounted(() => {
            window.removeEventListener('keydown', onKeyDown);
            if (pollTimer) clearInterval(pollTimer);
            if (mapInstance) {
                mapInstance.remove();
                mapInstance = null;
            }
        });

        return {
            docks, statusFilter, keyword, selectedDockId, selectedDock, filteredDocks,
            totalCount, onlineCount, flyingCount, batchLoading, loadingDockIds,
            baseLayerKey, allowMarkerDrag, mapSearchQuery, cursorWgs,
            pickMode, pickBannerText, rapidPreset, dockTypeOptions, rapidDroneOptions, flyToConfig,
            showClusterConfigDialog, savingClusterConfig, clusterConfig,
            showDockDialog, savingDock, editingDockId, dockForm, formDroneOptions,
            showBatchDialog, creatingBatch, batchForm,
            showLogDrawer, logDrawerDock, logTab, filteredInstanceMessages, instanceDiagnostics,
            msgDirectionFilter, msgKeyword, expandedMsgIndex,
            onRapidDockChange, onFormDockTypeChange, switchBaseLayer,
            saveClusterConfig, syncFromMainConfig,
            startSinglePickAdd, toggleContinuousAdd, startRelocateDock, startFlyToPick,
            pickBatchCenterOnMap, cancelPickMode,
            focusDock, fitAllDocks, fetchPlaceSuggestions, onPlaceSelect,
            openCreateDialogFromCenter, openEditDockDialog, queryDialogElevation, pickForDockDialog, submitDockForm,
            openBatchDialog, fillBatchCenterFromMap, submitBatchCreate,
            goOnlineDock, goOfflineDock, batchOnlineAll, batchOfflineAll,
            takeoffDock, returnHomeDock, removeDock, clearAllConfirm,
            openLogsDrawer, clearInstanceLogs, formatJsonPretty, copyText, getDroneModeText
        };
    },
    template: `
        <div class="multi-dock-workspace">
            <!-- 顶部工具条 -->
            <div class="multi-toolbar">
                <div class="multi-toolbar-group">
                    <div class="multi-stat-chip">
                        <span class="multi-stat-label">机场总数</span>
                        <span class="multi-stat-num">{{ totalCount }}</span>
                    </div>
                    <div class="multi-stat-chip online">
                        <span class="multi-stat-label">在线</span>
                        <span class="multi-stat-num">{{ onlineCount }}</span>
                    </div>
                    <div class="multi-stat-chip flying">
                        <span class="multi-stat-label">出舱飞行</span>
                        <span class="multi-stat-num">{{ flyingCount }}</span>
                    </div>
                    <div class="multi-divider"></div>
                    <span class="multi-broker-badge" @click="showClusterConfigDialog = true" title="点击修改多机场共享 MQTT 与注册参数">
                        MQTT {{ clusterConfig.mqtt_host }}:{{ clusterConfig.mqtt_port }}
                        <span v-if="clusterConfig.organization_id" style="opacity:0.75;"> · 组织 {{ clusterConfig.organization_id }}</span>
                    </span>
                    <el-button size="small" @click="showClusterConfigDialog = true">集群连接配置</el-button>
                    <el-button size="small" text type="primary" @click="syncFromMainConfig">同步单机配置</el-button>
                </div>

                <div class="multi-toolbar-group">
                    <el-button
                        size="small"
                        :type="pickMode === 'add_single' ? 'warning' : 'primary'"
                        @click="startSinglePickAdd">
                        {{ pickMode === 'add_single' ? '点击地图选点中...' : '+ 地图选点新增' }}
                    </el-button>

                    <div class="multi-rapid-box" :class="{ active: pickMode === 'add_continuous' }">
                        <el-select v-model="rapidPreset.dockType" size="small" style="width:86px;" @change="onRapidDockChange">
                            <el-option v-for="o in dockTypeOptions" :key="o.value" :label="o.label" :value="o.value"></el-option>
                        </el-select>
                        <el-select v-model="rapidPreset.droneType" size="small" style="width:82px;">
                            <el-option v-for="o in rapidDroneOptions" :key="o.value" :label="o.label" :value="o.value"></el-option>
                        </el-select>
                        <el-button
                            size="small"
                            :type="pickMode === 'add_continuous' ? 'warning' : 'default'"
                            @click="toggleContinuousAdd">
                            {{ pickMode === 'add_continuous' ? '结束连续布点' : '连续点选布点' }}
                        </el-button>
                    </div>

                    <el-button size="small" @click="openBatchDialog">区域批量布点</el-button>
                    <div class="multi-divider"></div>
                    <el-button size="small" type="success" :disabled="totalCount === 0" :loading="batchLoading" @click="batchOnlineAll(false)">全部注册上线</el-button>
                    <el-button size="small" type="success" plain :disabled="totalCount === 0" :loading="batchLoading" @click="batchOnlineAll(true)">全部快速上线</el-button>
                    <el-button size="small" type="danger" plain :disabled="onlineCount === 0" :loading="batchLoading" @click="batchOfflineAll">全部下线</el-button>
                </div>
            </div>

            <!-- 主体分栏：左侧机场列表 + 右侧全尺寸交互式选点地图 -->
            <div class="multi-body">
                <!-- 左侧列表 -->
                <div class="multi-sidebar">
                    <div class="multi-sidebar-header">
                        <div style="display:flex;justify-content:space-between;align-items:center;gap:6px;">
                            <el-radio-group v-model="statusFilter" size="small">
                                <el-radio-button value="all">全部</el-radio-button>
                                <el-radio-button value="online">在线</el-radio-button>
                                <el-radio-button value="offline">离线</el-radio-button>
                                <el-radio-button value="flying">飞行中</el-radio-button>
                            </el-radio-group>
                            <div style="display:flex;gap:4px;">
                                <el-button size="small" text type="primary" @click="openCreateDialogFromCenter">手动新增</el-button>
                                <el-button v-if="totalCount > 0" size="small" text type="danger" @click="clearAllConfirm">清空</el-button>
                            </div>
                        </div>
                        <el-input v-model="keyword" size="small" clearable placeholder="搜索机场名称 / SN / 型号"></el-input>
                    </div>

                    <div class="multi-dock-list">
                        <div v-if="filteredDocks.length === 0" class="multi-empty">
                            <div style="font-size:14px;font-weight:600;color:#334155;margin-bottom:6px;">
                                {{ totalCount === 0 ? '尚未添加模拟机场' : '无匹配的机场' }}
                            </div>
                            <div v-if="totalCount === 0" style="font-size:12px;color:#64748b;line-height:1.6;margin-bottom:12px;">
                                点击上方「<strong>+ 地图选点新增</strong>」或开启「<strong>连续点选布点</strong>」，直接在右侧地图上点击即可摆放多台机场。
                            </div>
                            <div v-if="totalCount === 0" style="display:flex;gap:8px;justify-content:center;">
                                <el-button size="small" type="primary" @click="startSinglePickAdd">在地图上选点新增</el-button>
                                <el-button size="small" @click="openBatchDialog">区域批量生成</el-button>
                            </div>
                        </div>

                        <div
                            v-for="d in filteredDocks"
                            :key="d.id"
                            class="multi-dock-card"
                            :class="{ selected: d.id === selectedDockId, online: d.online }"
                            @click="focusDock(d)">
                            <div class="multi-card-top">
                                <div style="display:flex;align-items:center;gap:6px;min-width:0;">
                                    <span class="multi-dot" :class="d.online ? (!d.droneInDock ? 'flying' : 'online') : 'offline'"></span>
                                    <span class="multi-dock-name" :title="d.name">{{ d.name }}</span>
                                    <el-tag size="small" effect="plain" type="info">{{ d.dockType }} · {{ d.droneType }}</el-tag>
                                </div>
                                <el-tag size="small" :type="d.online ? 'success' : (d.lastError ? 'danger' : 'info')">
                                    {{ d.connecting ? '连接中...' : (d.online ? '在线' : '离线') }}
                                </el-tag>
                            </div>

                            <div class="multi-card-meta">
                                <div class="multi-sn-row">
                                    <span>机场 SN: <code @click.stop="copyText(d.dockSn, '机场 SN')" title="点击复制">{{ d.dockSn }}</code></span>
                                    <span>电量: <strong>{{ d.batteryPercent }}%</strong></span>
                                </div>
                                <div class="multi-sn-row">
                                    <span>飞机 SN: <code @click.stop="copyText(d.droneSn, '飞行器 SN')" title="点击复制">{{ d.droneSn }}</code></span>
                                    <span :style="{ color: !d.droneInDock ? '#d97706' : '#64748b', fontWeight: !d.droneInDock ? 600 : 400 }">
                                        {{ getDroneModeText(d) }}<template v-if="!d.droneInDock"> {{ d.droneHeight.toFixed(0) }}m</template>
                                    </span>
                                </div>
                                <div class="multi-coord-row">
                                    <span>WGS-84: {{ d.latitude.toFixed(6) }}, {{ d.longitude.toFixed(6) }}</span>
                                    <span>海拔 {{ d.height.toFixed(1) }}m</span>
                                </div>
                                <div v-if="d.lastError" class="multi-error-tip">{{ d.lastError }}</div>
                            </div>

                            <div class="multi-card-actions" @click.stop>
                                <template v-if="!d.online">
                                    <el-button size="small" type="success" :loading="!!loadingDockIds[d.id]" @click="goOnlineDock(d, false)">注册上线</el-button>
                                    <el-button v-if="d.registered" size="small" type="success" plain :loading="!!loadingDockIds[d.id]" @click="goOnlineDock(d, true)">快速上线</el-button>
                                </template>
                                <el-button v-else size="small" type="danger" plain :loading="!!loadingDockIds[d.id]" @click="goOfflineDock(d)">下线</el-button>

                                <el-button size="small" :type="pickMode === 'relocate' && selectedDockId === d.id ? 'warning' : 'default'" @click="startRelocateDock(d)">地图选点</el-button>
                                <el-button v-if="d.droneInDock" size="small" type="primary" plain @click="takeoffDock(d)">起飞</el-button>
                                <el-button size="small" type="primary" plain @click="startFlyToPick(d)">指点飞</el-button>
                                <el-button v-if="!d.droneInDock" size="small" type="warning" plain @click="returnHomeDock(d)">返航</el-button>
                                <el-button size="small" text @click="openEditDockDialog(d)">编辑</el-button>
                                <el-button size="small" text @click="openLogsDrawer(d)">报文</el-button>
                                <el-button size="small" text type="danger" @click="removeDock(d)">删除</el-button>
                            </div>
                        </div>
                    </div>
                </div>

                <!-- 右侧大地图选点画布 -->
                <div class="multi-map-wrap">
                    <!-- 左上角地址/坐标搜索浮层 -->
                    <div class="multi-map-overlay top-left">
                        <el-autocomplete
                            v-model="mapSearchQuery"
                            :fetch-suggestions="fetchPlaceSuggestions"
                            placeholder="搜索地点名称或输入 纬度, 经度 定位"
                            size="small"
                            clearable
                            value-key="value"
                            style="width: 280px;"
                            @select="onPlaceSelect"
                        ></el-autocomplete>
                    </div>

                    <!-- 右上角底图切换与辅助开关浮层 -->
                    <div class="multi-map-overlay top-right">
                        <el-radio-group :model-value="baseLayerKey" size="small" @change="switchBaseLayer">
                            <el-radio-button value="amap_vec">高德街道</el-radio-button>
                            <el-radio-button value="amap_sat">高德卫星</el-radio-button>
                            <el-radio-button value="osm">OSM 标准</el-radio-button>
                        </el-radio-group>
                        <el-checkbox v-model="allowMarkerDrag" size="small" style="margin: 0 6px;">拖拽移位</el-checkbox>
                        <el-button size="small" @click="fitAllDocks" :disabled="totalCount === 0">视野自适应</el-button>
                    </div>

                    <!-- 选点/指点飞行激活态顶部居中提示横幅 -->
                    <div v-if="pickMode" class="multi-pick-banner">
                        <span>{{ pickBannerText }}</span>
                        <template v-if="pickMode === 'fly_to'">
                            <span style="margin-left:6px;font-size:12px;">高度(m):</span>
                            <el-input-number v-model="flyToConfig.height" size="small" :min="5" :max="500" :controls="false" style="width:58px;"></el-input-number>
                            <span style="font-size:12px;">速度(m/s):</span>
                            <el-input-number v-model="flyToConfig.speed" size="small" :min="2" :max="25" :controls="false" style="width:52px;"></el-input-number>
                        </template>
                        <el-button size="small" @click="cancelPickMode">取消 (Esc)</el-button>
                    </div>

                    <!-- 左下角实时鼠标 WGS-84 坐标读数 -->
                    <div class="multi-map-overlay bottom-left" v-if="cursorWgs.lat !== null">
                        <span>WGS-84 纬度 {{ cursorWgs.lat.toFixed(6) }} , 经度 {{ cursorWgs.lng.toFixed(6) }}</span>
                    </div>

                    <div id="multiDockMapContainer" class="multi-map-canvas"></div>
                </div>
            </div>

            <!-- 集群连接配置弹窗 -->
            <el-dialog v-model="showClusterConfigDialog" title="多机场共享连接与注册配置" width="460px">
                <el-form label-width="92px" size="small">
                    <el-form-item label="MQTT 主机">
                        <el-input v-model="clusterConfig.mqtt_host" placeholder="如 127.0.0.1"></el-input>
                    </el-form-item>
                    <el-form-item label="MQTT 端口">
                        <el-input-number v-model="clusterConfig.mqtt_port" :min="1" :max="65535" :controls="false" style="width:100%;"></el-input-number>
                    </el-form-item>
                    <el-form-item label="MQTT 账号">
                        <el-input v-model="clusterConfig.mqtt_username" placeholder="MQTT 用户名"></el-input>
                    </el-form-item>
                    <el-form-item label="MQTT 密码">
                        <el-input v-model="clusterConfig.mqtt_password" type="password" show-password :placeholder="clusterConfig.has_password ? '已保存密码（留空保持不变）' : '输入 MQTT 密码'"></el-input>
                    </el-form-item>
                    <el-form-item label="组织 ID">
                        <el-input v-model="clusterConfig.organization_id" placeholder="如 default-org"></el-input>
                    </el-form-item>
                    <el-form-item label="设备绑定码">
                        <el-input v-model="clusterConfig.device_binding_code" placeholder="平台生成的绑定码"></el-input>
                    </el-form-item>
                    <el-form-item label="DJI License">
                        <el-input v-model="clusterConfig.app_license" placeholder="留空则跳过 License 校验"></el-input>
                    </el-form-item>
                    <el-form-item label="物模型版本">
                        <el-input v-model="clusterConfig.thing_version" placeholder="1.2.3"></el-input>
                    </el-form-item>
                </el-form>
                <template #footer>
                    <el-button size="small" @click="syncFromMainConfig">从单机配置导入</el-button>
                    <el-button size="small" @click="showClusterConfigDialog = false">取消</el-button>
                    <el-button size="small" type="primary" :loading="savingClusterConfig" @click="saveClusterConfig">保存配置</el-button>
                </template>
            </el-dialog>

            <!-- 新增/编辑单台机场弹窗 -->
            <el-dialog v-model="showDockDialog" :title="editingDockId ? '编辑模拟机场' : '新增模拟机场'" width="480px">
                <el-form label-width="92px" size="small">
                    <el-form-item label="机场名称">
                        <el-input v-model="dockForm.name" placeholder="留空自动编号（如 机场-01）"></el-input>
                    </el-form-item>
                    <el-form-item label="机场型号">
                        <el-select v-model="dockForm.dockType" :disabled="dockForm.online" style="width:100%;" @change="onFormDockTypeChange">
                            <el-option v-for="o in dockTypeOptions" :key="o.value" :label="o.label" :value="o.value"></el-option>
                        </el-select>
                    </el-form-item>
                    <el-form-item label="飞行器型号">
                        <el-select v-model="dockForm.droneType" :disabled="dockForm.online" style="width:100%;">
                            <el-option v-for="o in formDroneOptions" :key="o.value" :label="o.label" :value="o.value"></el-option>
                        </el-select>
                    </el-form-item>
                    <el-form-item label="机场 SN">
                        <el-input v-model="dockForm.dockSn" :disabled="dockForm.online" clearable placeholder="留空自动生成与真机同构的唯一 SN"></el-input>
                    </el-form-item>
                    <el-form-item label="飞行器 SN">
                        <el-input v-model="dockForm.droneSn" :disabled="dockForm.online" clearable placeholder="留空自动生成与真机同构的唯一 SN"></el-input>
                    </el-form-item>
                    <el-form-item label="机场坐标">
                        <div style="display:grid;grid-template-columns:1fr 1fr auto;gap:6px;width:100%;">
                            <el-input-number v-model="dockForm.latitude" :precision="6" :step="0.0001" :controls="false" placeholder="纬度"></el-input-number>
                            <el-input-number v-model="dockForm.longitude" :precision="6" :step="0.0001" :controls="false" placeholder="经度"></el-input-number>
                            <el-button @click="pickForDockDialog">地图选点</el-button>
                        </div>
                    </el-form-item>
                    <el-form-item label="海拔高度(m)">
                        <div style="display:flex;gap:6px;width:100%;">
                            <el-input-number v-model="dockForm.height" :precision="1" :step="1" :controls="false" style="flex:1;"></el-input-number>
                            <el-button @click="queryDialogElevation">查海拔</el-button>
                        </div>
                    </el-form-item>
                    <template v-if="editingDockId">
                        <el-form-item label="飞机电量(%)">
                            <el-slider v-model="dockForm.batteryPercent" :min="0" :max="100" style="padding:0 6px;"></el-slider>
                        </el-form-item>
                        <el-form-item label="环境风速">
                            <el-input-number v-model="dockForm.windSpeed" :min="0" :max="30" :step="0.5" :precision="1" style="width:140px;"></el-input-number>
                            <span style="margin-left:6px;color:#64748b;font-size:12px;">m/s</span>
                        </el-form-item>
                    </template>
                </el-form>
                <template #footer>
                    <el-button size="small" @click="showDockDialog = false">取消</el-button>
                    <el-button size="small" type="primary" :loading="savingDock" @click="submitDockForm">
                        {{ editingDockId ? '保存修改' : '确认添加' }}
                    </el-button>
                </template>
            </el-dialog>

            <!-- 区域批量阵型布点弹窗 -->
            <el-dialog v-model="showBatchDialog" title="区域批量阵型布点" width="460px">
                <el-form label-width="92px" size="small">
                    <el-form-item label="中心坐标">
                        <div style="display:grid;grid-template-columns:1fr 1fr;gap:6px;width:100%;margin-bottom:6px;">
                            <el-input-number v-model="batchForm.latitude" :precision="6" :controls="false" placeholder="中心纬度"></el-input-number>
                            <el-input-number v-model="batchForm.longitude" :precision="6" :controls="false" placeholder="中心经度"></el-input-number>
                        </div>
                        <div style="display:flex;gap:6px;">
                            <el-button size="small" @click="pickBatchCenterOnMap">在地图上点选中心</el-button>
                            <el-button size="small" @click="fillBatchCenterFromMap">取当前视野中心</el-button>
                        </div>
                    </el-form-item>
                    <el-form-item label="基准海拔(m)">
                        <el-input-number v-model="batchForm.height" :precision="1" :controls="false" style="width:100%;"></el-input-number>
                    </el-form-item>
                    <el-form-item label="生成数量">
                        <el-input-number v-model="batchForm.count" :min="1" :max="30" style="width:140px;"></el-input-number>
                        <span style="margin-left:8px;color:#64748b;font-size:12px;">台（自动生成不冲突唯一 SN）</span>
                    </el-form-item>
                    <el-form-item label="布点阵型">
                        <el-radio-group v-model="batchForm.layout">
                            <el-radio-button value="GRID">网格矩阵</el-radio-button>
                            <el-radio-button value="RING">环形阵列</el-radio-button>
                            <el-radio-button value="LINE">线性走廊</el-radio-button>
                        </el-radio-group>
                    </el-form-item>
                    <el-form-item label="机场间距(m)">
                        <el-input-number v-model="batchForm.spacingMeters" :min="50" :max="20000" :step="100" style="width:140px;"></el-input-number>
                    </el-form-item>
                    <el-form-item label="机型搭配">
                        <el-select v-model="batchForm.dockType" style="width:100%;">
                            <el-option value="DOCK3" label="统一 Dock 3 + M4TD"></el-option>
                            <el-option value="DOCK2" label="统一 Dock 2 + M3TD"></el-option>
                            <el-option value="DOCK1" label="统一 Dock 1 + M30T"></el-option>
                            <el-option value="MIXED" label="三代机型混合轮询 (Dock3 / Dock2 / Dock1)"></el-option>
                        </el-select>
                    </el-form-item>
                    <el-form-item label="名称前缀">
                        <el-input v-model="batchForm.namePrefix" placeholder="如 东区机场"></el-input>
                    </el-form-item>
                </el-form>
                <template #footer>
                    <el-button size="small" @click="showBatchDialog = false">取消</el-button>
                    <el-button size="small" type="primary" :loading="creatingBatch" @click="submitBatchCreate">一键生成布点</el-button>
                </template>
            </el-dialog>

            <!-- 单台机场 MQTT 报文与诊断抽屉 -->
            <el-drawer
                v-model="showLogDrawer"
                :title="logDrawerDock ? (logDrawerDock.name + ' (' + logDrawerDock.dockSn + ') 通讯报文') : '机场通讯报文'"
                size="560px">
                <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px;gap:8px;">
                    <el-radio-group v-model="logTab" size="small">
                        <el-radio-button value="messages">MQTT 报文 ({{ filteredInstanceMessages.length }})</el-radio-button>
                        <el-radio-button value="diagnostics">诊断记录 ({{ instanceDiagnostics.length }})</el-radio-button>
                    </el-radio-group>
                    <el-button size="small" @click="clearInstanceLogs">清空日志</el-button>
                </div>

                <template v-if="logTab === 'messages'">
                    <div style="display:flex;gap:6px;margin-bottom:10px;">
                        <el-radio-group v-model="msgDirectionFilter" size="small">
                            <el-radio-button value="all">全部</el-radio-button>
                            <el-radio-button value="recv">收</el-radio-button>
                            <el-radio-button value="send">发</el-radio-button>
                        </el-radio-group>
                        <el-input v-model="msgKeyword" size="small" clearable placeholder="过滤 method / topic / 内容" style="flex:1;"></el-input>
                    </div>
                    <div style="max-height:calc(100vh - 170px);overflow-y:auto;border:1px solid #e2e8f0;border-radius:6px;">
                        <div v-if="filteredInstanceMessages.length === 0" style="padding:28px;text-align:center;color:#94a3b8;font-size:13px;">暂无 MQTT 报文</div>
                        <div
                            v-for="(m, idx) in filteredInstanceMessages"
                            :key="idx"
                            style="border-bottom:1px solid #f1f5f9;padding:7px 10px;font-size:12px;cursor:pointer;"
                            @click="expandedMsgIndex = (expandedMsgIndex === idx ? -1 : idx)">
                            <div style="display:flex;gap:8px;align-items:center;">
                                <span style="font-family:monospace;color:#64748b;">{{ m.time }}</span>
                                <span :style="{ color: m.direction === 'recv' ? '#10b981' : '#0ea5e9', fontWeight: 600 }">
                                    [{{ m.direction === 'recv' ? '收' : '发' }}]
                                </span>
                                <strong style="font-family:monospace;color:#0f172a;">{{ m.method || 'osd/state' }}</strong>
                                <span style="font-family:monospace;color:#64748b;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">{{ m.topic }}</span>
                            </div>
                            <pre v-if="expandedMsgIndex === idx" style="margin:6px 0 2px;padding:8px;background:#f8fafc;border:1px solid #e2e8f0;border-radius:4px;font-size:11px;overflow-x:auto;white-space:pre-wrap;word-break:break-all;">{{ formatJsonPretty(m.payload) }}</pre>
                        </div>
                    </div>
                </template>

                <template v-else>
                    <div style="max-height:calc(100vh - 130px);overflow-y:auto;border:1px solid #e2e8f0;border-radius:6px;">
                        <div v-if="instanceDiagnostics.length === 0" style="padding:28px;text-align:center;color:#94a3b8;font-size:13px;">暂无异常诊断记录</div>
                        <div v-for="(diag, idx) in instanceDiagnostics" :key="idx" style="border-bottom:1px solid #f1f5f9;padding:8px 10px;font-size:12px;">
                            <div style="display:flex;gap:8px;align-items:center;margin-bottom:3px;">
                                <span style="font-family:monospace;color:#64748b;">{{ diag.time }}</span>
                                <el-tag size="small" type="warning">{{ diag.code }}</el-tag>
                                <strong style="font-family:monospace;">{{ diag.method }}</strong>
                            </div>
                            <div style="color:#475569;">{{ diag.detail }}</div>
                        </div>
                    </div>
                </template>
            </el-drawer>
        </div>
    `
};
