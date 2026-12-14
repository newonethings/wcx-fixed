package com.wcx.rewardfix;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WCX「自动查看原图」修复层 v19（微信 8.0.80 / com.tencent.mm 8.0.80 versionCode3220）。
 *
 * 背景：
 *  原功能 com.Johnny.wcx.features.items.chat.AutoViewOriginalMedia 通过 DexKit 锚点
 *  （setHdImageActionDownloadable -> ImageGalleryUI.aa()、checkNeedShowOriginVideoBtn -> U7()）
 *  hook 按钮刷新方法，再遍历视图树按 TextView 文案点击。真机 logcat 中打开 ImageGalleryUI
 *  无任何该功能命中/点击/失败记录，判断锚点在 8.0.80 解析为 placeholder 或回调时序/匹配过严，
 *  导致"打开图片时不会立即执行"。
 *
 * 本修复不依赖 DexKit 字符串锚点，直接用 Xposed hook 固定类
 *  com.tencent.mm.ui.chatting.gallery.ImageGalleryUI：
 *   - onCreate(Bundle) / onResume()：Activity 打开/恢复时安排多次延迟扫描；
 *   - aa()V（setHdImageActionDownloadable 反射包装的按钮可见性刷新，8.0.80）；
 *   - U7()V（checkNeedShowOriginVideoBtn，8.0.80）：按钮状态刷新后再扫描。
 * 扫描 decorView 视图树：
 *   1) TextView 文本命中关键字（查看原图/查看原视频/查看高清/Full Image/Original quality 等）；
 *   2) 兜底按 8.0.80 原图按钮资源 id 0x7f0a17cd（ImageGalleryUI.p4，onClick 分支 g9() 判断后下载）。
 * 点击策略：目标 View 自身可点则 performClick；否则向上找最近 isClickable 祖先点击；
 * 仍失败则直接对目标 performClick（部分监听挂在 View 自身但 isClickable 标志未置位）。
 * 命中点击后 2.5s 全局节流，避免同一轮重复点击；每次打开 Activity 重置节流。
 *
 * 刻意不 hook 原图下载/确认弹窗（k0），与原功能"只点查看原图按钮"语义一致；
 * 所有 hook 与扫描均 try/catch，失败仅打日志，绝不影响微信主流程。
 */
public final class AutoOriginalFix {

    private static final String TAG = "WCXAutoOrig";
    private static final String GALLERY_CLS =
            "com.tencent.mm.ui.chatting.gallery.ImageGalleryUI";
    private static final String[] KEYWORDS = new String[]{
            "查看原图", "查看原视频", "查看高清", "查看原图视频",
            "Full Image", "Original quality", "View original", "View Origin",
            "查看原圖", "檢視原圖"
    };

    private static final long[] DELAYS = new long[]{120L, 350L, 700L, 1100L, 1600L};
    private static final long CLICK_THROTTLE_MS = 2500L;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // 最近一次成功点击时间（进程级，跨 Activity 实例也节流，防止连续切图重复点）。
    private static volatile long lastClickAt = 0L;
    // 当前正在调度扫描的 Activity，避免 onCreate/onResume/aa/U7 重复堆叠过多 Runnable。
    private static volatile Activity scheduledFor = null;

