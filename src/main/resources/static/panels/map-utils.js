/**
 * 地图公共工具模块（window.MapUtils）
 * - 开箱即用 Leaflet 底图工厂（高德电子地图 / 高德卫星混合 / OpenStreetMap）
 * - WGS-84 ↔ GCJ-02 双向高精度坐标转换（保证高德底图显示无偏移，后端与 DJI OSD 始终存储标准 WGS-84）
 * - 免 Key 地址/坐标混合搜索（内置 Nominatim + 兼容已配置的高德 Key 搜索）
 * - Open-Meteo 免费海拔高程查询（带超时保护）
 * - 机场 / 飞行器 / 目标点定制 SVG 图标生成
 */
(function () {
    const PI = Math.PI;
    const AXIS = 6378245.0;
    const EE = 0.00669342162296594323;

    function outOfChina(lat, lng) {
        return lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    function transformLat(x, y) {
        let ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * PI) + 40.0 * Math.sin(y / 3.0 * PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * PI) + 320 * Math.sin(y * PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    function transformLng(x, y) {
        let ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * PI) + 40.0 * Math.sin(x / 3.0 * PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * PI) + 300.0 * Math.sin(x / 30.0 * PI)) * 2.0 / 3.0;
        return ret;
    }

    function delta(lat, lng) {
        let dLat = transformLat(lng - 105.0, lat - 35.0);
        let dLng = transformLng(lng - 105.0, lat - 35.0);
        const radLat = lat / 180.0 * PI;
        let magic = Math.sin(radLat);
        magic = 1 - EE * magic * magic;
        const sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((AXIS * (1 - EE)) / (magic * sqrtMagic) * PI);
        dLng = (dLng * 180.0) / (AXIS / sqrtMagic * Math.cos(radLat) * PI);
        return [dLat, dLng];
    }

    /** WGS-84 -> GCJ-02 */
    function wgs84ToGcj02(lat, lng) {
        if (outOfChina(lat, lng)) return [lat, lng];
        const [dLat, dLng] = delta(lat, lng);
        return [lat + dLat, lng + dLng];
    }

    /** GCJ-02 -> WGS-84（两步迭代反解，精度优于 0.01m） */
    function gcj02ToWgs84(gcjLat, gcjLng) {
        if (outOfChina(gcjLat, gcjLng)) return [gcjLat, gcjLng];
        let [dLat, dLng] = delta(gcjLat, gcjLng);
        let wgsLat = gcjLat - dLat;
        let wgsLng = gcjLng - dLng;
        const [gLat, gLng] = wgs84ToGcj02(wgsLat, wgsLng);
        wgsLat += (gcjLat - gLat);
        wgsLng += (gcjLng - gLng);
        return [wgsLat, wgsLng];
    }

    /** 判断底图是否使用 GCJ-02 坐标系 */
    function isGcjLayer(layerKey) {
        return layerKey === 'amap_vec' || layerKey === 'amap_sat';
    }

    /** 将业务标准 WGS-84 坐标转为当前底图显示坐标 [lat, lng] */
    function toDisplayLatLng(wgsLat, wgsLng, layerKey) {
        return isGcjLayer(layerKey) ? wgs84ToGcj02(wgsLat, wgsLng) : [wgsLat, wgsLng];
    }

    /** 将地图点击/拖拽拾取的显示坐标还原为标准 WGS-84 [lat, lng] */
    function toWgs84LatLng(displayLat, displayLng, layerKey) {
        const [lat, lng] = isGcjLayer(layerKey)
            ? gcj02ToWgs84(displayLat, displayLng)
            : [displayLat, displayLng];
        return [
            Math.round(lat * 1000000) / 1000000,
            Math.round(lng * 1000000) / 1000000
        ];
    }

    /** 创建三套免 Key 瓦片图层实例 */
    function createTileLayer(layerKey) {
        if (layerKey === 'amap_sat') {
            const sat = L.tileLayer('https://webst0{s}.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}', {
                subdomains: ['1', '2', '3', '4'],
                maxZoom: 18,
                attribution: '&copy; 高德卫星影像'
            });
            const road = L.tileLayer('https://webst0{s}.is.autonavi.com/appmaptile?style=8&x={x}&y={y}&z={z}', {
                subdomains: ['1', '2', '3', '4'],
                maxZoom: 18
            });
            return L.layerGroup([sat, road]);
        }
        if (layerKey === 'osm') {
            return L.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png', {
                subdomains: ['a', 'b', 'c'],
                maxZoom: 19,
                attribution: '&copy; OpenStreetMap'
            });
        }
        // 默认高德电子地图（amap_vec）
        return L.tileLayer('https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}', {
            subdomains: ['1', '2', '3', '4'],
            maxZoom: 18,
            attribution: '&copy; 高德地图'
        });
    }

    function escapeHtml(str) {
        return String(str || '')
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;');
    }

    /** 构造机场定制 SVG Marker Icon */
    function createDockIcon(opts = {}) {
        const {
            label = '机场',
            subLabel = '',
            online = false,
            working = false,
            selected = false
        } = opts;
        const bg = working ? '#f59e0b' : (online ? '#10b981' : '#64748b');
        const ring = selected
            ? 'box-shadow: 0 0 0 4px rgba(14,165,233,0.42), 0 4px 10px rgba(15,23,42,0.28); transform: scale(1.08);'
            : 'box-shadow: 0 2px 8px rgba(15,23,42,0.26);';
        const badgeBorder = selected ? '#0ea5e9' : '#cbd5e1';
        const text = escapeHtml(label);
        const sub = subLabel ? `<span style="color:#64748b;margin-left:3px;font-weight:400;">${escapeHtml(subLabel)}</span>` : '';

        const html = `
            <div style="display:flex;flex-direction:column;align-items:center;transform:translate(-50%,-100%);pointer-events:auto;">
                <div style="background:rgba(255,255,255,0.96);border:1px solid ${badgeBorder};border-radius:4px;padding:1px 6px;font-size:11px;font-weight:600;color:#0f172a;white-space:nowrap;margin-bottom:3px;box-shadow:0 1px 4px rgba(15,23,42,0.14);line-height:1.4;">
                    <span style="display:inline-block;width:6px;height:6px;border-radius:50%;background:${bg};margin-right:4px;vertical-align:middle;"></span>${text}${sub}
                </div>
                <div style="width:28px;height:28px;border-radius:7px;background:${bg};border:2px solid #ffffff;display:flex;align-items:center;justify-content:center;transition:all 0.15s;${ring}">
                    <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="#ffffff" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                        <rect x="3" y="11" width="18" height="9" rx="2"></rect>
                        <path d="M5 11L9 6h6l4 5"></path>
                        <line x1="9" y1="15.5" x2="15" y2="15.5"></line>
                    </svg>
                </div>
                <div style="width:0;height:0;border-left:5px solid transparent;border-right:5px solid transparent;border-top:6px solid ${bg};margin-top:-1px;"></div>
            </div>`;
        return L.divIcon({
            className: 'hms-custom-div-icon',
            html,
            iconSize: [0, 0],
            iconAnchor: [0, 0],
            popupAnchor: [0, -44]
        });
    }

    /** 构造无人机方向箭头 SVG Icon */
    function createDroneIcon(opts = {}) {
        const { label = '', heading = 0, height = 0 } = opts;
        const rot = Number.isFinite(heading) ? heading : 0;
        const tag = label
            ? `<div style="background:rgba(15,23,42,0.85);color:#f8fafc;border-radius:3px;padding:1px 5px;font-size:10px;white-space:nowrap;margin-bottom:2px;font-family:monospace;">${escapeHtml(label)} · ${Number(height || 0).toFixed(0)}m</div>`
            : '';
        const html = `
            <div style="display:flex;flex-direction:column;align-items:center;transform:translate(-50%,-50%);pointer-events:auto;">
                ${tag}
                <div style="width:28px;height:28px;border-radius:50%;background:rgba(14,165,233,0.20);border:1.5px solid #0ea5e9;display:flex;align-items:center;justify-content:center;box-shadow:0 2px 8px rgba(14,165,233,0.35);">
                    <svg width="18" height="18" viewBox="0 0 24 24" style="transform:rotate(${rot}deg);transition:transform 0.25s linear;">
                        <path d="M12 2L19 20L12 16L5 20L12 2Z" fill="#0284c7" stroke="#ffffff" stroke-width="1.6" stroke-linejoin="round"/>
                    </svg>
                </div>
            </div>`;
        return L.divIcon({
            className: 'hms-custom-div-icon',
            html,
            iconSize: [0, 0],
            iconAnchor: [0, 0]
        });
    }

    /** 解析用户输入是否直接是经纬度坐标对 */
    function parseCoordinateQuery(q) {
        const m = String(q || '').trim().match(/^(-?\d+(?:\.\d+)?)\s*[,，\s]\s*(-?\d+(?:\.\d+)?)$/);
        if (!m) return null;
        const a = parseFloat(m[1]);
        const b = parseFloat(m[2]);
        if (!Number.isFinite(a) || !Number.isFinite(b)) return null;
        const results = [];
        if (Math.abs(a) <= 90 && Math.abs(b) <= 180) {
            results.push({ value: `坐标定位 (纬度 ${a}, 经度 ${b})`, lat: a, lng: b });
        }
        if (Math.abs(b) <= 90 && Math.abs(a) <= 180 && Math.abs(a) > 90) {
            results.push({ value: `坐标定位 (纬度 ${b}, 经度 ${a})`, lat: b, lng: a });
        } else if (Math.abs(b) <= 90 && Math.abs(a) <= 180 && a !== b) {
            results.push({ value: `坐标定位 (经度 ${a}, 纬度 ${b})`, lat: b, lng: a });
        }
        return results.length ? results : null;
    }

    /** 动态确保高德 AutoComplete 插件（仅当用户配置了 amapKey 时可选增强） */
    let amapAutoInstance = null;
    let amapLoadedKey = '';
    function ensureAmapAutoComplete(amapKey, securityCode) {
        return new Promise((resolve) => {
            if (!amapKey) return resolve(null);
            if (amapAutoInstance && amapLoadedKey === amapKey) return resolve(amapAutoInstance);
            if (securityCode) {
                window._AMapSecurityConfig = { securityJsCode: securityCode };
            }
            if (window.AMap && window.AMap.AutoComplete) {
                amapAutoInstance = new AMap.AutoComplete({ city: '全国' });
                amapLoadedKey = amapKey;
                return resolve(amapAutoInstance);
            }
            const script = document.createElement('script');
            script.src = `https://webapi.amap.com/maps?v=2.0&key=${encodeURIComponent(amapKey)}&plugin=AMap.AutoComplete`;
            script.onload = () => {
                try {
                    amapAutoInstance = new AMap.AutoComplete({ city: '全国' });
                    amapLoadedKey = amapKey;
                    resolve(amapAutoInstance);
                } catch (e) {
                    resolve(null);
                }
            };
            script.onerror = () => resolve(null);
            document.head.appendChild(script);
        });
    }

    /**
     * 地址/坐标搜索建议（返回标准 WGS-84 { value, lat, lng } 列表）
     */
    async function searchPlaces(queryString, amapKey, amapSecurityCode) {
        const q = String(queryString || '').trim();
        if (!q) return [];

        const coordMatches = parseCoordinateQuery(q);
        if (coordMatches) return coordMatches;

        // 若用户配置了高德 Key，优先走高德 POI 提示并转换回 WGS-84
        if (amapKey && amapKey.trim()) {
            const auto = await ensureAmapAutoComplete(amapKey.trim(), (amapSecurityCode || '').trim());
            if (auto) {
                const amapTips = await new Promise((resolve) => {
                    auto.search(q, (status, result) => {
                        if (status === 'complete' && result && Array.isArray(result.tips)) {
                            const items = result.tips
                                .filter(t => t.location && Number.isFinite(t.location.lat) && Number.isFinite(t.location.lng))
                                .slice(0, 8)
                                .map(t => {
                                    const [wgsLat, wgsLng] = gcj02ToWgs84(t.location.lat, t.location.lng);
                                    const dist = t.district ? ` (${t.district})` : '';
                                    return { value: `${t.name}${dist}`, lat: wgsLat, lng: wgsLng };
                                });
                            resolve(items);
                        } else {
                            resolve([]);
                        }
                    });
                });
                if (amapTips.length > 0) return amapTips;
            }
        }

        // 免 Key 兜底：OpenStreetMap Nominatim 全球/国内地名检索（直接返回 WGS-84）
        try {
            const ctrl = new AbortController();
            const timer = setTimeout(() => ctrl.abort(), 4500);
            const resp = await fetch(
                `https://nominatim.openstreetmap.org/search?format=json&limit=6&accept-language=zh-CN&q=${encodeURIComponent(q)}`,
                { signal: ctrl.signal }
            );
            clearTimeout(timer);
            if (!resp.ok) return [];
            const list = await resp.json();
            if (!Array.isArray(list)) return [];
            return list
                .filter(item => item.lat && item.lon)
                .map(item => ({
                    value: item.display_name,
                    lat: parseFloat(item.lat),
                    lng: parseFloat(item.lon)
                }));
        } catch (e) {
            return [];
        }
    }

    /** 查询 WGS-84 坐标点地形海拔（米），失败时返回 null */
    async function fetchElevation(wgsLat, wgsLng) {
        try {
            const ctrl = new AbortController();
            const timer = setTimeout(() => ctrl.abort(), 4000);
            const resp = await fetch(
                `https://api.open-meteo.com/v1/elevation?latitude=${wgsLat}&longitude=${wgsLng}`,
                { signal: ctrl.signal }
            );
            clearTimeout(timer);
            if (!resp.ok) return null;
            const data = await resp.json();
            const elev = Array.isArray(data.elevation) ? data.elevation[0] : data.elevation;
            if (elev !== undefined && elev !== null && Number.isFinite(Number(elev))) {
                return Math.round(Number(elev) * 10) / 10;
            }
            return null;
        } catch (e) {
            return null;
        }
    }

    window.MapUtils = {
        wgs84ToGcj02,
        gcj02ToWgs84,
        isGcjLayer,
        toDisplayLatLng,
        toWgs84LatLng,
        createTileLayer,
        createDockIcon,
        createDroneIcon,
        searchPlaces,
        fetchElevation
    };
})();
