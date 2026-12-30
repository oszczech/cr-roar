package com.crroar.bridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * New-scan settings for the mirror viewer, built from what Creality Scan sends live:
 * SupportedScanConfig (what this PC and scanner allow), AppliedScanParams (the last applied settings),
 * and scan.paramsSync (Creality Scan 4.3.5+ live UI visibility, option lists, voxel range, and current values).
 * Produces the scan.setParams payload.
 *
 * SupportedScanConfig:
 * {"infrared": {"face": {"fuse_modes": {"geo": {"accuracy": [fast, high], "fov": [normal, wide], "support": b}, ...},
 *               "support": b}, ..., "texture": [with, without], "scan_type": [...], "support": b},
 *  "blue_light": {"fuse_modes": [...], "light_type": [...], "scan_type": [...], "texture": [...],
 *                 "voxel_size": {"default": "0.15", "min": "0.10", "max": "2.00"}, "remove_plane": b, "support": b},
 *  "pid": 3089}
 * Values on the wire are the Orbbec enums (models/mirror-protocol.json "scan_params"): projection 0 infrared /
 * 1 blue laser; scan mode 0 face, 1 small, 2 medium, 3 big, 4 human; fuse 0 geometry, 1 texture (RGBD),
 * 2 marker, 3 markerless; accuracy 0 fast, 1 high; FOV 0 normal, 1 wide; texture 0 with, 1 without;
 * voxel size float mm; light type 0 parallel, 1 cross, 2 single; scan type 0 point cloud fused, 1 laser detailed,
 * 2 marker framework; plane remove bool (key 101).
 */
final class ScanSetup {
    static final int K_TEXTURE = 1, K_PROJECTION = 3, K_MODE = 4, K_ACCURACY = 5, K_FUSE = 6, K_FOV = 7,
            K_VOXEL_SIZE = 8, K_LIGHT_TYPE = 9, K_SCAN_TYPE = 10, K_MATERIAL = 12, K_PLANE_REMOVE = 101;
    static final int PROJ_INFRARED = 0, PROJ_BLUE_LASER = 1;
    static final int FUSE_MARKER = 2;
    static final int UI_EDITABLE = 1, UI_LOCKED = 2, UI_HIDDEN = 3;
    static final String[] PROJECTIONS = {"infrared", "blue_light"};
    static final String[] MODES = {"face", "obj_small", "obj_medium", "obj_big", "human"};
    static final String[] FUSES = {"geo", "rgbd", "marker", "markerless"};

    private final JSONObject cfg;
    private final JSONObject latestSync;
    private final Map<Integer, JSONObject> syncByProj;
    private final boolean appliedHasPlaneRemove;
    private final boolean preview;
    int projection, mode, fuse, accuracy, fov, texture, lightType, scanType, material;
    double voxelSize;
    boolean planeRemove;

    /** supported: SupportedScanConfig (object or its JSON string); applied: AppliedScanParams, may be null. */
    ScanSetup(Object supported, JSONObject applied) throws Exception {
        this(supported, applied, null, null);
    }

    /**
     * Full constructor including Creality Scan 4.3.5+ live {@code scan.paramsSync} state.
     *
     * @param supported        SupportedScanConfig (JSONObject or JSON string)
     * @param applied          AppliedScanParams (may be null)
     * @param paramsSync       latest scan.paramsSync DicDatas (may be null)
     * @param paramsSyncByProj cached editable (UIState=1) scan.paramsSync DicDatas keyed by projection (may be null)
     */
    ScanSetup(Object supported, JSONObject applied, JSONObject paramsSync,
              Map<Integer, JSONObject> paramsSyncByProj) throws Exception {
        this(supported, applied, paramsSync, paramsSyncByProj, false);
    }

