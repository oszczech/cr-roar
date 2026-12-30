package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.os.Handler;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static com.crroar.bridge.Widgets.*;

/**
 * Interactive dialogs for {@link MirrorActivity}: adaptive Blue Laser / Infrared New Scan & Preview Settings sheet,
 * Lights & Exposure sliders, and the Mirror Quality dialog.
 */
final class ScanSetupDialog {
    private final Activity act;
    private final MirrorSession ses;
    private final Handler h;
    private final Consumer<AlertDialog> showLocalDialog;

    private AlertDialog setupDialog;
    private Runnable setupFallbackTask;
    private boolean setupAutoShown, setupAutoOpened, setupForPreview;
    private long quietSetupUntil;

    ScanSetupDialog(Activity act, MirrorSession ses, Handler h, Consumer<AlertDialog> showLocalDialog) {
        this.act = act;
        this.ses = ses;
        this.h = h;
        this.showLocalDialog = showLocalDialog;
    }

    private int dp(float v) { return Widgets.dp(act, v); }

    private TextView singleText(float sp, int color, boolean bold) {
        TextView t = text(act, sp, color, bold);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    void resetSession() {
        if (setupFallbackTask != null) {
            h.removeCallbacks(setupFallbackTask);
            setupFallbackTask = null;
        }
        dismiss();
        setupAutoShown = false;
        setupAutoOpened = false;
        setupForPreview = false;
        quietSetupUntil = 0;
    }

    void dismiss() {
        if (setupDialog != null) {
            try { if (setupDialog.isShowing()) setupDialog.dismiss(); } catch (Exception ignored) { }
            setupDialog = null;
        }
        setupAutoOpened = false;
    }

    static boolean isTruthy(JSONObject k, String key, boolean def) {
        if (k == null || !k.has(key) || k.isNull(key)) return def;
        Object v = k.opt(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
            if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        }
        return def;
    }

    static byte[] decodeStateMachineBytes(Object raw) {
        if (raw == null || raw == JSONObject.NULL) return new byte[0];
        if (raw instanceof JSONArray) {
            JSONArray a = (JSONArray) raw;
            byte[] out = new byte[a.length()];
            for (int i = 0; i < a.length(); i++) out[i] = (byte) a.optInt(i, 0);
            return out;
        }
        if (raw instanceof Number) return new byte[]{(byte) ((Number) raw).intValue()};
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return new byte[0];
            try { return java.util.Base64.getDecoder().decode(s); }
            catch (IllegalArgumentException e) { return new byte[0]; }
        }
        return new byte[0];
    }

    static boolean controlsAvailableFor(JSONObject k) {
        if (k == null) return false;
        int st = k.optInt("ScanStatus", 0);
        return st >= 1 && st <= 4 && (k.has("IrExpValue") || isTruthy(k, "RgbFillLightSupport", false)
                || (isTruthy(k, "IrLaserVisible", false) && k.has("IrLaserValue"))
                || (isTruthy(k, "RgbRenderSupport", false) && k.has("RgbExpValue")));
    }

    static boolean isPcOnNewScanPage(JSONObject k) {
        if (k == null) return false;
        if (k.optInt("ScanStatus", -1) != 0 || k.optInt("ScanParamsModifyRange", 0) != 1 || !k.has("SupportedScanConfig")) return false;
        byte[] sm = decodeStateMachineBytes(k.opt("StateMachineState"));
        return sm.length > 0 && sm[0] == 2;           // MainStateSyncKey ScanFusionState
    }

    /** A scan exists but scanning hasn't started (Creality Scan's preview). */
    boolean previewing() {
        return ses.pcKeys().optInt("ScanStatus", 0) == 2;
    }

    /** No scan created yet (ScanParamsModifyRange All) and Creality Scan reported its supported options. */
    boolean canSetUpScan() {
        JSONObject k = ses.pcKeys();
        return k.optInt("ScanParamsModifyRange", 0) == 1 && k.has("SupportedScanConfig");
    }

