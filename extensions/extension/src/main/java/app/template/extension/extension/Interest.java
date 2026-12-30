package app.template.extension.extension;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

/** Mixes posts from recent searches into the For You feed. Recent keywords are kept across restarts. */
@SuppressWarnings("unused")
public class Interest {
    private static final String TAG = "TikTokTVInterest";
    private static final int MAX_QUEUE = 120;
    private static final LinkedList<Object> QUEUE = new LinkedList<>();
    private static final Set<String> SEEN = new HashSet<>();

    private static boolean restored;

    private static android.content.SharedPreferences prefs() throws Exception {
        android.content.Context app = (android.content.Context) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
        return app.getSharedPreferences("search_interest", 0);
    }

    /** Called with every request; keeps the last five distinct search words. */
    public static void remember(Object request) {
        try {
            String url = (String) request.getClass().getMethod("b").invoke(request);
            if (!url.contains("search")) return;
            String word = android.net.Uri.parse(url).getQueryParameter("keyword");
            if (word == null || word.trim().isEmpty()) return;
            String words = word.replace('\n', ' ');
            int kept = 1;
            for (String old : prefs().getString("words", "").split("\n")) {
                if (!old.isEmpty() && !old.equals(word) && kept++ < 5) words += "\n" + old;
            }
            prefs().edit().putString("words", words).apply();
        } catch (Throwable t) {
            Log.i(TAG, "remember failed: " + t);
        }
    }

    /** Once per launch: search the saved words again and queue the results. */
    private static synchronized void restore() {
        if (restored) return;
        restored = true;
        new Thread(() -> {
            try {
                String words = prefs().getString("words", "");
                for (String word : words.split("\n")) {
                    if (!word.isEmpty()) fetch(word);
                }
            } catch (Throwable t) {
                Log.i(TAG, "restore failed: " + t);
            }
        }).start();
    }

    private static void fetch(String word) throws Exception {
        Class<?> factoryClass = Class.forName("com.bytedance.ies.ugc.aweme.network.RetrofitFactory");
        String origin = null;
        for (int i = 0; i < 30 && (origin = Subtitles.origin()) == null; i++) Thread.sleep(1000);
        if (origin == null) return;
        Object factory = factoryClass.getMethod("createIRetrofitFactorybyMonsterPlugin").invoke(null);
        Object retrofit = factory.getClass().getMethod("create", String.class).invoke(factory, origin);
        Object api = retrofit.getClass().getMethod("a", Class.class).invoke(retrofit, SearchApi.class);
        Object call = api.getClass().getMethod("search", String.class, int.class).invoke(api, word, 20);
        Object response = call.getClass().getMethod("execute").invoke(call);
        Object body = response.getClass().getMethod("f").invoke(response);
        if (!(body instanceof String)) return;

        org.json.JSONObject root = new org.json.JSONObject((String) body);
        org.json.JSONArray list = root.optJSONArray("aweme_list");
        if (list == null) list = root.optJSONArray("search_item_list");
        if (list == null) {
            Log.i(TAG, "unknown search answer " + root.names());
            return;
        }
        Class<?> aweme = Class.forName("com.ss.android.ugc.aweme.feed.model.Aweme");
        Class<?> gsonClass = Class.forName("com.google.gson.Gson");
        Object gson = gsonClass.getConstructor().newInstance();
        List<Object> posts = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            org.json.JSONObject item = list.getJSONObject(i);
            if (item.has("aweme_info")) item = item.getJSONObject("aweme_info");
            posts.add(gsonClass.getMethod("fromJson", String.class, Class.class)
                    .invoke(gson, item.toString(), aweme));
        }
        learn(posts);
    }

    public static synchronized void learn(Object response) {
        try {
            List<Object> found = new ArrayList<>();
            collect(response, 0, found);
            int at = 0; // newest search goes first
            for (Object post : found) {
                if (SEEN.add(aidOf(post))) QUEUE.add(at++, post);
            }
            while (QUEUE.size() > MAX_QUEUE) QUEUE.removeLast();
            Log.i(TAG, "found " + found.size() + ", queued " + QUEUE.size());
        } catch (Throwable t) {
            Log.i(TAG, "learn failed: " + t);
        }
    }

    /** Inserts a queued post before every other feed post. */
    @SuppressWarnings("unchecked")
    public static synchronized void mix(Object response) {
        restore();
        if (response == null || QUEUE.isEmpty()) return;
        try {
            List<Object> items = (List<Object>) response.getClass().getMethod("getItems").invoke(response);
            if (items == null || items.isEmpty()) return;
            for (int i = 0; i <= items.size() && !QUEUE.isEmpty(); i += 2) {
                items.add(i, QUEUE.removeFirst());
            }
        } catch (Throwable t) {
            Log.i(TAG, "mix failed: " + t);
        }
    }

    private static void collect(Object o, int depth, List<Object> out) throws Exception {
        if (o == null || depth > 4) return;
        if (o instanceof List) {
            for (Object child : (List<?>) o) collect(child, depth + 1, out);
            return;
        }
        if (o.getClass().getName().endsWith(".Aweme")) {
            out.add(o);
            return;
        }
        if (!o.getClass().getName().startsWith("com.ss.")) return;
        for (Field f : o.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            collect(f.get(o), depth + 1, out);
        }
    }

    private static String aidOf(Object post) throws Exception {
        return String.valueOf(post.getClass().getMethod("getAid").invoke(post));
    }
}