    /**
     * preview: a scan exists and its settings are being changed. Creality Scan locks its own scan mode buttons then,
     * so that lock doesn't mean the scanner has only one mode: both stay on offer.
     */
    ScanSetup(Object supported, JSONObject applied, JSONObject paramsSync,
              Map<Integer, JSONObject> paramsSyncByProj, boolean preview) throws Exception {
        this.preview = preview;
        cfg = supported instanceof JSONObject ? (JSONObject) supported : new JSONObject(String.valueOf(supported));
        latestSync = paramsSync;
        syncByProj = new HashMap<>();
        if (paramsSyncByProj != null) syncByProj.putAll(paramsSyncByProj);
        if (paramsSync != null) {
            JSONObject pr = paramsSync.optJSONObject("Projection");
            if (pr != null && isCacheableModeSync(paramsSync)) {
                syncByProj.put(pr.optInt("Value", PROJ_INFRARED), paramsSync);
            }
        }
        JSONObject a = applied != null ? applied : new JSONObject();
        appliedHasPlaneRemove = a.has(String.valueOf(K_PLANE_REMOVE));
        projection = a.optInt(String.valueOf(K_PROJECTION), PROJ_INFRARED);
        mode = a.optInt(String.valueOf(K_MODE), 1);
        fuse = a.optInt(String.valueOf(K_FUSE), 0);
        accuracy = a.optInt(String.valueOf(K_ACCURACY), 1);
        fov = a.optInt(String.valueOf(K_FOV), 0);
        texture = a.optInt(String.valueOf(K_TEXTURE), 0);
        lightType = a.optInt(String.valueOf(K_LIGHT_TYPE), 0);
        scanType = a.optInt(String.valueOf(K_SCAN_TYPE), 0);
        material = a.optInt(String.valueOf(K_MATERIAL), 0);
        voxelSize = a.optDouble(String.valueOf(K_VOXEL_SIZE), 0.0);
        planeRemove = a.optBoolean(String.valueOf(K_PLANE_REMOVE), false);
        // Live scan.paramsSync reflects the PC's actual current setup (even before AppliedScanParams arrives).
        if (latestSync != null) {
            JSONObject pr = latestSync.optJSONObject("Projection");
            if (pr != null && pr.has("Value")) projection = pr.optInt("Value", projection);
            applySyncValues(latestSync);
        }
        fix();
    }

    private void applySyncValues(JSONObject dd) {
        if (dd == null) return;
        mode = syncInt(dd, "ScanMode", mode);
        fuse = syncInt(dd, "FuseMode", fuse);
        accuracy = syncInt(dd, "Accuracy", accuracy);
        fov = syncInt(dd, "ScanFov", fov);
        texture = syncInt(dd, "PostTexture", texture);
        lightType = syncInt(dd, "LightType", lightType);
        scanType = syncInt(dd, "ScanType", scanType);
        material = syncInt(dd, "ObjectMaterial", material);
        JSONObject vs = dd.optJSONObject("VoxelSize");
        if (vs != null && vs.optInt("UIState", 0) != UI_HIDDEN) {
            double v = vs.optDouble("Value", 0.0);
            if (Double.isFinite(v) && v > 0.0) voxelSize = v;
        }
        JSONObject pr = dd.optJSONObject("PlaneRemove");
        if (pr != null && pr.optInt("UIState", 0) != UI_HIDDEN && pr.has("Value")) {
            planeRemove = pr.optBoolean("Value", planeRemove);
        }
    }

    private static int syncInt(JSONObject dd, String key, int fallback) {
        JSONObject o = dd.optJSONObject(key);
        if (o == null || o.optInt("UIState", 0) == UI_HIDDEN || !o.has("Value")) return fallback;
        return o.optInt("Value", fallback);
    }

    private static List<Integer> intersectOrBase(List<Integer> opts, List<Integer> base) {
        if (opts.isEmpty()) return base;
        if (base.isEmpty()) return opts;
        List<Integer> filtered = new ArrayList<>();
        for (int v : opts) if (base.contains(v)) filtered.add(v);
        return filtered.isEmpty() ? base : filtered;
    }

    /** Switch projection (e.g. Blue Laser <-> Infrared), restoring cached live values for that mode if known. */
    void setProjection(int newProjection) {
        if (projection == newProjection) return;
        projection = newProjection;
        JSONObject cached = syncFor(newProjection);
        if (cached != null) applySyncValues(cached);
        fix();
    }

    /** True if a scan.paramsSync DicDatas payload contains at least one editable parameter (UIState == 1). */
    static boolean hasEditableParam(JSONObject dd) {
        if (dd == null) return false;
        for (java.util.Iterator<String> it = dd.keys(); it.hasNext(); ) {
            JSONObject item = dd.optJSONObject(it.next());
            if (item != null && item.optInt("UIState", 0) == UI_EDITABLE) return true;
        }
        return false;
    }

