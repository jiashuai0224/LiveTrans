package io.github.livetrans.app.hook;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.media.AudioTrack;
import java.nio.ByteBuffer;
import android.content.Context;
import android.content.Intent;
import java.util.HashSet;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.HashMap;
import java.util.Map;
import java.util.IdentityHashMap;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** TikTok LIVE lifecycle detector bundled into the LiveTrans application APK. */
public final class TikTokHook implements IXposedHookLoadPackage {
    private static final String TAG = "[LiveTransHook] ";
    private static final String TIKTOK = "com.zhiliaoapp.musically";
    private static final String ACTION = "io.github.livetrans.app.action.TIKTOK_ROOM_EVENT";
    private static final String APP = "io.github.livetrans.app";
    private static final String LIVE_ACTIVITY = "com.ss.android.ugc.aweme.live.LivePlayActivity";
    private static final String LIVE_FRAGMENT = "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment";
    private static final String ROOM_FRAGMENT = "com.bytedance.android.livesdk.LiveRoomFragment";
    private static final Set<String> INSTALLED = new HashSet<>();
    private static final Set<String> AWEME_HOOKED_CLASSES = new HashSet<>();
    private static volatile long lastAwemeStackTraceNanos = 0L;
    private static final Map<String, String> LAST_DIAGNOSTIC_SIGNATURE = new HashMap<>();
    // Sample only callbacks that already occur on the two exact preview owner methods.
    // Each owner instance is sampled at most five times, no more often than every 500 ms.
    private static final Object INLINE_PREVIEW_SAMPLE_LOCK = new Object();
    private static final Map<String, Integer> INLINE_PREVIEW_SAMPLE_COUNTS = new HashMap<>();
    private static final Map<String, Long> INLINE_PREVIEW_SAMPLE_TIMES = new HashMap<>();
    private static final Object EVENT_CONTEXT_LOCK = new Object();
    private static final ArrayDeque<Intent> PENDING_EVENTS = new ArrayDeque<>();
    private static volatile Context tikTokApplicationContext;
    private static volatile boolean firstAudioWriteLogged = false;
    private static volatile String currentProcessName = "unknown";
    private static volatile String lastObservedRoomId = "";
    private static volatile int activeLiveFragmentInstanceId = 0;
    private static volatile int discoveredVideoClassCount = 0;
    private static volatile int hookedVideoMethodCount = 0;
    private static final Object VIDEO_IDENTITY_LOCK = new Object();
    private static final Map<String, Long> PENDING_FEED_VIDEO_IDS = new HashMap<>();
    // Resolver-accepted feed items are paired with PlayerController identity to confirm the
    // initial playing item even when no previous player ID exists yet.
    private static final Map<String, Long> PENDING_CONFIRMED_FEED_VIDEO_IDS = new HashMap<>();
    private static volatile String lastPlayerControllerAid = "";
    // Last Aweme confirmed by the full-feed page-state callback. This is independent
    // of PlayerController, which can keep reporting the previous player during previews.
    private static volatile String lastSelectedFeedPageAid = "";
    // Last preview identity confirmed by the full-feed page-state resolver.
    private static volatile String lastSelectedLivePreviewAid = "";
    // Deduplicate confirmed inline LIVE preview identities without treating generic preloaded
    // Aweme#getAid calls as active media transitions.
    private static final long FEED_VIDEO_CANDIDATE_TTL_MS = 12_000L;

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TIKTOK.equals(lp.packageName)) return;
        currentProcessName = lp.processName;
        XposedBridge.log(TAG + "loaded in TikTok process " + lp.processName + "; pid=" + android.os.Process.myPid());
        hookApplicationContextCapture();
        // AudioTrack.write interception is disabled: LiveTrans uses Android Playback Capture
        // as its primary TikTok audio source. Do not add per-write work inside TikTok's playback
        // thread when Hook PCM is not selected by the receiver.
        // Keep only narrowly targeted identity/lifecycle hooks. Generic pager-method discovery,
        // global Fragment lifecycle probes, Activity instrumentation, and Aweme getter tracing
        // were diagnostic-only; they added work to TikTok's UI/class-loading paths and are not
        // authoritative media identity signals. The selected-feed resolver and PlayerController
        // probes below are the only ordinary-feed identity sources.
        hookFeedPageStateEvent(lp.classLoader);
        // Discover the concrete homepage pager ability and observe only explicit selection callbacks.
        // Binding/preload/prepare methods remain diagnostic inventory only and are never promoted.
        hookHomepageViewPagerAbility(lp.classLoader);
        hookPlayerControllerProgress(lp.classLoader);
        // The outer room container owns LIVE entry/exit. The nested playback Fragment
        // is observed only through its four stable room-ID getters, never broad callbacks.
        hookLiveFragment(lp.classLoader, ROOM_FRAGMENT, new String[] {
            "onResume", "endRoom"
        });
        hookStableRoomIdGetters(lp.classLoader);
    }


    /**
     * Capture successful PCM16 AudioTrack writes after Android accepted them. Work is copied to a
     * bounded queue; socket I/O is performed by HookPcmSocketClient's worker, never on this thread.
     */
    private void hookAudioTrackWrites() {
        try {
            XposedBridge.hookAllMethods(AudioTrack.class, "write", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.getResult() instanceof Integer)) return;
                        int written = (Integer) p.getResult();
                        if (written <= 0 || p.args == null || p.args.length < 3) return;
                        AudioTrack track = (AudioTrack) p.thisObject;
                        if (!firstAudioWriteLogged) {
                            firstAudioWriteLogged = true;
                            Object payload = p.args[0];
                            XposedBridge.log(TAG + "first AudioTrack.write pid=" + android.os.Process.myPid()
                                + " process=" + currentProcessName
                                + " encoding=" + track.getAudioFormat()
                                + " rate=" + track.getSampleRate()
                                + " channels=" + track.getChannelCount()
                                + " payload=" + (payload == null ? "null" : payload.getClass().getSimpleName())
                                + " written=" + written);
                        }
                        int offset = p.args[1] instanceof Integer ? (Integer) p.args[1] : 0;
                        Object data = p.args[0];
                        if (data instanceof short[]) {
                            short[] pcm = (short[]) data;
                            if (offset >= 0 && offset < pcm.length)
                                HookPcmSocketClient.offerShorts(track, pcm, offset,
                                    Math.min(written, pcm.length - offset));
                        } else if (data instanceof float[]) {
                            float[] pcm = (float[]) data;
                            if (offset >= 0 && offset < pcm.length)
                                HookPcmSocketClient.offerFloats(track, pcm, offset,
                                    Math.min(written, pcm.length - offset));
                        } else if (data instanceof byte[]) {
                            byte[] pcm = (byte[]) data;
                            if (offset >= 0 && offset < pcm.length)
                                HookPcmSocketClient.offerBytes(track, pcm, offset,
                                    Math.min(written, pcm.length - offset));
                        } else if (data instanceof ByteBuffer) {
                            HookPcmSocketClient.offerByteBuffer(track, (ByteBuffer) data, written);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "AudioTrack PCM capture skipped: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "hooked AudioTrack.write PCM16 overloads");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "AudioTrack hook failed: " + t);
        }
    }

    /**
     * Inventory TikTok's actual feed/video Fragment lifecycle transitions without changing
     * subtitle state. This identifies a reliable non-LIVE page signal before we use it to
     * clear captions; generic AudioTrack replacement is intentionally not treated as a boundary.
     */
    private void hookTikTokFragmentPageDiagnostics(ClassLoader loader) {
        try {
            Class<?> fragment = XposedHelpers.findClass("androidx.fragment.app.Fragment", loader);
            // Fragment.onResume/onPause are commonly overridden by subclasses, so hooking
            // those base methods does not reliably observe dispatch. Hook Fragment's internal
            // perform* dispatch methods instead; they run for every concrete Fragment instance.
            int hookedMethods = 0;
            for (String lifecycleMethod : new String[] {"performResume", "performPause", "performStart", "performStop"}) {
                Set<XC_MethodHook.Unhook> installed = XposedBridge.hookAllMethods(fragment, lifecycleMethod, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object instance = p.thisObject;
                            if (instance == null) return;
                            String owner = instance.getClass().getName();
                            String lower = owner.toLowerCase(java.util.Locale.ROOT);
                            boolean tiktokClass = lower.startsWith("com.ss.android.ugc.aweme.") ||
                                lower.startsWith("com.bytedance.android.");
                            boolean pageClass = lower.contains("feed") || lower.contains("video") ||
                                lower.contains("player") || lower.contains("live");
                            if (!tiktokClass || !pageClass) return;
                            int instanceId = System.identityHashCode(instance);
                            String key = "page-fragment:" + owner + "#" + lifecycleMethod + "#" + instanceId;
                            String signature = owner + "#" + lifecycleMethod + ";instance=" + instanceId;
                            if (shouldEmitCandidateDiagnostic(key, signature)) {
                                emit("TIKTOK_PAGE_DIAGNOSTIC", owner, lifecycleMethod, false,
                                    "fragmentLifecycle=" + signature, instanceId, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "page Fragment diagnostic skipped: " + t);
                        }
                    }
                });
                if (installed != null && !installed.isEmpty()) hookedMethods += installed.size();
            }
            XposedBridge.log(TAG + "hooked androidx Fragment perform* lifecycle diagnostics methods=" + hookedMethods);
            if (hookedMethods == 0) {
                XposedBridge.log(TAG + "WARNING: no androidx Fragment perform* methods hooked; feed page lifecycle probe unavailable");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "feed/video Fragment diagnostics unavailable: " + t);
        }
    }



    /**
     * Narrow entry point into TikTok's real feed pager. We report hook installation
     * independently from callback observations so a missing probe event is diagnosable.
     * Candidate methods are hooked only on the concrete ability class returned by TikTok;
     * there is no global ClassLoader scan and no recursive object-graph traversal.
     */
    private void hookHomepageViewPagerAbility(ClassLoader loader) {
        final String owner = "com.ss.android.ugc.aweme.main.MainActivity";
        try {
            Class<?> activity = XposedHelpers.findClass(owner, loader);
            emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                false, "stage=class-found;classLoader=" +
                (activity.getClassLoader() == null ? "bootstrap" :
                    activity.getClassLoader().getClass().getName()),
                System.identityHashCode(activity), false);
            Set<XC_MethodHook.Unhook> installed = XposedBridge.hookAllMethods(
                activity, "homepageViewPagerAbilityWithKnitExp", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object ability = p.getResult();
                            if (ability == null) {
                                emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                                    false, "stage=callback;result=null", p.thisObject == null ? 0 :
                                    System.identityHashCode(p.thisObject), false);
                                return;
                            }
                            Class<?> type = ability.getClass();
                            String className = type.getName();
                            String classKey = "homepage-pager-ability:" + className;
                            if (!INSTALLED.add(classKey)) return;

                            int emitted = 0;
                            int selectionMatched = 0;
                            int selectionHooked = 0;
                            int selectionHookFailed = 0;
                            int hierarchyDepth = 0;
                            Class<?> current = type;
                            while (current != null && current != Object.class &&
                                   hierarchyDepth++ < 3 && emitted < 24) {
                                for (Method method : current.getDeclaredMethods()) {
                                    if (emitted >= 40) break;
                                    if (method.isSynthetic() || method.isBridge() ||
                                        Modifier.isStatic(method.getModifiers()) ||
                                        method.getParameterTypes().length > 3) continue;
                                    String name = method.getName();
                                    String lower = name.toLowerCase(java.util.Locale.ROOT);
                                    if (!(lower.contains("page") || lower.contains("select") ||
                                          lower.contains("current") || lower.contains("scroll") ||
                                          lower.contains("position") || lower.contains("feed") ||
                                          lower.contains("video") || lower.contains("aweme") ||
                                          lower.contains("adapter") || lower.contains("item"))) continue;
                                    StringBuilder signature = new StringBuilder(
                                        current.getName()).append("#").append(name).append("(");
                                    Class<?>[] params = method.getParameterTypes();
                                    for (int i = 0; i < params.length; i++) {
                                        if (i > 0) signature.append(",");
                                        signature.append(params[i].getName());
                                    }
                                    signature.append("):").append(method.getReturnType().getName());
                                    String methodSignature = signature.toString();
                                    emit("TIKTOK_VIDEO_DIAGNOSTIC", owner, "abilityInventory",
                                        false, "abilityClass=" + className +
                                        ";candidateMethod=" + methodSignature,
                                        System.identityHashCode(ability), false);
                                    emitted++;

                                    // Inventory is useful even when the concrete ability exposes no
                                    // selected-page callback. Hook only explicit selection methods;
                                    // never hook onBind/prepare/preload or generic page/data methods.
                                    String lowerName = name.toLowerCase(java.util.Locale.ROOT);
                                    boolean selectionCallback = isPagerSelectionDiagnosticMethod(lowerName);
                                    if (selectionCallback) {
                                        selectionMatched++;
                                        String hookKey = "pager-selection-method:" + methodSignature;
                                        if (INSTALLED.add(hookKey)) {
                                            try {
                                                XposedBridge.hookMethod(method, new XC_MethodHook() {
                                                    @Override protected void afterHookedMethod(MethodHookParam q) {
                                                        String signal = "abilityClass=" + className +
                                                            ";selectionCallback=" + describePagerCallback(q, methodSignature);
                                                        int callbackInstance = q.thisObject == null ? 0 :
                                                            System.identityHashCode(q.thisObject);
                                                        if (shouldEmitCandidateDiagnostic(
                                                                "pager-selection:" + methodSignature + "#" + callbackInstance,
                                                                signal)) {
                                                            emit("TIKTOK_VIDEO_DIAGNOSTIC", owner,
                                                                "pagerSelectionCallback", false, signal,
                                                                callbackInstance, false);
                                                        }
                                                    }
                                                });
                                                selectionHooked++;
                                            } catch (Throwable hookError) {
                                                selectionHookFailed++;
                                                emit("TIKTOK_PROBE_STATUS", owner, name, false,
                                                    "stage=selection-method-hook-failed;signature=" + methodSignature +
                                                    ";error=" + hookError.getClass().getSimpleName(),
                                                    System.identityHashCode(ability), false);
                                            }
                                        }
                                    }
                                }
                                current = current.getSuperclass();
                            }
                            emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                                false, "stage=ability-observed;abilityClass=" + className +
                                ";candidateMethods=" + emitted +
                                ";selectionMethodsMatched=" + selectionMatched +
                                ";selectionHooksInstalled=" + selectionHooked +
                                ";selectionHookFailures=" + selectionHookFailed +
                                ";hierarchyDepth=" + hierarchyDepth,
                                System.identityHashCode(ability), false);
                        } catch (Throwable t) {
                            emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                                false, "stage=callback-error;error=" + t.getClass().getSimpleName(),
                                p.thisObject == null ? 0 : System.identityHashCode(p.thisObject), false);
                        }
                    }
                });
            int count = installed == null ? 0 : installed.size();
            emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                false, "stage=hook-installed;count=" + count, 0, false);
            if (count == 0) {
                emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                    false, "stage=hook-unavailable;reason=no-method-found", 0, false);
            }
        } catch (Throwable t) {
            emit("TIKTOK_PROBE_STATUS", owner, "homepageViewPagerAbilityWithKnitExp",
                false, "stage=class-lookup-failed;error=" + t.getClass().getSimpleName(),
                0, false);
        }
    }

    /**
     * Observe the real Aweme identity getters without scanning the ClassLoader or
     * changing playback/session state. This is diagnostic-only until device logs
     * prove that returned IDs track the item currently bound to the player.
     */
    private void hookAwemeIdentityMethods(final ClassLoader appLoader) {
        final String expectedClass = "com.ss.android.ugc.aweme.feed.model.Aweme";
        try {
            Class<?> loaded = XposedHelpers.findClassIfExists(expectedClass, appLoader);
            if (loaded != null) installAwemeIdentityGetters(loaded);

            // TikTok may load the model lazily or through a secondary class loader.
            // Filter only the exact class name; do not enumerate or inspect all classes.
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object result = p.getResult();
                        if (!(result instanceof Class<?>)) return;
                        Class<?> type = (Class<?>) result;
                        if (expectedClass.equals(type.getName())) installAwemeIdentityGetters(type);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "Aweme class-load probe skipped: " + t.getClass().getSimpleName());
                    }
                }
            });
            XposedBridge.log(TAG + "installed narrow Aweme class-load observer; target=" + expectedClass);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Aweme identity probe install failed: " + t);
            emit("TIKTOK_PROBE_STATUS", expectedClass, "getAid/getId",
                false, "stage=aweme-probe-install-failed;error=" + t.getClass().getSimpleName(), 0, false);
        }
    }


    /**
     * Observe the exact full-feed page-state EventBus subscriber found in Aweme.getAid()
     * caller stacks. This probe is diagnostic-only: it does not infer a current video,
     * emit media-change broadcasts, or clear subtitles. The obfuscated class is deliberately
     * allow-listed by exact name and is hooked lazily when TikTok loads it.
     */
    private void hookFeedPageStateEvent(final ClassLoader appLoader) {
        final String targetClass = "X.06Zs";
        final String targetMethod = "onFullFeedFragmentPageStateChangeEvent";
        try {
            Class<?> loaded = XposedHelpers.findClassIfExists(targetClass, appLoader);
            if (loaded != null) installFeedPageStateEventHook(loaded, targetMethod);
            installInlinePreviewProbeIfLoaded(appLoader,
                "com.ss.android.ugc.aweme.feed.adapter.widget.player.LivePreviewPlayerVM");
            installInlinePreviewProbeIfLoaded(appLoader,
                "com.ss.android.ugc.aweme.feed.adapter.widget.player.LivePreviewPlayerWidget");
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object result = p.getResult();
                        if (!(result instanceof Class<?>)) return;
                        Class<?> type = (Class<?>) result;
                        if (targetClass.equals(type.getName())) {
                            installFeedPageStateEventHook(type, targetMethod);
                        }
                        String loadedName = type.getName();
                        if ("com.ss.android.ugc.aweme.feed.adapter.widget.player.LivePreviewPlayerVM".equals(loadedName) ||
                            "com.ss.android.ugc.aweme.feed.adapter.widget.player.LivePreviewPlayerWidget".equals(loadedName)) {
                            installInlinePreviewObjectProbe(type);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "Feed page-state class-load probe skipped: " +
                            t.getClass().getSimpleName());
                    }
                }
            });
            emit("TIKTOK_PROBE_STATUS", targetClass, targetMethod, false,
                "stage=feed-page-state-class-observer-installed", 0, false);
        } catch (Throwable t) {
            emit("TIKTOK_PROBE_STATUS", targetClass, targetMethod, false,
                "stage=feed-page-state-probe-install-failed;error=" +
                    t.getClass().getSimpleName(), 0, false);
            XposedBridge.log(TAG + "Feed page-state probe install failed: " + t);
        }
    }

    /**
     * Diagnostic-only probe for the exact inline-preview binding path observed in the
     * 2026-12-18 device trace. Unlike the withdrawn Aweme#getAid stack hook, this hooks
     * only the two observed owner methods and never changes media/session/subtitle state.
     */
    private void installInlinePreviewProbeIfLoaded(ClassLoader loader, String className) {
        try {
            Class<?> type = XposedHelpers.findClassIfExists(className, loader);
            if (type != null) installInlinePreviewObjectProbe(type);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "inline preview class lookup skipped: " +
                t.getClass().getSimpleName());
        }
    }

    private void installInlinePreviewObjectProbe(final Class<?> ownerClass) {
        final String className = ownerClass.getName();
        final String methodName = className.endsWith("LivePreviewPlayerVM") ? "Vb3" : "h2";
        final String installKey = "inline-preview-object:" + className + "@" +
            System.identityHashCode(ownerClass.getClassLoader());
        if (!INSTALLED.add(installKey)) return;
        try {
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                ownerClass, methodName, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            int instanceId = p.thisObject == null ? 0 :
                                System.identityHashCode(p.thisObject);
                            String sampleKey = className + "#" + instanceId;
                            long sampleAtMs = System.currentTimeMillis();
                            int sampleNo = claimInlinePreviewSample(sampleKey, sampleAtMs);
                            if (sampleNo == 0) return;
                            String signal = describeInlinePreviewObject(p, methodName) +
                                ";previewArg0Identity=" + describeAwemeIdentity(
                                    p.args != null && p.args.length > 0 ? p.args[0] : null) +
                                ";previewResultIdentity=" + describeAwemeIdentity(p.getResult()) +
                                ";sampleNo=" + sampleNo +
                                ";sampleAtMs=" + sampleAtMs +
                                ";selectedFeedAid=" + (lastSelectedFeedPageAid.isEmpty()
                                    ? "unknown" : lastSelectedFeedPageAid) +
                                ";playerControllerAid=" + (lastPlayerControllerAid.isEmpty()
                                    ? "unknown" : lastPlayerControllerAid) +
                                ";stableRoomId=" + (lastObservedRoomId.isEmpty()
                                    ? "unknown" : lastObservedRoomId);
                            if (shouldEmitCandidateDiagnostic(
                                    "inline-preview-object:" + sampleKey, signal)) {
                                emit("TIKTOK_VIDEO_DIAGNOSTIC", className,
                                    "inlineLivePreviewObject", false, signal,
                                    instanceId, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "inline preview object probe skipped: " +
                                t.getClass().getSimpleName());
                        }
                    }
                });
            int count = hooks == null ? 0 : hooks.size();
            emit("TIKTOK_PROBE_STATUS", className, methodName, false,
                "stage=inline-preview-object-hook-installed;count=" + count,
                0, false);
            XposedBridge.log(TAG + "inline preview object probe " + className +
                "#" + methodName + " hooks=" + count);
        } catch (Throwable t) {
            emit("TIKTOK_PROBE_STATUS", className, methodName, false,
                "stage=inline-preview-object-hook-failed;error=" +
                    t.getClass().getSimpleName(), 0, false);
            XposedBridge.log(TAG + "inline preview object hook failed: " + t);
        }
    }

    /**
     * Returns a one-based sample number for an existing exact preview callback.
     * A VM/Widget instance is sampled at most five times with a 500 ms minimum interval.
     * No timer, observer, extra TikTok method hook, or media-state mutation is introduced.
     */
    private static int claimInlinePreviewSample(String key, long nowMs) {
        synchronized (INLINE_PREVIEW_SAMPLE_LOCK) {
            int count = INLINE_PREVIEW_SAMPLE_COUNTS.containsKey(key)
                ? INLINE_PREVIEW_SAMPLE_COUNTS.get(key) : 0;
            long previousAt = INLINE_PREVIEW_SAMPLE_TIMES.containsKey(key)
                ? INLINE_PREVIEW_SAMPLE_TIMES.get(key) : 0L;
            if (count >= 5 || (previousAt > 0L && nowMs - previousAt < 500L)) return 0;
            count++;
            INLINE_PREVIEW_SAMPLE_COUNTS.put(key, count);
            INLINE_PREVIEW_SAMPLE_TIMES.put(key, nowMs);
            if (INLINE_PREVIEW_SAMPLE_COUNTS.size() > 64) {
                INLINE_PREVIEW_SAMPLE_COUNTS.clear();
                INLINE_PREVIEW_SAMPLE_TIMES.clear();
                INLINE_PREVIEW_SAMPLE_COUNTS.put(key, count);
                INLINE_PREVIEW_SAMPLE_TIMES.put(key, nowMs);
            }
            return count;
        }
    }

    /**
     * Read only a small allow-listed set of direct fields. Object references are logged
     * as class + identity; only an Aweme reference is queried for its existing getAid().
     * No recursive object-graph traversal, method enumeration, or state mutation.
     */
    private static String describeInlinePreviewObject(
            XC_MethodHook.MethodHookParam p, String methodName) {
        StringBuilder out = new StringBuilder("probe=inline-preview-owner;method=")
            .append(methodName).append(";owner=")
            .append(p.thisObject == null ? "null" : p.thisObject.getClass().getName())
            .append(";instance=").append(p.thisObject == null ? 0 :
                System.identityHashCode(p.thisObject));
        if (p.args != null) {
            for (int i = 0; i < Math.min(p.args.length, 4); i++) {
                Object arg = p.args[i];
                out.append(";arg").append(i).append("=");
                appendPreviewDiagnosticValue(out, "arg" + i, arg, true);
            }
        }

        // Bounded field inventory. In addition to direct values, read the current value
        // only from known LiveData-family fields via their standard getValue() API.
        // This is diagnostic-only: no observers are registered and no state is changed.
        Object target = p.thisObject;
        if (target != null) {
            int inspected = 0;
            Class<?> type = target.getClass();
            int depth = 0;
            while (type != null && type != Object.class && depth < 4 && inspected < 48) {
                for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                    if (inspected >= 48) break;
                    if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                    inspected++;
                    String raw = field.getName();
                    String declared = field.getType().getName();
                    String normalized = raw.toLowerCase(java.util.Locale.ROOT).replace("_", "");
                    boolean semanticName = normalized.contains("aweme") ||
                        normalized.contains("room") || normalized.contains("live") ||
                        normalized.contains("preview") || normalized.contains("player") ||
                        normalized.contains("model") || normalized.contains("video") ||
                        normalized.contains("state") || normalized.contains("type") ||
                        normalized.contains("status") || normalized.contains("current") ||
                        normalized.contains("item") || normalized.equals("aid");
                    out.append(";field").append(inspected).append(".")
                        .append(raw).append(":").append(declared).append("=");
                    try {
                        field.setAccessible(true);
                        Object value = field.get(target);
                        appendPreviewDiagnosticValue(out, raw, value, semanticName);
                    } catch (Throwable ignored) {
                        out.append("unreadable");
                    }
                    if (out.length() > 5200) break;
                }
                if (out.length() > 5200) break;
                type = type.getSuperclass();
                depth++;
            }
        }
        // Inspect only the two explicitly requested owner references one level deep.
        // This does not walk object graphs, register observers, or invoke app callbacks.
        appendNamedOwnerReferenceSnapshot(out, target, "impl");
        appendNamedOwnerReferenceSnapshot(out, target, "dataChannel");

        Object result = p.getResult();
        out.append(";result=");
        appendPreviewDiagnosticValue(out, "result", result, true);
        String value = out.toString();
        return value.length() > 5600 ? value.substring(0, 5600) : value;
    }

    private static void appendNamedOwnerReferenceSnapshot(
            StringBuilder out, Object owner, String wantedField) {
        if (owner == null) return;
        Class<?> type = owner.getClass();
        int depth = 0;
        while (type != null && type != Object.class && depth++ < 4) {
            try {
                java.lang.reflect.Field field = type.getDeclaredField(wantedField);
                if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) {
                    out.append(";").append(wantedField).append("Snapshot=");
                    try {
                        field.setAccessible(true);
                        Object value = field.get(owner);
                        if (value == null) {
                            out.append("null");
                        } else {
                            out.append(value.getClass().getName()).append("@")
                                .append(System.identityHashCode(value));
                            String aid = directAwemeAid(value);
                            if (aid.matches("[0-9]{5,32}")) {
                                out.append(":awemeAid=").append(aid);
                            }
                            // Read only direct scalar/enum fields on this one referenced object.
                            // String values are exposed only for ID/type/state-like field names.
                            int inspected = 0;
                            Class<?> nestedType = value.getClass();
                            int nestedDepth = 0;
                            while (nestedType != null && nestedType != Object.class &&
                                    nestedDepth++ < 2 && inspected < 16) {
                                for (java.lang.reflect.Field nested : nestedType.getDeclaredFields()) {
                                    if (inspected >= 16) break;
                                    if (Modifier.isStatic(nested.getModifiers()) || nested.isSynthetic()) continue;
                                    inspected++;
                                    String name = nested.getName();
                                    String normalized = name.toLowerCase(java.util.Locale.ROOT)
                                        .replace("_", "");
                                    boolean identityName = normalized.contains("id") ||
                                        normalized.contains("aid") || normalized.contains("room") ||
                                        normalized.contains("aweme") || normalized.contains("video") ||
                                        normalized.contains("type") || normalized.contains("state");
                                    out.append("|").append(name).append(":")
                                        .append(nested.getType().getName()).append("=");
                                    try {
                                        nested.setAccessible(true);
                                        Object nestedValue = nested.get(value);
                                        if (nestedValue == null) {
                                            out.append("null");
                                        } else if (nestedValue instanceof Number ||
                                                nestedValue instanceof Boolean ||
                                                nestedValue instanceof Enum<?>) {
                                            out.append(nestedValue);
                                        } else if (nestedValue instanceof String) {
                                            String text = (String) nestedValue;
                                            out.append("String(").append(text.length()).append(")");
                                            if (identityName && text.length() <= 96) {
                                                out.append(":").append(text);
                                            }
                                        } else {
                                            out.append(nestedValue.getClass().getName()).append("@")
                                                .append(System.identityHashCode(nestedValue));
                                            String nestedAid = directAwemeAid(nestedValue);
                                            if (nestedAid.matches("[0-9]{5,32}")) {
                                                out.append(":awemeAid=").append(nestedAid);
                                            }
                                            appendPreviewCollectionSummary(out, nestedValue);
                                        }
                                    } catch (Throwable ignored) {
                                        out.append("unreadable");
                                    }
                                }
                                nestedType = nestedType.getSuperclass();
                            }
                        }
                    } catch (Throwable ignored) {
                        out.append("unreadable");
                    }
                    return;
                }
            } catch (NoSuchFieldException ignored) {
                // Continue only through the owner's superclass chain.
            } catch (Throwable ignored) {
                out.append("unreadable");
                return;
            }
            type = type.getSuperclass();
        }
        out.append(";").append(wantedField).append("Snapshot=not-found");
    }

    /**
     * Summarize only bounded Map/Set contents reachable from the two named preview-owner
     * references. Values are represented by safe scalar/type metadata; no arbitrary toString()
     * calls, recursive traversal, callbacks, or mutation are performed.
     */
    private static void appendPreviewCollectionSummary(StringBuilder out, Object value) {
        // Preserve room for the selected/player IDs appended after this snapshot.
        if (out.length() >= 4400) return;
        if (value instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) value;
            out.append(":mapSize=").append(map.size()).append(":mapEntries=");
            int count = 0;
            try {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (count >= 4) break;
                    if (count > 0) out.append(",");
                    appendPreviewCollectionItem(out, entry.getKey(), true);
                    out.append("->");
                    appendPreviewCollectionItem(out, entry.getValue(), false);
                    count++;
                }
            } catch (Throwable t) {
                out.append("unavailable:").append(t.getClass().getSimpleName());
            }
            if (map.size() > count) out.append(",...");
        } else if (value instanceof Set<?>) {
            Set<?> set = (Set<?>) value;
            out.append(":setSize=").append(set.size()).append(":setItems=");
            int count = 0;
            try {
                for (Object item : set) {
                    if (count >= 4) break;
                    if (count > 0) out.append(",");
                    appendPreviewCollectionItem(out, item, false);
                    count++;
                }
            } catch (Throwable t) {
                out.append("unavailable:").append(t.getClass().getSimpleName());
            }
            if (set.size() > count) out.append(",...");
        }
    }

    private static void appendPreviewCollectionItem(StringBuilder out, Object item,
                                                     boolean key) {
        if (item == null) {
            out.append("null");
        } else if (item instanceof Boolean || item instanceof Number ||
                item instanceof Enum<?>) {
            out.append(item.getClass().getSimpleName()).append(":").append(item);
        } else if (item instanceof String) {
            String text = (String) item;
            out.append("String(").append(text.length()).append(")");
            String lower = text.toLowerCase(java.util.Locale.ROOT);
            if (key || lower.contains("id") || lower.contains("room") ||
                    lower.contains("live") || lower.contains("preview") ||
                    lower.contains("type") || lower.contains("state")) {
                if (text.length() <= 64) out.append(":").append(text);
            }
        } else {
            out.append(item.getClass().getName()).append("@")
                .append(System.identityHashCode(item));
            String aid = directAwemeAid(item);
            if (aid.matches("[0-9]{5,32}")) out.append(":awemeAid=").append(aid);
        }
    }

    private static void appendPreviewDiagnosticValue(StringBuilder out, String fieldName,
                                                       Object value, boolean semanticName) {
        if (value == null) {
            out.append("null");
            return;
        }
        if (value instanceof Boolean || value instanceof Number || value instanceof Enum<?>) {
            out.append(value.getClass().getSimpleName()).append(":").append(value);
            return;
        }
        if (value instanceof String) {
            String text = (String) value;
            out.append("String:").append(text.length()).append("chars");
            if (semanticName && text.length() <= 96) out.append(":").append(text);
            return;
        }

        Class<?> valueClass = value.getClass();
        out.append(valueClass.getName()).append("@").append(System.identityHashCode(value));
        String aid = directAwemeAid(value);
        if (aid.matches("[0-9]{5,32}")) out.append(":awemeAid=").append(aid);

        // NextLiveData/MutableLiveData values were missing from the previous inventory.
        // Restrict invocation to classes whose hierarchy explicitly identifies LiveData.
        if (isLiveDataDiagnosticType(valueClass)) {
            try {
                Method getter = valueClass.getMethod("getValue");
                Object currentValue = getter.invoke(value);
                out.append(":liveDataValue=");
                appendPreviewNestedValue(out, currentValue);
            } catch (Throwable t) {
                out.append(":liveDataValue=unavailable(")
                    .append(t.getClass().getSimpleName()).append(")");
            }
        }
    }

    private static boolean isLiveDataDiagnosticType(Class<?> type) {
        Class<?> current = type;
        int depth = 0;
        while (current != null && current != Object.class && depth++ < 8) {
            String name = current.getName();
            if (name.equals("androidx.lifecycle.LiveData") ||
                name.endsWith(".LiveData") || name.contains("NextLiveData")) return true;
            current = current.getSuperclass();
        }
        return false;
    }

    private static void appendPreviewNestedValue(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
            return;
        }
        if (value instanceof Boolean || value instanceof Number || value instanceof Enum<?>) {
            out.append(value.getClass().getSimpleName()).append(":").append(value);
            return;
        }
        if (value instanceof String) {
            String text = (String) value;
            out.append("String:").append(text.length()).append("chars");
            if (text.length() <= 96) out.append(":").append(text);
            return;
        }
        out.append(value.getClass().getName()).append("@")
            .append(System.identityHashCode(value));
        String aid = directAwemeAid(value);
        if (aid.matches("[0-9]{5,32}")) out.append(":awemeAid=").append(aid);

        // One-level snapshot of the LiveData payload only. Capture booleans (including
        // obfuscated names) and semantically named state/room/type fields for comparison.
        int inspected = 0;
        Class<?> type = value.getClass();
        while (type != null && type != Object.class && inspected < 12) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (inspected >= 12) break;
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                inspected++;
                String name = field.getName();
                String normalized = name.toLowerCase(java.util.Locale.ROOT).replace("_", "");
                boolean semantic = normalized.contains("live") || normalized.contains("room") ||
                    normalized.contains("preview") || normalized.contains("state") ||
                    normalized.contains("type") || normalized.contains("status") ||
                    normalized.contains("aweme") || normalized.contains("video") ||
                    normalized.equals("aid");
                try {
                    field.setAccessible(true);
                    Object nested = field.get(value);
                    if (nested == null) continue;
                    if (nested instanceof Boolean || nested instanceof Enum<?> ||
                        (nested instanceof Number && semantic)) {
                        out.append(";payload.").append(name).append("=")
                            .append(nested);
                    } else if (nested instanceof String && semantic &&
                               ((String) nested).length() <= 96) {
                        out.append(";payload.").append(name).append("=")
                            .append(nested);
                    } else if (nested.getClass().getName().equals(
                            "com.ss.android.ugc.aweme.feed.model.Aweme")) {
                        String nestedAid = directAwemeAid(nested);
                        if (nestedAid.matches("[0-9]{5,32}"))
                            out.append(";payload.").append(name).append(".aid=")
                                .append(nestedAid);
                    }
                } catch (Throwable ignored) { }
            }
            type = type.getSuperclass();
        }
    }

    private void installFeedPageStateEventHook(Class<?> eventClass, String targetMethod) {
        final String className = eventClass.getName();
        final String installKey = "feed-page-state-event:" + className + "@" +
            System.identityHashCode(eventClass.getClassLoader());
        if (!INSTALLED.add(installKey)) return;
        try {
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                eventClass, targetMethod, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            String signature = className + "#" + targetMethod;
                            Object pageStateArg = p.args != null && p.args.length > 0 ? p.args[0] : null;
                            // Keep selected-page state fields at the front of the diagnostic signal.
                            // The previous generic video-object dump was long enough to truncate these
                            // fields before they reached the receiver, hiding page/preview transitions.
                            String pageStateClass = pageStateArg == null ? "null" :
                                pageStateArg.getClass().getName();
                            String pageStateFields = describePageStateFields(pageStateArg);
                            String callbackFields = describePageStateCallbackFields(p.thisObject, p.args);
                            StringBuilder eventArgs = new StringBuilder();
                            if (p.args != null) {
                                for (int i = 0; i < p.args.length && i < 4; i++) {
                                    if (i > 0) eventArgs.append(",");
                                    Object arg = p.args[i];
                                    eventArgs.append(i).append(":").append(
                                        arg == null ? "null" : arg.getClass().getName());
                                }
                            }
                            String signal = "probe=feed-page-state-event;subscriberClass=" +
                                (p.thisObject == null ? "null" : p.thisObject.getClass().getName()) +
                                ";eventClass=" + pageStateClass + ";eventArgs=" + eventArgs +
                                ";callbackFields=" + callbackFields +
                                ";pageStateFields=" + pageStateFields +
                                ";directAwemeArg0Aid=" + directAwemeAid(pageStateArg);
                            int instanceId = p.thisObject == null ? 0 :
                                System.identityHashCode(p.thisObject);
                            if (shouldEmitCandidateDiagnostic(
                                    "feed-page-state-event:" + instanceId, signal)) {
                                emit("TIKTOK_VIDEO_DIAGNOSTIC", className,
                                    "fullFeedPageStateIdentity", false, signal,
                                    instanceId, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "Feed page-state event probe skipped: " +
                                t.getClass().getSimpleName());
                        }
                    }
                });
            int count = hooks == null ? 0 : hooks.size();
            final String resolverInstallKey = "feed-page-state-resolver:" + className + "@" +
                System.identityHashCode(eventClass.getClassLoader());
            if (INSTALLED.add(resolverInstallKey)) {
                try {
                    Set<XC_MethodHook.Unhook> resolverHooks = XposedBridge.hookAllMethods(
                        eventClass, "LJFF", new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                try {
                                    String resolverSignal = describeVideoSignal(p,
                                        className + "#LJFF") +
                                        ";resolverReturn=" + String.valueOf(p.getResult()) +
                                        ";directAwemeArg0Aid=" + directAwemeAid(
                                            p.args != null && p.args.length > 0 ? p.args[0] : null) +
                                        ";" + describeAwemeIdentity(
                                            p.args != null && p.args.length > 0 ? p.args[0] : null);
                                    if (resolverSignal.isEmpty()) {
                                        resolverSignal = describePagerCallback(p,
                                            className + "#LJFF") +
                                            ";identity=not-found-in-feed-page-resolver";
                                    } else {
                                        resolverSignal = "probe=feed-page-state-resolver;" +
                                            resolverSignal;
                                    }
                                    int resolverInstance = p.thisObject == null ? 0 :
                                        System.identityHashCode(p.thisObject);
                                    Object resolverAweme = p.args != null && p.args.length > 0
                                        ? p.args[0] : null;
                                    String resolverAid = directAwemeAid(resolverAweme);
                                    observeFeedVideoCandidate(resolverAid, resolverInstance);
                                    if (isLivePreviewAweme(resolverAweme)) {
                                        emit("TIKTOK_VIDEO_DIAGNOSTIC", className,
                                            "livePreviewPageCandidate", false,
                                            "awemeType=101;resolverReturn=" + String.valueOf(p.getResult()) +
                                                ";candidateAid=" + resolverAid +
                                                ";selectedFeedAid=" + (lastSelectedFeedPageAid.isEmpty()
                                                    ? "unknown" : lastSelectedFeedPageAid) +
                                                ";playerControllerAid=" + (lastPlayerControllerAid.isEmpty()
                                                    ? "unknown" : lastPlayerControllerAid) +
                                                ";resolverInstance=" + resolverInstance,
                                            resolverInstance, false);
                                    }
                                    // LJFF is invoked from onFullFeedFragmentPageStateChangeEvent
                                    // for the page-state item. When its Boolean predicate accepts
                                    // the Aweme, this is a stronger selected-page signal than a
                                    // preload candidate or a delayed PlayerController progress ID.
                                    observeSelectedFeedPage(resolverAweme, resolverAid, p.getResult(), resolverInstance);
                                    if (shouldEmitCandidateDiagnostic(
                                            "feed-page-state-resolver:" + resolverInstance,
                                            resolverSignal)) {
                                        emit("TIKTOK_VIDEO_DIAGNOSTIC", className,
                                            "feedPageStateResolve", false, resolverSignal,
                                            resolverInstance, false);
                                    }
                                } catch (Throwable t) {
                                    XposedBridge.log(TAG + "Feed page-state resolver probe skipped: " +
                                        t.getClass().getSimpleName());
                                }
                            }
                        });
                    int resolverCount = resolverHooks == null ? 0 : resolverHooks.size();
                    emit("TIKTOK_PROBE_STATUS", className, "LJFF", false,
                        "stage=feed-page-state-resolver-hook-installed;count=" + resolverCount,
                        0, false);
                } catch (Throwable resolverError) {
                    emit("TIKTOK_PROBE_STATUS", className, "LJFF", false,
                        "stage=feed-page-state-resolver-hook-failed;error=" +
                            resolverError.getClass().getSimpleName(), 0, false);
                    XposedBridge.log(TAG + "Feed page-state resolver hook failed: " +
                        resolverError);
                }
            }
            emit("TIKTOK_PROBE_STATUS", className, targetMethod, false,
                "stage=feed-page-state-event-hook-installed;count=" + count,
                0, false);
            XposedBridge.log(TAG + "Feed page-state event hooks=" + count +
                " classLoader=" + System.identityHashCode(eventClass.getClassLoader()));
        } catch (Throwable t) {
            emit("TIKTOK_PROBE_STATUS", className, targetMethod, false,
                "stage=feed-page-state-event-hook-failed;error=" +
                    t.getClass().getSimpleName(), 0, false);
            XposedBridge.log(TAG + "Feed page-state event hook failed: " + t);
        }
    }

    /**
     * Observe the exact PlayerController callback seen in raw Aweme getter stacks.
     * This is diagnostic-only: it never changes media identity or subtitle state.
     * The callback's controller/arguments are inspected for an Aweme identity so
     * we can compare it with IDs read by unrelated preload/feed callbacks.
     */
    /** Bounded identity snapshot; diagnostic only, with no arbitrary graph traversal. */
    private static String describeAwemeIdentity(Object value) {
        if (value == null) return "aweme=null";
        if (!"com.ss.android.ugc.aweme.feed.model.Aweme".equals(value.getClass().getName()))
            return "awemeType=" + value.getClass().getName();
        StringBuilder out = new StringBuilder("awemeClass=").append(value.getClass().getName())
            .append(";awemeInstance=").append(System.identityHashCode(value))
            .append(";aid=").append(directAwemeAid(value));
        String[] getters = {"getAwemeType", "getRoomId", "getLiveRoomId",
            "getRoomFeedCellStruct", "getNewLiveRoomData", "isLive", "isLiveReplay"};
        for (String name : getters) {
            try {
                Method getter = value.getClass().getMethod(name);
                if (getter.getParameterTypes().length != 0) continue;
                out.append(";getter.").append(name).append("=");
                appendAwemeDiagnosticScalar(out, getter.invoke(value));
            } catch (NoSuchMethodException ignored) {
                out.append(";getter.").append(name).append("=absent");
            } catch (Throwable t) {
                out.append(";getter.").append(name).append("=error:")
                    .append(t.getClass().getSimpleName());
            }
        }
        int inspected = 0;
        Class<?> type = value.getClass();
        int depth = 0;
        while (type != null && type != Object.class && depth++ < 3 && inspected < 48) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (inspected >= 48) break;
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                String raw = field.getName();
                String key = raw.toLowerCase(java.util.Locale.ROOT).replace("_", "");
                if (!(key.equals("aid") || key.equals("id") || key.contains("room") ||
                    key.contains("live") || key.contains("aweme") || key.contains("type") ||
                    key.contains("preview"))) continue;
                inspected++;
                out.append(";field.").append(raw).append(":")
                    .append(field.getType().getSimpleName()).append("=");
                try {
                    field.setAccessible(true);
                    appendAwemeDiagnosticScalar(out, field.get(value));
                } catch (Throwable t) {
                    out.append("unreadable:").append(t.getClass().getSimpleName());
                }
                if (out.length() > 3400) break;
            }
            if (out.length() > 3400) break;
            type = type.getSuperclass();
        }
        String result = out.toString();
        return result.length() > 3600 ? result.substring(0, 3600) : result;
    }

    /** Type-only discriminator: this identifies a preview Aweme candidate, not visibility. */
    private static boolean isLivePreviewAweme(Object value) {
        if (value == null ||
            !"com.ss.android.ugc.aweme.feed.model.Aweme".equals(value.getClass().getName())) return false;
        try {
            Method getter = value.getClass().getMethod("getAwemeType");
            Object type = getter.invoke(value);
            return type instanceof Number && ((Number) type).intValue() == 101;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void appendAwemeDiagnosticScalar(StringBuilder out, Object value) {
        if (value == null) out.append("null");
        else if (value instanceof Number || value instanceof Boolean || value instanceof Enum<?>)
            out.append(value.getClass().getSimpleName()).append(":").append(value);
        else if (value instanceof String) {
            String text = (String) value;
            out.append("String(").append(text.length()).append(")");
            if (text.length() <= 96) out.append(":").append(text);
        } else {
            out.append(value.getClass().getName()).append("@")
                .append(System.identityHashCode(value));
            String aid = directAwemeAid(value);
            if (aid.matches("[0-9]{5,32}")) out.append(":nestedAwemeAid=").append(aid);
        }
    }

    private static String directAwemeAid(Object value) {
        if (value == null) return "null";
        if (!"com.ss.android.ugc.aweme.feed.model.Aweme".equals(value.getClass().getName()))
            return "not-aweme:" + value.getClass().getName();
        try {
            Method getter = value.getClass().getDeclaredMethod("getAid");
            getter.setAccessible(true);
            Object aid = getter.invoke(value);
            String id = aid == null ? "" : String.valueOf(aid).trim();
            return id.isEmpty() ? "empty" : id;
        } catch (Throwable t) {
            return "error:" + t.getClass().getSimpleName();
        }
    }

    private static String extractVideoGetterAid(String signal) {
        if (signal == null) return "";
        String marker = "videoGetter.getAid=";
        int start = signal.indexOf(marker);
        if (start < 0) return "";
        start += marker.length();
        int end = signal.indexOf(';', start);
        String value = (end < 0 ? signal.substring(start) : signal.substring(start, end)).trim();
        return value.matches("[0-9]{5,32}") ? value : "";
    }

    private void observeFeedVideoCandidate(String candidateAid, int resolverInstance) {
        if (candidateAid == null || !candidateAid.matches("[0-9]{5,32}")) return;
        long now = System.currentTimeMillis();
        String current;
        synchronized (VIDEO_IDENTITY_LOCK) {
            current = lastPlayerControllerAid;
            PENDING_FEED_VIDEO_IDS.entrySet().removeIf(
                entry -> now - entry.getValue() > FEED_VIDEO_CANDIDATE_TTL_MS);
            if (!candidateAid.equals(current)) {
                PENDING_FEED_VIDEO_IDS.put(candidateAid, now);
                while (PENDING_FEED_VIDEO_IDS.size() > 16) {
                    String oldest = null;
                    long oldestAt = Long.MAX_VALUE;
                    for (Map.Entry<String, Long> entry : PENDING_FEED_VIDEO_IDS.entrySet()) {
                        if (entry.getValue() < oldestAt) {
                            oldestAt = entry.getValue();
                            oldest = entry.getKey();
                        }
                    }
                    if (oldest == null) break;
                    PENDING_FEED_VIDEO_IDS.remove(oldest);
                }
            }
        }
        // A resolver may revisit the same feed candidate repeatedly while playback
        // progresses. Keep the first observation per Aid; repeated candidates do not need
        // another cross-process diagnostic broadcast or synchronous Xposed log write.
        String diagnosticKey = "feed-video-candidate:" + candidateAid;
        String diagnosticSignal = "candidateAid=" + candidateAid;
        if (shouldEmitCandidateDiagnostic(diagnosticKey, diagnosticSignal)) {
            emit("TIKTOK_VIDEO_DIAGNOSTIC", "X.06Zs", "feedVideoCandidate",
                false, diagnosticSignal + ";playerAidAtCandidate=" +
                    (current.isEmpty() ? "unknown" : current) +
                    ";candidateQueued=" + !candidateAid.equals(current),
                resolverInstance, false);
        }
    }

    /**
     * Promote an Aweme only when LJFF is called from the full-feed page-state subscriber.
     * Ordinary videos still require resolverResult=true. Inline LIVE previews are a special
     * case: TikTok may return false for the preview Aweme while the page-state callback is
     * processing it, so false is accepted only when the object has the full preview payload.
     */
    private void observeSelectedFeedPage(Object aweme, String aid, Object result, int resolverInstance) {
        if (aid == null || !aid.matches("[0-9]{5,32}")) return;

        // The stack check below is not stable on this TikTok build: the page-state subscriber
        // is obfuscated and the resolver is invoked through an interceptor, so the readable
        // callback name is absent even for the active item. Pair the positive resolver result
        // with the current PlayerController aid instead. This is safe for the initial item and
        // does not promote a preload whose aid is not the currently playing player aid.
        boolean previewType = isLivePreviewAweme(aweme);
        if (!previewType && result instanceof Boolean && ((Boolean) result)) {
            long now = System.currentTimeMillis();
            String previousSelected = "";
            boolean confirmedAgainstPlayer = false;
            synchronized (VIDEO_IDENTITY_LOCK) {
                PENDING_CONFIRMED_FEED_VIDEO_IDS.entrySet().removeIf(
                    entry -> now - entry.getValue() > FEED_VIDEO_CANDIDATE_TTL_MS);
                PENDING_CONFIRMED_FEED_VIDEO_IDS.put(aid, now);
                if (aid.equals(lastPlayerControllerAid) && !aid.equals(lastSelectedFeedPageAid)) {
                    previousSelected = lastSelectedFeedPageAid;
                    lastSelectedFeedPageAid = aid;
                    lastSelectedLivePreviewAid = "";
                    PENDING_CONFIRMED_FEED_VIDEO_IDS.remove(aid);
                    confirmedAgainstPlayer = true;
                }
            }
            if (confirmedAgainstPlayer) {
                emit("TIKTOK_VIDEO_IDENTITY_CONFIRMED", "X.06Zs", "feedVideoIdentityConfirmed",
                    false, "source=feed-page-resolver+player-controller-match;resolverResult=true" +
                        ";previousSelectedAid=" + (previousSelected.isEmpty() ? "unknown" : previousSelected) +
                        ";selectedAid=" + aid,
                    resolverInstance, false, aid);
                return;
            }
        }

        boolean fromFullFeedPageState = false;
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        for (int i = 0; i < frames.length && i < 24; i++) {
            StackTraceElement frame = frames[i];
            if ("X.06Zs".equals(frame.getClassName()) &&
                "onFullFeedFragmentPageStateChangeEvent".equals(frame.getMethodName())) {
                fromFullFeedPageState = true;
                break;
            }
        }
        if (!fromFullFeedPageState) {
            StringBuilder stackSummary = new StringBuilder();
            for (int i = 2; i < frames.length && i < 9; i++) {
                if (stackSummary.length() > 0) stackSummary.append(">");
                stackSummary.append(frames[i].getClassName()).append("#")
                    .append(frames[i].getMethodName());
            }
            String gateSignal = "reason=missing-full-feed-page-state-stack;aid=" + aid +
                ";resolverResult=" + String.valueOf(result) +
                ";awemeType=" + (isLivePreviewAweme(aweme) ? "101" : "ordinary-or-unknown") +
                ";stack=" + stackSummary;
            if (shouldEmitCandidateDiagnostic("selected-feed-gate-stack:" + aid, gateSignal)) {
                emit("TIKTOK_VIDEO_DIAGNOSTIC",
                    "com.ss.android.ugc.aweme.feed.model.Aweme", "selectedFeedIdentityGate",
                    false, gateSignal, resolverInstance, false);
            }
            return;
        }

        boolean previewType = isLivePreviewAweme(aweme);
        if (previewType) {
            // The resolver must have returned a Boolean, but false is valid for this
            // preview-specific path when both preview payload structures are present.
            if (!(result instanceof Boolean) || !hasLivePreviewPayload(aweme)) return;
            String previous;
            synchronized (VIDEO_IDENTITY_LOCK) {
                previous = lastSelectedLivePreviewAid;
                if (aid.equals(previous)) return;
                lastSelectedLivePreviewAid = aid;
                // Treat the preview as the current feed identity so returning to the
                // previous ordinary video is still recognized as a media boundary.
                lastSelectedFeedPageAid = aid;
            }
            emit("TIKTOK_LIVE_PREVIEW_IDENTITY_CONFIRMED",
                "com.ss.android.ugc.aweme.feed.model.Aweme", "livePreviewIdentityConfirmed",
                false, "source=full-feed-page-state-LJFF;awemeType=101" +
                    ";resolverResult=" + String.valueOf(result) +
                    ";roomFeedCellStruct=present;liveExtraInfoStruct=present" +
                    ";previousPreviewAid=" + (previous.isEmpty() ? "unknown" : previous) +
                    ";previewAid=" + aid,
                resolverInstance, false, aid);
            return;
        }

        // Never relax the ordinary-video predicate: only true confirms a normal feed item.
        if (!(result instanceof Boolean) || !((Boolean) result)) return;

        String previous;
        boolean selectedFeedBaselinePresent;
        synchronized (VIDEO_IDENTITY_LOCK) {
            selectedFeedBaselinePresent = !lastSelectedFeedPageAid.isEmpty();
            previous = lastSelectedFeedPageAid;
            if (previous.isEmpty()) previous = lastPlayerControllerAid;
            lastSelectedLivePreviewAid = "";
            // Keep the selected ordinary Feed identity independent from PlayerController,
            // which may temporarily continue reporting a previous item during page handoff.
            if (aid.equals(previous)) {
                lastSelectedFeedPageAid = aid;
                if (!selectedFeedBaselinePresent) {
                    String gateSignal = "reason=aid-matches-player-baseline;aid=" + aid +
                        ";selectedFeedBaselinePresent=false;playerControllerAid=" +
                        (lastPlayerControllerAid.isEmpty() ? "unknown" : lastPlayerControllerAid);
                    if (shouldEmitCandidateDiagnostic("selected-feed-gate-baseline:" + aid, gateSignal)) {
                        emit("TIKTOK_VIDEO_DIAGNOSTIC",
                            "com.ss.android.ugc.aweme.feed.model.Aweme", "selectedFeedIdentityGate",
                            false, gateSignal, resolverInstance, false);
                    }
                }
                return;
            }
            lastSelectedFeedPageAid = aid;
        }
        emit("TIKTOK_VIDEO_IDENTITY_CONFIRMED", "X.06Zs", "feedVideoIdentityConfirmed",
            false, "source=full-feed-page-state-LJFF;resolverResult=true" +
                ";previousSelectedAid=" + (previous.isEmpty() ? "unknown" : previous) +
                ";selectedAid=" + aid,
            resolverInstance, false, aid);
    }

    /**
     * Require both the aweme_type=101 discriminator and the two preview-specific payloads
     * observed in diagnostics. A type-101 candidate without these structures is not promoted.
     */
    private static boolean hasLivePreviewPayload(Object value) {
        if (!isLivePreviewAweme(value)) return false;
        try {
            Method roomFeedGetter = value.getClass().getMethod("getRoomFeedCellStruct");
            if (roomFeedGetter.getParameterTypes().length != 0 ||
                roomFeedGetter.invoke(value) == null) return false;
        } catch (Throwable ignored) {
            return false;
        }

        Class<?> type = value.getClass();
        int depth = 0;
        while (type != null && type != Object.class && depth++ < 4) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                String name = field.getName();
                if (!"_liveExtraInfoStruct".equals(name) &&
                    !"liveExtraInfoStruct".equals(name)) continue;
                try {
                    field.setAccessible(true);
                    return field.get(value) != null;
                } catch (Throwable ignored) {
                    return false;
                }
            }
            type = type.getSuperclass();
        }
        return false;
    }

    private void observePlayerControllerVideoIdentity(String playerAid, int playerInstance) {
        if (playerAid == null || !playerAid.matches("[0-9]{5,32}")) return;
        long now = System.currentTimeMillis();
        String previous;
        Long candidateAt = null;
        synchronized (VIDEO_IDENTITY_LOCK) {
            previous = lastPlayerControllerAid;
            lastPlayerControllerAid = playerAid;
            PENDING_FEED_VIDEO_IDS.entrySet().removeIf(
                entry -> now - entry.getValue() > FEED_VIDEO_CANDIDATE_TTL_MS);
            if (!previous.isEmpty() && !previous.equals(playerAid)) {
                candidateAt = PENDING_FEED_VIDEO_IDS.remove(playerAid);
                if (candidateAt != null) {
                    lastSelectedFeedPageAid = playerAid;
                }
            }
        }
        if (previous.isEmpty()) {
            Long acceptedAt = null;
            String previousSelected = "";
            synchronized (VIDEO_IDENTITY_LOCK) {
                long now = System.currentTimeMillis();
                PENDING_CONFIRMED_FEED_VIDEO_IDS.entrySet().removeIf(
                    entry -> now - entry.getValue() > FEED_VIDEO_CANDIDATE_TTL_MS);
                acceptedAt = PENDING_CONFIRMED_FEED_VIDEO_IDS.remove(playerAid);
                if (acceptedAt != null && !playerAid.equals(lastSelectedFeedPageAid)) {
                    previousSelected = lastSelectedFeedPageAid;
                    lastSelectedFeedPageAid = playerAid;
                    lastSelectedLivePreviewAid = "";
                } else {
                    acceptedAt = null;
                }
            }
            if (acceptedAt != null) {
                emit("TIKTOK_VIDEO_IDENTITY_CONFIRMED", "X.06Zs", "feedVideoIdentityConfirmed",
                    false, "source=feed-resolver+player-controller-initial-baseline" +
                        ";resolverResult=true;candidateAgeMs=" +
                        Math.max(0L, System.currentTimeMillis() - acceptedAt) +
                        ";previousSelectedAid=" + (previousSelected.isEmpty() ? "unknown" : previousSelected) +
                        ";selectedAid=" + playerAid,
                    playerInstance, false, playerAid);
            } else {
                emit("TIKTOK_VIDEO_DIAGNOSTIC", "com.ss.android.ugc.aweme.feed.controller.PlayerController",
                    "playerIdentityBaseline", false, "playerAid=" + playerAid,
                    playerInstance, false);
            }
            return;
        }
        if (!previous.equals(playerAid) && candidateAt != null) {
            long ageMs = Math.max(0L, now - candidateAt);
            emit("TIKTOK_VIDEO_IDENTITY_CONFIRMED", "X.06Zs", "feedVideoIdentityConfirmed",
                false, "source=LJFF-direct-Aweme-getAid;previousPlayerAid=" + previous +
                    ";confirmedPlayerAid=" + playerAid + ";candidateAgeMs=" + ageMs,
                playerInstance, false, playerAid);
        } else if (!previous.equals(playerAid)) {
            emit("TIKTOK_VIDEO_DIAGNOSTIC", "com.ss.android.ugc.aweme.feed.controller.PlayerController",
                "playerIdentityTransitionUnmatched", false,
                "previousPlayerAid=" + previous + ";playerAid=" + playerAid +
                    ";reason=no-pending-feed-candidate",
                playerInstance, false);
        }
    }

    private void hookPlayerControllerProgress(ClassLoader appLoader) {
        final String className = "com.ss.android.ugc.aweme.feed.controller.PlayerController";
        try {
            Class<?> controller = XposedHelpers.findClassIfExists(className, appLoader);
            if (controller == null) {
                emit("TIKTOK_PROBE_STATUS", className, "onPlayProgressChange", false,
                    "stage=player-controller-class-not-found", 0, false);
                return;
            }
            Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(
                controller, "onPlayProgressChange", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            String signal = describeVideoSignal(p,
                                className + "#onPlayProgressChange");
                            if (signal.isEmpty()) {
                                signal = describePagerCallback(p,
                                    className + "#onPlayProgressChange") +
                                    ";identity=not-found-in-controller-args-result";
                            } else {
                                signal = "probe=player-controller-progress;" + signal;
                            }
                            int instanceId = p.thisObject == null ? 0 :
                                System.identityHashCode(p.thisObject);
                            String playerAid = extractVideoGetterAid(signal);
                            observePlayerControllerVideoIdentity(playerAid, instanceId);
                            // onPlayProgressChange is overloaded. The old shared key was
                            // overwritten by alternating signatures, and progress values made
                            // every callback look new. Key by the concrete overload and log only
                            // when its media identity changes (or once when unavailable).
                            String overloadKey = p.method == null ? "unknown" : p.method.toString();
                            String identitySignal = playerAid.isEmpty()
                                ? "playerAid=unavailable" : "playerAid=" + playerAid;
                            if (shouldEmitCandidateDiagnostic(
                                    "player-progress:" + instanceId + ":" + overloadKey,
                                    identitySignal)) {
                                emit("TIKTOK_VIDEO_DIAGNOSTIC", className,
                                    "playerProgressIdentity", false,
                                    "overload=" + overloadKey + ";" + identitySignal,
                                    instanceId, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "PlayerController progress probe skipped: " +
                                t.getClass().getSimpleName());
                        }
                    }
                });
            int count = hooks == null ? 0 : hooks.size();
            emit("TIKTOK_PROBE_STATUS", className, "onPlayProgressChange", false,
                "stage=player-controller-progress-hook-installed;count=" + count,
                0, false);
            XposedBridge.log(TAG + "PlayerController progress identity probe hooks=" + count);
        } catch (Throwable t) {
            emit("TIKTOK_PROBE_STATUS", className, "onPlayProgressChange", false,
                "stage=player-controller-progress-hook-failed;error=" +
                    t.getClass().getSimpleName(), 0, false);
            XposedBridge.log(TAG + "PlayerController progress probe failed: " + t);
        }
    }

    private void installAwemeIdentityGetters(final Class<?> awemeClass) {
        final String className = awemeClass.getName();
        synchronized (AWEME_HOOKED_CLASSES) {
            if (!AWEME_HOOKED_CLASSES.add(className + "@" +
                    System.identityHashCode(awemeClass.getClassLoader()))) return;
        }
        int hooked = 0;
        for (String getter : new String[] {"getAid", "getId", "getAwemeId"}) {
            try {
                Method method = awemeClass.getDeclaredMethod(getter);
                if (method.getParameterTypes().length != 0 ||
                    method.getReturnType() == Void.TYPE) continue;
                method.setAccessible(true);
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object value = p.getResult();
                            if (value == null) return;
                            String id = String.valueOf(value).trim();
                            if (id.isEmpty() || id.length() > 64) return;
                            int instanceId = p.thisObject == null ? 0 :
                                System.identityHashCode(p.thisObject);
                            String sample = identifyKnownVideoSample(id);
                            String signal = "probe=aweme-identity;class=" + className +
                                ";getter=" + method.getName() + ";value=" + id +
                                ";instance=" + instanceId + ";sample=" + sample +
                                ";classLoader=" + System.identityHashCode(awemeClass.getClassLoader());
                            // Trace the first bounded set of distinct IDs, not only the three
                            // historical URL samples. This exposes TikTok's real getter callers
                            // so we can identify the player/feed binding path without broad hooks.
                            if (shouldTraceAwemeGetterStack()) {
                                Thread caller = Thread.currentThread();
                                StringBuilder stack = new StringBuilder(";callerThread=")
                                    .append(caller.getName()).append("#").append(caller.getId())
                                    .append(";callerStack=");
                                StackTraceElement[] frames = caller.getStackTrace();
                                int added = 0;
                                for (StackTraceElement frame : frames) {
                                    String owner = frame.getClassName();
                                    if ("java.lang.Thread".equals(owner)) continue;
                                    // Keep original class and method names, including obfuscated
                                    // TikTok names. Prefix filtering hid every useful frame on
                                    // some TikTok builds.
                                    stack.append(owner).append("#").append(frame.getMethodName())
                                        .append(":").append(frame.getLineNumber()).append("|");
                                    if (++added >= 12) break;
                                }
                                signal += stack.toString();
                                signal += ";stackTraceSample=rate-limited-raw-stack";
                            }
                            // Generic Aweme getter calls remain diagnostic-only; do not infer
                            // selected media identity from preloaded Feed objects.
                            if (shouldEmitCandidateDiagnostic(
                                    "aweme-getter:" + instanceId + "#" + method.getName(), signal)) {
                                emit("TIKTOK_VIDEO_DIAGNOSTIC", className,
                                    "awemeIdentityGetter", false, signal, instanceId, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "Aweme getter diagnostic skipped: " +
                                method.getName() + " " + t.getClass().getSimpleName());
                        }
                    }
                });
                hooked++;
            } catch (NoSuchMethodException ignored) {
                // This TikTok build may expose only one of the identity getters.
            } catch (Throwable t) {
                XposedBridge.log(TAG + "Aweme getter hook failed " + getter + ": " + t);
            }
        }
        emit("TIKTOK_PROBE_STATUS", className, "AwemeIdentityGetters", false,
            "stage=aweme-class-observed;classLoader=" +
                System.identityHashCode(awemeClass.getClassLoader()) +
                ";hookedGetters=" + hooked, 0, false);
        XposedBridge.log(TAG + "Aweme identity getters hooked class=" + className +
            " count=" + hooked);
    }

    private static String identifyKnownVideoSample(String id) {
        if ("7710003739465157902".equals(id)) return "sample-1";
        if ("7720592994373487873".equals(id)) return "sample-2";
        if ("7719251089517727007".equals(id)) return "sample-3";
        return "none";
    }

    /**
     * Sample raw getter callers throughout the TikTok process lifetime. A process-lifetime
     * unique-ID cap can be exhausted before LiveTrans starts logging, so use a small time
     * throttle instead. This remains diagnostic-only and does not inspect or mutate media state.
     */
    private static boolean shouldTraceAwemeGetterStack() {
        long now = System.nanoTime();
        synchronized (TikTokHook.class) {
            if (lastAwemeStackTraceNanos != 0L &&
                now - lastAwemeStackTraceNanos < 750_000_000L) return false;
            lastAwemeStackTraceNanos = now;
            return true;
        }
    }

    /**
     * Diagnostic-only callback filter. TikTok's concrete ability may expose an obfuscated
     * callback name or a delegate name rather than Android's onPageSelected spelling.
     * Keep this narrow and bounded; none of these callbacks is treated as identity proof.
     */
    private static boolean isPagerSelectionDiagnosticMethod(String lowerName) {
        return lowerName.equals("onpageselected") ||
            lowerName.equals("onviewholderselected") ||
            lowerName.equals("onselected") ||
            lowerName.equals("onpagechange") ||
            lowerName.contains("pageselected") ||
            lowerName.contains("viewholderselected") ||
            lowerName.contains("selectionchanged") ||
            lowerName.contains("selectpage") ||
            lowerName.contains("selectitem") ||
            lowerName.contains("currentpagechanged") ||
            lowerName.contains("currentitemchanged") ||
            lowerName.contains("scrollstatechanged");
    }

    private static String describePagerArgument(Object value) {
        if (value == null) return "null";
        StringBuilder out = new StringBuilder(value.getClass().getName())
            .append("@").append(System.identityHashCode(value));
        if (value instanceof String || value instanceof Number ||
            value instanceof Boolean || value instanceof Character) {
            out.append("=").append(value);
            return out.toString();
        }
        String aid = directAwemeAid(value);
        if (aid.matches("[0-9]{5,32}")) {
            out.append(";awemeAid=").append(aid)
                .append(";livePreviewCandidate=").append(isLivePreviewAweme(value));
            return out.toString();
        }
        if (value instanceof android.view.View) {
            appendPagerViewState(out, (android.view.View) value);
            return out.toString();
        }

        // RecyclerView ViewHolder is not itself a View. Read only its stable positional
        // accessors and itemView; never walk arbitrary fields or adapter contents.
        String className = value.getClass().getName();
        if (className.contains("ViewHolder")) {
            for (String getter : new String[] {
                    "getBindingAdapterPosition", "getAbsoluteAdapterPosition",
                    "getAdapterPosition", "getLayoutPosition", "getItemId"}) {
                appendNoArgDiagnosticGetter(out, value, getter);
            }
            Class<?> type = value.getClass();
            int depth = 0;
            while (type != null && type != Object.class && depth++ < 4) {
                try {
                    java.lang.reflect.Field field = type.getDeclaredField("itemView");
                    field.setAccessible(true);
                    Object itemView = field.get(value);
                    if (itemView instanceof android.view.View) {
                        out.append(";itemView=");
                        appendPagerViewState(out, (android.view.View) itemView);
                    }
                    break;
                } catch (NoSuchFieldException ignored) {
                    type = type.getSuperclass();
                } catch (Throwable ignored) {
                    break;
                }
            }
        }
        return out.toString();
    }

    private static void appendNoArgDiagnosticGetter(StringBuilder out, Object target, String name) {
        try {
            Method getter = target.getClass().getMethod(name);
            if (getter.getParameterTypes().length != 0) return;
            Object result = getter.invoke(target);
            if (result == null || result instanceof Number || result instanceof Boolean ||
                result instanceof String) {
                out.append(";").append(name).append("=").append(result);
            } else {
                out.append(";").append(name).append("Type=").append(result.getClass().getName());
            }
        } catch (Throwable ignored) { }
    }

    private static void appendPagerViewState(StringBuilder out, android.view.View view) {
        try {
            out.append(";visibility=").append(view.getVisibility())
                .append(";shown=").append(view.isShown())
                .append(";attached=").append(view.isAttachedToWindow())
                .append(";windowVisibility=").append(view.getWindowVisibility())
                .append(";size=").append(view.getWidth()).append("x").append(view.getHeight())
                .append(";alpha=").append(view.getAlpha());
        } catch (Throwable ignored) { }
    }

    private static String describePagerCallback(XC_MethodHook.MethodHookParam p, String signature) {
        StringBuilder out = new StringBuilder("probe=pager-ability-callback;signature=")
            .append(signature).append(";thisClass=")
            .append(p.thisObject == null ? "null" : p.thisObject.getClass().getName());
        if (p.args != null) {
            for (int i = 0; i < Math.min(p.args.length, 6); i++) {
                Object arg = p.args[i];
                out.append(";arg").append(i).append("=");
                out.append(describePagerArgument(arg));
            }
        }
        Object result = p.getResult();
        out.append(";result=");
        out.append(describePagerArgument(result));
        return out.length() > 1700 ? out.substring(0, 1700) : out.toString();
    }

    /**
     * Diagnostic-only discovery of TikTok feed/video model binding callbacks.
     * No callback from this probe changes subtitle/session state.
     */
    private void hookFeedVideoClassDiscovery() {
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object result = p.getResult();
                        if (!(result instanceof Class<?>)) return;
                        Class<?> loaded = (Class<?>) result;
                        String name = loaded.getName();
                        if (!isCandidateFeedVideoClass(name)) return;
                        hookFeedVideoClass(loaded);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "feed/video class discovery skipped: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "installed TikTok feed/video class discovery hook");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "feed/video class discovery unavailable: " + t);
        }
    }

    private static boolean isCandidateFeedVideoClass(String name) {
        if (name == null || !(name.startsWith("com.ss.android.ugc.aweme.") ||
                name.startsWith("com.bytedance.android."))) return false;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("feed") || lower.contains("video") ||
            lower.contains("player") || lower.contains("aweme") ||
            lower.contains("item") || lower.contains("adapter");
    }

    private void hookFeedVideoClass(Class<?> type) {
        if (type == null || discoveredVideoClassCount >= 100) return;
        String className = type.getName();
        String classKey = "feed-video-class:" + className;
        if (!INSTALLED.add(classKey)) return;
        discoveredVideoClassCount++;
        XposedBridge.log(TAG + "discovered feed/video class " + className +
            " count=" + discoveredVideoClassCount);
        int localHooks = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (localHooks >= 20 || hookedVideoMethodCount >= 500) break;
            String methodName = method.getName();
            String lower = methodName.toLowerCase(java.util.Locale.ROOT);
            if (Modifier.isAbstract(method.getModifiers()) || method.isSynthetic() || method.isBridge()) continue;
            if (!isCandidateVideoCallback(lower)) continue;
            StringBuilder signature = new StringBuilder(className).append("#").append(methodName).append("(");
            Class<?>[] params = method.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (i > 0) signature.append(",");
                signature.append(params[i].getName());
            }
            signature.append("):").append(method.getReturnType().getName());
            String methodSignature = signature.toString();
            String key = "feed-video-method:" + methodSignature;
            if (!INSTALLED.add(key)) continue;
            try {
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            String signal = describeVideoSignal(p, methodSignature);
                            if (signal.isEmpty()) return;
                            int instanceId = p.thisObject == null ? 0 : System.identityHashCode(p.thisObject);
                            String diagnosticKey = key + "#" + instanceId;
                            if (shouldEmitCandidateDiagnostic(diagnosticKey, signal)) {
                                emit("TIKTOK_VIDEO_DIAGNOSTIC", className, methodName, false,
                                    signal, instanceId, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "video callback probe skipped " + methodSignature + ": " + t);
                        }
                    }
                });
                localHooks++;
                hookedVideoMethodCount++;
                emit("TIKTOK_VIDEO_DIAGNOSTIC", className, methodName, false,
                    "callbackInventory=" + methodSignature, 0, false);
            } catch (Throwable t) {
                XposedBridge.log(TAG + "video callback hook failed " + methodSignature + ": " + t);
            }
        }
        if (localHooks > 0) {
            XposedBridge.log(TAG + "hooked feed/video callbacks class=" + className +
                " methods=" + localHooks + " total=" + hookedVideoMethodCount);
        }
    }

    private static boolean isCandidateVideoCallback(String name) {
        String[] tokens = {"bind", "setdata", "onbind", "update", "play", "prepare",
            "start", "switch", "select", "scroll", "page", "change", "attach", "load",
            "submit", "display", "render", "holder"};
        for (String token : tokens) if (name.contains(token)) return true;
        return false;
    }

    private static String describeVideoSignal(XC_MethodHook.MethodHookParam p, String signature) {
        StringBuilder out = new StringBuilder("callback=").append(signature)
            .append(";thisClass=").append(p.thisObject == null ? "static" : p.thisObject.getClass().getName());
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        boolean found = false;
        if (p.args != null) {
            for (int i = 0; i < Math.min(p.args.length, 8); i++) {
                Object arg = p.args[i];
                if (arg == null) continue;
                out.append(";arg").append(i).append("Class=").append(arg.getClass().getName());
                int before = out.length();
                appendVideoIdentityFields(out, arg, 0, false, seen);
                if (out.length() > before) found = true;
            }
        }
        if (p.thisObject != null) {
            int before = out.length();
            appendVideoIdentityFields(out, p.thisObject, 0, false, seen);
            if (out.length() > before) found = true;
        }
        Object result = p.getResult();
        if (result != null) {
            out.append(";returnClass=").append(result.getClass().getName());
            int before = out.length();
            appendVideoIdentityFields(out, result, 0, false, seen);
            if (out.length() > before) found = true;
        }
        if (!found) return "";
        String value = out.toString();
        return value.length() > 1700 ? value.substring(0, 1700) : value;
    }

    /**
     * Diagnostic-only extraction of the selected feed-page state carried by TikTok's
     * obfuscated page-state event. Keep this deliberately narrow: never log arbitrary
     * strings or traverse the whole object graph.
     */
    /**
     * Capture a bounded snapshot of the page-state subscriber and its first event arguments.
     * TikTok's callback may resolve the selected Aweme through subscriber-owned objects rather
     * than placing the Aweme directly in args[0]. This inspects only identity/state-like fields.
     */
    private static String describePageStateCallbackFields(Object subscriber, Object[] args) {
        StringBuilder out = new StringBuilder();
        if (subscriber != null) {
            out.append("subscriber{");
            String fields = describePageStateFields(subscriber);
            out.append(fields.length() > 300 ? fields.substring(0, 300) : fields).append("}");
        }
        if (args != null) {
            for (int i = 0; i < args.length && i < 4; i++) {
                Object arg = args[i];
                if (arg == null) {
                    out.append(";arg").append(i).append("=null");
                    continue;
                }
                out.append(";arg").append(i).append("{class=").append(arg.getClass().getName());
                String aid = directAwemeAid(arg);
                if (aid.matches("[0-9]{5,32}")) out.append(";awemeAid=").append(aid);
                String fields = describePageStateFields(arg);
                if (!"no-matching-fields".equals(fields) && !"null".equals(fields)) {
                    out.append(";fields=").append(fields.length() > 220 ?
                        fields.substring(0, 220) : fields);
                }
                out.append("}");
                if (out.length() > 760) break;
            }
        }
        String value = out.length() == 0 ? "none" : out.toString();
        return value.length() > 760 ? value.substring(0, 760) : value;
    }

    private static String describePageStateFields(Object root) {
        if (root == null) return "null";
        StringBuilder out = new StringBuilder();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        appendPageStateFields(out, root, 0, seen);
        String value = out.length() == 0 ? "no-matching-fields" : out.toString();
        return value.length() > 900 ? value.substring(0, 900) : value;
    }

    private static void appendPageStateFields(StringBuilder out, Object target, int depth,
                                               IdentityHashMap<Object, Boolean> seen) {
        if (target == null || depth > 3 || seen.size() > 24 ||
            target instanceof String || target instanceof Number || target instanceof Boolean ||
            target.getClass().getName().startsWith("java.")) return;
        if (seen.put(target, Boolean.TRUE) != null) return;
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                String raw = field.getName();
                String name = raw.toLowerCase(java.util.Locale.ROOT).replace("_", "");
                boolean relevant = name.contains("page") || name.contains("state") ||
                    name.contains("status") || name.contains("type") || name.contains("live") ||
                    name.contains("room") || name.contains("position") || name.contains("index") ||
                    name.contains("current") || name.contains("select") || name.contains("preview") ||
                    name.contains("visible") || name.contains("feed") || name.contains("item");
                if (!relevant) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (value == null) continue;
                    if (value instanceof Boolean || value instanceof Enum<?>) {
                        out.append(raw).append("=").append(value).append(",");
                    } else if (value instanceof Number &&
                        (name.contains("position") || name.contains("index") ||
                         name.contains("state") || name.contains("type"))) {
                        out.append(raw).append("=").append(value).append(",");
                    } else if (value instanceof String) {
                        String str = ((String) value).trim();
                        if (str.length() > 0 && str.length() <= 64 &&
                            !str.contains("http") && !str.contains("@")) {
                            out.append(raw).append("=").append(str).append(",");
                        }
                    } else if (!field.getType().isPrimitive() &&
                               (value.getClass().getName().startsWith("X.") ||
                                name.contains("page") || name.contains("state") ||
                                name.contains("item") || name.contains("feed") ||
                                name.contains("current") || name.contains("select"))) {
                        out.append(raw).append("{");
                        appendPageStateFields(out, value, depth + 1, seen);
                        out.append("},");
                    }
                    if (out.length() > 850 || seen.size() > 24) return;
                } catch (Throwable ignored) { }
            }
            type = type.getSuperclass();
        }
    }

    private static void appendVideoIdentityFields(StringBuilder out, Object target, int depth,
                                                   boolean insideVideoObject,
                                                   IdentityHashMap<Object, Boolean> seen) {
        if (target == null || depth > 4 || seen.size() > 80 ||
            target instanceof String || target instanceof Number || target instanceof Boolean ||
            target.getClass().isPrimitive() || target.getClass().getName().startsWith("java.")) return;
        if (seen.put(target, Boolean.TRUE) != null) return;
        Class<?> type = target.getClass();
        String className = type.getName().toLowerCase(java.util.Locale.ROOT);
        boolean videoContext = insideVideoObject || className.contains("aweme") ||
            className.contains("video") || className.contains("item");
        while (type != null && type != Object.class) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                String rawName = field.getName();
                String name = rawName.toLowerCase(java.util.Locale.ROOT).replace("_", "");
                boolean directId = name.equals("awemeid") || name.equals("itemid") ||
                    name.equals("groupid") || name.equals("videoid") ||
                    // TikTok Aweme models commonly store the canonical video identity as `aid`.
                    // Restrict the short field name to a video-model object to avoid unrelated IDs.
                    (videoContext && (name.equals("aid") || name.equals("id") || name.equals("mid")));
                boolean nested = name.contains("aweme") || name.contains("item") ||
                    name.contains("video") || name.contains("feed") || name.contains("model") ||
                    name.contains("data") || name.contains("detail") || name.contains("player") ||
                    name.contains("holder") || name.contains("current") || name.contains("selected") ||
                    name.contains("content") || isVideoModelType(field.getType());
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if (directId && (value instanceof String || value instanceof Number)) {
                        String id = String.valueOf(value).trim();
                        if (!id.isEmpty() && !"0".equals(id) && !"null".equals(id)) {
                            out.append(";videoIdField.").append(rawName).append("=").append(id);
                        }
                    } else if (value != null && !field.getType().isPrimitive() && nested) {
                        appendVideoIdentityFields(out, value, depth + 1,
                            videoContext || name.contains("aweme") || name.contains("item") ||
                                name.contains("video"), seen);
                    }
                } catch (Throwable ignored) { }
                if (out.length() > 1600 || seen.size() > 80) return;
            }
            // Prefer explicit model getters when TikTok obfuscates backing field names.
            for (Method getter : type.getDeclaredMethods()) {
                if (getter.getParameterTypes().length != 0 || Modifier.isStatic(getter.getModifiers())) continue;
                String getterName = getter.getName().toLowerCase(java.util.Locale.ROOT);
                boolean identityGetter = getterName.equals("getawemeid") || getterName.equals("getaid") ||
                    getterName.equals("getitemid") || getterName.equals("getgroupid") ||
                    getterName.equals("getvideoid") || (videoContext && getterName.equals("getid"));
                if (!identityGetter) continue;
                try {
                    getter.setAccessible(true);
                    Object value = getter.invoke(target);
                    if (value instanceof String || value instanceof Number) {
                        String id = String.valueOf(value).trim();
                        if (!id.isEmpty() && !"0".equals(id) && !"null".equals(id)) {
                            out.append(";videoGetter.").append(getter.getName()).append("=").append(id);
                        }
                    }
                } catch (Throwable ignored) { }
                if (out.length() > 1600) return;
            }
            type = type.getSuperclass();
        }
    }

    private static boolean isVideoModelType(Class<?> type) {
        if (type == null) return false;
        String name = type.getName().toLowerCase(java.util.Locale.ROOT);
        return name.contains("aweme") || name.contains("video") || name.contains("item") ||
            name.contains("feed") || name.contains("player") || name.contains("detail");
    }

    private void hookActivityLifecycle() {
        try {
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnResume", Activity.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Activity a = (Activity) p.args[0];
                        if (a != null && LIVE_ACTIVITY.equals(a.getClass().getName()))
                            emit("LIVE_FRAGMENT_VISIBLE", LIVE_ACTIVITY, "activityResume", false);
                    }
                });
            XposedHelpers.findAndHookMethod(Instrumentation.class, "callActivityOnPause", Activity.class,
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        Activity a = (Activity) p.args[0];
                        if (a != null && LIVE_ACTIVITY.equals(a.getClass().getName()))
                            emit("LIVE_FRAGMENT_HIDDEN", LIVE_ACTIVITY, "activityPause", false);
                    }
                });
        } catch (Throwable t) { XposedBridge.log(TAG + "activity hook failed: " + t); }
    }

    private void hookLiveFragment(ClassLoader loader, String className, String[] methods) {
        try {
            Class<?> type = XposedHelpers.findClass(className, loader);
            for (String method : methods) {
                String key = className + "#" + method;
                if (!INSTALLED.add(key)) continue;
                try {
                    Set<XC_MethodHook.Unhook> hooks = XposedBridge.hookAllMethods(type, method, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            // Keep the callback constant-time: no argument graph traversal,
                            // field reflection, or method inventory on TikTok's UI thread.
                            int instanceId = p.thisObject == null ? 0 : System.identityHashCode(p.thisObject);
                            boolean hidden = "endRoom".equals(method);
                            String stableId = hidden ? "" : readStableRoomId(p.thisObject);
                            boolean identityChanged = !hidden && observeRoomIdentity(stableId);
                            emit(hidden ? "LIVE_FRAGMENT_HIDDEN" : "LIVE_FRAGMENT_VISIBLE",
                                className, method, identityChanged,
                                "stableRoomId=" + stableId,
                                instanceId, identityChanged, stableId);
                        }
                    });
                    if (hooks == null || hooks.isEmpty()) XposedBridge.log(TAG + "method unavailable: " + key);
                    else XposedBridge.log(TAG + "hooked " + key + " x" + hooks.size());
                } catch (Throwable t) { XposedBridge.log(TAG + "hook failed " + key + ": " + t); }
            }
            // Keep only the explicitly named LIVE lifecycle callbacks above.
            // Runtime method discovery and reflective hooks across the LIVE class hierarchy
            // are disabled: they add unnecessary hooks to TikTok's playback/UI process and
            // are not required for the confirmed room lifecycle events.
        } catch (Throwable t) { XposedBridge.log(TAG + "class unavailable " + className + ": " + t); }
    }

    /**
     * Observe only TikTok's known stable room-ID getters on the nested playback Fragment.
     * These callbacks are identity observations, not independent LIVE-entry signals.
     */
    private void hookStableRoomIdGetters(ClassLoader loader) {
        final String owner = "com.bytedance.android.livesdk.chatroom.ui.LivePlayFragment";
        final Set<String> getterNames = new HashSet<>(java.util.Arrays.asList(
            "getRoomId", "getLiveRoomId", "get_room_id", "getLive_room_id"
        ));
        try {
            Class<?> root = XposedHelpers.findClass(owner, loader);
            Class<?> type = root;
            int depth = 0;
            int installed = 0;
            while (type != null && type != Object.class && depth++ < 4 &&
                   type.getName().startsWith("com.bytedance.android.livesdk.")) {
                for (Method method : type.getDeclaredMethods()) {
                    if (!getterNames.contains(method.getName()) ||
                        method.getParameterTypes().length != 0 ||
                        Modifier.isStatic(method.getModifiers()) || method.isSynthetic() ||
                        method.isBridge()) continue;
                    Class<?> resultType = method.getReturnType();
                    // The method name and zero-argument signature identify the getter.
                    // Normalize its runtime result instead of assuming TikTok's return type.
                    String signature = type.getName() + "#" + method.getName() +
                        "():" + resultType.getName();
                    if (!INSTALLED.add("stable-room-getter:" + signature)) continue;
                    try {
                        method.setAccessible(true);
                        XposedBridge.hookMethod(method, new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                try {
                                    String roomId = normalizeRoomId(p.getResult());
                                    if (roomId.isEmpty() || p.thisObject == null) return;
                                    int instanceId = System.identityHashCode(p.thisObject);
                                    String signal = "stableRoomIdGetter=" + signature +
                                        ";roomId=" + roomId;
                                    if (!shouldEmitCandidateDiagnostic(
                                            "stable-room-id:" + signature + "#" + instanceId, signal)) return;
                                    emit("LIVE_FRAGMENT_DIAGNOSTIC", owner, method.getName(), false,
                                        signal, instanceId, false, roomId);
                                } catch (Throwable callbackError) {
                                    XposedBridge.log(TAG + "stable room getter callback skipped " +
                                        signature + ": " + callbackError.getClass().getSimpleName());
                                }
                            }
                        });
                        installed++;
                        XposedBridge.log(TAG + "hooked stable room ID getter " + signature);
                    } catch (Throwable hookError) {
                        XposedBridge.log(TAG + "stable room ID getter hook failed " + signature +
                            ": " + hookError.getClass().getSimpleName());
                    }
                }
                type = type.getSuperclass();
            }
            XposedBridge.log(TAG + "stable room ID getter hooks installed=" + installed);
            if (installed == 0) XposedBridge.log(TAG +
                "WARNING: no verified stable room ID getters found on LivePlayFragment");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "LivePlayFragment stable room getter class unavailable: " +
                t.getClass().getSimpleName());
        }
    }

    private void hookDiscoveredRoomCallbacks(Class<?> root, String owner) {
        Class<?> type = root;
        int hierarchyDepth = 0;
        while (type != null && type != Object.class && hierarchyDepth++ < 4) {
            for (Method method : type.getDeclaredMethods()) {
                String name = method.getName();
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                if (!lower.contains("room")) continue;
                if (!(lower.contains("enter") || lower.contains("start") ||
                      lower.contains("change") || lower.contains("switch") ||
                      lower.contains("replace") || lower.contains("join") ||
                      lower.contains("create") || lower.contains("load"))) continue;
                String key = owner + "#" + method.getDeclaringClass().getName() + "#" + name;
                if (!INSTALLED.add(key)) continue;
                try {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            String stableId = extractStableRoomId(p);
                            boolean changed = observeRoomIdentity(stableId);
                            String signal = "stableRoomId=" + stableId + ";discoveredCallback=" + name
                                + ";" + describeRoomSignal(p);
                            emit("LIVE_FRAGMENT_VISIBLE", owner, name, changed, signal,
                                System.identityHashCode(p.thisObject), changed);
                        }
                    });
                    XposedBridge.log(TAG + "discovered room callback " + key);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "discovered room hook failed " + key + ": " + t);
                }
            }
            type = type.getSuperclass();
        }
    }

    /**
     * TikTok changes room state through version-specific player/page callbacks that do not
     * necessarily contain the word "room". Observe a bounded set of candidate callbacks for
     * diagnostics only; these events never create or clear a room epoch.
     */
    private void hookCandidateCallbacks(Class<?> root, String owner) {
        Class<?> type = root;
        int hierarchyDepth = 0;
        while (type != null && type != Object.class && hierarchyDepth++ < 4) {
            for (Method method : type.getDeclaredMethods()) {
                String name = method.getName();
                String lower = name.toLowerCase(java.util.Locale.ROOT);
                // Avoid instrumenting inherited AndroidX Fragment plumbing (which produces
                // hundreds of irrelevant lifecycle callbacks). Keep TikTok-owned room getters
                // and transition callbacks, plus directly declared methods on the root class.
                boolean tikTokOwned = method.getDeclaringClass().getName().startsWith("com.bytedance.android.livesdk.");
                if (!tikTokOwned || !isCandidateRoomCallback(lower) ||
                    Modifier.isStatic(method.getModifiers()) || method.isSynthetic() || method.isBridge()) continue;

                StringBuilder signature = new StringBuilder(method.getDeclaringClass().getName())
                    .append("#").append(name).append("(");
                Class<?>[] parameters = method.getParameterTypes();
                for (int i = 0; i < parameters.length; i++) {
                    if (i > 0) signature.append(",");
                    signature.append(parameters[i].getName());
                }
                signature.append("):").append(method.getReturnType().getName());
                String methodSignature = signature.toString();
                String key = "candidate:" + methodSignature;
                if (!INSTALLED.add(key)) continue;

                // Record the available callback inventory once per loaded TikTok class version.
                emit("LIVE_FRAGMENT_DIAGNOSTIC", owner, name, false,
                    "candidateMethodInventory=" + methodSignature, 0, false);
                try {
                    XposedBridge.hookMethod(method, new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            int instanceId = p.thisObject == null ? 0 : System.identityHashCode(p.thisObject);
                            String stableId = extractStableRoomId(p);
                            Object returned = p.getResult();
                            boolean roomIdGetter = "getRoomId".equals(name) ||
                                "getLiveRoomId".equals(name) || "get_room_id".equals(name) ||
                                "getLive_room_id".equals(name);
                            String returnSignal = "";
                            if (roomIdGetter) {
                                String returnedRoomId = normalizeRoomId(returned);
                                if (!returnedRoomId.isEmpty()) {
                                    returnSignal = ";getterRoomId=" + returnedRoomId;
                                    stableId = returnedRoomId;
                                } else {
                                    stableId = readStableRoomId(p.thisObject);
                                    if (!stableId.isEmpty()) returnSignal = ";roomIdReadAfterCallback=true";
                                }
                            } else {
                                // Re-read the Fragment's live room ID after every candidate callback.
                                // The callback arguments/fields can still expose the previous room
                                // while TikTok has already committed the new room to its current model.
                                String callbackRoomId = readStableRoomId(p.thisObject);
                                if (!callbackRoomId.isEmpty()) {
                                    stableId = callbackRoomId;
                                    returnSignal = ";roomIdReadAfterCallback=true";
                                }
                            }
                            String signal = "candidateCallback=" + methodSignature +
                                ";stableRoomId=" + stableId + returnSignal + ";" + describeRoomSignal(p);
                            // Keep getter observations diagnostic-only here. The app process
                            // validates the instance against its persisted active Fragment state.
                            String diagnosticKey = key + "#" + instanceId;
                            if (shouldEmitCandidateDiagnostic(diagnosticKey, signal)) {
                                emit("LIVE_FRAGMENT_DIAGNOSTIC", owner, name, false,
                                    signal, instanceId, false, stableId);
                            }
                        }
                    });
                    XposedBridge.log(TAG + "hooked candidate callback " + methodSignature);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "candidate callback hook failed " + methodSignature + ": " + t);
                }
            }
            type = type.getSuperclass();
        }
    }

    private static String normalizeRoomId(Object value) {
        if (value instanceof Number) {
            long id = ((Number) value).longValue();
            return id > 0L ? String.valueOf(id) : "";
        }
        if (value instanceof String) {
            String id = ((String) value).trim();
            return !id.isEmpty() && !"0".equals(id) && !"null".equals(id) ? id : "";
        }
        return "";
    }

    /**
     * Read the current room identity from the same Fragment after a room/player transition
     * callback. This closes the gap where TikTok updates its model but does not itself invoke
     * getRoomId() during the callback we already observe.
     */
    private static String readStableRoomId(Object fragment) {
        if (fragment == null) return "";
        Class<?> type = fragment.getClass();
        int depth = 0;
        while (type != null && type != Object.class && depth++ < 5) {
            for (Method method : type.getDeclaredMethods()) {
                String name = method.getName();
                if (!("getRoomId".equals(name) || "getLiveRoomId".equals(name) ||
                      "get_room_id".equals(name) || "getLive_room_id".equals(name)) ||
                    method.getParameterTypes().length != 0 ||
                    Modifier.isStatic(method.getModifiers())) continue;
                try {
                    method.setAccessible(true);
                    String id = normalizeRoomId(method.invoke(fragment));
                    if (!id.isEmpty()) return id;
                } catch (Throwable ignored) { }
            }
            type = type.getSuperclass();
        }
        return "";
    }

    private static boolean isCandidateRoomCallback(String name) {
        String[] tokens = {
            "room", "live", "enter", "switch", "change", "replace", "join",
            "create", "load", "page", "fragment", "player", "stream", "prepare",
            "start", "attach", "route"
        };
        for (String token : tokens) if (name.contains(token)) return true;
        return false;
    }

    private static boolean shouldEmitCandidateDiagnostic(String key, String signature) {
        synchronized (LAST_DIAGNOSTIC_SIGNATURE) {
            String previous = LAST_DIAGNOSTIC_SIGNATURE.get(key);
            if (signature.equals(previous)) return false;
            if (LAST_DIAGNOSTIC_SIGNATURE.size() > 256) LAST_DIAGNOSTIC_SIGNATURE.clear();
            LAST_DIAGNOSTIC_SIGNATURE.put(key, signature);
            return true;
        }
    }

    private static boolean isNewRoomMethod(String m) {
        return "startRoom".equals(m) || "enterRoom".equals(m) || "onRoomEnter".equals(m)
            || "onRoomStart".equals(m) || "onRoomChanged".equals(m);
    }
    private static boolean isHiddenMethod(String m) {
        return "onConceal".equals(m) || "endRoom".equals(m) || "onPause".equals(m);
    }

    private static String describeRoomSignal(XC_MethodHook.MethodHookParam p) {
        StringBuilder out = new StringBuilder();
        out.append("instance=").append(System.identityHashCode(p.thisObject));
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        if (p.args != null) {
            for (int i = 0; i < Math.min(p.args.length, 8); i++) {
                Object value = p.args[i];
                if (value == null) continue;
                out.append(";arg").append(i).append("Type=").append(value.getClass().getName());
                if (value instanceof String || value instanceof Number || value instanceof Boolean) {
                    out.append(";arg").append(i).append("=").append(String.valueOf(value));
                }
                appendRoomFields(out, value, 0, false, seen);
            }
        }
        appendRoomFields(out, p.thisObject, 0, false, seen);
        String result = out.toString();
        return result.length() > 1800 ? result.substring(0, 1800) : result;
    }

    private static String extractStableRoomId(XC_MethodHook.MethodHookParam p) {
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        if (p.args != null) {
            for (int i = 0; i < Math.min(p.args.length, 8); i++) {
                String value = findRoomId(p.args[i], 0, false, seen);
                if (!value.isEmpty()) return value;
            }
        }
        return findRoomId(p.thisObject, 0, false, seen);
    }

    private static boolean observeRoomIdentity(String roomId) {
        if (roomId == null || roomId.isEmpty()) return false;
        synchronized (TikTokHook.class) {
            if (lastObservedRoomId.isEmpty()) {
                lastObservedRoomId = roomId;
                XposedBridge.log(TAG + "initial stable room identity=" + roomId);
                return false;
            }
            if (lastObservedRoomId.equals(roomId)) return false;
            String previous = lastObservedRoomId;
            lastObservedRoomId = roomId;
            XposedBridge.log(TAG + "stable room identity changed " + previous + " -> " + roomId);
            return true;
        }
    }

    private static String findRoomId(Object target, int depth, boolean insideRoomObject,
                                     IdentityHashMap<Object, Boolean> seen) {
        if (target == null || depth > 3 || seen.size() > 100 ||
            target instanceof String || target instanceof Number || target instanceof Boolean ||
            target.getClass().isPrimitive() || target.getClass().getName().startsWith("java.")) return "";
        if (seen.put(target, Boolean.TRUE) != null) return "";
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                String name = field.getName().toLowerCase(java.util.Locale.ROOT);
                boolean roomIdField = name.equals("roomid") || name.equals("mroomid") ||
                    name.equals("live_room_id") || name.equals("liveroomid") ||
                    name.equals("mliveroomid") || name.equals("room_id") ||
                    name.equals("roomkey") || name.equals("mroomkey");
                boolean nestedRoom = name.contains("room") || name.contains("live") ||
                    name.contains("model") || name.contains("data") || name.contains("info") ||
                    name.contains("state");
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if ((roomIdField || (insideRoomObject && (name.equals("id") || name.equals("mid")))) &&
                        (value instanceof String || value instanceof Number)) {
                        String candidate = String.valueOf(value).trim();
                        if (!candidate.isEmpty() && !"0".equals(candidate) && !"null".equals(candidate)) return candidate;
                    }
                    if (value != null && !field.getType().isPrimitive() && nestedRoom) {
                        String nested = findRoomId(value, depth + 1,
                            name.contains("room") || name.contains("live") || insideRoomObject, seen);
                        if (!nested.isEmpty()) return nested;
                    }
                } catch (Throwable ignored) { }
                if (seen.size() > 100) break;
            }
            type = type.getSuperclass();
        }
        return "";
    }

    private static void appendRoomFields(StringBuilder out, Object target, int depth,
                                         boolean insideRoomObject, IdentityHashMap<Object, Boolean> seen) {
        if (target == null || depth > 3 || seen.size() > 100 ||
            target instanceof String || target instanceof Number || target instanceof Boolean ||
            target.getClass().isPrimitive() || target.getClass().getName().startsWith("java.")) return;
        if (seen.put(target, Boolean.TRUE) != null) return;
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                String name = field.getName().toLowerCase(java.util.Locale.ROOT);
                boolean roomIdField = name.equals("roomid") || name.equals("mroomid") ||
                    name.equals("live_room_id") || name.equals("liveroomid") ||
                    name.equals("mliveroomid") || name.equals("room_id") ||
                    name.equals("roomkey") || name.equals("mroomkey");
                boolean nestedRoom = name.contains("room") || name.contains("live") ||
                    name.contains("model") || name.contains("data") || name.contains("info") ||
                    name.contains("state");
                try {
                    field.setAccessible(true);
                    Object value = field.get(target);
                    if ((roomIdField || (insideRoomObject && (name.equals("id") || name.equals("mid")))) &&
                        (value instanceof String || value instanceof Number)) {
                        out.append(";roomField.").append(field.getName()).append("=")
                            .append(String.valueOf(value));
                    } else if (value != null && !field.getType().isPrimitive() && nestedRoom) {
                        appendRoomFields(out, value, depth + 1,
                            name.contains("room") || name.contains("live") || insideRoomObject, seen);
                    }
                } catch (Throwable ignored) { }
                if (out.length() > 1700 || seen.size() > 100) return;
            }
            type = type.getSuperclass();
        }
    }

    private void emit(String type, String owner, String method, boolean forceNewRoom) {
        emit(type, owner, method, forceNewRoom, "no-room-signal", 0);
    }

    private void emit(String type, String owner, String method, boolean forceNewRoom, String roomSignal, int instanceId) {
        emit(type, owner, method, forceNewRoom, roomSignal, instanceId, false);
    }

    private void emit(String type, String owner, String method, boolean forceNewRoom, String roomSignal,
                      int instanceId, boolean stableRoomIdentityChanged) {
        emit(type, owner, method, forceNewRoom, roomSignal, instanceId, stableRoomIdentityChanged, "");
    }

    /**
     * Capture TikTok's Application context after attach. handleLoadPackage runs before this
     * point, so probe-install events must be buffered rather than silently discarded.
     */
    private void hookApplicationContextCapture() {
        try {
            XposedBridge.hookAllMethods(Application.class, "attach", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length == 0 || !(p.args[0] instanceof Context)) {
                            XposedBridge.log(TAG + "application context capture failed: attach context missing");
                            return;
                        }
                        Context context = ((Context) p.args[0]).getApplicationContext();
                        if (context == null) context = (Context) p.args[0];
                        tikTokApplicationContext = context;
                        flushPendingEvents(context);
                        XposedBridge.log(TAG + "TikTok application context captured package=" +
                            context.getPackageName() + " process=" + currentProcessName);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "application context capture failed: " + t);
                    }
                }
            });
            XposedBridge.log(TAG + "hooked Application.attach for event context capture");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Application.attach context hook unavailable: " + t);
        }
    }

    private static void flushPendingEvents(Context context) {
        while (true) {
            Intent event;
            synchronized (EVENT_CONTEXT_LOCK) {
                event = PENDING_EVENTS.pollFirst();
            }
            if (event == null) return;
            try {
                context.sendBroadcast(event);
                XposedBridge.log(TAG + "flushed buffered event type=" +
                    event.getStringExtra("type") + " owner=" + event.getStringExtra("owner"));
            } catch (Throwable t) {
                XposedBridge.log(TAG + "buffered broadcast failed type=" +
                    event.getStringExtra("type") + ": " + t);
            }
        }
    }

    private void emit(String type, String owner, String method, boolean forceNewRoom, String roomSignal,
                      int instanceId, boolean stableRoomIdentityChanged, String stableRoomId) {
        Intent event = new Intent(ACTION).setPackage(APP);
        event.putExtra("type", type);
        event.putExtra("owner", owner);
        event.putExtra("method", method);
        event.putExtra("force_new_room", forceNewRoom);
        event.putExtra("room_identity_changed", stableRoomIdentityChanged);
        event.putExtra("stable_room_id", stableRoomId);
        event.putExtra("room_signal", roomSignal);
        event.putExtra("instance_id", instanceId);
        event.putExtra("time", System.currentTimeMillis());
        try {
            Context context = tikTokApplicationContext;
            if (context == null) {
                try {
                    Class<?> thread = XposedHelpers.findClass("android.app.ActivityThread", null);
                    context = (Context) XposedHelpers.callStaticMethod(thread, "currentApplication");
                } catch (Throwable lookupError) {
                    XposedBridge.log(TAG + "currentApplication lookup failed: " +
                        lookupError.getClass().getSimpleName());
                }
            }
            if (context == null) {
                synchronized (EVENT_CONTEXT_LOCK) {
                    if (PENDING_EVENTS.size() >= 64) {
                        Intent dropped = PENDING_EVENTS.pollFirst();
                        XposedBridge.log(TAG + "pending event queue full; dropped oldest type=" +
                            (dropped == null ? "unknown" : dropped.getStringExtra("type")));
                    }
                    PENDING_EVENTS.addLast(new Intent(event));
                }
                XposedBridge.log(TAG + "event buffered until Application.attach type=" + type +
                    " owner=" + owner + " method=" + method + " pending=" + PENDING_EVENTS.size());
                return;
            }
            context.sendBroadcast(event);
            XposedBridge.log(TAG + type + " " + owner + "#" + method + " force=" + forceNewRoom
                + " instance=" + instanceId + " signal=" + roomSignal);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "broadcast failed type=" + type + " owner=" + owner +
                " method=" + method + ": " + t);
        }
    }
}