    /** A scan exists (created, previewing, scanning or paused) and Creality Scan reported camera controls. */
    boolean controlsAvailable() {
        return controlsAvailableFor(ses.pcKeys());
    }

    /** Creality Scan is on its scan page with no scan created yet: its own "new scan" settings are open. */
    private boolean pcOnNewScanPage() {
        return isPcOnNewScanPage(ses.pcKeys());
    }

    /** Auto-opens the New Scan sheet once per visit to Creality Scan's New Scan page, and closes it when left. */
    void refreshSetup() {
        if (SystemClock.elapsedRealtime() < quietSetupUntil) return;
        boolean onPage = pcOnNewScanPage();
        if (setupForPreview && setupDialog != null && setupDialog.isShowing()) {
            if (!previewing()) {
                setupDialog.dismiss();
                setupDialog = null;
            }
            return;
        }
        if (onPage && !setupAutoShown && !act.isFinishing() && !act.isDestroyed()) {
            setupAutoShown = true;
            if (setupDialog == null || !setupDialog.isShowing()) showNewScan(false, true);
        } else if (!onPage) {
            setupAutoShown = false;
            if (setupDialog != null && setupDialog.isShowing() && (setupAutoOpened || !canSetUpScan())) {
                setupDialog.dismiss();
                setupDialog = null;
                setupAutoOpened = false;
            }
        }
    }

    // ------------------------------------------------------------------ New Scan / Preview Settings sheet
    void showNewScan(boolean change) { showNewScan(change, false); }