    /**
     * True if {@code dd} has editable scan-mode structure (Projection, ScanMode, FuseMode, LightType, ScanType, or
     * VoxelSize) rather than a preview-only sync where Creality Scan locks those controls and leaves only PlaneRemove editable.
     */
    static boolean isCacheableModeSync(JSONObject dd) {
        if (dd == null) return false;
        for (String k : new String[]{"Projection", "ScanMode", "FuseMode", "LightType", "ScanType", "VoxelSize"}) {
            JSONObject item = dd.optJSONObject(k);
            if (item != null && item.optInt("UIState", 0) == UI_EDITABLE) return true;
        }
        return false;
    }

    private JSONObject syncFor(int p) {
        JSONObject cached = syncByProj.get(p);
        if (cached != null) return cached;
        if (latestSync != null && isCacheableModeSync(latestSync)) {
            JSONObject pr = latestSync.optJSONObject("Projection");
            if (pr != null && pr.optInt("Value", -1) == p) {
                return latestSync;
            }
        }
        return null;
    }

    private JSONObject syncItem(int p, String name) {
        JSONObject s = syncFor(p);
        return s != null ? s.optJSONObject(name) : null;
    }

    private JSONObject syncPlaneRemove(int p) {
        JSONObject si = syncItem(p, "PlaneRemove");
        if (si != null) return si;
        if (latestSync != null) {
            JSONObject pr = latestSync.optJSONObject("Projection");
            if (pr != null && pr.optInt("Value", -1) == p) return latestSync.optJSONObject("PlaneRemove");
        }
        return null;
    }

