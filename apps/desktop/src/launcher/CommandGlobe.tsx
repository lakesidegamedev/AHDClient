import { useEffect, useRef, useState } from "react";
import topology from "../assets/countries-110m.json";

export interface EraTheme {
  phosphor: string;
  dim: string;
  label: string;
}

export type GlobeWorldKey = "ahd" | "awd";

export interface LiveGlobeSummary {
  world: GlobeWorldKey;
  label: string;
  online: boolean;
  turn?: number | null;
  dateLabel?: string | null;
  players?: number | null;
  activeWars?: number | null;
  era?: string | null;
}

const ERA_THEMES: Record<string, EraTheme> = {
  "1953": { phosphor: "#3b82f6", dim: "59,130,246", label: "World map · 1953" },
  "1979": { phosphor: "#d97742", dim: "217,119,66", label: "World map · 1979" },
  "1991": { phosphor: "#648ca6", dim: "100,140,166", label: "World map · 1991" },
  "1999": { phosphor: "#2ea69e", dim: "46,166,158", label: "World map · 1999" },
  "2007": { phosphor: "#c99738", dim: "201,151,56", label: "World map · 2007" },
  "2019": { phosphor: "#cf4a68", dim: "207,74,104", label: "World map · 2019" },
  "2023": { phosphor: "#8166e0", dim: "129,102,224", label: "World map · 2023" },
  "2027": { phosphor: "#4f46e5", dim: "79,70,229", label: "World map · 2027" },
};

const DEFAULT_THEME: EraTheme = ERA_THEMES["2027"]!;

export function themeForEra(eraId: string): EraTheme {
  return ERA_THEMES[eraId] ?? { ...DEFAULT_THEME, label: `World map · ${eraId}` };
}

/** Paradox-style political nation colors keyed by ISO 3166-1 numeric ID (countries-110m.json). */
const PARADOX_COLORS: Record<string, string> = {
  "840": "#2f6fb3", // United States — steel blue
  "826": "#d16c98", // United Kingdom — imperial rose
  "250": "#4f8fd6", // France — azure
  "276": "#346950", // Germany — Prussian green
  "643": "#b8353b", // Russia / USSR — crimson
  "156": "#c98934", // China — imperial amber
  "392": "#cf6170", // Japan — coral rose
  "380": "#3b9461", // Italy — emerald
  "724": "#c9a03c", // Spain — gold ochre
  "076": "#499c46", // Brazil — green
  "124": "#bf5e60", // Canada — maple salmon
  "036": "#318a8e", // Australia — teal
  "356": "#cf7a32", // India — saffron
  "804": "#c4aa3f", // Ukraine — wheat gold
  "616": "#be5d6b", // Poland — rose
  "792": "#b06846", // Turkey — copper
  "410": "#517db8", // South Korea — slate blue
  "752": "#3d7294", // Sweden — Nordic blue
  "372": "#328f57", // Ireland — shamrock
  "056": "#ae963e", // Belgium — ochre
  "528": "#cc722b", // Netherlands — Dutch orange
  "484": "#528256", // Mexico — sage
  "032": "#5d9ac7", // Argentina — sky blue
  "566": "#427a52", // Nigeria — olive green
  "818": "#c49d5a", // Egypt — sandstone
  "710": "#3f8273", // South Africa — jade
  "578": "#446e99", // Norway
  "246": "#6889ad", // Finland
  "208": "#9c4b4b", // Denmark
  "620": "#487f5a", // Portugal
  "300": "#5b8ec4", // Greece
  "642": "#8f7a44", // Romania
  "348": "#557d5d", // Hungary
  "203": "#4f7fa3", // Czechia
  "100": "#5a8268", // Bulgaria
  "040": "#a85258", // Austria
  "756": "#b54949", // Switzerland
  "682": "#3e7d57", // Saudi Arabia
  "364": "#6c8c62", // Iran
  "376": "#5689c7", // Israel
  "360": "#9e5c52", // Indonesia
  "586": "#477d56", // Pakistan
  "764": "#7c65a6", // Thailand
  "704": "#b34f46", // Vietnam
  "608": "#6d7fa8", // Philippines
  "408": "#8f3238", // North Korea
  "158": "#4d86b0", // Taiwan
  "170": "#b89b3b", // Colombia
  "152": "#6b84a8", // Chile
  "604": "#9e5858", // Peru
  "862": "#8e7b3f", // Venezuela
  "012": "#467d5e", // Algeria
  "504": "#a85a4a", // Morocco
  "231": "#66824e", // Ethiopia
  "404": "#7a5248", // Kenya
  "554": "#42787d", // New Zealand
  "398": "#548a9c", // Kazakhstan
  "496": "#7d6856", // Mongolia
  "112": "#7a4a4a", // Belarus
  "860": "#567d8a", // Uzbekistan
  "760": "#8f6f52", // Syria
  "368": "#78855c", // Iraq
  "004": "#7d6a54", // Afghanistan
  "104": "#807a4f", // Myanmar
};

