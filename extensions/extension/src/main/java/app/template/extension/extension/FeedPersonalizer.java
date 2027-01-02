package app.template.extension.extension;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Stand-alone, no-login feed personalization. Everything here runs off signals the TV client
 * already has in hand (outgoing request URLs, already-fetched feed/search responses) and keeps
 * its own bucket model locally, with an optional best-effort sync to a Supabase table so the
 * model can follow the profile across reinstalls. Nothing here touches TikTok's own auth.
 */
@SuppressWarnings("unused")
public class FeedPersonalizer {

    private static final String TAG = "TikTokTVPersonalize";
    private static final String PREFS = "feed_personalizer";
    private static final String KEY_BUCKETS = "buckets_json";
    private static final String KEY_PROFILE_ID = "profile_id";

    // ---- Fill these in with your own Supabase project before building --------------------------
    private static final String SUPABASE_URL = ""; // e.g. "https://xxxx.supabase.co"
    private static final String SUPABASE_ANON_KEY = "";
    private static final boolean SUPABASE_ENABLED = false; // flip on once the two values above are set
    // --------------------------------------------------------------------------------------------

    private static final long HALF_LIFE_MS = 7L * 24 * 60 * 60 * 1000;
    private static final double MIN_SCORE_THRESHOLD = 4.0;
    private static final int MAX_TOP_BUCKETS = 3;
    private static final int INSERT_EVERY_DEFAULT = 5;
    private static final int RECENT_AUTHOR_WINDOW = 8;

    private static WeakReference<Context> sContext;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();

    private static Map<String, Bucket> sBuckets; // bucket id -> bucket, loaded lazily
    private static final Deque<String> sRecentAuthors = new ArrayDeque<>(RECENT_AUTHOR_WINDOW);
    private static final Map<String, String> sSeenItemBuckets = new HashMap<>(); // itemId -> bucketId, small ring
    private static String sLastSearchQuery;

    private static final String[] KNOWN_BUCKET_IDS = {"anime", "news", "music", "sports", "gaming"};
    private static final String[][] KNOWN_BUCKET_KEYWORDS = {
        {"anime", "manga", "อนิเมะ", "มังงะ", "isekai"},
        {"news", "ข่าว", "การเมือง", "politic"},
        {"music", "เพลง", "mv", "song"},
        {"sports", "football", "บอล", "กีฬา"},
        {"gaming", "game", "เกม", "gameplay"},
    };

    private static final class Bucket {
        String id;
        double score;
        long lastHitAt;

        Bucket(String id) {
            this.id = id;
        }
    }

    // ---------------------------------------------------------------------------------------- //
    // Context plumbing (same trick BackgroundPlay uses: no hook here hands us a Context, so we
    // fall back to ActivityThread.currentApplication() the first time we need one).
    // ---------------------------------------------------------------------------------------- //

    public static void noteContext(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        sContext = new WeakReference<>(app == null ? context : app);
    }