    private static List<Integer> intArray(JSONArray a) {
        List<Integer> out = new ArrayList<>();
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                int v = a.optInt(i, -1);
                if (v >= 0 && !out.contains(v)) out.add(v);
            }
        }
        return out;
    }

    private JSONObject proj(int p) {
        JSONObject o = p >= 0 && p < PROJECTIONS.length ? cfg.optJSONObject(PROJECTIONS[p]) : null;
        return o != null && o.optBoolean("support", false) ? o : null;
    }

    /** True for flat projection objects (e.g. Raptor's blue_light) whose fuse_modes/light_type/fov are arrays directly on the projection. */
    boolean isFlat(int p) {
        JSONObject pr = proj(p);
        return pr != null && pr.optJSONArray("fuse_modes") != null;
    }

    private JSONObject modeObj(int p, int m) {
        JSONObject pr = proj(p);
        JSONObject o = pr != null && m >= 0 && m < MODES.length ? pr.optJSONObject(MODES[m]) : null;
        return o != null && o.optBoolean("support", false) ? o : null;
    }

    private JSONObject fuseObj(int p, int m, int f) {
        JSONObject mo = modeObj(p, m);
        JSONObject fm = mo != null ? mo.optJSONObject("fuse_modes") : null;
        JSONObject o = fm != null && f >= 0 && f < FUSES.length ? fm.optJSONObject(FUSES[f]) : null;
        return o != null && o.optBoolean("support", false) ? o : null;
    }

    private static List<Integer> flags(JSONArray a) {
        List<Integer> out = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) if (a.optBoolean(i, false)) out.add(i);
        return out;
    }

    private List<Integer> supportedProjections() {
        List<Integer> supported = new ArrayList<>();
        for (int p = 0; p < PROJECTIONS.length; p++) {
            if (proj(p) == null) continue;
            if (isFlat(p) ? !cfgFuses(p, 0).isEmpty() : !cfgModes(p).isEmpty()) supported.add(p);
        }
        return supported;
    }

    List<Integer> projections() {
        List<Integer> supported = supportedProjections();
        if (latestSync != null) {
            JSONObject pr = latestSync.optJSONObject("Projection");
            if (pr != null) {
                int ui = pr.optInt("UIState", 0);
                if (ui == UI_HIDDEN) return Collections.emptyList();
                if (preview && ui == UI_LOCKED) return supported;
                if (ui == UI_LOCKED) {
                    int v = pr.optInt("Value", -1);
                    if (supported.contains(v)) return Collections.singletonList(v);
                    return supported.isEmpty() ? Collections.emptyList() : Collections.singletonList(supported.get(0));
                }
                if (ui == UI_EDITABLE) {
                    List<Integer> opts = intArray(pr.optJSONArray("Options"));
                    if (!opts.isEmpty()) {
                        List<Integer> filtered = new ArrayList<>();
                        for (int p : opts) if (supported.contains(p)) filtered.add(p);
                        if (!filtered.isEmpty()) return filtered;
                    }
                }
            }
        }
        return supported;
    }

    private List<Integer> cfgModes(int p) {
        List<Integer> out = new ArrayList<>();
        if (isFlat(p)) return out;
        for (int m = 0; m < MODES.length; m++) if (modeObj(p, m) != null && !cfgFuses(p, m).isEmpty()) out.add(m);
        return out;
    }

    private List<Integer> cfgFuses(int p, int m) {
        if (isFlat(p)) return flags(proj(p).optJSONArray("fuse_modes"));
        List<Integer> out = new ArrayList<>();
        for (int f = 0; f < FUSES.length; f++) if (fuseObj(p, m, f) != null) out.add(f);
        return out;
    }

    List<Integer> modes() {
        List<Integer> base = cfgModes(projection);
        JSONObject si = syncItem(projection, "ScanMode");
        if (si == null) return base;
        int ui = si.optInt("UIState", 0);
        if (ui == UI_HIDDEN) return Collections.emptyList();
        if (preview && ui == UI_LOCKED) return base;
        if (ui == UI_LOCKED) {
            int v = si.optInt("Value", -1);
            if (base.contains(v)) return Collections.singletonList(v);
            return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(0));
        }
        List<Integer> opts = intArray(si.optJSONArray("Options"));
        if (opts.isEmpty()) return base;
        List<Integer> filtered = new ArrayList<>();
        for (int v : opts) if (base.contains(v)) filtered.add(v);
        return filtered.isEmpty() ? base : filtered;
    }

    List<Integer> fuses() {
        List<Integer> base = cfgFuses(projection, mode);
        JSONObject si = syncItem(projection, "FuseMode");
        if (si == null) return base;
        int ui = si.optInt("UIState", 0);
        if (preview && ui == UI_LOCKED) return base;
        if (ui == UI_HIDDEN || ui == UI_LOCKED) {
            int v = si.optInt("Value", -1);
            if (base.contains(v)) return Collections.singletonList(v);
            return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(0));
        }
        List<Integer> opts = intArray(si.optJSONArray("Options"));
        if (opts.isEmpty()) return base;
        List<Integer> filtered = new ArrayList<>();
        for (int v : opts) if (base.contains(v)) filtered.add(v);
        return filtered.isEmpty() ? base : filtered;
    }

    List<Integer> lightTypes() {
        JSONObject pr = proj(projection);
        List<Integer> base = pr != null ? flags(pr.optJSONArray("light_type")) : new ArrayList<>();
        JSONObject si = syncItem(projection, "LightType");
        if (si == null) return base;
        int ui = si.optInt("UIState", 0);
        if (ui == UI_HIDDEN) return Collections.emptyList();
        if (preview && ui == UI_LOCKED) return base;
        if (ui == UI_LOCKED) {
            int v = si.optInt("Value", -1);
            if (base.isEmpty() ? v >= 0 : base.contains(v)) return Collections.singletonList(v);
            return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(0));
        }
        return intersectOrBase(intArray(si.optJSONArray("Options")), base);
    }

    List<Integer> scanTypes() {
        JSONObject pr = proj(projection);
        List<Integer> base = isFlat(projection) && pr != null ? flags(pr.optJSONArray("scan_type")) : Collections.emptyList();
        JSONObject si = syncItem(projection, "ScanType");
        if (si != null) {
            int ui = si.optInt("UIState", 0);
            if (ui == UI_HIDDEN) return Collections.emptyList();
            if (preview && ui == UI_LOCKED) return base;
            if (ui == UI_LOCKED) {
                int v = si.optInt("Value", -1);
                if (base.isEmpty() ? v >= 0 : base.contains(v)) return Collections.singletonList(v);
                return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(0));
            }
            return intArray(si.optJSONArray("Options"));
        }
        return base;
    }

    List<Integer> accuracies() {
        if (isFlat(projection)) return Collections.emptyList();
        JSONObject f = fuseObj(projection, mode, fuse);
        List<Integer> base = f != null ? flags(f.optJSONArray("accuracy")) : new ArrayList<>();
        JSONObject si = syncItem(projection, "Accuracy");
        if (si == null) return base;
        int ui = si.optInt("UIState", 0);
        if (preview && ui == UI_LOCKED) return base;
        if (ui == UI_HIDDEN || ui == UI_LOCKED) {
            int v = si.optInt("Value", -1);
            if (base.contains(v)) return Collections.singletonList(v);
            return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(base.size() - 1));
        }
        return intersectOrBase(intArray(si.optJSONArray("Options")), base);
    }

    List<Integer> fovs() {
        List<Integer> base;
        if (isFlat(projection)) base = flags(proj(projection).optJSONArray("fov"));
        else {
            JSONObject f = fuseObj(projection, mode, fuse);
            base = f != null ? flags(f.optJSONArray("fov")) : new ArrayList<>();
        }
        JSONObject si = syncItem(projection, "ScanFov");
        if (si == null) return base;
        int ui = si.optInt("UIState", 0);
        if (preview && ui == UI_LOCKED) return base;
        if (ui == UI_HIDDEN || ui == UI_LOCKED) {
            int v = si.optInt("Value", -1);
            if (base.contains(v)) return Collections.singletonList(v);
            return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(0));
        }
        return intersectOrBase(intArray(si.optJSONArray("Options")), base);
    }

    /** Texture choices (0 with, 1 without) for the projection; only offered when both are allowed. */
    List<Integer> textures() {
        JSONObject pr = proj(projection);
        List<Integer> base = pr != null ? flags(pr.optJSONArray("texture")) : new ArrayList<>();
        JSONObject si = syncItem(projection, "PostTexture");
        if (si == null) return base;
        int ui = si.optInt("UIState", 0);
        if (preview && ui == UI_LOCKED) return base;
        if (ui == UI_HIDDEN || ui == UI_LOCKED) {
            int v = si.optInt("Value", -1);
            if (base.contains(v)) return Collections.singletonList(v);
            return base.isEmpty() ? Collections.emptyList() : Collections.singletonList(base.get(0));
        }
        return intersectOrBase(intArray(si.optJSONArray("Options")), base);
    }

    /**
     * Object color (0 standard, 1 black, 2 white, 3 highly reflective): Creality Scan's new-scan page asks for it
     * in Marker mode unless scan.paramsSync explicitly hides ObjectMaterial (e.g. Raptor Pro Max Blue Laser).
     */
    List<Integer> materials() {
        JSONObject si = syncItem(projection, "ObjectMaterial");
        if (si != null) {
            if (si.optInt("UIState", 0) != UI_EDITABLE) return Collections.emptyList();
            List<Integer> opts = intArray(si.optJSONArray("Options"));
            if (!opts.isEmpty()) return opts;
        }
        List<Integer> out = new ArrayList<>();
        if (fuse == FUSE_MARKER) for (int i = 0; i < 4; i++) out.add(i);
        return out;
    }

    /** True when resolution / voxel size (mm) is configurable for the current projection (Blue Laser). */
    boolean hasVoxelSize() {
        JSONObject si = syncItem(projection, "VoxelSize");
        if (si != null) {
            int ui = si.optInt("UIState", 0);
            return ui == UI_EDITABLE || (preview && ui == UI_LOCKED);
        }
        JSONObject pr = proj(projection);
        return pr != null && pr.optJSONObject("voxel_size") != null;
    }

    private boolean includeVoxelInParams() {
        if (hasVoxelSize()) return true;
        JSONObject si = syncItem(projection, "VoxelSize");
        return si != null && si.optInt("UIState", 0) == UI_LOCKED && Double.isFinite(voxelSize) && voxelSize > 0.0;
    }

    double voxelMin() {
        JSONObject si = syncItem(projection, "VoxelSize");
        if (si != null && si.optJSONObject("Range") != null) {
            double v = si.optJSONObject("Range").optDouble("Min", 0.10);
            if (Double.isFinite(v) && v > 0) return Math.min(v, 49.0);
        }
        JSONObject pr = proj(projection);
        JSONObject vs = pr != null ? pr.optJSONObject("voxel_size") : null;
        double min = parseDouble(vs != null ? vs.opt("min") : null, 0.10);
        return min > 0 ? Math.min(min, 49.0) : 0.10;
    }

    double voxelMax() {
        double min = voxelMin();
        JSONObject si = syncItem(projection, "VoxelSize");
        if (si != null && si.optJSONObject("Range") != null) {
            double v = si.optJSONObject("Range").optDouble("Max", 2.00);
            if (Double.isFinite(v) && v > min) return Math.min(v, 50.0);
        }
        JSONObject pr = proj(projection);
        JSONObject vs = pr != null ? pr.optJSONObject("voxel_size") : null;
        double max = parseDouble(vs != null ? vs.opt("max") : null, 2.00);
        return max > min ? Math.min(max, 50.0) : Math.max(2.00, min + 0.05);
    }

    double voxelStep() {
        JSONObject si = syncItem(projection, "VoxelSize");
        if (si != null && si.optJSONObject("Constraint") != null) {
            double s = si.optJSONObject("Constraint").optDouble("Step", 0.05);
            if (Double.isFinite(s) && s > 0 && s <= 1.0) return Math.max(0.01, s);
        }
        return 0.05;
    }

    double voxelDefault() {
        double min = voxelMin(), max = voxelMax();
        JSONObject si = syncItem(projection, "VoxelSize");
        if (si != null) {
            double v = si.optDouble("Value", 0.0);
            if (Double.isFinite(v) && v >= min && v <= max) return v;
        }
        JSONObject pr = proj(projection);
        JSONObject vs = pr != null ? pr.optJSONObject("voxel_size") : null;
        double d = parseDouble(vs != null ? vs.opt("default") : null, 0.15);
        return Math.max(min, Math.min(max, d));
    }

    /** True when "Exclude flat base" (PlaneRemove, key 101) is offered for the current projection. */
    boolean hasPlaneRemove() {
        JSONObject si = syncPlaneRemove(projection);
        if (si != null) return si.optInt("UIState", 0) == UI_EDITABLE;
        JSONObject pr = proj(projection);
        return pr != null && pr.optBoolean("remove_plane", false);
    }

    private static double parseDouble(Object o, double fallback) {
        if (o instanceof Number) {
            double v = ((Number) o).doubleValue();
            return Double.isFinite(v) ? v : fallback;
        }
        if (o != null) {
            try {
                double v = Double.parseDouble(String.valueOf(o).trim());
                if (Double.isFinite(v)) return v;
            } catch (Exception ignored) { }
        }
        return fallback;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** After any change: move every later choice to a valid value, keeping it where it is still allowed. */
    void fix() {
        List<Integer> projs = projections();
        projection = keep(!projs.isEmpty() ? projs : supportedProjections(), projection);
        mode = keep(modes(), mode);
        List<Integer> fs = fuses();
        if (!fs.isEmpty() && !fs.contains(fuse)) {
            fuse = (isFlat(projection) && fs.contains(FUSE_MARKER)) ? FUSE_MARKER : fs.get(fs.size() - 1);
        }
        lightType = keep(lightTypes(), lightType);
        scanType = keep(scanTypes(), scanType);
        accuracy = keep(accuracies(), accuracy);
        fov = keep(fovs(), fov);
        texture = keep(textures(), texture);
        material = keep(materials(), material);
        if (includeVoxelInParams()) {
            double min = voxelMin(), max = voxelMax();
            if (!Double.isFinite(voxelSize) || voxelSize < min || voxelSize > max) voxelSize = voxelDefault();
            voxelSize = round2(Math.max(min, Math.min(max, voxelSize)));
        }
    }

    /** Prefer the last value (High for accuracy is the higher index, so a lost choice falls to the last one). */
    private static int keep(List<Integer> allowed, int v) {
        if (allowed.isEmpty() || allowed.contains(v)) return v;
        return allowed.get(allowed.size() - 1);
    }

    boolean valid() {
        if (isFlat(projection)) return fuses().contains(fuse);
        return fuseObj(projection, mode, fuse) != null;
    }

    /** scan.setParams params: {"DicDatas": {key: value}}, the settings this sheet chooses. */
    JSONObject params() throws Exception {
        JSONObject d = new JSONObject();
        d.put(String.valueOf(K_PROJECTION), projection);
        if (!modes().isEmpty()) d.put(String.valueOf(K_MODE), mode);
        d.put(String.valueOf(K_FUSE), fuse);
        if (!lightTypes().isEmpty()) d.put(String.valueOf(K_LIGHT_TYPE), lightType);
        if (!scanTypes().isEmpty()) d.put(String.valueOf(K_SCAN_TYPE), scanType);
        if (!accuracies().isEmpty()) d.put(String.valueOf(K_ACCURACY), accuracy);
        if (!fovs().isEmpty()) d.put(String.valueOf(K_FOV), fov);
        if (!textures().isEmpty()) d.put(String.valueOf(K_TEXTURE), texture);
        if (includeVoxelInParams()) d.put(String.valueOf(K_VOXEL_SIZE), round2(voxelSize));
        if (!materials().isEmpty()) d.put(String.valueOf(K_MATERIAL), material);
        if (hasPlaneRemove() && (syncPlaneRemove(projection) != null || appliedHasPlaneRemove || planeRemove)) {
            d.put(String.valueOf(K_PLANE_REMOVE), planeRemove);
        }
        return new JSONObject().put("DicDatas", d);
    }
}