const COLD_WAR_BLOC_OVERRIDES: Record<string, string> = {
  "643": "#a6242a", // USSR crimson
  "112": "#a6242a",
  "804": "#a6242a",
  "398": "#a6242a",
  "860": "#a6242a",
  "616": "#9c3339", // Warsaw Pact
  "642": "#9c3339",
  "348": "#9c3339",
  "203": "#9c3339",
  "100": "#9c3339",
  "276": "#3b6e56",
  "156": "#b53c34",
};

const BACKGROUND_SWATCHES = [
  "#384556", "#404d5e", "#3a4c57", "#474d5c", "#3d4654", "#495163", "#364652",
];

function colorForCountry(id: string, coldWar: boolean): string {
  if (coldWar && COLD_WAR_BLOC_OVERRIDES[id]) return COLD_WAR_BLOC_OVERRIDES[id]!;
  if (PARADOX_COLORS[id]) return PARADOX_COLORS[id]!;
  let hash = 0;
  for (let i = 0; i < id.length; i += 1) hash = (hash * 31 + id.charCodeAt(i)) % 997;
  return BACKGROUND_SWATCHES[hash % BACKGROUND_SWATCHES.length]!;
}

/** Real major city clusters for night-side golden city-light glow. */
const CITY_LIGHTS: readonly (readonly [number, number, number])[] = [
  // [lat, lon, weight 0.4..1.0]
  [40.7, -74.0, 1.0], [38.9, -77.0, 0.85], [42.3, -71.1, 0.75], [39.9, -75.2, 0.7],
  [41.9, -87.6, 0.9], [43.7, -79.4, 0.75], [45.5, -73.6, 0.65], [33.7, -84.4, 0.75],
  [25.8, -80.2, 0.8], [29.8, -95.4, 0.8], [32.8, -96.8, 0.75], [34.0, -118.2, 0.95],
  [37.8, -122.4, 0.8], [47.6, -122.3, 0.65], [39.7, -105.0, 0.55], [33.4, -112.1, 0.65],
  [19.4, -99.1, 0.9], [20.7, -103.3, 0.55], [25.7, -100.3, 0.55], [23.1, -82.4, 0.45],
  [4.7, -74.1, 0.6], [-12.0, -77.0, 0.55], [-23.5, -46.6, 0.95], [-22.9, -43.2, 0.8],
  [-34.6, -58.4, 0.85], [-33.4, -70.7, 0.6], [-15.8, -47.9, 0.55],
  [51.5, -0.1, 1.0], [53.5, -2.2, 0.7], [53.3, -6.3, 0.55], [55.9, -3.2, 0.5],
  [48.9, 2.3, 0.95], [43.3, 5.4, 0.6], [45.8, 4.8, 0.55],
  [52.4, 4.9, 0.8], [50.8, 4.4, 0.75], [50.9, 6.9, 0.85], [52.5, 13.4, 0.85],
  [48.1, 11.6, 0.7], [53.6, 10.0, 0.65], [47.4, 8.5, 0.6], [48.2, 16.4, 0.7],
  [40.4, -3.7, 0.8], [41.4, 2.2, 0.75], [38.7, -9.1, 0.6],
  [45.5, 9.2, 0.85], [41.9, 12.5, 0.8], [40.8, 14.3, 0.65],
  [59.3, 18.1, 0.65], [59.9, 10.7, 0.5], [55.7, 12.6, 0.6], [60.2, 24.9, 0.5],
  [52.2, 21.0, 0.75], [50.1, 14.4, 0.65], [47.5, 19.0, 0.65], [44.4, 26.1, 0.65],
  [50.4, 30.5, 0.8], [49.9, 36.2, 0.6], [46.5, 30.7, 0.55],
  [55.7, 37.6, 0.95], [59.9, 30.3, 0.8], [56.8, 60.6, 0.55], [55.0, 82.9, 0.5],
  [41.0, 29.0, 0.9], [39.9, 32.9, 0.65], [37.9, 23.7, 0.65],
  [30.0, 31.2, 0.95], [31.2, 29.9, 0.7], [33.6, -7.6, 0.6], [36.8, 3.1, 0.6],
  [6.5, 3.4, 0.75], [-26.2, 28.0, 0.75], [-33.9, 18.4, 0.55], [-1.3, 36.8, 0.5],
  [24.7, 46.7, 0.75], [25.2, 55.3, 0.9], [29.4, 47.9, 0.6], [35.7, 51.4, 0.8],
  [33.3, 44.4, 0.7], [32.1, 34.8, 0.75],
  [28.6, 77.2, 1.0], [19.1, 72.9, 0.95], [12.9, 77.6, 0.85], [22.6, 88.4, 0.85],
  [13.1, 80.3, 0.75], [17.4, 78.5, 0.75], [24.9, 67.0, 0.8], [31.5, 74.3, 0.75],
  [23.8, 90.4, 0.7],
  [13.8, 100.5, 0.8], [1.3, 103.8, 0.85], [3.1, 101.7, 0.65], [-6.2, 106.8, 0.85],
  [14.6, 121.0, 0.8], [10.8, 106.7, 0.7], [21.0, 105.8, 0.65],
  [39.9, 116.4, 1.0], [31.2, 121.5, 1.0], [23.1, 113.3, 0.95], [22.3, 114.2, 0.9],
  [30.6, 104.1, 0.75], [29.6, 106.5, 0.7], [34.3, 108.9, 0.7], [36.1, 120.4, 0.75],
  [37.6, 127.0, 0.95], [35.2, 129.1, 0.7],
  [35.7, 139.7, 1.0], [34.7, 135.5, 0.9], [35.2, 136.9, 0.75], [33.6, 130.4, 0.65],
  [25.0, 121.5, 0.8],
  [-33.9, 151.2, 0.75], [-37.8, 145.0, 0.65], [-27.5, 153.0, 0.55], [-36.9, 174.8, 0.45],
];

