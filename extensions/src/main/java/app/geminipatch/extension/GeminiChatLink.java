package app.geminipatch.extension;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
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
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Adds a compact draggable button to Gemini's MainActivity with:
 * - Persistent local backup chat history (up to 200 chats, searchable, pin/star, rename, delete, import)
 * - One-tap copy link (https://gemini.google.com/app/<id>) and Markdown link export
 * - Quick browser shortcuts for full Web history, Gems/Skills, and Scheduled Actions
 */
public final class GeminiChatLink {
    private static final String TAG = "GeminiChatLink";
    private static final String PREFS = "gemini_chat_link_prefs";
    private static final String KEY_Y_FRACTION = "button_y_fraction";
    private static final String KEY_SAVED_CHATS = "saved_chats_v1";
    private static final String VIEW_TAG = "morphe_gemini_chat_link_btn";
    private static final int MAX_SAVED = 200;

    private static final Pattern CHAT_ID_PATTERN = Pattern.compile("^c_([0-9a-fA-F]{12,32})$");
    private static final Pattern CHAT_URL_PATTERN = Pattern.compile("gemini\\.google\\.com/app/([0-9a-fA-F]{12,32})");
    private static final Pattern RAW_HEX_PATTERN = Pattern.compile("^([0-9a-fA-F]{12,32})$");

    private static final Object LOCK = new Object();
    private static volatile String activeChatId = null;
    private static volatile boolean loadedFromPrefs = false;
    private static volatile Context appContext = null;
    private static final LinkedHashMap<String, ChatEntry> SAVED_CHATS = new LinkedHashMap<String, ChatEntry>();

    private static final class ChatEntry {
        final String id;
        String title;
        long updatedMs;
        boolean starred;
        boolean hasRealTitle;

        ChatEntry(String id, String title, long updatedMs, boolean starred, boolean hasRealTitle) {
            this.id = id;
            this.title = title;
            this.updatedMs = updatedMs;
            this.starred = starred;
            this.hasRealTitle = hasRealTitle;
        }
    }

    private GeminiChatLink() {}

    /** Called reflectively from GeminiTaskHistory when loading the history drawer. */
    public static void recordHistory(String id, String title) {
        String hex = normalizeChatId(id);
        if (hex == null) return;
        String cleanTitle = title != null ? title.trim() : "";
        boolean real = cleanTitle.length() > 0;
        String label = real ? cleanTitle : ("Chat " + shortId(hex));
        upsertChat(hex, label, real, true);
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
                    upsertChat(hex, "Chat " + shortId(hex), false, true);
                    Log.i(TAG, "Captured active chat id length=" + hex.length());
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

    private static void ensureLoaded(Context context) {
        if (context == null || loadedFromPrefs) return;
        synchronized (LOCK) {
            if (loadedFromPrefs) return;
            loadedFromPrefs = true;
            try {
                SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String raw = prefs.getString(KEY_SAVED_CHATS, null);
                if (raw == null || raw.length() == 0) return;
                JSONArray arr = new JSONArray(raw);
                boolean hadPreloaded = !SAVED_CHATS.isEmpty();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String id = normalizeHex(o.optString("id", ""));
                    if (id == null) continue;
                    if (SAVED_CHATS.containsKey(id)) continue;
                    String title = o.optString("title", "Chat " + shortId(id));
                    long updated = o.optLong("ts", 0L);
                    boolean starred = o.optBoolean("star", false);
                    boolean hasReal = o.optBoolean("real", false);
                    SAVED_CHATS.put(id, new ChatEntry(id, title, updated, starred, hasReal));
                }
                if (hadPreloaded) {
                    persistLocked(context);
                }
                Log.i(TAG, "Loaded saved backup history count=" + SAVED_CHATS.size());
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
                arr.put(o);
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_SAVED_CHATS, arr.toString())
                    .apply();
        } catch (JSONException | RuntimeException ignored) {
            // Best-effort persistence only.
        }
    }

    private static void upsertChat(String hex, String title, boolean isRealTitle, boolean bumpTimestamp) {
        Context ctx = appContext;
        if (ctx != null) ensureLoaded(ctx);
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            ChatEntry existing = SAVED_CHATS.get(hex);
            if (existing != null) {
                if (isRealTitle || !existing.hasRealTitle) {
                    existing.title = title;
                    existing.hasRealTitle = isRealTitle || existing.hasRealTitle;
                }
                if (bumpTimestamp) {
                    existing.updatedMs = now;
                }
            } else {
                SAVED_CHATS.put(hex, new ChatEntry(hex, title, now, false, isRealTitle));
            }
            trimLocked();
            persistLocked(ctx);
        }
    }

    private static void trimLocked() {
        while (SAVED_CHATS.size() > MAX_SAVED) {
            String dropKey = null;
            long oldest = Long.MAX_VALUE;
            for (ChatEntry entry : SAVED_CHATS.values()) {
                if (entry.starred) continue;
                if (entry.updatedMs < oldest) {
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

        final int sizePx = dp(activity, 38);
        final int marginRightPx = dp(activity, 10);
        final SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int screenHeight = Math.max(dm.heightPixels, dp(activity, 640));
        float yFraction = prefs.getFloat(KEY_Y_FRACTION, 0.24f);
        int initialTop = clamp((int) (screenHeight * yFraction), dp(activity, 64), Math.max(dp(activity, 120), screenHeight - dp(activity, 140)));

        final TextView btn = new TextView(activity);
        btn.setTag(VIEW_TAG);
        btn.setText("\uD83D\uDD17");
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btn.setGravity(Gravity.CENTER);
        btn.setContentDescription("Gemini history backup and chat links");
        btn.setAlpha(0.75f);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.argb(214, 32, 33, 36));
        bg.setStroke(dp(activity, 1), Color.argb(120, 255, 255, 255));
        btn.setBackground(bg);
        btn.setElevation(dp(activity, 6));

        final FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(sizePx, sizePx);
        params.gravity = Gravity.TOP | Gravity.END;
        params.topMargin = initialTop;
        params.rightMargin = marginRightPx;
        root.addView(btn, params);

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
                        showHubDialog(activity, btn);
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
                            int maxTop = Math.max(dp(activity, 64), root.getHeight() - sizePx - dp(activity, 80));
                            params.topMargin = clamp((int) (startTop + dy), dp(activity, 48), maxTop);
                            btn.setLayoutParams(params);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        longPressHandler.removeCallbacks(longPressRunnable);
                        btn.setAlpha(0.75f);
                        if (dragged) {
                            int h = Math.max(1, root.getHeight());
                            prefs.edit().putFloat(KEY_Y_FRACTION, (float) params.topMargin / (float) h).apply();
                        } else if (!longPressed && event.getActionMasked() == MotionEvent.ACTION_UP) {
                            onTap(activity, btn);
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private static void onTap(Activity activity, View buttonView) {
        String id = activeChatId;
        if (id != null) {
            copyChatUrl(activity, id, "Copied link (hold button for history & browser)");
            return;
        }
        showHubDialog(activity, buttonView);
    }

    private static void showHubDialog(final Activity activity, final View buttonView) {
        ensureLoaded(activity);
        final String currentId = activeChatId;
        int count;
        synchronized (LOCK) {
            count = SAVED_CHATS.size();
        }

        final List<String> labels = new ArrayList<String>();
        final List<Runnable> actions = new ArrayList<Runnable>();

        if (currentId != null) {
            labels.add("Copy current chat link");
            actions.add(new Runnable() {
                @Override public void run() { copyChatUrl(activity, currentId, null); }
            });
            labels.add("Open current chat in browser");
            actions.add(new Runnable() {
                @Override public void run() { openUrl(activity, buildUrl(currentId)); }
            });
            labels.add("Copy current chat as Markdown link");
            actions.add(new Runnable() {
                @Override public void run() { copyMarkdownLink(activity, currentId); }
            });
        }
        labels.add("Saved history backup (" + count + ")");
        actions.add(new Runnable() {
            @Override public void run() { showHistoryDialog(activity); }
        });
        labels.add("Add chat URL manually");
        actions.add(new Runnable() {
            @Override public void run() { showAddUrlDialog(activity); }
        });
        labels.add("Open full history on Web");
        actions.add(new Runnable() {
            @Override public void run() { openUrl(activity, "https://gemini.google.com/app"); }
        });
        labels.add("Open Gems / Skills on Web");
        actions.add(new Runnable() {
            @Override public void run() { openUrl(activity, "https://gemini.google.com/gems/view"); }
        });
        labels.add("Open Scheduled Actions on Web");
        actions.add(new Runnable() {
            @Override public void run() { openUrl(activity, "https://gemini.google.com/scheduled"); }
        });
        if (count > 0) {
            labels.add("Export backup history as Markdown");
            actions.add(new Runnable() {
                @Override public void run() { exportAllAsMarkdown(activity); }
            });
        }
        labels.add("Hide button until restart");
        actions.add(new Runnable() {
            @Override public void run() { buttonView.setVisibility(View.GONE); }
        });

        CharSequence[] items = labels.toArray(new CharSequence[labels.size()]);
        new AlertDialog.Builder(activity)
                .setTitle("Gemini Tools & History Backup")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        actions.get(which).run();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static List<ChatEntry> snapshotSorted() {
        List<ChatEntry> list = new ArrayList<ChatEntry>();
        synchronized (LOCK) {
            for (ChatEntry entry : SAVED_CHATS.values()) {
                list.add(new ChatEntry(entry.id, entry.title, entry.updatedMs, entry.starred, entry.hasRealTitle));
            }
        }
        Collections.sort(list, new Comparator<ChatEntry>() {
            @Override
            public int compare(ChatEntry a, ChatEntry b) {
                if (a.starred != b.starred) return a.starred ? -1 : 1;
                return Long.compare(b.updatedMs, a.updatedMs);
            }
        });
        return list;
    }

    private static void showHistoryDialog(final Activity activity) {
        final List<ChatEntry> all = snapshotSorted();
        if (all.isEmpty()) {
            Toast.makeText(activity, "No chats captured yet. Open a chat or tap 'Add chat URL manually'.", Toast.LENGTH_LONG).show();
            return;
        }

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 12);
        container.setPadding(pad, dp(activity, 6), pad, 0);

        final EditText search = new EditText(activity);
        search.setHint("Search saved chats...");
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        container.addView(search, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final ListView listView = new ListView(activity);
        final List<ChatEntry> filtered = new ArrayList<ChatEntry>(all);
        final List<String> display = new ArrayList<String>();
        final ArrayAdapter<String> adapter = new ArrayAdapter<String>(
                activity, android.R.layout.simple_list_item_1, display);
        listView.setAdapter(adapter);
        fillDisplay(filtered, display);
        adapter.notifyDataSetChanged();

        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(activity, 360));
        container.addView(listView, listParams);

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
                fillDisplay(filtered, display);
                adapter.notifyDataSetChanged();
            }
        });

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Saved Chat History (" + all.size() + ")")
                .setView(container)
                .setNeutralButton("Add URL", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showAddUrlDialog(activity); }
                })
                .setPositiveButton("Export MD", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { exportAllAsMarkdown(activity); }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                dialog.dismiss();
                if (position >= 0 && position < filtered.size()) {
                    showEntryActions(activity, filtered.get(position));
                }
            }
        });
        dialog.show();
    }

    private static void fillDisplay(List<ChatEntry> entries, List<String> display) {
        display.clear();
        for (ChatEntry entry : entries) {
            String prefix = entry.starred ? "\u2605 " : "";
            display.add(prefix + entry.title + "\n" + "gemini.google.com/app/" + shortId(entry.id));
        }
    }

    private static void showEntryActions(final Activity activity, final ChatEntry entry) {
        final String[] options = new String[] {
                "Open in browser",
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
                                openUrl(activity, buildUrl(entry.id));
                                break;
                            case 1:
                                activeChatId = entry.id;
                                copyChatUrl(activity, entry.id, null);
                                break;
                            case 2:
                                activeChatId = entry.id;
                                copyMarkdownLink(activity, entry.id);
                                break;
                            case 3:
                                toggleStar(activity, entry.id);
                                showHistoryDialog(activity);
                                break;
                            case 4:
                                showRenameDialog(activity, entry);
                                break;
                            case 5:
                                deleteEntry(activity, entry.id);
                                showHistoryDialog(activity);
                                break;
                            default:
                                break;
                        }
                    }
                })
                .setNegativeButton("Back", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { showHistoryDialog(activity); }
                })
                .show();
    }

    private static void showAddUrlDialog(final Activity activity) {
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
                .setTitle("Add chat to backup history")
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
                        upsertChat(hex, real ? title : ("Chat " + shortId(hex)), real, true);
                        activeChatId = hex;
                        Toast.makeText(activity, "Saved chat to backup history", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void showRenameDialog(final Activity activity, final ChatEntry entry) {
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
                                    persistLocked(activity.getApplicationContext());
                                }
                            }
                        }
                        showHistoryDialog(activity);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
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
            String star = entry.starred ? "★ " : "";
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
