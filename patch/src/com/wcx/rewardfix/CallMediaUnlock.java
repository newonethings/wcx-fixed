package com.wcx.rewardfix;

import android.util.Log;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WCX「视频通话中解锁聊天媒体播放」修复层 v15。
 *
 * 真机结论（微信 8.0.80 / 视频通话中点击聊天语音消息，Toast："正在视频通话，可稍后再试"）：
 *  - 文案资源 0x7f100acc 仅由 Lsq/b;->G(Context,Z)String 产出；G 被 Lsq/b;->F 及
 *    聊天语音总闸门 Lcom/tencent/mm/ui/chatting/viewitems/sq;->g(...)Z 调用。
 *  - 聊天语音点击链：sq.h -> sq.g，sq.g 依次查
 *      VoipCheckIsDeviceUsingEvent.g.c（直接读事件字段，弹 e4 对话框）
 *      sq.b.q / u / m / n / v / e / d / a，任一占用即拦截播放。
 *  - 通话中点击聊天消息的统一监听 Lcom/tencent/mm/ui/chatting/viewitems/qr;->a(...)
 *    依次查 sq.b.v / s / e / m / n / q / l，并读 VoipCheckIsDeviceUsingEvent.g.a/b/c 弹 Toast。
 *  - 其它聊天媒体 ViewItem（e2/ib/ud/wd）调用 sq.b.C / v / e / g / s。
 *  - WCX 原 RemoveLimitsDuringCalls 只 hook 了 sq.b 的 v/w/h/C/D/d/e/a/c 共 9 个方法，
 *    漏掉 q/u/m/n/l/g/s/F/d 以及直接读取的 VoipCheckIsDeviceUsingEvent.g 字段，
 *    因此"有的能跳、有的不能"。
 *
 * 修复策略（底层统一放行，不改动 sq.g 的返回值语义，避免跳过其播放准备逻辑）：
 *  1. 对聊天媒体链路实际使用的 sq.b 静态 boolean 检查方法 hookBefore 直接返回 false；
 *  2. hook IEvent.e() after（仅对 VoipCheckIsDeviceUsingEvent 生效，Class.isInstance 判定、
 *     字段预缓存），把事件结果对象 g(Lim/b10) 的 a/b/c 占用标志置 false，让 sq.g / qr 的
 *     事件直读检查放行；
 *  3. 不 hook sq.b.G：G 只决定 Toast 文案、不决定拦截返回值；置空会在标志未清时弹空白 Toast。
 *
 * 版本演进：v15 首版（14 sq.b + G 置空 + IEvent 清 g）；v16 修正 IEvent 父类 hook 后真机功能正常；
 * v17 误删 IEvent 清理且保留 G 置空 -> 空白 Toast + 功能失效；v18 恢复事件清理并优化回调、移除 G。
 *
 * 刻意不 hook 通话核心状态方法 H()/r()/o()/j()，避免打断真实 VoIP 通话。
 * 所有 hook 均 try/catch 容错，类/方法缺失时静默跳过，不影响微信与激励广告修复。
 */
public final class CallMediaUnlock {

    private static final String TAG = "WCXCallMedia";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private static final String SQ_B = "sq.b";
    private static final String VOIP_EVENT =
            "com.tencent.mm.autogen.events.VoipCheckIsDeviceUsingEvent";
    private static final String IEVENT = "com.tencent.mm.sdk.event.IEvent";

    // 聊天媒体播放链路实际调用、且属于"设备占用检查"的 boolean 静态方法。
    // 刻意排除 H/r/o（VoIP 通话核心状态）与 j（int 计数）。
    private static final String[] BOOL_CHECKS = new String[]{
            "C", "v", "e", "g", "s", "q", "u", "m", "n", "l", "c", "d", "a", "F"
    };