const CAPITALS: readonly { name: string; lat: number; lon: number; major?: boolean }[] = [
  { name: "WASHINGTON", lat: 38.9, lon: -77.0, major: true },
  { name: "LONDON", lat: 51.5, lon: -0.1, major: true },
  { name: "PARIS", lat: 48.9, lon: 2.3 },
  { name: "BERLIN", lat: 52.5, lon: 13.4 },
  { name: "KYIV", lat: 50.4, lon: 30.5 },
  { name: "MOSCOW", lat: 55.7, lon: 37.6, major: true },
  { name: "BEIJING", lat: 39.9, lon: 116.4, major: true },
  { name: "TOKYO", lat: 35.7, lon: 139.7, major: true },
  { name: "BRASILIA", lat: -15.8, lon: -47.9 },
];
const CAPITALS_BY_RANK = [...CAPITALS].sort((a, b) => Number(b.major ?? false) - Number(a.major ?? false));

const DIPLOMATIC_ARCS: readonly (readonly [[number, number], [number, number]])[] = [
  [[38.9, -77.0], [51.5, -0.1]],
  [[51.5, -0.1], [52.5, 13.4]],
  [[52.5, 13.4], [50.4, 30.5]],
  [[38.9, -77.0], [35.7, 139.7]],
  [[55.7, 37.6], [39.9, 116.4]],
];

const STARS: readonly (readonly [number, number, number, number])[] = (() => {
  const list: [number, number, number, number][] = [];
  let seed = 4219;
  for (let i = 0; i < 64; i += 1) {
    seed = (seed * 1664525 + 1013904223) >>> 0;
    const x = (seed % 1000) / 1000;
    seed = (seed * 1664525 + 1013904223) >>> 0;
    const y = (seed % 1000) / 1000;
    seed = (seed * 1664525 + 1013904223) >>> 0;
    const r = 0.45 + ((seed % 100) / 100) * 1.1;
    const a = 0.14 + ((seed % 70) / 100) * 0.55;
    list.push([x, y, r, a]);
  }
  return list;
})();

