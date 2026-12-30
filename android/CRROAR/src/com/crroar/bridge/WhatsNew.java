package com.crroar.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * "What's new": release notes for the latest version only, shown after an update or from the dashboard footer.
 */
final class WhatsNew {
    private WhatsNew() {}

    enum Result { FIRST_RUN, SHOWN, NONE }

    private static final String K_SEEN = "seen_version_code";
    private static final java.util.concurrent.atomic.AtomicBoolean showingAll = new java.util.concurrent.atomic.AtomicBoolean();
    private static java.lang.ref.WeakReference<AlertDialog> activeAllDialog;

    /**
     * Call once per fresh launch. First run (or the first run of a build that has this feature) records the version
     * and shows nothing; a higher versionCode than last time shows the latest version's notes.
     */
    static Result maybeShowAfterUpdate(Activity a) {
        SharedPreferences p = a.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        int seen = p.getInt(K_SEEN, -1);
        int cur = AppVersion.CODE;
        if (seen == -1) {
            p.edit().putInt(K_SEEN, cur).apply();
            return Result.FIRST_RUN;
        }
        return showAfterUpdate(a) != null ? Result.SHOWN : Result.NONE;
    }

    /** Shows the update release notes dialog if versionCode increased (loads CHANGELOG off the UI thread). */
    static void showAfterUpdate(Activity a, java.util.function.Consumer<AlertDialog> onShown) {
        SharedPreferences p = a.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        int seen = p.getInt(K_SEEN, -1);
        int cur = AppVersion.CODE;
        if (seen == -1 || cur <= seen) {
            if (seen != cur) p.edit().putInt(K_SEEN, cur).apply();
            return;
        }
        final Context app = a.getApplicationContext();
        final int from = seen, to = cur;
        new Thread(() -> {
            List<Changelog.Entry> notes = Changelog.latestBetween(Changelog.load(app), from, to);
            BLog.log("whats_new", "from", from, "to", to, "entries", notes.size());
            if (notes.isEmpty()) {
                app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putInt(K_SEEN, to).apply();
                return;
            }
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                app.getSharedPreferences("bridge", Context.MODE_PRIVATE).edit().putInt(K_SEEN, to).apply();
                AlertDialog d = new AlertDialog.Builder(a)
                        .setTitle("What's new")
                        .setView(notesView(a, "Updated to CR-ROAR " + AppVersion.NAME + ".", notes))
                        .setPositiveButton("Got it", null)
                        .create();
                if (onShown != null) onShown.accept(d);
                Widgets.showStyled(d);
            });
        }, "whats-new-load").start();
    }

    /** Synchronous fallback (retained for callers/tests expecting an AlertDialog return). */
    static AlertDialog showAfterUpdate(Activity a) {
        SharedPreferences p = a.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        int seen = p.getInt(K_SEEN, -1);
        int cur = AppVersion.CODE;
        if (seen != cur) p.edit().putInt(K_SEEN, cur).apply();
        if (seen == -1 || cur <= seen) return null;
        List<Changelog.Entry> notes = Changelog.latestBetween(Changelog.load(a), seen, cur);
        BLog.log("whats_new", "from", seen, "to", cur, "entries", notes.size());
        if (notes.isEmpty()) return null;
        AlertDialog d = new AlertDialog.Builder(a)
                .setTitle("What's new")
                .setView(notesView(a, "Updated to CR-ROAR " + AppVersion.NAME + ".", notes))
                .setPositiveButton("Got it", null)
                .create();
        Widgets.showStyled(d);
        return d;
    }

    /** Latest version's release notes, from the dashboard footer (loads CHANGELOG off the UI thread). */
    static void showAll(Activity a, java.util.function.Consumer<AlertDialog> onShown) {
        AlertDialog existing = activeAllDialog != null ? activeAllDialog.get() : null;
        if (existing != null && existing.isShowing()) return;
        if (!showingAll.compareAndSet(false, true)) return;
        final Context app = a.getApplicationContext();
        new Thread(() -> {
            boolean handedOff = false;
            try {
                List<Changelog.Entry> notes = Changelog.latest(Changelog.load(app));
                if (!a.isFinishing() && !a.isDestroyed()) {
                    handedOff = true;
                    a.runOnUiThread(() -> {
                        showingAll.set(false);
                        if (a.isFinishing() || a.isDestroyed()) return;
                        AlertDialog cur = activeAllDialog != null ? activeAllDialog.get() : null;
                        if (cur != null && cur.isShowing()) return;
                        AlertDialog d = new AlertDialog.Builder(a)
                                .setTitle("What's new")
                                .setView(notesView(a, "CR-ROAR " + AppVersion.NAME + " · Remote Orbbec Android Relay.\n"
                                        + "Based on CR-BYOB by NickLD · MIT License.", notes))
                                .setPositiveButton("Close", null)
                                .create();
                        activeAllDialog = new java.lang.ref.WeakReference<>(d);
                        if (onShown != null) onShown.accept(d);
                        Widgets.showStyled(d);
                    });
                }
            } finally {
                if (!handedOff) showingAll.set(false);
            }
        }, "whats-new-all").start();
    }

    /** Latest version's release notes (synchronous helper). */
    static AlertDialog showAll(Activity a) {
        List<Changelog.Entry> notes = Changelog.latest(Changelog.load(a));
        AlertDialog d = new AlertDialog.Builder(a)
                .setTitle("What's new")
                .setView(notesView(a, "CR-ROAR " + AppVersion.NAME + " · Remote Orbbec Android Relay.\n"
                        + "Based on CR-BYOB by NickLD · MIT License.", notes))
                .setPositiveButton("Close", null)
                .create();
        Widgets.showStyled(d);
        return d;
    }

    /** Scrollable list of release notes: an optional header line, then per version a title and its notes. */
    static View notesView(Context c, String header, List<Changelog.Entry> entries) {
        LinearLayout col = new LinearLayout(c);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Widgets.dp(c, 22), Widgets.dp(c, 4), Widgets.dp(c, 22), Widgets.dp(c, 8));
        if (header != null) {
            TextView h = text(c, 14, Widgets.SUB);
            h.setText(header);
            col.addView(h);
        }
        if (entries.isEmpty()) {
            TextView t = text(c, 14, Widgets.SUB);
            t.setText("No release notes in this build.");
            t.setPadding(0, Widgets.dp(c, 12), 0, 0);
            col.addView(t);
        }
        for (Changelog.Entry e : entries) {
            TextView title = text(c, 17, Widgets.TEXT);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            SpannableStringBuilder sb = new SpannableStringBuilder(e.version);
            if (e.date != null) {
                int st = sb.length();
                sb.append("  ·  ").append(e.date);
                sb.setSpan(new ForegroundColorSpan(Widgets.SUB), st, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            title.setText(sb);
            title.setPadding(0, Widgets.dp(c, 16), 0, Widgets.dp(c, 4));
            col.addView(title);
            TextView body = text(c, 14, Widgets.TEXT);
            body.setLineSpacing(Widgets.dp(c, 2), 1f);
            body.setText(Markdown.render(c, e.body));
            col.addView(body);
        }
        ScrollView sv = new ScrollView(c);
        sv.addView(col);
        return sv;
    }

    private static TextView text(Context c, float sp, int color) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }
}