    public static void install(ClassLoader hostCl) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        if (hostCl == null) {
            log("install skipped: hostCl null");
            return;
        }
        try {
            Class<?> gallery = XposedHelpers.findClass(GALLERY_CLS, hostCl);
            log("install: found " + GALLERY_CLS);

            XC_MethodHook trigger = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object thiz = param.thisObject;
                        if (thiz instanceof Activity) {
                            scheduleScan((Activity) thiz);
                        }
                    } catch (Throwable t) {
                        log("trigger after failed: " + t);
                    }
                }
            };

            // 标准生命周期（签名固定）。
            hookIfExists(gallery, "onCreate",
                    new Class[]{android.os.Bundle.class}, trigger);
            hookIfExists(gallery, "onResume", new Class[0], trigger);

            // 8.0.80 混淆的按钮刷新方法（名字随版本变化，逐个容错）。
            hookIfExists(gallery, "aa", new Class[0], trigger);
            hookIfExists(gallery, "U7", new Class[0], trigger);

            log("install done (v19)");
        } catch (Throwable t) {
            log("install failed: " + t);
        }
    }

    private static void hookIfExists(Class<?> cls, String name, Class<?>[] sig, XC_MethodHook cb) {
        try {
            // findAndHookMethod(Class, String, Object... parameterTypesAndCallback)
            // 必须把 sig 各 Class 与 callback 展开为可变参数，不能把 Class[] 当单个参数传入。
            Object[] args = new Object[sig.length + 1];
            for (int i = 0; i < sig.length; i++) args[i] = sig[i];
            args[sig.length] = cb;
            XposedHelpers.findAndHookMethod(cls, name, args);
            log("hooked " + name + sigDesc(sig));
        } catch (NoSuchMethodError e) {
            log("skip " + name + sigDesc(sig) + ": " + e.getMessage());
        } catch (Throwable t) {
            log("hook " + name + " failed: " + t);
        }
    }

    private static String sigDesc(Class<?>[] sig) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < sig.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(sig[i].getSimpleName());
        }
        return sb.append(")").toString();
    }

    private static void scheduleScan(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        // 同一 Activity 已排程则不重复堆叠（不同 Activity 实例允许重新排程）。
        if (scheduledFor == activity) return;
        scheduledFor = activity;
        for (final long d : DELAYS) {
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        scanAndClick(activity);
                    } catch (Throwable t) {
                        log("scan run failed: " + t);
                    }
                }
            }, d);
        }
        // 最后一轮结束后释放标记，允许后续 aa/U7 再次触发。
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (scheduledFor == activity) scheduledFor = null;
            }
        }, DELAYS[DELAYS.length - 1] + 200L);
    }

    private static void scanAndClick(Activity activity) {
        long now = System.currentTimeMillis();
        if (now - lastClickAt < CLICK_THROTTLE_MS) return;

        View decor;
        try {
            decor = activity.getWindow().getDecorView();
        } catch (Throwable t) {
            return;
        }
        if (decor == null) return;

        List<View> hits = new ArrayList<>();
        collect(decor, hits);
        if (hits.isEmpty()) return;

        for (View v : hits) {
            try {
                if (!v.isShown()) continue;
                // 只认文本控件（Button/TextView），且文本必须命中关键字。
                // 不再按裸资源 id 兜底：8.0.80 的 0x7f0a17cd 命中的是 FrameLayout 容器，
                // 在已下载原图状态下点击会误触转发等其它操作。
                if (!(v instanceof TextView)) continue;
                CharSequence cs = ((TextView) v).getText();
                String text = cs == null ? null : cs.toString();
                if (text == null || text.trim().isEmpty() || !matchesKeyword(text)) continue;

                log("hit candidate text='" + text + "' cls=" + v.getClass().getName()
                        + " clickable=" + v.isClickable() + " enabled=" + v.isEnabled());

                if (clickView(v)) {
                    lastClickAt = System.currentTimeMillis();
                    log("CLICKED text='" + text + "'");
                    return; // 一轮只点一个，避免误点多个
                }
            } catch (Throwable t) {
                log("click candidate failed: " + t);
            }
        }
    }

    private static boolean clickView(View target) {
        // 1) 文本控件自身可点（真机日志：查看原图/查看原视频均为 android.widget.Button）：直接点。
        if (target.isClickable() && target.isEnabled()) {
            try {
                if (target.performClick()) return true;
            } catch (Throwable ignore) {
            }
        }
        // 2) 文本在子 TextView、点击监听挂在父 Button/容器时：向上找最近可点击祖先。
        //    仅在祖先为 Button/TextView/可点击容器且可见时点击，避免点到无关底部栏。
        ViewParentWalk w = findClickableAncestor(target);
        if (w != null) {
            try {
                if (w.view.performClick()) {
                    log("clicked ancestor cls=" + w.view.getClass().getName()
                            + " id=0x" + Integer.toHexString(w.view.getId()));
                    return true;
                }
            } catch (Throwable ignore) {
            }
        }
        return false;
    }

    private static ViewParentWalk findClickableAncestor(View v) {
        View cur = v;
        for (int i = 0; i < 8 && cur != null; i++) {
            Object p = cur.getParent();
            if (!(p instanceof View)) break;
            View pv = (View) p;
            if (pv.isClickable() && pv.isEnabled() && pv.isShown()) {
                return new ViewParentWalk(pv);
            }
            cur = pv;
        }
        return null;
    }

    private static boolean matchesKeyword(String text) {
        if (text == null) return false;
        String low = text.toLowerCase();
        for (String k : KEYWORDS) {
            if (low.contains(k.toLowerCase())) return true;
        }
        return false;
    }

    private static void collect(View root, List<View> out) {
        if (root == null) return;
        out.add(root);
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collect(vg.getChildAt(i), out);
            }
        }
    }

    private static final class ViewParentWalk {
        final View view;
        ViewParentWalk(View v) { this.view = v; }
    }

    private static void log(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignore) {
        }
    }
}
