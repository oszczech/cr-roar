package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.crroar.bridge.Widgets.*;

/**
 * Dashboard "Experimental" card and secondary dialogs: scanner frame-rate override, larger USB transfers,
 * scanner profile picker, custom {@code scanners.json} import/reset, and Wi-Fi Direct credential editor.
 */
final class CompatDialogs {
    static final int REQ_IMPORT_SCANNERS = 4102;
    static final String STOCK_NOTE = "Creality Scan Bridge default";
    static final String BOOST_NOTE = "the scanner's rate closest to halfway between Stock and Max";
    static final String MAX_LINK = "needs a very fast and stable link (Wi-Fi 6E/7 or Gigabit Ethernet)";

    interface Host {
        Activity activity();
        Handler handler();
        ExecutorService idleSampler();
        ExecutorService saveExec();
        AtomicInteger pendingSaves();
        void noteSaveStarted();
        boolean isBridgeBusyOrRunning();
        boolean isBridgeRunningSteady();
        P2pGroup p2pAccess();
        void putStreamMapOffline(String key, Object value);
        void trackDialog(AlertDialog d);
        void trackDialog(AlertDialog d, Runnable onDismiss);
        void requestRefresh();
    }

    private final Host host;
    private final Activity act;
    private final Handler h;

    // Experimental: FPS override & scanner compatibility
    private TextView fpsTitle, fpsNote, modelOverrideLine, customScannersLine;
    private RadioGroup fpsGroup;
    private boolean fpsUpdating;
    private String fpsKey = "";
    private Button modelOverrideBtn, importScannersBtn, resetScannersBtn;

    // Wi-Fi Direct credential editor & model picker dialogs
    private LinearLayout p2pEditor;
    private EditText editSlug, editPass;
    private TextView editPreview, editError;
    private AlertDialog editorDialog, pickerDialog;
    private boolean editorOpening, pickerOpening;

    CompatDialogs(Host host) {
        this.host = host;
        this.act = host.activity();
        this.h = host.handler();
    }