    public static void install(ClassLoader hostCl) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            if (hostCl == null) {
                log("host classloader null, abort");
                return;
            }
            Class<?> sqb = XposedHelpers.findClassIfExists(SQ_B, hostCl);
            if (sqb == null) {
                log("sq.b not found, abort");
                return;
            }
            int ok = 0;
            for (String name : BOOL_CHECKS) {
                try {
                    hookBoolFalse(sqb, name);
                    ok++;
                } catch (Throwable t) {
                    log("hook " + name + " skip: " + t);
                }
            }
            // v18: 不再 hook sq.b.G 置空文案。G 只决定 Toast 文案、不决定拦截返回值；
            // 置空会在事件标志未清时弹出空白 Toast（v17 真机复现：屏幕中央深灰空框）。
            // 放行由 sq.b before=false 与 VoipCheck 事件 g 标志清理共同完成，正常链路走不到 G。
            // v18: 恢复 VoipCheck 事件 g 标志清理（v16 已真机验证功能正常），
            // 回调内用 Class.isInstance 直接判定 + 预缓存 Field，避免字符串比较与每次反射。
            hookVoipEvent(hostCl);
            log("install done (v18), bool hooks=" + ok + "/" + BOOL_CHECKS.length + ", event-clear=on, G=off");
        } catch (Throwable t) {
            log("install failed: " + t);
        }
    }

    private static void hookBoolFalse(Class<?> sqb, final String name) throws NoSuchMethodException {
        Method m = null;
        for (Method mm : sqb.getDeclaredMethods()) {
            if (mm.getName().equals(name) && mm.getReturnType() == boolean.class) {
                m = mm;
                break;
            }
        }
        if (m == null) {
            throw new NoSuchMethodException(name);
        }
        final Class<?>[] pts = m.getParameterTypes();
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(false);
            }
        };
        XposedBridge.hookMethod(m, hook);
        log("hook sq.b." + name + " " + describe(pts) + " -> false");
    }

    private static void hookVoipEvent(ClassLoader hostCl) {
        try {
            // VoipCheckIsDeviceUsingEvent 自身只声明 <init> 和字段 g，e()Z 继承自抽象父类 IEvent。
            Class<?> ev = XposedHelpers.findClassIfExists(VOIP_EVENT, hostCl);
            if (ev == null) {
                log("VoipCheckIsDeviceUsingEvent not found");
                return;
            }
            Class<?> iEvent = XposedHelpers.findClassIfExists(IEVENT, hostCl);
            if (iEvent == null) {
                log("IEvent not found");
                return;
            }
            Method eMethod = null;
            for (Method mm : iEvent.getDeclaredMethods()) {
                if (mm.getName().equals("e") && mm.getParameterTypes().length == 0
                        && mm.getReturnType() == boolean.class) {
                    eMethod = mm;
                    break;
                }
            }
            if (eMethod == null) {
                log("IEvent.e()Z not found");
                return;
            }
            // 预解析事件 g 字段与结果对象 Lim/b10 的 a/b/c 字段，回调内零反射查找。
            final Field gField = ev.getDeclaredField("g");
            gField.setAccessible(true);
            final Class<?> b10 = gField.getType();
            final Field fA = b10.getDeclaredField("a");
            final Field fB = b10.getDeclaredField("b");
            final Field fC = b10.getDeclaredField("c");
            fA.setAccessible(true);
            fB.setAccessible(true);
            fC.setAccessible(true);
            XposedBridge.hookMethod(eMethod, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object event = param.thisObject;
                        // Class.isInstance 等价 instanceof，比 getClass().getName() 字符串比较快。
                        if (event == null || !ev.isInstance(event)) return;
                        Object g = gField.get(event);
                        if (g == null) return;
                        // Lim/b10: a=isVoiceUsing, b=isCameraUsing, c=isDeviceUsing
                        fA.setBoolean(g, false);
                        fB.setBoolean(g, false);
                        fC.setBoolean(g, false);
                    } catch (Throwable t) {
                        log("clear event g failed: " + t);
                    }
                }
            });
            log("hook IEvent.e() -> clear VoipCheck g flags (cached fields)");
        } catch (Throwable t) {
            log("hookVoipEvent failed: " + t);
        }
    }

    private static String describe(Class<?>[] pts) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < pts.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(pts[i].getSimpleName());
        }
        return sb.append(")Z").toString();
    }

    private static void log(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }
}