const DEG = Math.PI / 180;

type TopologyArc = number[][];
type CountryGeometry = {
  id?: string | number;
  type: "Polygon" | "MultiPolygon";
  arcs: number[][] | number[][][];
};
type CountryTopology = {
  arcs: TopologyArc[];
  objects: { countries: { geometries: CountryGeometry[] } };
  transform: { scale: [number, number]; translate: [number, number] };
};

interface LandFeature {
  id: string;
  rings: readonly (readonly [number, number][])[];
}

function buildLandFeatures(source: CountryTopology): readonly LandFeature[] {
  const [sx, sy] = source.transform.scale;
  const [tx, ty] = source.transform.translate;
  const decoded = source.arcs.map((arc) => {
    let x = 0;
    let y = 0;
    return arc.map(([dx, dy]) => {
      x += dx!;
      y += dy!;
      return [x * sx + tx, y * sy + ty] as [number, number];
    });
  });
  const ring = (indices: readonly number[]) =>
    indices.flatMap((index) => {
      const arc = decoded[index >= 0 ? index : ~index] ?? [];
      return index >= 0 ? arc : [...arc].reverse();
    });
  return source.objects.countries.geometries.map((geometry) => {
    const polygons =
      geometry.type === "Polygon" ? [geometry.arcs as number[][]] : (geometry.arcs as number[][][]);
    const id = String(geometry.id ?? "").padStart(3, "0");
    return {
      id,
      rings: polygons.map((polygon) => ring(polygon[0] ?? [])),
    };
  });
}

const LAND_FEATURES = buildLandFeatures(topology as unknown as CountryTopology);

type ProjectedPoint = { x: number; y: number; z: number; nx: number; ny: number };

interface Props {
  eraId: string;
  live?: boolean;
  worldEnabled?: boolean;
  activeWorld?: GlobeWorldKey;
  onSelectWorld?: (world: GlobeWorldKey) => void;
  liveSummary?: LiveGlobeSummary | null;
}

export function globeBackingSize(cssPixels: number, devicePixelRatio: number): number {
  return Math.max(1, Math.round(cssPixels * Math.min(Math.max(devicePixelRatio, 1), 3)));
}

function toVec3(latDeg: number, lonDeg: number): [number, number, number] {
  const lat = latDeg * DEG;
  const lon = lonDeg * DEG;
  const c = Math.cos(lat);
  return [c * Math.sin(lon), Math.sin(lat), c * Math.cos(lon)];
}