    /** Builds the "Experimental" card and prepares the Wi-Fi Direct credential editor view. */
    void attachExperimentalCard(LinearLayout root) {
        LinearLayout c = card(act, root, "🧪 Experimental");
        TextView intro = text(act, 13, SUB, false);
        intro.setText("Experimental features, may be buggy.");
        intro.setPadding(0, 0, 0, dp(act, 4));
        c.addView(intro);

        // Scanner frame rate: Stock / Boost / Max, resolved against the attached scanner (FpsChoice)
        fpsTitle = label(act, "Scanner frame-rate override");
        fpsTitle.setPadding(0, dp(act, 8), 0, dp(act, 2));
        c.addView(fpsTitle);
        fpsGroup = new RadioGroup(act);
        for (String mode : new String[]{FpsChoice.STOCK, FpsChoice.BOOST, FpsChoice.MAX}) {
            RadioButton rb = new RadioButton(act);
            rb.setId(View.generateViewId());
            rb.setTag(mode);
            rb.setTextColor(TEXT);
            rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            rb.setButtonTintList(ColorStateList.valueOf(BLUE));
            rb.setPadding(dp(act, 4), dp(act, 6), 0, dp(act, 6));
            fpsGroup.addView(rb);
        }
        fpsGroup.setOnCheckedChangeListener((g, id) -> {
            if (fpsUpdating || id == View.NO_ID) return;
            View rb = g.findViewById(id);
            if (rb != null && rb.getTag() != null) setFpsMode((String) rb.getTag());
        });
        c.addView(fpsGroup);
        fpsNote = text(act, 13, SUB, false);
        c.addView(fpsNote);

        Switch big = new Switch(act);
        big.setText("Larger USB transfers\n"
                + "Reads about 128 KB per USB transfer instead of one small video payload, "
                + "so the phone's USB controller handles ~8–10× fewer transfers (on by default on Android 9+; "
                + "turn off only if a phone's USB controller has trouble with large transfers). Applies on next stream.");
        big.setTextColor(SUB);
        big.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        big.setChecked(act.getSharedPreferences("bridge", Context.MODE_PRIVATE)
                .getBoolean(Bridge.PREF_BIG_USB_XFERS, BridgeConfig.DEFAULT_BIG_USB_XFERS));
        big.setOnCheckedChangeListener((v, on) -> {
            act.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putBoolean(Bridge.PREF_BIG_USB_XFERS, on).apply();
            BLog.log("big_usb_xfers_set", "on", on);
        });
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bl.topMargin = dp(act, 12);
        c.addView(big, bl);

        // Scanner compatibility overrides: zero-adb profile picker + custom scanners.json import
        TextView compatTitle = label(act, "Scanner compatibility (other / new Orbbec scanners)");
        compatTitle.setPadding(0, dp(act, 14), 0, dp(act, 4));
        c.addView(compatTitle);
        modelOverrideLine = text(act, 13, SUB, false);
        c.addView(modelOverrideLine);
        modelOverrideBtn = button(act, "Choose scanner profile…");
        modelOverrideBtn.setOnClickListener(v -> openModelOverridePicker());
        LinearLayout.LayoutParams mol = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mol.topMargin = dp(act, 6);
        c.addView(modelOverrideBtn, mol);

        customScannersLine = text(act, 13, SUB, false);
        customScannersLine.setPadding(0, dp(act, 10), 0, 0);
        c.addView(customScannersLine);
        LinearLayout csRow = new LinearLayout(act);
        csRow.setOrientation(LinearLayout.HORIZONTAL);
        csRow.setGravity(Gravity.CENTER_VERTICAL);
        importScannersBtn = button(act, "Import scanners.json");
        importScannersBtn.setOnClickListener(v -> openImportScanners());
        csRow.addView(importScannersBtn);
        resetScannersBtn = button(act, "Reset");
        resetScannersBtn.setVisibility(View.GONE);
        resetScannersBtn.setOnClickListener(v -> confirmResetCustomScanners());
        csRow.addView(resetScannersBtn, wrapLeft(dp(act, 8)));
        LinearLayout.LayoutParams csl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        csl.topMargin = dp(act, 6);
        c.addView(csRow, csl);

        buildP2pEditorView();
    }