    private void showNewScan(boolean change, boolean autoOpened) {
        if (act.isFinishing() || act.isDestroyed()) return;
        JSONObject k = ses.pcKeys();
        final ScanSetup ss;
        try {
            ss = new ScanSetup(k.opt("SupportedScanConfig"), k.optJSONObject("AppliedScanParams"),
                    ses.paramsSync(), ses.paramsSyncByProj(), change);
        } catch (Exception e) {
            Toast.makeText(act, "Creality Scan didn't send its scan options", Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), 0, dp(20), dp(4));
        final AlertDialog[] dlgRef = new AlertDialog[1];
        Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            box.removeAllViews();
            fillSetup(box, ss, rebuild[0]);
            TextView note = singleText(12, SUB, false);
            note.setSingleLine(false);
            note.setMaxLines(4);
            note.setText(change ? "Creality Scan restarts the preview with these. Then tap Start to scan."
                    : "Creality Scan applies these, creates the scan and starts the preview. Then tap Start to scan.");
            note.setPadding(0, dp(12), 0, 0);
            box.addView(note);
            if (dlgRef[0] != null) {
                Button pos = dlgRef[0].getButton(AlertDialog.BUTTON_POSITIVE);
                if (pos != null) pos.setEnabled(ss.valid());
            }
        };
        rebuild[0].run();
        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        String dev = connectedScannerShortName();
        String baseTitle = change ? "Scan settings" : "New scan";
        String dlgTitle = dev.isEmpty() ? baseTitle : baseTitle + " · " + dev;
        AlertDialog d = new AlertDialog.Builder(act).setTitle(dlgTitle).setView(sv)
                .setPositiveButton(change ? "Apply" : "Create", (x, w) -> { if (ss.valid()) sendSetup(ss, !change); })
                .setNegativeButton("Cancel", null).create();
        dlgRef[0] = d;
        dismiss();
        setupDialog = d;
        setupAutoOpened = autoOpened;
        setupForPreview = change;
        d.setOnDismissListener(x -> { if (setupDialog == d) { setupDialog = null; setupAutoOpened = false; } });
        Widgets.showStyled(d);
        Button pos = d.getButton(AlertDialog.BUTTON_POSITIVE);
        if (pos != null) pos.setEnabled(ss.valid());
    }

    private String connectedScannerShortName() {
        String dev = ses.pcKeys().optString("DeviceName", "");
        if (dev.isEmpty()) {
            Dash.Snap snap = MirrorService.bridgeDashSnap();
            if (snap != null && snap.scanner) dev = snap.scannerModel;
        }
        if (dev == null) return "";
        dev = dev.trim();
        if (dev.startsWith("Creality ")) dev = dev.substring("Creality ".length()).trim();
        return dev;
    }

    private void fillSetup(LinearLayout box, ScanSetup ss, Runnable rebuild) {
        ss.fix();
        addProjectionSection(box, ss, rebuild);
        boolean blue = ss.projection == ScanSetup.PROJ_BLUE_LASER;
        int accent = blue ? BLUE : AMBER;
        if (blue) {
            sheetSection(box, "Laser lines", ScanSetup.K_LIGHT_TYPE, ss.lightTypes(), ss.lightType, accent, 3,
                    v -> ss.lightType = v, rebuild);
            sheetSection(box, "Scan type", ScanSetup.K_SCAN_TYPE, ss.scanTypes(), ss.scanType, accent, 3,
                    v -> ss.scanType = v, rebuild);
            addVoxelSection(box, ss, accent, rebuild);
            sheetSection(box, "Color texture", ScanSetup.K_TEXTURE, ss.textures(), ss.texture, accent, 2,
                    v -> ss.texture = v, rebuild);
            sheetSection(box, "Alignment", ScanSetup.K_FUSE, ss.fuses(), ss.fuse, accent, 3,
                    v -> ss.fuse = v, rebuild);
            sheetSection(box, "Field of view", ScanSetup.K_FOV, ss.fovs(), ss.fov, accent, 2,
                    v -> ss.fov = v, rebuild);
            sheetSection(box, "Object color", ScanSetup.K_MATERIAL, ss.materials(), ss.material, accent, 4,
                    v -> ss.material = v, rebuild);
        } else {
            sheetSection(box, "Object / Size", ScanSetup.K_MODE, ss.modes(), ss.mode, accent, 3,
                    v -> ss.mode = v, rebuild);
            sheetSection(box, "Tracking mode", ScanSetup.K_FUSE, ss.fuses(), ss.fuse, accent, 3,
                    v -> ss.fuse = v, rebuild);
            sheetSection(box, "Accuracy", ScanSetup.K_ACCURACY, ss.accuracies(), ss.accuracy, accent, 2,
                    v -> ss.accuracy = v, rebuild);
            sheetSection(box, "Field of view", ScanSetup.K_FOV, ss.fovs(), ss.fov, accent, 2,
                    v -> ss.fov = v, rebuild);
            sheetSection(box, "Color texture", ScanSetup.K_TEXTURE, ss.textures(), ss.texture, accent, 2,
                    v -> ss.texture = v, rebuild);
            sheetSection(box, "Object color", ScanSetup.K_MATERIAL, ss.materials(), ss.material, accent, 4,
                    v -> ss.material = v, rebuild);
        }
        if (ss.hasPlaneRemove()) {
            Switch sw = controlSwitch("Exclude flat base", ss.planeRemove);
            sw.setOnCheckedChangeListener((v, on) -> { ss.planeRemove = on; rebuild.run(); });
            box.addView(sw);
        }
        if (!blue && (ss.mode == 3 || ss.mode == 4)) {
            JSONObject ap = ses.pcKeys().optJSONObject("AppliedScanParams");
            JSONObject dr = ap != null ? ap.optJSONObject("103") : null;
            int dMin = dr != null ? dr.optInt("Min", 0) : 0;
            int dMax = dr != null ? dr.optInt("Max", 0) : 0;
            StringBuilder hint = new StringBuilder();
            if (ss.planeRemove) {
                hint.append("• Turn off \"Exclude flat base\" when scanning walls, floors, or rooms.");
            }
            if (dMax > 0 && dMax <= 850) {
                if (hint.length() > 0) hint.append('\n');
                hint.append("• PC Scanning Distance is ").append(dMin).append("–").append(dMax)
                        .append(" mm. Raise it to 1200 mm in Creality Scan on PC for rooms.");
            }
            if (hint.length() > 0) {
                TextView tip = singleText(12, AMBER, false);
                tip.setSingleLine(false);
                tip.setMaxLines(5);
                tip.setText(hint.toString());
                tip.setPadding(dp(10), dp(7), dp(10), dp(7));
                tip.setBackground(roundRect(0xFF2B2210, dp(8)));
                LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tl.topMargin = dp(8);
                box.addView(tip, tl);
            }
        }
    }

    private void addProjectionSection(LinearLayout box, ScanSetup ss, Runnable rebuild) {
        List<Integer> raw = ss.projections();
        if (raw.isEmpty()) return;
        List<Integer> projs = new ArrayList<>();
        if (raw.contains(ScanSetup.PROJ_BLUE_LASER)) projs.add(ScanSetup.PROJ_BLUE_LASER);
        if (raw.contains(ScanSetup.PROJ_INFRARED)) projs.add(ScanSetup.PROJ_INFRARED);
        for (int p : raw) if (!projs.contains(p)) projs.add(p);

        boolean blue = ss.projection == ScanSetup.PROJ_BLUE_LASER;
        int accent = blue ? BLUE : AMBER;
        if (projs.size() >= 2) {
            TextView t = singleText(14, SUB, true);
            t.setText("Scan mode");
            t.setPadding(0, dp(8), 0, dp(5));
            box.addView(t);
            LinearLayout row = new LinearLayout(act);
            for (int i = 0; i < projs.size(); i++) {
                final int p = projs.get(i);
                boolean picked = p == ss.projection;
                int pColor = p == ScanSetup.PROJ_BLUE_LASER ? BLUE : AMBER;
                TextView seg = singleText(15, picked ? BG : TEXT, true);
                seg.setText(shortScanLabel(ScanSetup.K_PROJECTION, p));
                seg.setGravity(Gravity.CENTER);
                seg.setPadding(dp(6), dp(11), dp(6), dp(11));
                seg.setBackground(roundRect(picked ? pColor : LINE, dp(10)));
                seg.setOnClickListener(v -> {
                    ss.setProjection(p);
                    rebuild.run();
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                lp.setMargins(i == 0 ? 0 : dp(4), 0, i == projs.size() - 1 ? 0 : dp(4), 0);
                row.addView(seg, lp);
            }
            box.addView(row);
        }
        TextView badge = singleText(12, accent, true);
        badge.setSingleLine(false);
        badge.setMaxLines(4);
        String tip = MirrorProtocol.scanTip(act, ScanSetup.K_PROJECTION, ss.projection);
        String head = blue ? "Blue Laser mode · high-precision line lasers" : "Infrared mode · fast markerless scanning";
        badge.setText(tip.isEmpty() ? head : head + "\n" + tip);
        badge.setPadding(dp(10), dp(7), dp(10), dp(7));
        badge.setBackground(roundRect(blue ? 0xFF152538 : 0xFF2B2210, dp(8)));
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = dp(8);
        box.addView(badge, bl);
    }

    private void addVoxelSection(LinearLayout box, ScanSetup ss, int accentColor, Runnable rebuild) {
        if (!ss.hasVoxelSize()) return;
        double min = ss.voxelMin(), max = ss.voxelMax(), step = ss.voxelStep();
        int steps = Math.max(1, Math.min(2000, (int) Math.round((max - min) / step)));
        int curStep = Math.max(0, Math.min(steps, (int) Math.round((ss.voxelSize - min) / step)));

        LinearLayout hdr = new LinearLayout(act);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setPadding(0, dp(12), 0, dp(4));
        TextView title = singleText(14, SUB, true);
        title.setText("Resolution");
        TextView valLabel = singleText(14, accentColor, true);
        valLabel.setText(String.format(Locale.US, "%.2f mm", ss.voxelSize));
        hdr.addView(title, weight(1));
        hdr.addView(valLabel);
        box.addView(hdr);

        SeekBar sb = new SeekBar(act);
        sb.setMax(steps);
        sb.setProgress(curStep);
        sb.setProgressTintList(ColorStateList.valueOf(accentColor));
        sb.setThumbTintList(ColorStateList.valueOf(accentColor));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int pr, boolean user) {
                double v = Math.round((min + pr * step) * 100.0) / 100.0;
                ss.voxelSize = Math.max(min, Math.min(max, v));
                valLabel.setText(String.format(Locale.US, "%.2f mm", ss.voxelSize));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { rebuild.run(); }
        });
        box.addView(sb);

        double[] candidates = {0.15, 0.25, 0.50, 1.00};
        List<Double> presets = new ArrayList<>();
        for (double c : candidates) if (c >= min - 1e-6 && c <= max + 1e-6) presets.add(c);
        if (!presets.isEmpty()) {
            String[] pLabels = new String[presets.size()];
            int sel = -1;
            for (int i = 0; i < presets.size(); i++) {
                double pv = presets.get(i);
                pLabels[i] = String.format(Locale.US, "%.2f mm", pv);
                if (Math.abs(ss.voxelSize - pv) < 0.015) sel = i;
            }
            LinearLayout chips = segments(pLabels, sel, accentColor, presets.size(), idx -> {
                ss.voxelSize = presets.get(idx);
                rebuild.run();
            });
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cl.topMargin = dp(4);
            box.addView(chips, cl);
        }
    }

    private LinearLayout segments(String[] labels, int selected, int accentColor, int maxPerRow, IntConsumer onPick) {
        int perRow = Math.max(1, Math.min(labels.length, maxPerRow));
        LinearLayout rows = new LinearLayout(act);
        rows.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = null;
        for (int i = 0; i < labels.length; i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(act);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rl.topMargin = i == 0 ? 0 : dp(6);
                rows.addView(row, rl);
            }
            final int idx = i;
            boolean picked = i == selected;
            TextView t = singleText(14, picked ? BG : TEXT, picked);
            t.setText(labels[i]);
            t.setGravity(Gravity.CENTER);
            t.setPadding(dp(4), dp(10), dp(4), dp(10));
            t.setBackground(roundRect(picked ? accentColor : LINE, dp(9)));
            t.setOnClickListener(v -> onPick.accept(idx));
            int col = i % perRow;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            lp.setMargins(col == 0 ? 0 : dp(3), 0, col == perRow - 1 ? 0 : dp(3), 0);
            row.addView(t, lp);
        }
        for (int j = labels.length % perRow == 0 ? perRow : labels.length % perRow; j < perRow && labels.length > perRow; j++)
            row.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1));
        return rows;
    }

    private String shortScanLabel(int key, int val) {
        String s = MirrorProtocol.scanValue(act, key, val).replace(" Object", "");
        if (key == ScanSetup.K_PROJECTION) {
            if (val == ScanSetup.PROJ_BLUE_LASER) return "Blue Laser";
            if (val == ScanSetup.PROJ_INFRARED) return "Infrared";
        } else if (key == ScanSetup.K_SCAN_TYPE) {
            if (val == 0) return "Point cloud";
            if (val == 1) return "Local detail";
            if (val == 2) return "Marker frame";
        } else if (key == ScanSetup.K_LIGHT_TYPE) {
            if (val == 0) return "Parallel lines";
            if (val == 1) return "Cross lines";
            if (val == 2) return "Single line";
        }
        return s;
    }

    private void sheetSection(LinearLayout box, String title, int key, List<Integer> values, int current,
                              int accentColor, int maxPerRow, IntConsumer set, Runnable rebuild) {
        if (values.size() < 2) return;
        TextView t = singleText(14, SUB, true);
        t.setText(title);
        t.setPadding(0, dp(12), 0, dp(5));
        box.addView(t);
        String[] labels = new String[values.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = shortScanLabel(key, values.get(i));
        box.addView(segments(labels, values.indexOf(current), accentColor, maxPerRow, i -> {
            set.accept(values.get(i));
            rebuild.run();
        }));
        String tip = MirrorProtocol.scanTip(act, key, current);
        if (!tip.isEmpty()) {
            TextView tv = singleText(12, SUB, false);
            tv.setSingleLine(false);
            tv.setMaxLines(6);
            tv.setEllipsize(null);
            tv.setText(tip);
            tv.setPadding(dp(2), dp(5), dp(2), 0);
            box.addView(tv);
        }
    }

    private void sendSetup(ScanSetup ss, boolean createFallback) {
        try {
            quietSetupUntil = SystemClock.elapsedRealtime() + 4000;
            ses.rpc("scan.setParams", ss.params());
            if (setupFallbackTask != null) {
                h.removeCallbacks(setupFallbackTask);
                setupFallbackTask = null;
            }
            if (createFallback) {
                setupFallbackTask = () -> {
                    setupFallbackTask = null;
                    JSONObject pk = ses.pcKeys();
                    if (pk.optInt("ScanStatus", 0) == 0 && pk.optInt("ScanParamsModifyRange", 0) == 1) ses.rpc("scanCreate");
                };
                h.postDelayed(setupFallbackTask, 2500);
            }
        } catch (Exception e) {
            Toast.makeText(act, "Couldn't send the settings: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ Lights & Exposure dialog
    private SeekBar slider(int min, int max, int value, boolean enabled, IntConsumer onSet, TextView valueLabel) {
        SeekBar sb = new SeekBar(act);
        sb.setMax(Math.max(1, max - min));
        sb.setProgress(Math.max(0, Math.min(max, value) - min));
        sb.setEnabled(enabled);
        sb.setAlpha(enabled ? 1f : 0.4f);
        sb.setProgressTintList(ColorStateList.valueOf(BLUE));
        sb.setThumbTintList(ColorStateList.valueOf(BLUE));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int pr, boolean user) {
                valueLabel.setText(String.valueOf(pr + min));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { onSet.accept(s.getProgress() + min); }
        });
        return sb;
    }

    private Switch controlSwitch(String label, boolean on) {
        Switch sw = new Switch(act);
        sw.setText(label);
        sw.setTextColor(TEXT);
        sw.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        sw.setChecked(on);
        sw.setPadding(0, dp(10), 0, dp(2));
        return sw;
    }

    private void autoAndSlider(LinearLayout box, String title, boolean auto, String autoCmd, int min, int max, int value,
                               String valueCmd) {
        Switch sw = controlSwitch(title + ": auto", auto);
        box.addView(sw);
        LinearLayout row = new LinearLayout(act);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView val = singleText(13, SUB, false);
        val.setText(String.valueOf(value));
        val.setMinWidth(dp(44));
        val.setGravity(Gravity.END);
        SeekBar sb = slider(min, max, value, !auto, v -> ses.rpc(valueCmd, new JSONArray().put(v)), val);
        row.addView(sb, weight(1));
        row.addView(val);
        box.addView(row);
        sw.setOnCheckedChangeListener((v, on) -> {
            ses.rpc(autoCmd, new JSONArray().put(on));
            sb.setEnabled(!on);
            sb.setAlpha(on ? 0.4f : 1f);
        });
    }

    void showControls() {
        JSONObject k = ses.pcKeys();
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), 0, dp(22), dp(4));
        if (isTruthy(k, "RgbFillLightSupport", false)) {
            Switch fill = controlSwitch("Fill light", isTruthy(k, "RgbFillLightOn", false));
            fill.setOnCheckedChangeListener((v, on) -> ses.rpc("rgb.fillLight", new JSONArray().put(on)));
            box.addView(fill);
        }
        if (k.has("IrExpValue"))
            autoAndSlider(box, "IR exposure", isTruthy(k, "IrExpAutoMode", true), "ir.expSwitchAutoMode",
                    k.optInt("IrExpMin", 1), k.optInt("IrExpMax", 1000), k.optInt("IrExpValue", 500), "ir.expChange");
        if (isTruthy(k, "IrLaserVisible", false) && k.has("IrLaserValue"))
            autoAndSlider(box, "Laser power", isTruthy(k, "IrLaserAutoMode", true), "ir.laserSwitchAutoMode",
                    k.optInt("IrLaserMin", 1), k.optInt("IrLaserMax", 1000), k.optInt("IrLaserValue", 500), "ir.laserChange");
        if (isTruthy(k, "RgbRenderSupport", false) && k.has("RgbExpValue"))
            autoAndSlider(box, "Color exposure", isTruthy(k, "RgbAutoMode", true), "rgb.switchAutoMode",
                    k.optInt("RgbExpMin", 1), k.optInt("RgbExpMax", 1000), k.optInt("RgbExpValue", 500), "rgb.expChange");
        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        AlertDialog d = new AlertDialog.Builder(act).setTitle("Lights & exposure").setView(sv)
                .setPositiveButton("Done", null).create();
        showLocalDialog.accept(d);
    }

    // ------------------------------------------------------------------ Mirror quality dialog
    void showMirrorQuality() {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(4), dp(22), 0);
        Switch adapt = new Switch(act);
        adapt.setText("Adjust automatically");
        adapt.setTextColor(TEXT);
        adapt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        adapt.setChecked(ses.adaptSetting());
        adapt.setPadding(0, dp(8), 0, dp(2));
        box.addView(adapt);
        TextView now = singleText(12, SUB, false);
        now.setSingleLine(false);
        now.setMaxLines(4);
        box.addView(now);
        int[] fpsOpts = MirrorAuto.FPS, resOpts = MirrorAuto.RES;
        String[] aspOpts = {MirrorSession.ASPECT_16_9, MirrorSession.ASPECT_4_3};
        String[] aspLabels = {"Widescreen (16:9)", "Classic (4:3)"};
        String[] prevOpts = {MirrorSession.PREVIEWS_FULL, MirrorSession.PREVIEWS_LOW, MirrorSession.PREVIEWS_OFF};
        String[] prevLabels = {"Full rate", "Low rate (5 fps — saves Wi-Fi)", "Hidden (saves Wi-Fi & screen)"};
        String[] fpsLabels = new String[fpsOpts.length];
        for (int i = 0; i < fpsOpts.length; i++) fpsLabels[i] = fpsOpts[i] + " fps";
        String curAspect = ses.aspectSetting();
        String[] resLabels = new String[resOpts.length];
        for (int i = 0; i < resOpts.length; i++) {
            int[] m = ses.modelSize(resOpts[i], curAspect);
            resLabels[i] = (resOpts[i] == 100 ? "Full" : resOpts[i] + "%") + " · " + m[0] + "×" + m[1];
        }
        TextView[] titles = new TextView[4];
        RadioGroup fpsGroup = qualityGroup(box, "Frame rate", fpsLabels, indexOf(fpsOpts, ses.fpsSetting()), null, titles, 0);
        RadioGroup resGroup = qualityGroup(box, "3D view resolution", resLabels, indexOf(resOpts, ses.resSetting()),
                "Resolution or aspect changes reconnect the mirror for a second or two.", titles, 1);
        int aspIdx = MirrorSession.ASPECT_4_3.equals(curAspect) ? 1 : 0;
        RadioGroup aspGroup = qualityGroup(box, "3D aspect ratio", aspLabels, aspIdx,
                "16:9 fills modern phones in landscape with 25% fewer pixels than 4:3.", titles, 2);
        String curPrev = ses.previewsSetting();
        int prevIdx = MirrorSession.PREVIEWS_LOW.equals(curPrev) ? 1 : MirrorSession.PREVIEWS_OFF.equals(curPrev) ? 2 : 0;
        RadioGroup prevGroup = qualityGroup(box, "RGB & IR previews", prevLabels, prevIdx, null, titles, 3);
        aspGroup.setOnCheckedChangeListener((g, id) -> {
            String a = aspOpts[checkedIndex(aspGroup)];
            for (int i = 0; i < resGroup.getChildCount() && i < resOpts.length; i++) {
                View ch = resGroup.getChildAt(i);
                if (ch instanceof RadioButton) {
                    int[] m = ses.modelSize(resOpts[i], a);
                    ((RadioButton) ch).setText((resOpts[i] == 100 ? "Full" : resOpts[i] + "%") + " · " + m[0] + "×" + m[1]);
                }
            }
        });
        Runnable relabel = () -> {
            boolean on = adapt.isChecked();
            titles[0].setText(on ? "Frame rate: up to" : "Frame rate");
            titles[1].setText(on ? "3D view resolution: up to" : "3D view resolution");
            now.setText(on ? "Lowers the resolution, then the frame rate, when the mirror stutters, and raises them "
                    + "again up to your choices once it's smooth. Now " + ses.visibleFps() + " fps · " + ses.visibleRes() + "%."
                    : "Uses exactly your choices.");
        };
        adapt.setOnCheckedChangeListener((v, on) -> relabel.run());
        relabel.run();
        TextView note = singleText(13, SUB, false);
        note.setSingleLine(false);
        note.setMaxLines(3);
        note.setText("Only the mirror changes. The scanner streams to the PC are not affected.");
        note.setPadding(0, dp(12), 0, dp(4));
        box.addView(note);
        ScrollView sv = new ScrollView(act);
        sv.addView(box);
        AlertDialog d = new AlertDialog.Builder(act).setTitle("Mirror quality").setView(sv)
                .setPositiveButton("Apply", (x, w) -> ses.setMirrorQuality(adapt.isChecked(),
                        fpsOpts[checkedIndex(fpsGroup)], resOpts[checkedIndex(resGroup)],
                        aspOpts[checkedIndex(aspGroup)], prevOpts[checkedIndex(prevGroup)]))
                .setNegativeButton("Cancel", null).create();
        showLocalDialog.accept(d);
    }

    private RadioGroup qualityGroup(LinearLayout box, String title, String[] labels, int checked, String hint,
                                    TextView[] titles, int slot) {
        TextView t = singleText(14, SUB, true);
        t.setText(title);
        titles[slot] = t;
        t.setPadding(0, dp(12), 0, dp(2));
        box.addView(t);
        RadioGroup g = new RadioGroup(act);
        for (int i = 0; i < labels.length; i++) {
            RadioButton rb = new RadioButton(act);
            rb.setId(View.generateViewId());
            rb.setTag(i);
            rb.setText(labels[i]);
            rb.setTextColor(TEXT);
            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            rb.setButtonTintList(ColorStateList.valueOf(BLUE));
            rb.setPadding(dp(4), dp(6), 0, dp(6));
            g.addView(rb);
            if (i == checked) rb.setChecked(true);
        }
        box.addView(g);
        if (hint != null) {
            TextView hn = singleText(12, SUB, false);
            hn.setSingleLine(false);
            hn.setMaxLines(3);
            hn.setText(hint);
            box.addView(hn);
        }
        return g;
    }

    private static int checkedIndex(RadioGroup g) {
        View v = g.findViewById(g.getCheckedRadioButtonId());
        return v != null && v.getTag() instanceof Integer ? (Integer) v.getTag() : 0;
    }

    private static int indexOf(int[] a, int v) {
        for (int i = 0; i < a.length; i++) if (a[i] == v) return i;
        return 0;
    }
}
