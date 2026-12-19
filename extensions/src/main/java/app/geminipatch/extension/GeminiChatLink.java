package app.geminipatch.extension;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Adds a compact draggable button to Gemini's MainActivity with:
 * - Persistent searchable chat history (up to 300 chats, pin/star, rename, delete, import, Markdown export)
 * - In-app Gemini Web History viewer & live sync (gemini.google.com/app) with Refresh button
 * - One-tap open in app (WebView) or external browser, copy URL, and copy Markdown link
 * - Quick web shortcuts for Gems/Skills and Scheduled Actions
 */
public final class GeminiChatLink {
    private static final String TAG = "GeminiChatLink";
    private static final String PREFS = "gemini_chat_link_prefs";
    private static final String KEY_Y_FRACTION = "button_y_fraction";
    private static final String KEY_SAVED_CHATS = "saved_chats_v1";
    private static final String KEY_LAST_WEB_SYNC = "last_web_sync_ms";
    private static final String VIEW_TAG = "morphe_gemini_chat_link_btn";
    private static final String SPEED_PILL_TAG = "morphe_gemini_speed_pill";
    private static final String GEMINI_WEB_URL = "https://gemini.google.com/app";
    private static final int MAX_SAVED = 300;
    private static final String JS_BRIDGE_NAME = "MorpheGeminiHistory";

    private static final Pattern CHAT_ID_PATTERN = Pattern.compile("^c_([0-9a-fA-F]{12,32})$");
    private static final Pattern CHAT_URL_PATTERN = Pattern.compile("gemini\\.google\\.com/app/([0-9a-fA-F]{12,32})");
    private static final Pattern RAW_HEX_PATTERN = Pattern.compile("^([0-9a-fA-F]{12,32})$");

    private static final String SCRAPE_JS =
            "(function(){"
            + "try{"
            + "var out=[];var seen={};"
            + "var skip={\"new chat\":1,\"gemini\":1,\"gems\":1,\"gem manager\":1,\"settings\":1,\"activity\":1,\"help\":1,\"upgrade\":1,\"scheduled\":1,\"images\":1,\"students\":1,\"more\":1,\"notebooks\":1,\"all notebooks\":1,\"new notebook\":1,\"all\":1,\"pinned\":1};"
            + "var links=document.querySelectorAll('a[href*=\"/app/\"]');"
            + "for(var i=0;i<links.length;i++){"
            + "var a=links[i];var href=a.getAttribute('href')||'';"
            + "var m=href.match(/\\/app\\/([0-9a-fA-F]{12,32})(?:[\\/?#]|$)/);"
            + "if(!m)continue;"
            + "var id=m[1].toLowerCase();if(seen[id])continue;"
            + "var raw=(a.innerText||a.textContent||a.getAttribute('aria-label')||a.getAttribute('title')||'').replace(/\\s+/g,' ').trim();"
            + "if(!raw||skip[raw.toLowerCase()])continue;"
            + "if(raw.length>140)raw=raw.substring(0,140);"
            + "var pinned=false;"
            + "try{var p=a.closest('[data-test-id*=\"pinned\"],[aria-label*=\"Pinned\"]');if(p)pinned=true;}catch(e){}"
            + "seen[id]=1;out.push({id:id,title:raw,pinned:pinned});"
            + "}"
            + "if(window." + JS_BRIDGE_NAME + "&&window." + JS_BRIDGE_NAME + ".onChats){"
            + "window." + JS_BRIDGE_NAME + ".onChats(JSON.stringify(out));"
            + "}"
            + "return out.length;"
            + "}catch(err){return -1;}"
            + "})()";

    private static final Object LOCK = new Object();
    private static volatile String activeChatId = null;
    private static volatile boolean loadedFromPrefs = false;
    private static volatile Context appContext = null;
    private static volatile long lastWebSyncMs = 0L;
    private static final LinkedHashMap<String, ChatEntry> SAVED_CHATS = new LinkedHashMap<String, ChatEntry>();

    private static final class ChatEntry {
        final String id;
        String title;
        long updatedMs;
        boolean starred;
        boolean hasRealTitle;
        String source; // "web", "app", "manual", "active"

        ChatEntry(String id, String title, long updatedMs, boolean starred, boolean hasRealTitle, String source) {
            this.id = id;
            this.title = title;
            this.updatedMs = updatedMs;
            this.starred = starred;
            this.hasRealTitle = hasRealTitle;
            this.source = source != null ? source : "app";
        }
    }

    private GeminiChatLink() {}

    /** Backwards-compatible hook called reflectively from GeminiTaskHistory. */
    public static void recordHistory(String id, String title) {
        recordHistory(id, title, false);
    }

    /** Hook called reflectively from GeminiTaskHistory with pinned state. */
    public static void recordHistory(String id, String title, boolean pinned) {
        String hex = normalizeChatId(id);
        if (hex == null) hex = normalizeHex(id);
        if (hex == null) return;
        String cleanTitle = title != null ? title.trim() : "";
        boolean real = cleanTitle.length() > 0 && !isPlaceholderTitle(cleanTitle);
        String label = real ? cleanTitle : ("Chat " + shortId(hex));
        upsertChat(hex, label, real, real, pinned, "app");
    }

    /** Called reflectively from ConversationUpdateCompatibility on reply/history protobufs. */
    public static void recordFromProto(Object proto) {
        if (proto == null) return;
        try {
            String found = findChatId(proto, 0);
            if (found != null) {
                String hex = normalizeChatId(found);
                if (hex != null) {
                    activeChatId = hex;
                    // Never overwrite or bump real titled history entries with a placeholder id.
                    upsertChat(hex, "Chat " + shortId(hex), false, false, false, "active");
                }
            }
        } catch (RuntimeException ignored) {
            // Never disrupt response processing.
        }
    }