    private static Context appContext() {
        Context context = sContext == null ? null : sContext.get();
        if (context != null) return context;
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null);
            if (app instanceof Context) {
                noteContext((Context) app);
                return (Context) app;
            }
        } catch (Throwable failure) {
            Log.i(TAG, "no app context " + failure);
        }
        return null;
    }

    private static SharedPreferences prefs() {
        Context context = appContext();
        if (context == null) return null;
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------------------------------- //
    // Loading / saving the bucket model (local file is always the source of truth; Supabase, if
    // configured, is a best-effort mirror that never blocks or crashes the app on failure).
    // ---------------------------------------------------------------------------------------- //

    private static Map<String, Bucket> buckets() {
        synchronized (LOCK) {
            if (sBuckets != null) return sBuckets;
            sBuckets = new HashMap<>();
            SharedPreferences sp = prefs();
            if (sp == null) return sBuckets;
            String json = sp.getString(KEY_BUCKETS, null);
            if (json == null) return sBuckets;
            try {
                JSONObject root = new JSONObject(json);
                Iterator<String> keys = root.keys();
                while (keys.hasNext()) {
                    String id = keys.next();
                    JSONObject b = root.getJSONObject(id);
                    Bucket bucket = new Bucket(id);
                    bucket.score = b.optDouble("score", 0);
                    bucket.lastHitAt = b.optLong("lastHitAt", 0);
                    sBuckets.put(id, bucket);
                }
            } catch (JSONException e) {
                Log.i(TAG, "bucket load failed: " + e);
            }
            return sBuckets;
        }
    }

    private static void persist() {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        try {
            JSONObject root = new JSONObject();
            synchronized (LOCK) {
                for (Bucket b : sBuckets.values()) {
                    JSONObject entry = new JSONObject();
                    entry.put("score", b.score);
                    entry.put("lastHitAt", b.lastHitAt);
                    root.put(b.id, entry);
                }
            }
            sp.edit().putString(KEY_BUCKETS, root.toString()).apply();
        } catch (JSONException e) {
            Log.i(TAG, "bucket save failed: " + e);
        }
        IO.execute(FeedPersonalizer::syncToSupabase);
    }

    private static String profileId() {
        SharedPreferences sp = prefs();
        if (sp == null) return "local";
        String id = sp.getString(KEY_PROFILE_ID, null);
        if (id == null) {
            id = UUID.randomUUID().toString();
            sp.edit().putString(KEY_PROFILE_ID, id).apply();
        }
        return id;
    }

    // ---------------------------------------------------------------------------------------- //
    // Signal capture. Both entry points are fed from the SAME CallServerInterceptor hook already
    // used by the (opt-in) search-debug patch, so they are real, exercised call sites, not guesses.
    // ---------------------------------------------------------------------------------------- //

    private static final String DIGG_URL = "/aweme/v1/commit/item/digg/";

    /**
     * For the one endpoint a guest device can never get a real answer from (digg/like — the
     * server requires an account), this builds a synthetic "success" response locally instead
     * of letting the request go out and come back as a login-required error. Every other
     * request is untouched: this returns null for anything that isn't the digg endpoint, and
     * the caller is expected to proceed to the real network as normal in that case.
     *
     * Every type here (BaseResponse, retrofit2.b.d, retrofit2.z) was confirmed by decompiling
     * this build of the app, not guessed: see the same confirmed shapes in FeedApi.kt
     * (digg's real return type), the existing BaseResponse source, and the real
     * UrlTransformInterceptorTTNet/TTPInterceptor call sites that build a retrofit2.z the same
     * way. Reflection is used (rather than importing these types directly) only because the
     * extension module's compile classpath for app-internal classes isn't something this patch
     * build environment can verify; if a class or member below doesn't resolve at runtime,
     * this falls back to null and the request proceeds to the real network unchanged.
     */
    public static Object shortCircuitDigg(Object request) {
        try {
            String url = callString(request, "b");
            if (url == null || !url.contains(DIGG_URL)) return null;

            String awemeId = paramValue(url, "aweme_id");
            String typeValue = paramValue(url, "type");
            boolean turningOn = !"0".equals(typeValue);
            if (turningOn && awemeId != null) {
                String bucketSignal = sSeenItemBuckets.get(awemeId);
                if (bucketSignal == null) {
                    bucketSignal = sLastSearchQuery != null ? sLastSearchQuery : "unknown";
                }
                recordInteraction(InteractionKind.LIKE, awemeId, bucketSignal);
            }

            Object baseResponse = Class.forName("com.ss.android.ugc.aweme.base.api.BaseResponse")
                    .getDeclaredConstructor().newInstance();
            baseResponse.getClass().getField("status_code").setInt(baseResponse, 0);

            Class<?> metaClass = Class.forName("com.bytedance.retrofit2.b.d");
            Class<?> typedInputClass = Class.forName("com.bytedance.retrofit2.mime.TypedInput");
            Object meta = metaClass
                    .getConstructor(String.class, int.class, String.class, List.class, typedInputClass)
                    .newInstance(url, 200, "OK", java.util.Collections.emptyList(), null);

            Class<?> zClass = Class.forName("com.bytedance.retrofit2.z");
            Method factory = zClass.getMethod("a", Object.class, metaClass);
            Object synthetic = factory.invoke(null, baseResponse, meta);
            Log.i(TAG, "short-circuited digg for " + awemeId + " (no network call made)");
            return synthetic;
        } catch (Throwable throwable) {
            Log.i(TAG, "shortCircuitDigg unavailable, falling back to real network: "
                    + throwable.getClass().getSimpleName());
            return null;
        }
    }

    /** Called for every outgoing request; cheap no-ops unless the URL looks relevant. */
    public static void captureRequest(Object request) {
        if (request == null) return;
        try {
            String url = callString(request, "b"); // same getter SearchDebug uses for the URL
            if (url == null) return;

            if (url.contains("/search") || url.contains("/suggest")) {
                String query = paramValue(url, "keyword");
                if (query == null) query = paramValue(url, "query");
                if (query != null) {
                    sLastSearchQuery = query;
                    recordEvent("search", query, null, 2.0);
                }
                return;
            }

            // "favorite"/"digg" is the like action; "collect" is save/bookmark (same term
            // SearchDebug.java already filters requests on in this repo).
            boolean isLike = url.contains("favorite") || url.contains("digg");
            boolean isSave = url.contains("collect");
            if (isLike || isSave) {
                Object body = call(request, "d");
                String awemeId = body == null ? null : fieldFromBody(body, "aweme_id");
                // BEST GUESS, not confirmed: the like/collect endpoints normally carry a
                // type=1/type=0 (on/off) field in the body so a toggle-off isn't scored. The
                // exact field name may differ on this build — turn on the repo's own "Debug
                // search logging" patch (default=false) once to read the real body via
                // SearchDebug.logRequest in logcat, then fix this key if it doesn't match.
                String typeValue = body == null ? null : fieldFromBody(body, "type");
                if ("0".equals(typeValue)) return;

                String bucketId = awemeId != null ? sSeenItemBuckets.get(awemeId) : null;
                String signal = bucketId != null ? bucketId
                        : (sLastSearchQuery != null ? sLastSearchQuery : "unknown");
                recordInteraction(isLike ? InteractionKind.LIKE : InteractionKind.SAVE, awemeId, signal);
            }
        } catch (Throwable throwable) {
            Log.i(TAG, "captureRequest failed: " + throwable.getClass().getSimpleName());
        }
    }

    /**
     * Safe, non-network entry point: called unconditionally (no branching bytecode needed) from
     * the same static helper that fires the fire-and-forget digg request
     * (com.ss.android.ugc.aweme.tv.feed.fragment.interaction.b.a(String, int)). That method
     * takes only a String and an int, so the patch wiring it up reuses the exact
     * parameterRegister() helper already proven safe by the re-ranking patch — no new risk.
     *
     * type follows the real digg endpoint's convention confirmed via FeedApi.kt: 1 = like,
     * 0 = unlike. An unlike is simply not scored (never scored negative) rather than ignored
     * outright, since the caller may later like it again.
     */
    public static void recordLikeSignal(String awemeId, int type) {
        try {
            if (type == 0 || awemeId == null) return;
            String bucketSignal = sSeenItemBuckets.get(awemeId);
            if (bucketSignal == null) {
                bucketSignal = sLastSearchQuery != null ? sLastSearchQuery : "unknown";
            }
            recordInteraction(InteractionKind.LIKE, awemeId, bucketSignal);
        } catch (Throwable throwable) {
            Log.i(TAG, "recordLikeSignal failed: " + throwable.getClass().getSimpleName());
        }
    }

    private enum InteractionKind { LIKE, SAVE }

    private static final class ItemSignal {
        boolean liked;
        boolean saved;
        boolean scoredMedium;
        boolean scoredStrong;
    }

    private static final Map<String, ItemSignal> sItemSignals = new HashMap<>();
    private static final double MEDIUM_DELTA = 2.0;  // only liked, OR only saved
    private static final double STRONG_DELTA = 5.0;  // both liked AND saved on the same video
    private static final double UPGRADE_DELTA = STRONG_DELTA - MEDIUM_DELTA;

    /**
     * Liking a video you swiped past counts as medium interest. Liking it AND saving it is
     * read as "really wants more of this" and scores the bucket much higher — but only once per
     * video, and however the two actions arrive (either order, on separate taps).
     */
    private static void recordInteraction(InteractionKind kind, String awemeId, String bucketSignal) {
        String key = awemeId != null ? awemeId : "anon:" + bucketSignal;
        if (sItemSignals.size() > 500) sItemSignals.clear(); // simple ring, no LRU needed here
        ItemSignal signal = sItemSignals.get(key);
        if (signal == null) {
            signal = new ItemSignal();
            sItemSignals.put(key, signal);
        }
        if (kind == InteractionKind.LIKE) signal.liked = true;
        else signal.saved = true;

        if (signal.liked && signal.saved && !signal.scoredStrong) {
            double delta = signal.scoredMedium ? UPGRADE_DELTA : STRONG_DELTA;
            signal.scoredStrong = true;
            recordEvent("like+save", bucketSignal, awemeId, delta);
        } else if (!signal.scoredMedium && !signal.scoredStrong) {
            signal.scoredMedium = true;
            recordEvent(kind == InteractionKind.LIKE ? "like" : "save", bucketSignal, awemeId, MEDIUM_DELTA);
        }
    }

    /** Called with the same feed/search/profile response objects RemoveFeedAdsPatch already sees. */
    public static void observeAndRerank(Object response) {
        try {
            List<Object> items = itemsOf(response);
            if (items == null || items.isEmpty()) return;

            // Remember each item's bucket (from its own hashtags) so a later like can be attributed
            // even without a search context, and feed the small ring buffer used by fieldFromBody.
            for (Object item : items) {
                String id = stringField(item, "aweme_id", "getAid");
                String tags = hashtagsOf(item);
                if (id != null && tags != null && !tags.isEmpty()) {
                    String bucketId = classifyToBucket(tags);
                    rememberSeen(id, bucketId);
                }
            }

            applyDecay();
            List<Bucket> top = topBuckets();
            if (top.isEmpty()) return;

            int insertEvery = dynamicInsertEvery(top.get(0).score);
            interleave(items, top, insertEvery);
        } catch (Throwable throwable) {
            Log.i(TAG, "observeAndRerank failed: " + throwable.getClass().getSimpleName());
        }
    }

    private static void rememberSeen(String id, String bucketId) {
        if (sSeenItemBuckets.size() > 500) sSeenItemBuckets.clear(); // simple ring, no LRU needed here
        sSeenItemBuckets.put(id, bucketId);
    }

    // ---------------------------------------------------------------------------------------- //
    // Bucket math
    // ---------------------------------------------------------------------------------------- //

    private static void recordEvent(String type, String text, String itemId, double delta) {
        String bucketId = classifyToBucket(text);
        Map<String, Bucket> all = buckets();
        Bucket bucket = all.get(bucketId);
        if (bucket == null) {
            bucket = new Bucket(bucketId);
            all.put(bucketId, bucket);
        }
        bucket.score += delta;
        bucket.lastHitAt = System.currentTimeMillis();
        persist();
        Log.i(TAG, type + " -> bucket=" + bucketId + " score=" + bucket.score);
    }

    private static void applyDecay() {
        long now = System.currentTimeMillis();
        for (Bucket b : buckets().values()) {
            long since = now - b.lastHitAt;
            if (since <= 0) continue;
            double factor = Math.pow(0.5, since / (double) HALF_LIFE_MS);
            b.score *= factor;
        }
    }

    private static List<Bucket> topBuckets() {
        List<Bucket> sorted = new ArrayList<>(buckets().values());
        sorted.removeIf(b -> b.score <= MIN_SCORE_THRESHOLD);
        sorted.sort((a, b) -> Double.compare(b.score, a.score));
        return sorted.size() > MAX_TOP_BUCKETS ? sorted.subList(0, MAX_TOP_BUCKETS) : sorted;
    }

    private static int dynamicInsertEvery(double topScore) {
        if (topScore > 15) return 3;
        if (topScore > 8) return 4;
        return INSERT_EVERY_DEFAULT;
    }

    private static String classifyToBucket(String text) {
        String normalized = text.toLowerCase().trim();
        for (int i = 0; i < KNOWN_BUCKET_IDS.length; i++) {
            for (String keyword : KNOWN_BUCKET_KEYWORDS[i]) {
                if (normalized.contains(keyword)) return KNOWN_BUCKET_IDS[i];
            }
        }
        String fallback = normalized.replace(" ", "_");
        return fallback.length() > 32 ? fallback.substring(0, 32) : fallback;
    }

    /**
     * Re-orders the already-fetched page in place: every {@code insertEvery}-th position is
     * swapped (never duplicated) toward the nearest later item whose bucket is a current top
     * bucket and whose author hasn't shown up in the last {@link #RECENT_AUTHOR_WINDOW} slots.
     * This only reshuffles what the server already returned — it never fetches anything extra,
     * so there is no silent background search call to reason about.
     */
    private static void interleave(List<Object> items, List<Bucket> topBuckets, int insertEvery) {
        int bucketCursor = 0;
        for (int i = 0; i < items.size(); i += insertEvery) {
            Bucket targetBucket = topBuckets.get(bucketCursor % topBuckets.size());
            bucketCursor++;

            int bestIndex = -1;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int j = i; j < items.size(); j++) {
                Object candidate = items.get(j);
                String tags = hashtagsOf(candidate);
                if (tags == null) continue;
                String candidateBucket = classifyToBucket(tags);
                if (!candidateBucket.equals(targetBucket.id)) continue;

                String authorId = stringField(candidate, null, "getAuthorId");
                if (authorId != null && sRecentAuthors.contains(authorId)) continue;

                double score = targetBucket.score + (j == i ? 0 : -0.01 * (j - i)); // mild recency bias
                if (score > bestScore) {
                    bestScore = score;
                    bestIndex = j;
                }
            }

            if (bestIndex > i) {
                Object moved = items.remove(bestIndex);
                items.add(i, moved);
                String authorId = stringField(moved, null, "getAuthorId");
                if (authorId != null) {
                    if (sRecentAuthors.size() >= RECENT_AUTHOR_WINDOW) sRecentAuthors.removeFirst();
                    sRecentAuthors.addLast(authorId);
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------- //
    // Supabase mirror (optional). Local SharedPreferences is already saved by the time this runs,
    // so a failed or slow network call never holds up anything the user sees.
    // ---------------------------------------------------------------------------------------- //

    private static void syncToSupabase() {
        if (!SUPABASE_ENABLED || SUPABASE_URL.isEmpty() || SUPABASE_ANON_KEY.isEmpty()) return;
        try {
            JSONArray rows = new JSONArray();
            String profile = profileId();
            synchronized (LOCK) {
                for (Bucket b : sBuckets.values()) {
                    JSONObject row = new JSONObject();
                    row.put("profile_id", profile);
                    row.put("bucket_id", b.id);
                    row.put("score", b.score);
                    row.put("last_hit_at", b.lastHitAt);
                    rows.put(row);
                }
            }
            if (rows.length() == 0) return;

            URL endpoint = new URL(SUPABASE_URL + "/rest/v1/interest_buckets?on_conflict=profile_id,bucket_id");
            HttpURLConnection connection = (HttpURLConnection) endpoint.openConnection();
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setRequestProperty("apikey", SUPABASE_ANON_KEY);
            connection.setRequestProperty("Authorization", "Bearer " + SUPABASE_ANON_KEY);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Prefer", "resolution=merge-duplicates");

            byte[] payload = rows.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(payload);
            }
            int status = connection.getResponseCode();
            Log.i(TAG, "supabase sync status=" + status);
            connection.disconnect();
        } catch (Throwable throwable) {
            Log.i(TAG, "supabase sync failed (kept locally): " + throwable.getClass().getSimpleName());
        }
    }

    /** Call once on startup (e.g. from the same hook that notes Context for other extensions). */
    public static void pullFromSupabase() {
        if (!SUPABASE_ENABLED || SUPABASE_URL.isEmpty() || SUPABASE_ANON_KEY.isEmpty()) return;
        IO.execute(() -> {
            try {
                String profile = profileId();
                URL endpoint = new URL(SUPABASE_URL + "/rest/v1/interest_buckets?profile_id=eq."
                        + profile + "&select=bucket_id,score,last_hit_at");
                HttpURLConnection connection = (HttpURLConnection) endpoint.openConnection();
                connection.setRequestProperty("apikey", SUPABASE_ANON_KEY);
                connection.setRequestProperty("Authorization", "Bearer " + SUPABASE_ANON_KEY);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                int status = connection.getResponseCode();
                if (status != 200) {
                    connection.disconnect();
                    return;
                }
                String body = readAll(connection.getInputStream());
                connection.disconnect();
                JSONArray rows = new JSONArray(body);
                synchronized (LOCK) {
                    Map<String, Bucket> all = buckets();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.getJSONObject(i);
                        String id = row.getString("bucket_id");
                        Bucket bucket = all.get(id);
                        if (bucket == null) {
                            bucket = new Bucket(id);
                            all.put(id, bucket);
                        }
                        // Remote only fills in what local doesn't already have more recent data for.
                        long remoteHit = row.optLong("last_hit_at", 0);
                        if (remoteHit > bucket.lastHitAt) {
                            bucket.score = row.optDouble("score", bucket.score);
                            bucket.lastHitAt = remoteHit;
                        }
                    }
                }
                Log.i(TAG, "supabase pull merged " + rows.length() + " buckets");
            } catch (Throwable throwable) {
                Log.i(TAG, "supabase pull failed: " + throwable.getClass().getSimpleName());
            }
        });
    }

    public static void forgetEverything() {
        synchronized (LOCK) {
            sBuckets = new HashMap<>();
        }
        sSeenItemBuckets.clear();
        sRecentAuthors.clear();
        SharedPreferences sp = prefs();
        if (sp != null) sp.edit().remove(KEY_BUCKETS).apply();
    }

    // ---------------------------------------------------------------------------------------- //
    // Small reflection helpers (same style as Ads.java / SearchDebug.java in this project)
    // ---------------------------------------------------------------------------------------- //

    @SuppressWarnings("unchecked")
    private static List<Object> itemsOf(Object response) {
        if (response instanceof List) return (List<Object>) response;
        try {
            Method method = response.getClass().getMethod("getItems");
            Object value = method.invoke(response);
            return value instanceof List ? (List<Object>) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String hashtagsOf(Object item) {
        try {
            Method getter = item.getClass().getMethod("getTextExtra");
            Object textExtra = getter.invoke(item);
            if (!(textExtra instanceof List)) return stringField(item, null, "getDesc");
            StringBuilder sb = new StringBuilder();
            for (Object extra : (List<?>) textExtra) {
                Object tag = callAny(extra, "getHashtagName");
                if (tag != null) sb.append(tag).append(' ');
            }
            String desc = stringField(item, null, "getDesc");
            if (desc != null) sb.append(desc);
            return sb.toString();
        } catch (Throwable ignored) {
            return stringField(item, null, "getDesc");
        }
    }

    private static String stringField(Object target, String fieldName, String getterName) {
        if (getterName != null) {
            Object value = callAny(target, getterName);
            if (value != null) return String.valueOf(value);
        }
        if (fieldName != null) {
            try {
                Field field = target.getClass().getField(fieldName);
                Object value = field.get(target);
                if (value != null) return String.valueOf(value);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object callAny(Object target, String name) {
        try {
            Method method = target.getClass().getMethod(name);
            method.setAccessible(true);
            return method.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object call(Object target, String name) {
        return callAny(target, name);
    }

    private static String callString(Object target, String name) {
        Object value = call(target, name);
        return value == null ? null : String.valueOf(value);
    }

    /** Best-effort read of one field out of the raw JSON request body TikTok's client builds. */
    private static String fieldFromBody(Object body, String key) {
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            body.getClass().getMethod("writeTo", java.io.OutputStream.class).invoke(body, out);
            String json = out.toString("UTF-8");
            String needle = "\"" + key + "\":\"";
            int at = json.indexOf(needle);
            if (at < 0) {
                needle = "\"" + key + "\":"; // numeric, unquoted
                at = json.indexOf(needle);
                if (at < 0) return null;
                int start = at + needle.length();
                int end = start;
                while (end < json.length() && Character.isDigit(json.charAt(end))) end++;
                return json.substring(start, end);
            }
            int start = at + needle.length();
            int end = json.indexOf('"', start);
            return end < 0 ? null : json.substring(start, end);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String paramValue(String url, String key) {
        String needle = key + "=";
        int at = url.indexOf('?' + needle);
        if (at < 0) at = url.indexOf('&' + needle);
        if (at < 0) return null;
        int start = at + 1 + needle.length();
        int end = url.indexOf('&', start);
        String raw = end < 0 ? url.substring(start) : url.substring(start, end);
        try {
            return java.net.URLDecoder.decode(raw, "UTF-8");
        } catch (Throwable ignored) {
            return raw;
        }
    }

    private static String readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        return out.toString("UTF-8");
    }
}