    void dismiss() {
        AlertDialog ed = editorDialog;
        editorDialog = null;
        if (ed != null) try { if (ed.isShowing()) ed.dismiss(); } catch (Exception ignored) { }
        AlertDialog pd = pickerDialog;
        pickerDialog = null;
        if (pd != null) try { if (pd.isShowing()) pd.dismiss(); } catch (Exception ignored) { }
    }

    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_IMPORT_SCANNERS && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            importScannersFromUri(data.getData());
        }
    }

    /**
     * Saves the scanner frame-rate mode (stream_map.json "fps_mode") and drops any test "fps_floor" so the choice
     * wins. Creality Scan picks it up on its next connection, even while the bridge runs.
     */
    void setFpsMode(String mode) {
        String m = FpsChoice.normalize(mode);
        BLog.log("fps_mode_set", "mode", m, "bridge_running", BridgeService.current() != null);
        Object v = FpsChoice.STOCK.equals(m) ? null : m;
        Bridge b = BridgeService.current();
        if (b != null) {
            try {
                host.saveExec().execute(() -> { b.putStreamMap("fps_floor", null); b.putStreamMap("fps_mode", v); });
            } catch (RejectedExecutionException ignored) { }
        } else {
            host.putStreamMapOffline("fps_floor", null);
            host.putStreamMapOffline("fps_mode", v);
        }
        fpsKey = "";
        h.postDelayed(host::requestRefresh, 150);
    }

    /** Labels with the attached scanner's rates, and the saved mode checked; rebuilt only when something changes. */
    void refreshFps(Dash.Snap s) {
        FpsChoice c = s.fpsChoice;
        String saved = s.fpsMode;
        String[] label = new String[3];
        boolean[] offered = {true, c == null || c.boost > 0, c == null || c.max > 0};
        if (c == null) {
            label[0] = "Stock: " + STOCK_NOTE;
            label[1] = "Boost: " + BOOST_NOTE;
            label[2] = "Max: " + MAX_LINK;
        } else {
            label[0] = "Stock · " + (c.stock > 0 ? c.stock + " fps · ~" + c.mbps(c.stock) + " Mbit/s · " : "") + STOCK_NOTE;
            label[1] = "Boost · " + c.boost + " fps · ~" + c.mbps(c.boost) + " Mbit/s · " + BOOST_NOTE;
            label[2] = "Max · " + c.max + " fps · ~" + c.mbps(c.max) + " Mbit/s · " + MAX_LINK;
        }
        boolean none = c != null && c.max == 0 && c.boost == 0;
        boolean locked = s.pcs > 0;
        String note = c == null ? "Actual rates show once the scanner is connected and the bridge is running."
                : none ? "This scanner already streams at its top rate."
                : locked ? "Creality Scan is connected. Close it to change the frame rate."
                : "Applies the next time Creality Scan connects. The bridge can keep running.";
        if (c != null && c.width > 0 && !s.fpsOthers.isEmpty()) note = note + "\n" + FpsChoice.othersNote(c, s.fpsOthers);
        fpsTitle.setText(locked ? "Scanner frame-rate override (close Creality Scan to change)" : "Scanner frame-rate override");
        String key = saved + "|" + String.join("|", label) + "|" + offered[1] + offered[2] + "|" + note + "|" + locked;
        if (key.equals(fpsKey)) return;
        fpsKey = key;
        fpsNote.setText(note);
        String effective = c == null ? FpsChoice.normalize(saved) : c.effective(saved);
        fpsUpdating = true;
        for (int i = 0; i < 3; i++) {
            RadioButton rb = (RadioButton) fpsGroup.getChildAt(i);
            rb.setText(label[i]);
            show(rb, offered[i]);
            rb.setEnabled(!locked);
            rb.setAlpha(locked && !rb.getTag().equals(effective) ? 0.4f : 1f);
            if (rb.getTag().equals(effective)) rb.setChecked(true);
        }
        fpsUpdating = false;
    }

    void refreshCompat(Dash.Snap s, boolean running, boolean locked) {
        if (modelOverrideLine == null) return;
        boolean hasOv = s.modelOverride != null && !s.modelOverride.isEmpty();
        setTextIfChanged(modelOverrideLine, hasOv
                ? "Profile override: " + s.modelOverrideName + " (" + s.modelOverride + ") — used instead of USB PID"
                : "Profile: Auto (matches USB PID, with UVC auto-detection for unknown scanners)");
        modelOverrideLine.setTextColor(hasOv ? AMBER : SUB);
        boolean steadyRunning = running && !BridgeService.switching();
        modelOverrideBtn.setEnabled(!locked);
        modelOverrideBtn.setAlpha(locked ? 0.4f : 1f);
        setTextIfChanged(modelOverrideBtn, steadyRunning ? "Choose scanner profile… (stop bridge first)"
                : locked ? "Choose scanner profile… (one moment…)" : "Choose scanner profile…");

        setTextIfChanged(customScannersLine, s.hasCustomScanners
                ? "Custom scanners.json active (merged over built-in scanner table)"
                : "Built-in scanner table active. Import a custom scanners.json to add or tune a model without adb.");
        customScannersLine.setTextColor(s.hasCustomScanners ? TEXT : SUB);
        importScannersBtn.setEnabled(!locked);
        importScannersBtn.setAlpha(locked ? 0.4f : 1f);
        show(resetScannersBtn, s.hasCustomScanners);
        resetScannersBtn.setEnabled(!locked);
        resetScannersBtn.setAlpha(locked ? 0.4f : 1f);
    }

    // ------------------------------------------------------------------ Wi-Fi Direct credential editor
    private void buildP2pEditorView() {
        p2pEditor = new LinearLayout(act);
        p2pEditor.setOrientation(LinearLayout.VERTICAL);
        p2pEditor.setPadding(dp(act, 24), dp(act, 4), dp(act, 24), 0);
        p2pEditor.addView(label(act, "Name (Android requires the " + P2pGroup.PREFIX + " prefix)"));
        LinearLayout nr = new LinearLayout(act);
        nr.setGravity(Gravity.CENTER_VERTICAL);
        TextView pre = text(act, 18, SUB, false);
        pre.setTypeface(Typeface.MONOSPACE);
        pre.setText(P2pGroup.PREFIX);
        nr.addView(pre);
        editSlug = edit(act, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        nr.addView(editSlug, weight(1));
        p2pEditor.addView(nr);
        p2pEditor.addView(label(act, "Password (8–63 characters)"));
        editPass = edit(act, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        p2pEditor.addView(editPass);
        editPreview = text(act, 14, TEXT, false);
        editPreview.setPadding(0, dp(act, 6), 0, 0);
        p2pEditor.addView(editPreview);
        editError = text(act, 14, RED, false);
        p2pEditor.addView(editError);
        TextWatcher w = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable e) { validateEditor(); }
        };
        editSlug.addTextChangedListener(w);
        editPass.addTextChangedListener(w);
        TextView note = text(act, 13, SUB, false);
        note.setText("The PC must re-join with the new name/password afterwards.");
        note.setPadding(0, dp(act, 6), 0, 0);
        p2pEditor.addView(note);
    }

    /** Wi-Fi Direct name/password in a dialog; reads/writes credentials off the UI thread. */
    void openP2pEditor() {
        if (editorOpening || (editorDialog != null && editorDialog.isShowing())) return;
        if (host.isBridgeBusyOrRunning()) {
            Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "change Wi-Fi Direct settings"), Toast.LENGTH_SHORT).show();
            return;
        }
        editorOpening = true;
        try {
            host.idleSampler().execute(() -> {
                String[] cr;
                try {
                    cr = host.p2pAccess().credentials();
                } catch (RuntimeException e) {
                    h.post(() -> editorOpening = false);
                    throw e;
                }
                h.post(() -> {
                    editorOpening = false;
                    if (act.isFinishing() || act.isDestroyed() || host.isBridgeBusyOrRunning()) return;
                    if (editorDialog != null && editorDialog.isShowing()) return;
                    editSlug.setText(P2pGroup.slugOf(cr[0]));
                    editPass.setText(cr[1] != null ? cr[1] : "");
                    validateEditor();
                    if (p2pEditor.getParent() != null) ((ViewGroup) p2pEditor.getParent()).removeView(p2pEditor);
                    ScrollView sv = new ScrollView(act);
                    sv.addView(p2pEditor);
                    AlertDialog d = new AlertDialog.Builder(act)
                            .setTitle("Wi-Fi Direct settings")
                            .setView(sv)
                            .setPositiveButton("Save", null)
                            .setNegativeButton("Cancel", null)
                            .create();
                    editorDialog = d;
                    host.trackDialog(d, () -> {
                        sv.removeView(p2pEditor);
                        if (editorDialog == d) editorDialog = null;
                    });
                    d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE)
                            .setOnClickListener(v -> saveEditor(d)));
                    Widgets.showStyled(d);
                });
            });
        } catch (RejectedExecutionException ignored) {
            editorOpening = false;
        }
    }

    private boolean validateEditor() {
        String slug = editSlug.getText().toString().trim(), pass = editPass.getText().toString();
        editPreview.setText("Full name: " + P2pGroup.PREFIX + slug);
        String err = P2pGroup.checkSlug(slug);
        if (err == null) err = P2pGroup.checkPassphrase(pass);
        editError.setText(err == null ? "" : err);
        editError.setVisibility(err == null ? View.GONE : View.VISIBLE);
        return err == null;
    }

    private void saveEditor(AlertDialog d) {
        if (host.isBridgeBusyOrRunning()) {
            Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "change Wi-Fi Direct settings"), Toast.LENGTH_SHORT).show();
            try { d.dismiss(); } catch (Exception ignored) { }
            return;
        }
        if (!validateEditor()) return;
        Button pos = d.getButton(AlertDialog.BUTTON_POSITIVE);
        if (pos != null) pos.setEnabled(false);
        String slug = editSlug.getText().toString().trim(), pass = editPass.getText().toString();
        host.noteSaveStarted();
        host.pendingSaves().incrementAndGet();
        try {
            host.saveExec().execute(() -> {
                String err;
                try {
                    err = host.p2pAccess().setCredentials(slug, pass);
                } finally {
                    host.pendingSaves().decrementAndGet();
                }
                h.post(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (err != null) {
                        if (pos != null) pos.setEnabled(true);
                        editError.setText(err);
                        editError.setVisibility(View.VISIBLE);
                        return;
                    }
                    try { d.dismiss(); } catch (Exception ignored) { }
                    Toast.makeText(act, "Saved: " + P2pGroup.PREFIX + slug, Toast.LENGTH_SHORT).show();
                    host.requestRefresh();
                });
            });
        } catch (RejectedExecutionException ignored) {
            host.pendingSaves().decrementAndGet();
            if (pos != null) pos.setEnabled(true);
        }
    }

    // ------------------------------------------------------------------ scanner profile & custom scanners.json
    private void openModelOverridePicker() {
        if (pickerOpening || (pickerDialog != null && pickerDialog.isShowing())) return;
        if (host.isBridgeBusyOrRunning()) {
            Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "change the scanner profile"), Toast.LENGTH_SHORT).show();
            return;
        }
        pickerOpening = true;
        try {
            host.idleSampler().execute(() -> {
                List<ScannerModel.Choice> choices;
                String[] labels;
                int checked = 0;
                try {
                    JSONObject doc = ScannerModel.loadDocument(act, act.getFilesDir());
                    choices = ScannerModel.selectableModels(doc);
                    String cur = ScannerModel.readModelPidOverride(act.getFilesDir());
                    labels = new String[choices.size() + 1];
                    labels[0] = "Auto (match scanner USB PID)";
                    for (int i = 0; i < choices.size(); i++) {
                        ScannerModel.Choice ch = choices.get(i);
                        labels[i + 1] = ch.name + " (" + ch.key + ")" + ("verified".equals(ch.status) ? " · verified" : "");
                        if (ch.key.equals(cur)) checked = i + 1;
                    }
                } catch (RuntimeException e) {
                    h.post(() -> pickerOpening = false);
                    throw e;
                }
                final int sel = checked;
                final List<ScannerModel.Choice> finalChoices = choices;
                final String[] finalLabels = labels;
                h.post(() -> {
                    pickerOpening = false;
                    if (act.isFinishing() || act.isDestroyed() || host.isBridgeBusyOrRunning()) return;
                    if (pickerDialog != null && pickerDialog.isShowing()) return;
                    AlertDialog d = new AlertDialog.Builder(act)
                            .setTitle("Scanner profile override")
                            .setSingleChoiceItems(finalLabels, sel, (dlg, which) -> {
                                if (host.isBridgeBusyOrRunning()) {
                                    try { dlg.dismiss(); } catch (Exception ignored) { }
                                    Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "change the scanner profile"), Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                String pid = which == 0 ? null : finalChoices.get(which - 1).key;
                                String pickedName = which == 0 ? "Auto" : finalChoices.get(which - 1).name;
                                Dash.invalidateIdlePlug();
                                BLog.log("model_pid_override_set", "pid", pid == null ? "auto" : pid);
                                host.putStreamMapOffline("model_pid", pid);
                                try { dlg.dismiss(); } catch (Exception ignored) { }
                                Toast.makeText(act, pid == null ? "Scanner profile set to Auto"
                                        : "Profile override: " + pickedName + " (" + pid + ")", Toast.LENGTH_SHORT).show();
                            })
                            .setNegativeButton("Cancel", null)
                            .create();
                    pickerDialog = d;
                    host.trackDialog(d, () -> { if (pickerDialog == d) pickerDialog = null; });
                    Widgets.showStyled(d);
                });
            });
        } catch (RejectedExecutionException ignored) {
            pickerOpening = false;
        }
    }

    @SuppressWarnings("deprecation")
    private void openImportScanners() {
        if (host.isBridgeBusyOrRunning()) {
            Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "import scanners.json"), Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/json", "text/plain", "application/octet-stream"});
        try {
            act.startActivityForResult(i, REQ_IMPORT_SCANNERS);
        } catch (RuntimeException e) {
            Toast.makeText(act, "No file picker available on this device", Toast.LENGTH_LONG).show();
        }
    }

    private void importScannersFromUri(Uri uri) {
        if (host.isBridgeBusyOrRunning()) {
            Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "import scanners.json"), Toast.LENGTH_SHORT).show();
            return;
        }
        host.noteSaveStarted();
        host.pendingSaves().incrementAndGet();
        try {
            host.saveExec().execute(() -> {
                try {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (InputStream in = act.getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException("Could not open selected file");
                        byte[] buf = new byte[8192];
                        int n, total = 0;
                        while ((n = in.read(buf)) > 0) {
                            total += n;
                            if (total > ScannerModel.MAX_OVERRIDE_BYTES)
                                throw new IllegalArgumentException("File is too large (max " + (ScannerModel.MAX_OVERRIDE_BYTES / 1024) + " KB)");
                            out.write(buf, 0, n);
                        }
                    }
                    byte[] bytes = out.toByteArray();
                    String raw = new String(bytes, StandardCharsets.UTF_8);
                    String err = ScannerModel.validateOverrideJson(raw, ScannerModel.loadBundledDocument(act), false);
                    if (err != null) {
                        h.post(() -> {
                            if (!act.isFinishing() && !act.isDestroyed())
                                Toast.makeText(act, "Invalid scanners.json: " + err, Toast.LENGTH_LONG).show();
                        });
                        return;
                    }
                    File dst = new File(act.getFilesDir(), ScannerModel.LOCAL);
                    Bridge.writeFileAtomic(dst, bytes);
                    Dash.invalidateIdlePlug();
                    BLog.log("scanners_override_imported", "bytes", bytes.length);
                    h.post(() -> {
                        if (act.isFinishing() || act.isDestroyed()) return;
                        Toast.makeText(act, "Custom scanners.json loaded (" + bytes.length + " B)", Toast.LENGTH_SHORT).show();
                        host.requestRefresh();
                    });
                } catch (Throwable e) {
                    if (e instanceof Error && !(e instanceof StackOverflowError || e instanceof OutOfMemoryError)) throw (Error) e;
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    h.post(() -> {
                        if (!act.isFinishing() && !act.isDestroyed())
                            Toast.makeText(act, "Import failed: " + msg, Toast.LENGTH_LONG).show();
                    });
                } finally {
                    host.pendingSaves().decrementAndGet();
                }
            });
        } catch (RejectedExecutionException ignored) {
            host.pendingSaves().decrementAndGet();
        }
    }

    private void confirmResetCustomScanners() {
        if (host.isBridgeBusyOrRunning()) {
            Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "reset scanners.json"), Toast.LENGTH_SHORT).show();
            return;
        }
        AlertDialog d = new AlertDialog.Builder(act)
                .setTitle("Remove custom scanners.json?")
                .setMessage("CR-ROAR will return to its built-in scanner model table.")
                .setPositiveButton("Remove", (dlg, w) -> {
                    if (host.isBridgeBusyOrRunning()) {
                        Toast.makeText(act, MainActivity.lockedNote(host.isBridgeRunningSteady(), "reset scanners.json"), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    host.noteSaveStarted();
                    host.pendingSaves().incrementAndGet();
                    try {
                        host.saveExec().execute(() -> {
                            try {
                                File f = new File(act.getFilesDir(), ScannerModel.LOCAL);
                                boolean ok = !f.exists() || f.delete();
                                Dash.invalidateIdlePlug();
                                BLog.log("scanners_override_removed", "ok", ok);
                                h.post(() -> {
                                    if (act.isFinishing() || act.isDestroyed()) return;
                                    Toast.makeText(act, ok ? "Returned to built-in scanners.json" : "Could not remove file", Toast.LENGTH_SHORT).show();
                                    host.requestRefresh();
                                });
                            } finally {
                                host.pendingSaves().decrementAndGet();
                            }
                        });
                    } catch (RejectedExecutionException ignored) {
                        host.pendingSaves().decrementAndGet();
                    }
                })
                .setNegativeButton("Cancel", null)
                .create();
        host.trackDialog(d);
        Widgets.showStyled(d);
    }
}