export function CommandGlobe({
  eraId,
  live = false,
  worldEnabled = false,
  activeWorld = "ahd",
  onSelectWorld,
  liveSummary = null,
}: Props): JSX.Element {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const rotationRef = useRef<{ lon: number; lat: number }>({
    lon: activeWorld === "awd" ? 18 : -18,
    lat: 24,
  });
  const dragRef = useRef<{ active: boolean; x: number; y: number; lon: number; lat: number }>({
    active: false,
    x: 0,
    y: 0,
    lon: 0,
    lat: 0,
  });

  useEffect(() => {
    rotationRef.current = {
      lon: activeWorld === "awd" ? 18 : -18,
      lat: 24,
    };
  }, [activeWorld]);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;

    const era = themeForEra(eraId);
    const coldWar = activeWorld === "awd" || eraId === "1953" || eraId === "1979";
    let S = 0;
    let R = 0;
    let dpr = 1;
    let pendingResize: number | null = null;
    let pendingDragFrame: number | null = null;

    // Fixed dramatic twilight sun so Western Europe & East Coast show crisp city lights at the terminator.
    const sunLon = (-72) * DEG;
    const sunLat = 16 * DEG;
    const sunVec: [number, number, number] = [
      Math.cos(sunLat) * Math.sin(sunLon),
      Math.sin(sunLat),
      Math.cos(sunLat) * Math.cos(sunLon),
    ];

    function project(lonDeg: number, latDeg: number, cx: number, cy: number): ProjectedPoint {
      const centerLon = rotationRef.current.lon * DEG;
      const centerLat = rotationRef.current.lat * DEG;
      const lon = lonDeg * DEG - centerLon;
      const lat = latDeg * DEG;
      const cosLat = Math.cos(lat);
      const sinLat = Math.sin(lat);
      const cosLon = Math.cos(lon);
      const sinLon = Math.sin(lon);
      const sinC = Math.sin(centerLat);
      const cosC = Math.cos(centerLat);

      const nx = cosLat * sinLon;
      const ny = cosC * sinLat - sinC * cosLat * cosLon;
      const z = sinC * sinLat + cosC * cosLat * cosLon;
      return { x: cx + R * nx, y: cy - R * ny, z, nx, ny };
    }

    function sunlightAt(latDeg: number, lonDeg: number): number {
      const v = toVec3(latDeg, lonDeg);
      return v[0] * sunVec[0] + v[1] * sunVec[1] + v[2] * sunVec[2];
    }

    function drawIfNeeded(): void {
      const size = Math.max(canvas!.clientWidth, canvas!.getBoundingClientRect().width);
      const ratio = Math.min(Math.max(window.devicePixelRatio || 1, 1), 3);
      if (size === 0 || (size === S && ratio === dpr)) return;

      S = size;
      R = S * 0.44;
      dpr = ratio;
      canvas!.width = globeBackingSize(S, dpr);
      canvas!.height = canvas!.width;
      ctx!.setTransform(dpr, 0, 0, dpr, 0, 0);
      drawGlobe();
    }

    function drawGlobe(): void {
      if (S === 0) return;
      const cx = S / 2;
      const cy = S / 2;
      ctx!.clearRect(0, 0, S, S);

      // Subtle deep-space starfield around the sphere
      for (const [sx, sy, sr, sa] of STARS) {
        const px = sx * S;
        const py = sy * S;
        const dist = Math.hypot(px - cx, py - cy);
        if (dist < R * 1.04) continue;
        ctx!.globalAlpha = sa;
        ctx!.fillStyle = "#e8efff";
        ctx!.beginPath();
        ctx!.arc(px, py, sr, 0, Math.PI * 2);
        ctx!.fill();
      }
      ctx!.globalAlpha = 1;

      // Outer atmospheric Fresnel halo
      const halo = ctx!.createRadialGradient(cx, cy, R * 0.88, cx, cy, R * 1.13);
      halo.addColorStop(0, coldWar ? "rgba(125, 165, 255, 0.30)" : "rgba(99, 155, 255, 0.32)");
      halo.addColorStop(0.55, coldWar ? "rgba(220, 38, 38, 0.08)" : "rgba(79, 70, 229, 0.14)");
      halo.addColorStop(1, "rgba(0, 0, 0, 0)");
      ctx!.fillStyle = halo;
      ctx!.beginPath();
      ctx!.arc(cx, cy, R * 1.13, 0, Math.PI * 2);
      ctx!.fill();

      ctx!.save();
      ctx!.beginPath();
      ctx!.arc(cx, cy, R, 0, Math.PI * 2);
      ctx!.clip();

      // Deep realistic ocean base with bathymetric specular highlight
      const ocean = ctx!.createRadialGradient(cx - R * 0.34, cy - R * 0.28, R * 0.04, cx, cy, R * 1.08);
      ocean.addColorStop(0, "#245787");
      ocean.addColorStop(0.28, "#14375d");
      ocean.addColorStop(0.62, "#0a1f3d");
      ocean.addColorStop(1, "#040d1e");
      ctx!.fillStyle = ocean;
      ctx!.fillRect(0, 0, S, S);

      // Subtle latitude / longitude cartographic graticule
      ctx!.strokeStyle = "rgba(148, 184, 224, 0.09)";
      ctx!.lineWidth = 0.6;
      for (let lat = -60; lat <= 60; lat += 30) {
        ctx!.beginPath();
        let moved = false;
        for (let lon = -180; lon <= 180; lon += 5) {
          const p = project(lon, lat, cx, cy);
          if (p.z >= 0) {
            if (!moved) { ctx!.moveTo(p.x, p.y); moved = true; }
            else ctx!.lineTo(p.x, p.y);
          } else {
            moved = false;
          }
        }
        ctx!.stroke();
      }
      for (let lon = -180; lon < 180; lon += 30) {
        ctx!.beginPath();
        let moved = false;
        for (let lat = -85; lat <= 85; lat += 5) {
          const p = project(lon, lat, cx, cy);
          if (p.z >= 0) {
            if (!moved) { ctx!.moveTo(p.x, p.y); moved = true; }
            else ctx!.lineTo(p.x, p.y);
          } else {
            moved = false;
          }
        }
        ctx!.stroke();
      }

      const horizonPoint = (
        from: readonly [number, number],
        to: readonly [number, number],
        fromZ: number,
      ): ProjectedPoint => {
        let lo = 0;
        let hi = 1;
        for (let i = 0; i < 8; i += 1) {
          const t = (lo + hi) / 2;
          const point = project(
            from[0] + (to[0] - from[0]) * t,
            from[1] + (to[1] - from[1]) * t,
            cx,
            cy,
          );
          if ((fromZ >= 0) === (point.z >= 0)) lo = t;
          else hi = t;
        }
        const t = (lo + hi) / 2;
        return project(
          from[0] + (to[0] - from[0]) * t,
          from[1] + (to[1] - from[1]) * t,
          cx,
          cy,
        );
      };

      // Paradox-style political countries with crisp borders
      for (const feature of LAND_FEATURES) {
        const fill = colorForCountry(feature.id, coldWar);
        for (const land of feature.rings) {
          if (land.length < 2) continue;
          ctx!.beginPath();
          let previous = land[land.length - 1]!;
          let previousPoint = project(previous[0], previous[1], cx, cy);
          let started = false;
          let visibleCount = 0;
          for (const current of land) {
            const currentPoint = project(current[0], current[1], cx, cy);
            const previousVisible = previousPoint.z >= 0;
            const currentVisible = currentPoint.z >= 0;
            if (currentVisible !== previousVisible) {
              const edge = horizonPoint(previous, current, previousPoint.z);
              if (currentVisible) ctx!.moveTo(edge.x, edge.y);
              else ctx!.lineTo(edge.x, edge.y);
              started = currentVisible;
            }
            if (currentVisible) {
              visibleCount += 1;
              if (!started) ctx!.moveTo(currentPoint.x, currentPoint.y);
              else ctx!.lineTo(currentPoint.x, currentPoint.y);
              started = true;
            } else {
              started = false;
            }
            previous = current;
            previousPoint = currentPoint;
          }
          if (visibleCount === 0) continue;
          ctx!.fillStyle = fill;
          ctx!.globalAlpha = 0.88;
          ctx!.fill();
          ctx!.globalAlpha = 0.62;
          ctx!.strokeStyle = "rgba(8, 12, 22, 0.72)";
          ctx!.lineWidth = 0.75;
          ctx!.stroke();
        }
      }
      ctx!.globalAlpha = 1;

      // Solar day / night shading (soft terminator across the sphere)
      const nightGrad = ctx!.createRadialGradient(
        cx + R * 0.62,
        cy + R * 0.22,
        R * 0.12,
        cx + R * 0.28,
        cy + R * 0.1,
        R * 1.18,
      );
      nightGrad.addColorStop(0, "rgba(3, 6, 16, 0.76)");
      nightGrad.addColorStop(0.45, "rgba(4, 8, 22, 0.44)");
      nightGrad.addColorStop(0.75, "rgba(8, 16, 36, 0.12)");
      nightGrad.addColorStop(1, "rgba(255, 226, 178, 0.06)");
      ctx!.fillStyle = nightGrad;
      ctx!.fillRect(0, 0, S, S);

      // Realistic golden night-side city lights
      for (const [lat, lon, weight] of CITY_LIGHTS) {
        const p = project(lon, lat, cx, cy);
        if (p.z < 0.04) continue;
        const sun = sunlightAt(lat, lon);
        // Brightest on night/twilight side, subtle gleam even in daylight corners
        const nightFactor = Math.max(0.28, Math.min(1, 0.82 - sun * 0.95));
        const glowRadius = (2.4 + weight * 3.8) * (S / 420);
        const alpha = nightFactor * weight * Math.min(1, p.z + 0.25);

        const glow = ctx!.createRadialGradient(p.x, p.y, 0, p.x, p.y, glowRadius * 2.1);
        glow.addColorStop(0, `rgba(255, 244, 204, ${alpha})`);
        glow.addColorStop(0.32, `rgba(255, 184, 78, ${alpha * 0.65})`);
        glow.addColorStop(1, "rgba(255, 140, 40, 0)");
        ctx!.fillStyle = glow;
        ctx!.beginPath();
        ctx!.arc(p.x, p.y, glowRadius * 2.1, 0, Math.PI * 2);
        ctx!.fill();

        ctx!.fillStyle = `rgba(255, 250, 226, ${Math.min(1, alpha * 1.15)})`;
        ctx!.beginPath();
        ctx!.arc(p.x, p.y, Math.max(0.8, 1.2 * weight * (S / 420)), 0, Math.PI * 2);
        ctx!.fill();
      }

      // Great-circle diplomatic arcs between major capitals
      ctx!.strokeStyle = coldWar ? "rgba(248, 113, 113, 0.34)" : "rgba(165, 180, 252, 0.36)";
      ctx!.lineWidth = 1;
      for (const [start, end] of DIPLOMATIC_ARCS) {
        const steps = 20;
        ctx!.beginPath();
        let moved = false;
        for (let i = 0; i <= steps; i += 1) {
          const t = i / steps;
          const lat = start[0] + (end[0] - start[0]) * t;
          const lon = start[1] + (end[1] - start[1]) * t;
          const p = project(lon, lat, cx, cy);
          if (p.z >= 0) {
            const lift = 1 + Math.sin(t * Math.PI) * 0.045;
            const ax = cx + (p.x - cx) * lift;
            const ay = cy + (p.y - cy) * lift;
            if (!moved) { ctx!.moveTo(ax, ay); moved = true; }
            else ctx!.lineTo(ax, ay);
          } else {
            moved = false;
          }
        }
        ctx!.stroke();
      }

      // Pulsing-look capital pins & crisp labels
      ctx!.font = "600 9px ui-sans-serif, system-ui, sans-serif";
      const taken: { left: number; right: number; y: number }[] = [];
      // Major capitals first, so they keep their names where Europe gets crowded.
      for (const c of CAPITALS_BY_RANK) {
        const p = project(c.lon, c.lat, cx, cy);
        if (p.z < 0.22) continue;
        const alpha = Math.min(1, p.z + 0.18);
        ctx!.globalAlpha = alpha;
        ctx!.fillStyle = c.major ? "#fff7d6" : era.phosphor;
        ctx!.beginPath();
        ctx!.arc(p.x, p.y, c.major ? 2.4 : 1.8, 0, Math.PI * 2);
        ctx!.fill();
        ctx!.strokeStyle = coldWar ? "rgba(248, 113, 113, 0.65)" : "rgba(165, 180, 252, 0.7)";
        ctx!.lineWidth = 0.8;
        ctx!.beginPath();
        ctx!.arc(p.x, p.y, c.major ? 5.2 : 3.8, 0, Math.PI * 2);
        ctx!.stroke();
        ctx!.fillStyle = "rgba(240, 244, 255, 0.9)";
        const width = ctx!.measureText(c.name).width;
        const free = [p.x + 7, p.x - 7 - width].find((left) =>
          taken.every((box) => Math.abs(box.y - p.y) >= 10 || left > box.right + 4 || left + width < box.left - 4),
        );
        if (free === undefined) continue;
        taken.push({ left: free, right: free + width, y: p.y });
        ctx!.fillText(c.name, free, p.y + 3);
      }
      ctx!.globalAlpha = 1;

      // Inner atmospheric limb scattering (crisp realistic blue horizon edge)
      const limb = ctx!.createRadialGradient(cx, cy, R * 0.72, cx, cy, R);
      limb.addColorStop(0, "rgba(0, 0, 0, 0)");
      limb.addColorStop(0.75, "rgba(38, 96, 178, 0.14)");
      limb.addColorStop(0.95, "rgba(116, 184, 255, 0.42)");
      limb.addColorStop(1, "rgba(186, 224, 255, 0.68)");
      ctx!.fillStyle = limb;
      ctx!.fillRect(0, 0, S, S);

      // Crisp horizon edge
      ctx!.strokeStyle = coldWar ? "rgba(220, 120, 130, 0.55)" : `rgba(${era.dim}, 0.6)`;
      ctx!.lineWidth = 1.25;
      ctx!.beginPath();
      ctx!.arc(cx, cy, R, 0, Math.PI * 2);
      ctx!.stroke();
      ctx!.restore();
    }

    drawIfNeeded();

    const scheduleResize = () => {
      if (pendingResize !== null) return;
      pendingResize = requestAnimationFrame(() => {
        pendingResize = null;
        drawIfNeeded();
      });
    };

    const scheduleDragDraw = () => {
      if (pendingDragFrame !== null) return;
      pendingDragFrame = requestAnimationFrame(() => {
        pendingDragFrame = null;
        drawGlobe();
      });
    };

    const onPointerDown = (event: PointerEvent) => {
      dragRef.current = {
        active: true,
        x: event.clientX,
        y: event.clientY,
        lon: rotationRef.current.lon,
        lat: rotationRef.current.lat,
      };
      canvas.setPointerCapture?.(event.pointerId);
    };

    const onPointerMove = (event: PointerEvent) => {
      if (!dragRef.current.active) return;
      const dx = event.clientX - dragRef.current.x;
      const dy = event.clientY - dragRef.current.y;
      rotationRef.current = {
        lon: dragRef.current.lon - dx * 0.35,
        lat: Math.max(-55, Math.min(62, dragRef.current.lat + dy * 0.25)),
      };
      scheduleDragDraw();
    };

    const onPointerUp = (event: PointerEvent) => {
      dragRef.current.active = false;
      canvas.releasePointerCapture?.(event.pointerId);
    };

    const resizeObserver = typeof ResizeObserver === "undefined" ? null : new ResizeObserver(scheduleResize);
    resizeObserver?.observe(canvas);
    window.addEventListener("resize", scheduleResize);
    canvas.addEventListener("pointerdown", onPointerDown);
    window.addEventListener("pointermove", onPointerMove);
    window.addEventListener("pointerup", onPointerUp);
    window.addEventListener("pointercancel", onPointerUp);

    return () => {
      if (pendingResize !== null) cancelAnimationFrame(pendingResize);
      if (pendingDragFrame !== null) cancelAnimationFrame(pendingDragFrame);
      resizeObserver?.disconnect();
      window.removeEventListener("resize", scheduleResize);
      canvas.removeEventListener("pointerdown", onPointerDown);
      window.removeEventListener("pointermove", onPointerMove);
      window.removeEventListener("pointerup", onPointerUp);
      window.removeEventListener("pointercancel", onPointerUp);
    };
  }, [eraId, activeWorld]);

  const theme = themeForEra(eraId);
  const showingAwd = activeWorld === "awd";

  return (
    <div className="launcher-globe-wrap">
      <canvas ref={canvasRef} className="launcher-globe-canvas" aria-hidden="true" />
      <div className="launcher-globe-hud">
        {worldEnabled && onSelectWorld && (
          <div className="launcher-globe-switch" role="tablist" aria-label="Live world map">
            <button
              type="button"
              role="tab"
              aria-selected={!showingAwd}
              className={!showingAwd ? "active" : ""}
              onClick={() => onSelectWorld("ahd")}
            >
              A House Divided
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={showingAwd}
              className={showingAwd ? "active" : ""}
              onClick={() => onSelectWorld("awd")}
            >
              World Divided
            </button>
          </div>
        )}
        <div className="launcher-globe-chip">
          <span
            className={live || liveSummary?.online ? "launcher-globe-dot live" : "launcher-globe-dot"}
            style={live || liveSummary?.online ? undefined : { background: theme.phosphor }}
            aria-hidden="true"
          />
          <span>
            {liveSummary
              ? `${liveSummary.label}${liveSummary.turn != null ? ` · Turn ${liveSummary.turn}` : ""}${liveSummary.dateLabel ? ` · ${liveSummary.dateLabel}` : ""}`
              : live
                ? showingAwd
                  ? "World Divided · Live"
                  : "A House Divided · Live"
                : theme.label}
          </span>
        </div>
      </div>
    </div>
  );
}