    /** Hooked at the end of MainActivity.onCreate(Bundle). */
    public static void attach(final Activity activity) {
        if (activity == null) return;
        appContext = activity.getApplicationContext();
        ensureLoaded(appContext);
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    installButton(activity);
                } catch (RuntimeException ignored) {
                    // Never crash MainActivity if view hierarchy differs.
                }
            }
        });
    }

    private static boolean isPlaceholderTitle(String title) {
        return title.startsWith("Chat ") && title.length() <= 14;
    }

    private static void ensureLoaded(Context context) {
        if (context == null || loadedFromPrefs) return;
        synchronized (LOCK) {
            if (loadedFromPrefs) return;
            loadedFromPrefs = true;
            try {
                SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                lastWebSyncMs = prefs.getLong(KEY_LAST_WEB_SYNC, 0L);
                String raw = prefs.getString(KEY_SAVED_CHATS, null);
                if (raw == null || raw.length() == 0) return;
                JSONArray arr = new JSONArray(raw);
                boolean hadPreloaded = !SAVED_CHATS.isEmpty();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = normalizeHex(o.optString("id", ""));
                    if (id == null) continue;
                    String title = o.optString("title", "Chat " + shortId(id));
                    long updated = o.optLong("ts", 0L);
                    boolean starred = o.optBoolean("star", false);
                    boolean hasReal = o.optBoolean("real", !isPlaceholderTitle(title));
                    String source = o.optString("src", "app");
                    ChatEntry existing = SAVED_CHATS.get(id);
                    if (existing != null) {
                        if (!existing.hasRealTitle && hasReal) {
                            existing.title = title;
                            existing.hasRealTitle = true;
                            existing.source = source;
                        }
                        if (starred && !existing.starred) existing.starred = true;
                        if (updated > existing.updatedMs) existing.updatedMs = updated;
                        continue;
                    }
                    SAVED_CHATS.put(id, new ChatEntry(id, title, updated, starred, hasReal, source));
                }
                if (hadPreloaded) {
                    persistLocked(context);
                }
                Log.i(TAG, "Loaded saved history count=" + SAVED_CHATS.size());
            } catch (JSONException | RuntimeException ignored) {
                // Keep empty cache if prefs cannot be parsed.
            }
        }
    }

    private static void persistLocked(Context context) {
        if (context == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (ChatEntry entry : SAVED_CHATS.values()) {
                JSONObject o = new JSONObject();
                o.put("id", entry.id);
                o.put("title", entry.title);
                o.put("ts", entry.updatedMs);
                o.put("star", entry.starred);
                o.put("real", entry.hasRealTitle);
                o.put("src", entry.source);
                arr.put(o);
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SAVED_CHATS, arr.toString())
                    .putLong(KEY_LAST_WEB_SYNC, lastWebSyncMs)
                    .apply();
        } catch (JSONException | RuntimeException ignored) {
            // Best-effort persistence only.
        }
    }

    private static void upsertChat(
            String hex,
            String title,
            boolean isRealTitle,
            boolean bumpTimestamp,
            boolean pinned,
            String source
    ) {
        Context ctx = appContext;
        if (ctx != null) ensureLoaded(ctx);
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            ChatEntry existing = SAVED_CHATS.get(hex);
            if (existing != null) {
                // Never overwrite a real title with a placeholder, and let manual/web titles win over empty app placeholders.
                if (isRealTitle && (!existing.hasRealTitle || !"manual".equals(existing.source))) {
                    existing.title = title;
                    existing.hasRealTitle = true;
                    if ("web".equals(source) || "manual".equals(source) || !"web".equals(existing.source)) {
                        existing.source = source;
                    }
                }
                if (pinned) {
                    existing.starred = true;
                }
                if (bumpTimestamp) {
                    existing.updatedMs = now;
                }
            } else {
                SAVED_CHATS.put(hex, new ChatEntry(hex, title, now, pinned, isRealTitle, source));
            }
            trimLocked();
            persistLocked(ctx);
        }
    }

    private static int mergeWebChats(Context ctx, String json) {
        if (json == null || json.length() == 0) return 0;
        ensureLoaded(ctx);
        int imported = 0;
        try {
            JSONArray arr = new JSONArray(json);
            synchronized (LOCK) {
                long baseNow = System.currentTimeMillis();
                // Iterate in reverse so top-of-sidebar items get slightly newer timestamps and keep exact web order.
                for (int i = arr.length() - 1; i >= 0; i--) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = normalizeHex(o.optString("id", ""));
                    if (id == null) continue;
                    String title = o.optString("title", "").trim();
                    if (title.length() == 0) continue;
                    boolean pinned = o.optBoolean("pinned", false);
                    long stamp = baseNow + (arr.length() - i);
                    ChatEntry existing = SAVED_CHATS.get(id);
                    if (existing != null) {
                        if (!"manual".equals(existing.source)) {
                            existing.title = title;
                            existing.hasRealTitle = true;
                            existing.source = "web";
                        }
                        if (pinned) existing.starred = true;
                        existing.updatedMs = stamp;
                    } else {
                        SAVED_CHATS.put(id, new ChatEntry(id, title, stamp, pinned, true, "web"));
                    }
                    imported++;
                }
                if (imported > 0) {
                    lastWebSyncMs = baseNow;
                    trimLocked();
                    persistLocked(ctx);
                }
            }
            Log.i(TAG, "Web sync imported count=" + imported);
        } catch (JSONException | RuntimeException ignored) {
            return 0;
        }
        return imported;
    }

    private static void trimLocked() {
        while (SAVED_CHATS.size() > MAX_SAVED) {
            String dropKey = null;
            boolean dropIsPlaceholder = false;
            long oldest = Long.MAX_VALUE;
            for (ChatEntry entry : SAVED_CHATS.values()) {
                if (entry.starred) continue;
                boolean isPh = !entry.hasRealTitle;
                if ((isPh && !dropIsPlaceholder)
                        || (isPh == dropIsPlaceholder && entry.updatedMs < oldest)) {
                    dropIsPlaceholder = isPh;
                    oldest = entry.updatedMs;
                    dropKey = entry.id;
                }
            }
            if (dropKey == null) {
                dropKey = SAVED_CHATS.keySet().iterator().next();
            }
            SAVED_CHATS.remove(dropKey);
        }
    }

    private static void installButton(final Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        View rootView = activity.findViewById(android.R.id.content);
        if (!(rootView instanceof FrameLayout)) return;
        final FrameLayout root = (FrameLayout) rootView;
        if (root.findViewWithTag(VIEW_TAG) != null) return;

        final int sizePx = dp(activity, 40);
        final int marginRightPx = dp(activity, 10);
        final SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int screenHeight = Math.max(dm.heightPixels, dp(activity, 640));
        float yFraction = prefs.getFloat(KEY_Y_FRACTION, 0.24f);
        int initialTop = clamp((int) (screenHeight * yFraction), dp(activity, 64),
                Math.max(dp(activity, 120), screenHeight - dp(activity, 140)));

        final TextView btn = new TextView(activity);
        btn.setTag(VIEW_TAG);
        btn.setText("\uD83D\uDD17");
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btn.setGravity(Gravity.CENTER);
        btn.setContentDescription("Gemini history and web sync");
        btn.setAlpha(0.80f);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.argb(222, 26, 28, 32));
        bg.setStroke(dp(activity, 1), Color.argb(140, 138, 180, 248));
        btn.setBackground(bg);
        btn.setElevation(dp(activity, 6));

        final FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(sizePx, sizePx);
        params.gravity = Gravity.TOP | Gravity.END;
        params.topMargin = initialTop;
        params.rightMargin = marginRightPx;
        root.addView(btn, params);

        final int pillW = dp(activity, 40);
        final int pillH = dp(activity, 20);
        final TextView speedPill = new TextView(activity);
        speedPill.setTag(SPEED_PILL_TAG);
        speedPill.setText(formatSpeed(getListenSpeed(activity)));
        speedPill.setTextColor(Color.rgb(210, 224, 252));
        speedPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        speedPill.setGravity(Gravity.CENTER);
        speedPill.setContentDescription("Gemini Listen playback speed");
        speedPill.setAlpha(0.78f);
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setCornerRadius(dp(activity, 10));
        pillBg.setColor(Color.argb(220, 26, 28, 32));
        pillBg.setStroke(dp(activity, 1), Color.argb(120, 138, 180, 248));
        speedPill.setBackground(pillBg);
        speedPill.setElevation(dp(activity, 5));

        final FrameLayout.LayoutParams pillParams = new FrameLayout.LayoutParams(pillW, pillH);
        pillParams.gravity = Gravity.TOP | Gravity.END;
        pillParams.topMargin = initialTop + sizePx + dp(activity, 4);
        pillParams.rightMargin = marginRightPx;
        root.addView(speedPill, pillParams);

        speedPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showListenSpeedDialog(activity, new Runnable() {
                    @Override public void run() {
                        speedPill.setText(formatSpeed(getListenSpeed(activity)));
                    }
                });
            }
        });

        final int touchSlop = dp(activity, 8);
        final Handler longPressHandler = new Handler(Looper.getMainLooper());
        btn.setOnTouchListener(new View.OnTouchListener() {
            float downRawY = 0f;
            int startTop = 0;
            boolean dragged = false;
            boolean longPressed = false;
            final Runnable longPressRunnable = new Runnable() {
                @Override
                public void run() {
                    if (!dragged) {
                        longPressed = true;
                        btn.setAlpha(1.0f);
                        String id = activeChatId;
                        if (id != null) {
                            copyChatUrl(activity, id, "Copied active chat link");
                        } else {
                            openWebHistoryDialog(activity, GEMINI_WEB_URL);
                        }
                    }
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY = event.getRawY();
                        startTop = params.topMargin;
                        dragged = false;
                        longPressed = false;
                        btn.setAlpha(1.0f);
                        longPressHandler.postDelayed(longPressRunnable, 500);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = event.getRawY() - downRawY;
                        if (Math.abs(dy) > touchSlop) {
                            dragged = true;
                            longPressHandler.removeCallbacks(longPressRunnable);
                            int maxTop = Math.max(dp(activity, 64), root.getHeight() - sizePx - pillH - dp(activity, 84));
                            int nextTop = clamp((int) (startTop + dy), dp(activity, 48), maxTop);
                            params.topMargin = nextTop;
                            btn.setLayoutParams(params);
                            pillParams.topMargin = nextTop + sizePx + dp(activity, 4);
                            speedPill.setLayoutParams(pillParams);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        longPressHandler.removeCallbacks(longPressRunnable);
                        btn.setAlpha(0.80f);
                        if (dragged) {
                            int h = Math.max(1, root.getHeight());
                            prefs.edit().putFloat(KEY_Y_FRACTION, (float) params.topMargin / (float) h).apply();
                        } else if (!longPressed && event.getActionMasked() == MotionEvent.ACTION_UP) {
                            showHistoryDialog(activity, btn);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private static List<ChatEntry> snapshotSorted() {
        List<ChatEntry> list = new ArrayList<ChatEntry>();
        synchronized (LOCK) {
            for (ChatEntry entry : SAVED_CHATS.values()) {
                list.add(new ChatEntry(entry.id, entry.title, entry.updatedMs, entry.starred, entry.hasRealTitle, entry.source));
            }
        }
        Collections.sort(list, new Comparator<ChatEntry>() {
            @Override
            public int compare(ChatEntry a, ChatEntry b) {
                if (a.starred != b.starred) return a.starred ? -1 : 1;
                if (a.hasRealTitle != b.hasRealTitle) return a.hasRealTitle ? -1 : 1;
                return Long.compare(b.updatedMs, a.updatedMs);
            }
        });
        return list;
    }

    /** Primary History Hub dialog with live Web Sync/Refresh button right at the top. */
    private static void showHistoryDialog(final Activity activity, final View buttonView) {
        ensureLoaded(activity);
        final List<ChatEntry> all = snapshotSorted();
        int realCount = 0;
        for (ChatEntry e : all) {
            if (e.hasRealTitle) realCount++;
        }

        final Dialog dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 19, 22));
        int pad = dp(activity, 12);

        // Top bar
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, dp(activity, 12), pad, dp(activity, 8));
        header.setBackgroundColor(Color.rgb(26, 28, 33));

        TextView titleView = new TextView(activity);
        titleView.setText("Gemini History (" + all.size() + ")");
        titleView.setTextColor(Color.WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(titleView, titleLp);

        Button webRefreshBtn = makeSmallButton(activity, "\u21BB Refresh Web", Color.rgb(42, 92, 168));
        webRefreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                openWebHistoryDialog(activity, GEMINI_WEB_URL);
            }
        });
        header.addView(webRefreshBtn);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("\u2715");
        closeBtn.setTextColor(Color.rgb(210, 214, 220));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        closeBtn.setPadding(dp(activity, 14), dp(activity, 4), dp(activity, 6), dp(activity, 4));
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        header.addView(closeBtn);
        root.addView(header);

        // Sync status subtitle
        TextView status = new TextView(activity);
        String syncNote = lastWebSyncMs > 0L
                ? ("Web synced " + formatTime(lastWebSyncMs) + " \u2022 " + realCount + " named")
                : "Tap \u21BB Refresh Web once to load all chats from gemini.google.com";
        status.setText(syncNote);
        status.setTextColor(Color.rgb(160, 170, 186));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setPadding(pad, dp(activity, 6), pad, dp(activity, 4));
        root.addView(status);

        // Active chat quick bar (if known)
        final String currentId = activeChatId;
        if (currentId != null) {
            LinearLayout activeBar = new LinearLayout(activity);
            activeBar.setOrientation(LinearLayout.HORIZONTAL);
            activeBar.setGravity(Gravity.CENTER_VERTICAL);
            activeBar.setPadding(pad, dp(activity, 4), pad, dp(activity, 6));
            activeBar.setBackgroundColor(Color.rgb(28, 34, 44));

            TextView activeLabel = new TextView(activity);
            activeLabel.setText("Current chat: " + shortId(currentId));
            activeLabel.setTextColor(Color.rgb(174, 203, 250));
            activeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            activeBar.addView(activeLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button copyBtn = makeSmallButton(activity, "Copy Link", Color.rgb(48, 54, 66));
            copyBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { copyChatUrl(activity, currentId, null); }
            });
            activeBar.addView(copyBtn);

            Button openBtn = makeSmallButton(activity, "Open", Color.rgb(48, 54, 66));
            LinearLayout.LayoutParams openLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            openLp.leftMargin = dp(activity, 6);
            openBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    showOpenChoiceDialog(activity, buttonView, currentId, "Chat " + shortId(currentId));
                }
            });
            activeBar.addView(openBtn, openLp);
            root.addView(activeBar);
        }

        // Search input
        final EditText search = new EditText(activity);
        search.setHint("Search chats (title or ID)...");
        search.setHintTextColor(Color.rgb(125, 132, 144));
        search.setTextColor(Color.WHITE);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setBackgroundColor(Color.rgb(34, 37, 43));
        search.setPadding(pad, dp(activity, 10), pad, dp(activity, 10));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchLp.setMargins(pad, dp(activity, 6), pad, dp(activity, 6));
        root.addView(search, searchLp);

        // Chat list
        final List<ChatEntry> filtered = new ArrayList<ChatEntry>(all);
        final ChatListAdapter adapter = new ChatListAdapter(activity, filtered);
        final ListView listView = new ListView(activity);
        listView.setAdapter(adapter);
        listView.setDividerHeight(dp(activity, 1));
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(listView, listLp);

        if (all.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No chats saved yet.\n\nTap \u21BB Refresh Web above to sign in once and fetch your full Gemini conversation history from gemini.google.com.");
            empty.setTextColor(Color.rgb(176, 182, 194));
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(activity, 24), dp(activity, 24), dp(activity, 24), dp(activity, 24));
            listView.setEmptyView(empty);
            root.addView(empty, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s != null ? s.toString().trim().toLowerCase(Locale.ROOT) : "";
                filtered.clear();
                for (ChatEntry entry : all) {
                    if (q.length() == 0
                            || entry.title.toLowerCase(Locale.ROOT).contains(q)
                            || entry.id.toLowerCase(Locale.ROOT).contains(q)) {
                        filtered.add(entry);
                    }
                }
                adapter.notifyDataSetChanged();
            }
        });

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < filtered.size()) {
                    ChatEntry selected = filtered.get(position);
                    activeChatId = selected.id;
                    dialog.dismiss();
                    showEntryActions(activity, buttonView, selected);
                }
            }
        });

        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < filtered.size()) {
                    dialog.dismiss();
                    showEntryActions(activity, buttonView, filtered.get(position));
                    return true;
                }
                return false;
            }
        });

        // Bottom tools strip
        LinearLayout footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(pad, dp(activity, 8), pad, dp(activity, 10));
        footer.setBackgroundColor(Color.rgb(26, 28, 33));

        Button addBtn = makeSmallButton(activity, "+ URL", Color.rgb(48, 54, 66));
        addBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showAddUrlDialog(activity, buttonView);
            }
        });
        footer.addView(addBtn, weightedButtonLp(dp(activity, 3)));

        final Button speedBtn = makeSmallButton(activity, "\uD83D\uDD0A " + formatSpeed(getListenSpeed(activity)), Color.rgb(54, 72, 102));
        speedBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showListenSpeedDialog(activity, new Runnable() {
                    @Override public void run() {
                        speedBtn.setText("\uD83D\uDD0A " + formatSpeed(getListenSpeed(activity)));
                    }
                });
            }
        });
        footer.addView(speedBtn, weightedButtonLp(dp(activity, 3)));

        Button moreBtn = makeSmallButton(activity, "Tools \u22EE", Color.rgb(48, 54, 66));
        moreBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                showToolsMenu(activity, buttonView, all.size());
            }
        });
        footer.addView(moreBtn, weightedButtonLp(dp(activity, 3)));

        Button browserBtn = makeSmallButton(activity, "Web \u2197", Color.rgb(48, 54, 66));
        browserBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openUrl(activity, GEMINI_WEB_URL); }
        });
        footer.addView(browserBtn, weightedButtonLp(dp(activity, 3)));

        root.addView(footer);
        dialog.setContentView(root);
        applyEdgeToEdgeInsets(dialog, root, header, footer, dp(activity, 12), dp(activity, 10), pad);
        dialog.show();
    }

    private static void showToolsMenu(final Activity activity, final View buttonView, int count) {
        final List<String> labels = new ArrayList<String>();
        final List<Runnable> actions = new ArrayList<Runnable>();

        labels.add("Listen playback speed (" + formatSpeed(getListenSpeed(activity)) + ")");
        actions.add(new Runnable() {
            @Override public void run() { showListenSpeedDialog(activity, null); }
        });
        labels.add("Open Gems / Skills on Web");
        actions.add(new Runnable() {
            @Override public void run() { openWebHistoryDialog(activity, "https://gemini.google.com/gems/view"); }
        });
        labels.add("Open Scheduled Actions on Web");
        actions.add(new Runnable() {
            @Override public void run() { openWebHistoryDialog(activity, "https://gemini.google.com/scheduled"); }
        });
        if (count > 0) {
            labels.add("Export saved history as Markdown");
            actions.add(new Runnable() {
                @Override public void run() { exportAllAsMarkdown(activity); }
            });
            labels.add("Clear placeholder (unnamed) entries");
            actions.add(new Runnable() {
                @Override
                public void run() {
                    int removed = clearPlaceholders(activity);
                    Toast.makeText(activity, "Removed " + removed + " unnamed entries", Toast.LENGTH_SHORT).show();
                    showHistoryDialog(activity, buttonView);
                }
            });
        }
        labels.add("Hide buttons until restart");
        actions.add(new Runnable() {
            @Override public void run() {
                if (buttonView != null) buttonView.setVisibility(View.GONE);
                View pill = findTaggedView(activity, SPEED_PILL_TAG);
                if (pill != null) pill.setVisibility(View.GONE);
            }
        });

        CharSequence[] items = labels.toArray(new CharSequence[labels.size()]);
        new AlertDialog.Builder(activity)
                .setTitle("Gemini History Tools")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { actions.get(which).run(); }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHistoryDialog(activity, buttonView); }
                })
                .show();
    }

    private static int clearPlaceholders(Context context) {
        int removed = 0;
        synchronized (LOCK) {
            List<String> drop = new ArrayList<String>();
            for (ChatEntry entry : SAVED_CHATS.values()) {
                if (!entry.hasRealTitle && !entry.starred) {
                    drop.add(entry.id);
                }
            }
            for (String key : drop) {
                SAVED_CHATS.remove(key);
                removed++;
            }
            if (removed > 0) persistLocked(context.getApplicationContext());
        }
        return removed;
    }

    /** In-app WebView dialog showing gemini.google.com with live Sync + Refresh controls. */
    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private static void openWebHistoryDialog(final Activity activity, final String startUrl) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        final Dialog dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar);

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final WebView webView;
        try {
            webView = new WebView(activity);
        } catch (Throwable unavailable) {
            Toast.makeText(activity, "WebView unavailable; opening in browser", Toast.LENGTH_SHORT).show();
            openUrl(activity, startUrl);
            return;
        }

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 19, 22));
        int pad = dp(activity, 8);

        // Toolbar
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(pad, dp(activity, 8), pad, dp(activity, 6));
        bar.setBackgroundColor(Color.rgb(26, 28, 33));

        Button savedBtn = makeSmallButton(activity, "\u2630 Saved", Color.rgb(48, 54, 66));
        bar.addView(savedBtn);

        Button refreshBtn = makeSmallButton(activity, "\u21BB Refresh", Color.rgb(42, 92, 168));
        LinearLayout.LayoutParams refLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        refLp.leftMargin = dp(activity, 6);
        bar.addView(refreshBtn, refLp);

        Button syncBtn = makeSmallButton(activity, "\u2193 Sync", Color.rgb(46, 125, 86));
        LinearLayout.LayoutParams syncLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        syncLp.leftMargin = dp(activity, 5);
        bar.addView(syncBtn, syncLp);

        final Button webSpeedBtn = makeSmallButton(activity, formatSpeed(getListenSpeed(activity)), Color.rgb(54, 72, 102));
        LinearLayout.LayoutParams spdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spdLp.leftMargin = dp(activity, 5);
        bar.addView(webSpeedBtn, spdLp);

        View spacer = new View(activity);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        Button extBtn = makeSmallButton(activity, "\u2197", Color.rgb(48, 54, 66));
        bar.addView(extBtn);

        TextView closeBtn = new TextView(activity);
        closeBtn.setText("\u2715");
        closeBtn.setTextColor(Color.rgb(220, 224, 230));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        closeBtn.setPadding(dp(activity, 12), dp(activity, 2), dp(activity, 6), dp(activity, 2));
        closeBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dialog.dismiss(); }
        });
        bar.addView(closeBtn);
        root.addView(bar);

        // Status line
        final TextView statusText = new TextView(activity);
        statusText.setText("Loading Gemini Web history...");
        statusText.setTextColor(Color.rgb(174, 203, 250));
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        statusText.setPadding(dp(activity, 10), dp(activity, 3), dp(activity, 10), dp(activity, 3));
        statusText.setBackgroundColor(Color.rgb(22, 24, 29));
        root.addView(statusText);

        // Progress bar
        final ProgressBar progress = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setIndeterminate(false);
        root.addView(progress, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 3)));

        // WebView setup
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setBackgroundColor(Color.rgb(18, 19, 22));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }
        try {
            String ua = ws.getUserAgentString();
            if (ua != null) {
                ua = ua.replace("; wv", "").replaceAll("Version/\\d+\\.\\d+\\s*", "");
                ws.setUserAgentString(ua);
            }
        } catch (RuntimeException ignored) {}

        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cm.setAcceptThirdPartyCookies(webView, true);
            }
        } catch (RuntimeException ignored) {}

        final AtomicBoolean manualSyncRequested = new AtomicBoolean(false);
        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void onChats(final String jsonArray) {
                final int saved = mergeWebChats(activity, jsonArray);
                final boolean notify = manualSyncRequested.getAndSet(false);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (saved > 0) {
                            statusText.setText("Synced " + saved + " chats from Gemini Web");
                            if (notify) {
                                Toast.makeText(activity, "Synced " + saved + " chats!", Toast.LENGTH_SHORT).show();
                            }
                        } else if (notify) {
                            statusText.setText("Open the Gemini menu/sidebar, then tap \u2193 Sync");
                            Toast.makeText(activity, "Open the Gemini sidebar first, then tap \u2193 Sync", Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, JS_BRIDGE_NAME);

        final Runnable runScrape = new Runnable() {
            @Override
            public void run() {
                try {
                    String url = webView.getUrl();
                    if (url != null && url.contains("gemini.google.com")) {
                        webView.evaluateJavascript(SCRAPE_JS, null);
                    }
                } catch (Throwable ignored) {}
            }
        };

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progress.setProgress(newProgress);
                progress.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                if (uri == null) return false;
                String scheme = uri.getScheme();
                String host = uri.getHost();
                if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
                    return true;
                }
                if (host != null && (host.endsWith("google.com") || host.endsWith("googleusercontent.com")
                        || host.endsWith("gstatic.com") || host.endsWith("youtube.com"))) {
                    return false;
                }
                openUrl(activity, uri.toString());
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        CookieManager.getInstance().flush();
                    }
                } catch (RuntimeException ignored) {}
                if (url != null && url.contains("accounts.google.")) {
                    statusText.setText("Sign in once to load your full Gemini history");
                } else if (url != null && url.contains("gemini.google.com")) {
                    String hex = extractAnyChatId(url);
                    if (hex != null) activeChatId = hex;
                    statusText.setText("Gemini Web ready \u2022 Open sidebar & tap \u2193 Sync to save list");
                    applyWebViewSpeed(webView, getListenSpeed(activity));
                    mainHandler.postDelayed(runScrape, 1800);
                    mainHandler.postDelayed(runScrape, 4500);
                }
            }
        });

        savedBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mainHandler.post(runScrape);
                dialog.dismiss();
                showHistoryDialog(activity, findButtonView(activity));
            }
        });

        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                statusText.setText("Refreshing Gemini Web history...");
                manualSyncRequested.set(true);
                String current = webView.getUrl();
                if (current != null && current.contains("gemini.google.com")) {
                    webView.reload();
                } else {
                    webView.loadUrl(GEMINI_WEB_URL);
                }
            }
        });

        syncBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                manualSyncRequested.set(true);
                statusText.setText("Scanning sidebar for chats...");
                mainHandler.post(runScrape);
            }
        });

        webSpeedBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showListenSpeedDialog(activity, new Runnable() {
                    @Override public void run() {
                        float sp = getListenSpeed(activity);
                        webSpeedBtn.setText(formatSpeed(sp));
                        applyWebViewSpeed(webView, sp);
                    }
                });
            }
        });

        extBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String current = webView.getUrl();
                openUrl(activity, current != null && current.length() > 0 ? current : startUrl);
            }
        });

        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, android.view.KeyEvent event) {
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK
                        && event.getAction() == android.view.KeyEvent.ACTION_UP
                        && webView.canGoBack()) {
                    webView.goBack();
                    return true;
                }
                return false;
            }
        });

        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                mainHandler.removeCallbacksAndMessages(null);
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        CookieManager.getInstance().flush();
                    }
                } catch (Throwable ignored) {}
                try {
                    webView.stopLoading();
                    ViewGroup parent = (ViewGroup) webView.getParent();
                    if (parent != null) parent.removeView(webView);
                    webView.destroy();
                } catch (Throwable ignored) {}
            }
        });

        root.addView(webView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        dialog.setContentView(root);
        applyEdgeToEdgeInsets(dialog, root, bar, null, dp(activity, 8), 0, pad);
        dialog.show();
        webView.loadUrl(startUrl);
    }

    /**
     * Prevents full-screen dialogs from overlapping the status bar, camera cutout,
     * navigation bar, or soft keyboard on Android 16 (edge-to-edge enforced).
     */
    @SuppressWarnings("deprecation")
    private static void applyEdgeToEdgeInsets(
            Dialog dialog,
            final View root,
            final View header,
            final View footer,
            final int headerBaseTop,
            final int footerBaseBottom,
            final int sideBase
    ) {
        final int barColor = Color.rgb(26, 28, 33);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            try {
                win.setStatusBarColor(barColor);
                win.setNavigationBarColor(barColor);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    win.setDecorFitsSystemWindows(false);
                    WindowInsetsController controller = win.getInsetsController();
                    if (controller != null) {
                        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        controller.setSystemBarsAppearance(0, mask);
                    }
                } else {
                    int flags = win.getDecorView().getSystemUiVisibility();
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    win.getDecorView().setSystemUiVisibility(flags);
                }
            } catch (RuntimeException ignored) {}
        }

        // Immediate fallback padding before the first WindowInsets dispatch (important on MIUI/HyperOS).
        final int fallbackTop = getSystemDimenPx(root.getContext(), "status_bar_height");
        final int fallbackBottom = getSystemDimenPx(root.getContext(), "navigation_bar_height");
        if (header != null && fallbackTop > 0) {
            header.setPadding(sideBase, headerBaseTop + fallbackTop, sideBase, header.getPaddingBottom());
        }
        if (footer != null && fallbackBottom > 0) {
            footer.setPadding(sideBase, footer.getPaddingTop(), sideBase, footerBaseBottom + fallbackBottom);
        } else if (fallbackBottom > 0) {
            root.setPadding(0, 0, 0, fallbackBottom);
        }

        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int top;
                int bottom;
                int left;
                int right;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    android.graphics.Insets sys = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    top = sys.top;
                    left = sys.left;
                    right = sys.right;
                    bottom = Math.max(sys.bottom, ime.bottom);
                } else {
                    top = insets.getSystemWindowInsetTop();
                    left = insets.getSystemWindowInsetLeft();
                    right = insets.getSystemWindowInsetRight();
                    bottom = insets.getSystemWindowInsetBottom();
                }
                if (header != null) {
                    header.setPadding(sideBase + left, headerBaseTop + top, sideBase + right, header.getPaddingBottom());
                }
                if (footer != null) {
                    footer.setPadding(sideBase + left, footer.getPaddingTop(), sideBase + right, footerBaseBottom + bottom);
                } else {
                    v.setPadding(left, header == null ? top : 0, right, bottom);
                }
                return insets;
            }
        });
        root.requestApplyInsets();
    }

    private static int getSystemDimenPx(Context context, String name) {
        try {
            int id = context.getResources().getIdentifier(name, "dimen", "android");
            return id > 0 ? context.getResources().getDimensionPixelSize(id) : 0;
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    private static void showOpenChoiceDialog(final Activity activity, final View buttonView, final String hexId, final String title) {
        final String[] options = new String[] {
                "Open in Gemini (Morphe)",
                "Open in browser",
                "Open in Gemini Web (in-app)",
                "Copy link"
        };
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setItems(options, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            openInGeminiMorpheApp(activity, hexId);
                        } else if (which == 1) {
                            openInBrowser(activity, buildUrl(hexId));
                        } else if (which == 2) {
                            openWebHistoryDialog(activity, buildUrl(hexId));
                        } else {
                            copyChatUrl(activity, hexId, null);
                        }
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHistoryDialog(activity, buttonView); }
                })
                .show();
    }

    private static float getListenSpeed(Context context) {
        try {
            Object val = Class.forName("app.geminipatch.extension.GeminiListenSpeed")
                    .getMethod("getSpeed", Context.class)
                    .invoke(null, context);
            if (val instanceof Float) return ((Float) val).floatValue();
        } catch (Throwable ignored) {}
        try {
            return context.getApplicationContext()
                    .getSharedPreferences("gemini_listen_speed_prefs", Context.MODE_PRIVATE)
                    .getFloat("speed_f", 1.0f);
        } catch (RuntimeException ignored) {
            return 1.0f;
        }
    }

    private static void setListenSpeed(Context context, float speed) {
        boolean handled = false;
        try {
            Class.forName("app.geminipatch.extension.GeminiListenSpeed")
                    .getMethod("setSpeed", Context.class, float.class)
                    .invoke(null, context, Float.valueOf(speed));
            handled = true;
        } catch (Throwable ignored) {}
        if (!handled) {
            try {
                context.getApplicationContext()
                        .getSharedPreferences("gemini_listen_speed_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putFloat("speed_f", speed)
                        .apply();
            } catch (RuntimeException ignored) {}
        }
    }

    private static String formatSpeed(float speed) {
        if (Math.abs(speed - Math.round(speed)) < 0.01f) {
            return String.format(Locale.US, "%dx", Integer.valueOf(Math.round(speed)));
        }
        if (Math.abs(speed * 10f - Math.round(speed * 10f)) < 0.05f) {
            return String.format(Locale.US, "%.1fx", Float.valueOf(speed));
        }
        return String.format(Locale.US, "%.2fx", Float.valueOf(speed));
    }

    private static void showListenSpeedDialog(final Activity activity, final Runnable onUpdated) {
        final float[] presets = new float[] { 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 2.5f, 3.0f };
        float current = getListenSpeed(activity);
        String[] labels = new String[presets.length];
        int checked = 1;
        for (int i = 0; i < presets.length; i++) {
            labels[i] = formatSpeed(presets[i]) + (Math.abs(presets[i] - 1.0f) < 0.01f ? " (Normal)" : "");
            if (Math.abs(presets[i] - current) < 0.05f) checked = i;
        }
        new AlertDialog.Builder(activity)
                .setTitle("Listen Playback Speed")
                .setSingleChoiceItems(labels, checked, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        float chosen = presets[which];
                        setListenSpeed(activity, chosen);
                        View pill = findTaggedView(activity, SPEED_PILL_TAG);
                        if (pill instanceof TextView) {
                            ((TextView) pill).setText(formatSpeed(chosen));
                        }
                        Toast.makeText(activity, "Listen speed: " + formatSpeed(chosen), Toast.LENGTH_SHORT).show();
                        if (onUpdated != null) onUpdated.run();
                        dialog.dismiss();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void applyWebViewSpeed(WebView webView, float speed) {
        if (webView == null) return;
        String js = "(function(r){try{"
                + "window.__morpheListenSpeed=r;"
                + "if(!window.__morpheSpeedHooked){"
                + "window.__morpheSpeedHooked=1;"
                + "var orig=HTMLMediaElement.prototype.play;"
                + "HTMLMediaElement.prototype.play=function(){"
                + "try{if(window.__morpheListenSpeed)this.playbackRate=window.__morpheListenSpeed;}catch(e){}"
                + "return orig.apply(this,arguments);};"
                + "}"
                + "var els=document.querySelectorAll('audio,video');"
                + "for(var i=0;i<els.length;i++){try{els[i].playbackRate=r;}catch(e){}}"
                + "}catch(e){}})(" + String.format(Locale.US, "%.2f", Float.valueOf(speed)) + ")";
        try {
            webView.evaluateJavascript(js, null);
        } catch (Throwable ignored) {}
    }

    private static View findTaggedView(Activity activity, String tag) {
        try {
            View content = activity.findViewById(android.R.id.content);
            return content != null ? content.findViewWithTag(tag) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static View findButtonView(Activity activity) {
        return findTaggedView(activity, VIEW_TAG);
    }

    private static void showEntryActions(final Activity activity, final View buttonView, final ChatEntry entry) {
        final String[] options = new String[] {
                "Open in Gemini (Morphe)",
                "Open in browser",
                "Open in Gemini Web (in-app)",
                "Copy link",
                "Copy as Markdown link",
                entry.starred ? "Unstar / unpin" : "Star / pin to top",
                "Rename",
                "Delete from backup"
        };
        new AlertDialog.Builder(activity)
                .setTitle(entry.title)
                .setItems(options, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        switch (which) {
                            case 0:
                                activeChatId = entry.id;
                                openInGeminiMorpheApp(activity, entry.id);
                                break;
                            case 1:
                                activeChatId = entry.id;
                                openInBrowser(activity, buildUrl(entry.id));
                                break;
                            case 2:
                                activeChatId = entry.id;
                                openWebHistoryDialog(activity, buildUrl(entry.id));
                                break;
                            case 3:
                                activeChatId = entry.id;
                                copyChatUrl(activity, entry.id, null);
                                break;
                            case 4:
                                activeChatId = entry.id;
                                copyMarkdownLink(activity, entry.id);
                                break;
                            case 5:
                                toggleStar(activity, entry.id);
                                showHistoryDialog(activity, buttonView);
                                break;
                            case 6:
                                showRenameDialog(activity, buttonView, entry);
                                break;
                            case 7:
                                deleteEntry(activity, entry.id);
                                showHistoryDialog(activity, buttonView);
                                break;
                            default:
                                break;
                        }
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHistoryDialog(activity, buttonView); }
                })
                .show();
    }

    private static void showAddUrlDialog(final Activity activity, final View buttonView) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 14);
        layout.setPadding(pad, dp(activity, 8), pad, 0);

        final EditText titleInput = new EditText(activity);
        titleInput.setHint("Title (optional)");
        titleInput.setSingleLine(true);
        layout.addView(titleInput);

        final EditText urlInput = new EditText(activity);
        urlInput.setHint("https://gemini.google.com/app/... or c_...");
        urlInput.setSingleLine(true);
        layout.addView(urlInput);

        new AlertDialog.Builder(activity)
                .setTitle("Add chat to history")
                .setView(layout)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String raw = urlInput.getText() != null ? urlInput.getText().toString().trim() : "";
                        String hex = extractAnyChatId(raw);
                        if (hex == null) {
                            Toast.makeText(activity, "Could not find a Gemini chat ID in that text.", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        String title = titleInput.getText() != null ? titleInput.getText().toString().trim() : "";
                        boolean real = title.length() > 0;
                        upsertChat(hex, real ? title : ("Chat " + shortId(hex)), real, true, false, "manual");
                        activeChatId = hex;
                        showHistoryDialog(activity, buttonView);
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHistoryDialog(activity, buttonView); }
                })
                .show();
    }

    private static void showRenameDialog(final Activity activity, final View buttonView, final ChatEntry entry) {
        final EditText input = new EditText(activity);
        input.setText(entry.title);
        input.setSingleLine(true);
        input.setSelection(input.getText().length());

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 14);
        layout.setPadding(pad, dp(activity, 8), pad, 0);
        layout.addView(input);

        new AlertDialog.Builder(activity)
                .setTitle("Rename chat")
                .setView(layout)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String newTitle = input.getText() != null ? input.getText().toString().trim() : "";
                        if (newTitle.length() > 0) {
                            synchronized (LOCK) {
                                ChatEntry target = SAVED_CHATS.get(entry.id);
                                if (target != null) {
                                    target.title = newTitle;
                                    target.hasRealTitle = true;
                                    target.source = "manual";
                                    persistLocked(activity.getApplicationContext());
                                }
                            }
                        }
                        showHistoryDialog(activity, buttonView);
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHistoryDialog(activity, buttonView); }
                })
                .show();
    }

    private static final class ChatListAdapter extends BaseAdapter {
        private final Context context;
        private final List<ChatEntry> items;

        ChatListAdapter(Context context, List<ChatEntry> items) {
            this.context = context;
            this.items = items;
        }

        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            TextView title;
            TextView meta;
            if (convertView instanceof LinearLayout) {
                row = (LinearLayout) convertView;
                title = (TextView) row.getChildAt(0);
                meta = (TextView) row.getChildAt(1);
            } else {
                row = new LinearLayout(context);
                row.setOrientation(LinearLayout.VERTICAL);
                int hPad = dp(context, 14);
                int vPad = dp(context, 10);
                row.setPadding(hPad, vPad, hPad, vPad);

                title = new TextView(context);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                title.setSingleLine(true);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                row.addView(title);

                meta = new TextView(context);
                meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                meta.setPadding(0, dp(context, 2), 0, 0);
                row.addView(meta);
            }
            ChatEntry entry = items.get(position);
            String prefix = entry.starred ? "\u2605 " : "";
            title.setText(prefix + entry.title);
            title.setTextColor(entry.hasRealTitle ? Color.WHITE : Color.rgb(160, 166, 176));
            String srcLabel = "web".equals(entry.source) ? "Web"
                    : ("manual".equals(entry.source) ? "Saved"
                    : ("active".equals(entry.source) ? "Recent ID" : "App"));
            meta.setText(srcLabel + " \u2022 " + shortId(entry.id) + " \u2022 " + formatTime(entry.updatedMs)
                    + "  (tap for options)");
            meta.setTextColor(Color.rgb(138, 148, 164));
            return row;
        }
    }

    private static Button makeSmallButton(Context context, String text, int color) {
        Button b = new Button(context);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setMinimumHeight(0);
        b.setMinHeight(0);
        b.setMinimumWidth(0);
        b.setMinWidth(0);
        b.setPadding(dp(context, 10), dp(context, 6), dp(context, 10), dp(context, 6));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(context, 8));
        bg.setColor(color);
        b.setBackground(bg);
        return b;
    }

    private static LinearLayout.LayoutParams weightedButtonLp(int marginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = marginPx;
        lp.rightMargin = marginPx;
        return lp;
    }

    private static String formatTime(long ms) {
        if (ms <= 0L) return "";
        long diff = System.currentTimeMillis() - ms;
        if (diff < 60_000L) return "just now";
        if (diff < 3_600_000L) return (diff / 60_000L) + "m ago";
        if (diff < 86_400_000L) return (diff / 3_600_000L) + "h ago";
        return new SimpleDateFormat("MMM d", Locale.US).format(new Date(ms));
    }

    private static void toggleStar(Context context, String id) {
        synchronized (LOCK) {
            ChatEntry target = SAVED_CHATS.get(id);
            if (target != null) {
                target.starred = !target.starred;
                persistLocked(context.getApplicationContext());
            }
        }
    }

    private static void deleteEntry(Context context, String id) {
        synchronized (LOCK) {
            SAVED_CHATS.remove(id);
            persistLocked(context.getApplicationContext());
        }
    }

    private static void copyMarkdownLink(Context context, String hexId) {
        String title = "Gemini chat " + shortId(hexId);
        synchronized (LOCK) {
            ChatEntry entry = SAVED_CHATS.get(hexId);
            if (entry != null && entry.title != null && entry.title.length() > 0) {
                title = entry.title.replace("[", "\\[").replace("]", "\\]");
            }
        }
        String md = "[" + title + "](" + buildUrl(hexId) + ")";
        copyText(context, "Gemini chat Markdown", md, "Copied Markdown link");
    }

    private static void exportAllAsMarkdown(Context context) {
        List<ChatEntry> list = snapshotSorted();
        StringBuilder sb = new StringBuilder();
        sb.append("# Gemini Saved Chat History\n\n");
        for (ChatEntry entry : list) {
            String safeTitle = entry.title.replace("[", "\\[").replace("]", "\\]");
            String star = entry.starred ? "\u2605 " : "";
            sb.append("- ").append(star).append("[").append(safeTitle).append("](").append(buildUrl(entry.id)).append(")\n");
        }
        copyText(context, "Gemini history backup", sb.toString(),
                "Copied " + list.size() + " chats as Markdown");
    }

    private static void copyChatUrl(Context context, String hexId, String customToast) {
        String url = buildUrl(hexId);
        copyText(context, "Gemini chat link", url, customToast != null ? customToast : ("Copied link: " + url));
    }

    private static void copyText(Context context, String label, String text, String toastMessage) {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
        }
        Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show();
    }

    /** Opens a chat natively inside this Gemini (Morphe) clone via its deep link handler. */
    private static void openInGeminiMorpheApp(Activity activity, String id) {
        String hex = normalizeChatId(id);
        if (hex == null) hex = normalizeHex(id);
        String pkg = activity.getPackageName();
        String[] candidates = new String[] {
                "https://gemini.google.com/app/" + (hex != null ? hex : id),
                "https://gemini.google.com/app/c_" + (hex != null ? hex : id)
        };
        android.content.pm.PackageManager pm = activity.getPackageManager();
        for (int i = 0; i < candidates.length; i++) {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(candidates[i]));
                intent.addCategory(Intent.CATEGORY_DEFAULT);
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.setPackage(pkg);
                android.content.pm.ResolveInfo ri = pm.resolveActivity(intent, 0);
                if (ri != null && ri.activityInfo != null) {
                    intent.setClassName(ri.activityInfo.packageName, ri.activityInfo.name);
                    intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    Log.i(TAG, "Opening chat natively via " + ri.activityInfo.name);
                    activity.startActivity(intent);
                    return;
                }
            } catch (RuntimeException failure) {
                Log.i(TAG, "Native deep link candidate[" + i + "] failed: " + failure.getClass().getSimpleName());
            }
        }
        Toast.makeText(activity, "This clone has no native chat deep link; opening in-app", Toast.LENGTH_LONG).show();
        openWebHistoryDialog(activity, buildUrl(hex != null ? hex : id));
    }

    /** Opens a URL in an actual web browser, skipping Google/Gemini app link handlers. */
    private static void openInBrowser(Context context, String url) {
        try {
            android.content.pm.PackageManager pm = context.getPackageManager();
            Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
            probe.addCategory(Intent.CATEGORY_BROWSABLE);
            List<android.content.pm.ResolveInfo> browsers = pm.queryIntentActivities(probe, 0);
            String selfPkg = context.getPackageName();
            if (browsers != null) {
                for (android.content.pm.ResolveInfo ri : browsers) {
                    if (ri.activityInfo == null) continue;
                    String bp = ri.activityInfo.packageName;
                    if (bp == null || bp.equals(selfPkg)
                            || bp.equals("com.google.android.googlequicksearchbox")
                            || bp.equals("com.google.android.apps.bard")) {
                        continue;
                    }
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    intent.setPackage(bp);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(intent);
                    return;
                }
            }
        } catch (RuntimeException ignored) {}
        openUrl(context, url);
    }

    private static void openUrl(Context context, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (RuntimeException ignored) {
            copyText(context, "Gemini URL", url, "No browser found; copied link");
        }
    }

    public static String buildUrl(String id) {
        String hex = normalizeChatId(id);
        if (hex == null) hex = normalizeHex(id);
        return "https://gemini.google.com/app/" + (hex != null ? hex : id);
    }

    private static String extractAnyChatId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        String direct = normalizeChatId(trimmed);
        if (direct != null) return direct;
        String hex = normalizeHex(trimmed);
        if (hex != null) return hex;
        Matcher urlMatcher = CHAT_URL_PATTERN.matcher(trimmed);
        if (urlMatcher.find()) {
            return urlMatcher.group(1).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static String normalizeChatId(String raw) {
        if (raw == null) return null;
        Matcher m = CHAT_ID_PATTERN.matcher(raw.trim());
        if (m.matches()) {
            return m.group(1).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static String normalizeHex(String raw) {
        if (raw == null) return null;
        Matcher m = RAW_HEX_PATTERN.matcher(raw.trim());
        if (m.matches()) {
            return m.group(1).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private static String shortId(String hex) {
        return hex.length() > 8 ? hex.substring(0, 8) : hex;
    }

    private static String findChatId(Object obj, int depth) {
        if (obj == null || depth > 2) return null;
        if (obj instanceof String) {
            String s = (String) obj;
            return CHAT_ID_PATTERN.matcher(s).matches() ? s : null;
        }
        Class<?> cls = obj.getClass();
        String clsName = cls.getName();
        if (cls.isPrimitive() || cls.isArray() || clsName.startsWith("java.")
                || clsName.startsWith("android.") || clsName.startsWith("kotlin.")) {
            return null;
        }
        Field[] fields = cls.getDeclaredFields();
        int visited = 0;
        for (int i = 0; i < fields.length && visited < 24; i++) {
            Field f = fields[i];
            if (Modifier.isStatic(f.getModifiers())) continue;
            Class<?> ft = f.getType();
            if (ft.isPrimitive()) continue;
            visited++;
            try {
                f.setAccessible(true);
                Object val = f.get(obj);
                if (val instanceof String) {
                    String s = (String) val;
                    if (CHAT_ID_PATTERN.matcher(s).matches()) {
                        return s;
                    }
                } else if (depth < 2 && val != null && !(val instanceof Iterable)) {
                    String nested = findChatId(val, depth + 1);
                    if (nested != null) return nested;
                }
            } catch (IllegalAccessException | RuntimeException ignored) {
                // Skip inaccessible fields.
            }
        }
        return null;
    }

    private static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
