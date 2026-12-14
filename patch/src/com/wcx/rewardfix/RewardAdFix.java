package com.wcx.rewardfix;

import android.app.Activity;
import android.app.AndroidAppHelper;
import android.app.Application;
import android.app.Dialog;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * WCX「跳过激励广告」通用修复层 v5。
 *
 * 真机结论（微信 8.0.80 / Android17 / 小程序 wx9595e9826485b081）：
 *  - 标准视频激励广告走微信内嵌 MB 运行时：WAGameAd.js / WAAppAd.js 是游戏侧广告 SDK，
 *    native 经 eventChannel 推 mbAd_MbRewardAd_* 事件；广告页是 AppBrandUI1 内 WebView/Surface，
 *    无独立 Activity/Dialog，返回键被 SetNavigateBackInterception 拦截。
 *  - 原模块 JS 补丁只在 PLAYABLE_FIRST_FRAME_READY（试玩首帧）注入，标准视频不触发。
 *  - 直接反射调用 Java 桥接出口（invokeCallbackHandler/b/a）会在主线程进入 native 卡死/ANR 闪退，
 *    v3 已验证不可行，v5 彻底移除。
 *
 * v6 方案（纯 JS 侧，走 SDK 官方收尾链，修复重复使用卡死）：
 *  在 e3.h（com.tencent.mm.plugin.appbrand.utils 包内，args[6] 为待求值 SDK 脚本）求值前改写脚本：
 *   1. 脚本头部注入 globalThis.__wcxRewardSkipV6(inst, videoState)；
 *   2. 在 UpdateVideoState 处理器（X.mbRewardState.videoState=Y）内追加触发调用；
 *   3. 视频开始播放（isStart/position>0）后延迟 420ms：
 *      emitClose({isEnded:true,rewardType:1}) 等价 native OnClose -> emitter.emit("close") 发奖；
 *      resetStatus() 走 GQ(MB_RESET) 复位包装类状态并预取下一条（不重复发 close）；
 *      onResetStatus() 发 JS->native ResetStatus 关闭全屏广告页；
 *      不调用 destroy()（v5 用 destroy 会留下陈旧 mbId/connectPromise，导致后续 show 无响应）；
 *      包装 inst.show 在每次新展示时清零 __wcxSkipped，支持同一实例连续多次跳过。
 *  同时保留：桥接事件日志、Activity/Dialog 兜底、延迟视图 dump、SDK 脚本落盘。
 */
public final class RewardAdFix {

    private static final String TAG = "WCX-RewardFix";
    private static final String BRIDGE_CLASS =
            "com.tencent.mm.appbrand.commonjni.AppBrandJsBridgeBinding";

    private static final long SESSION_TTL_MS = 180_000L;
    private static final long FINISH_DELAY_STRONG_MS = 220L;
    private static final long FINISH_DELAY_GENERIC_MS = 420L;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final AtomicLong SESSION_UNTIL = new AtomicLong(0L);
    private static final Set<Integer> DISMISSED = ConcurrentHashMap.newKeySet();
    private static final Set<String> LOGGED_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Set<String> LOGGED_LOAD = ConcurrentHashMap.newKeySet();
    private static final Set<String> ACTIVE_SCHEDULED = ConcurrentHashMap.newKeySet();
    private static final Set<String> UTILS_DUMPED = ConcurrentHashMap.newKeySet();
    private static final Set<String> SCRIPT_DUMPED = ConcurrentHashMap.newKeySet();
    private static final WeakHashMap<Activity, Integer> BACK_COUNT = new WeakHashMap<>();

    private static volatile Activity lastActivity;

    // ---------------- v13 自动关闭（模拟用户正常返回/点击，不走 Destroy） ----------------
    // v13：v12 已验证连续复用稳定（17 轮 show 全 ok），开启自动关页。
    // 主力是 dispatchKeyEvent(BACK) 走 native 返回拦截器正常关闭链；
    // autoClickClose 仅在严格排除小程序胶囊(actionbar)后兜底，避免误点“关闭”退出小程序。
    private static final boolean AUTO_CLOSE_ENABLED = true;
    private static final Handler AUTO_MAIN = new Handler(Looper.getMainLooper());
    private static final List<Runnable> AUTO_TASKS = new ArrayList<>();
    private static final AtomicBoolean AUTO_CLOSE_ACTIVE = new AtomicBoolean(false);
    private static volatile boolean AUTO_CLOSE_CLOSED = false;
    private static volatile long AUTO_CLOSE_ARMED_AT = 0L;
    private static volatile String AUTO_CLOSE_MBID = null;
    private static volatile long LAST_AD_EVENT_AT = 0L;
    /** 标记当前 BACK 是我们注入的，供 onBackPressed hook 识别（诊断/后续拦截用）。 */
    private static volatile boolean INJECTING_BACK = false;

    private static final String[] TERMINAL_NAME_KEYS = {
            "onclose", "onreward", "adclose", "adreward", "videoend", "playableclose",
            "mbad_close", "mbad_reward", "mbad_onclose", "mbad_onreward", "onadclose",
            "onadreward", "adended", "onvideoend", "closead", "rewardclose", "rewardend",
            "onrewarded", "adfinish", "onadfinish", "endpage", "onrewardverify", "onverify"
    };

    private static final String[] SESSION_NAME_KEYS = {
            "reward", "playable", "mbad", "adshow", "adload", "adexpose", "impression",
            "onvideo", "showad", "loadad", "adplay", "videoad", "gdt", "adunit"
    };

    private static final String[] REWARD_DATA_KEYS = {
            "isended", "isrewarded", "reward", "adunitid", "adunit", "pos_id", "posid",
            "playable", "traceid", "adproxy", "rewarded", "isreward", "adslot"
    };

    private static final Set<String> FORCE_TRUE_KEYS = new HashSet<>(Arrays.asList(
            "isended", "ended", "isrewarded", "rewarded", "hasreward", "isreward",
            "rewardflag", "complete", "completed", "iscomplete", "watched", "finished",
            "isfinished", "success", "issuccess", "isover", "over", "isend", "endreward"
    ));

    private static final String[] STRONG_AD_TOKENS = {
            "com.qq.e.ads", "com.qq.e.comm", "rewardvideo", "rewardedvideo",
            "appbrand.ad", "appbrand/ad", "advideo", "videoadactivity", "playablead",
            "mbadactivity", "adcontaineractivity", "adactivity", "rewardad", "adreward"
    };

    private static final String[] GENERIC_AD_TOKENS = {
            "adactivity", "addialog", "adview", "adcontainer", "adwindow", "adpage",
            "videoad", "advideo", "playable", "reward"
    };

    private static final String[] LOAD_CLASS_TOKENS = {
            "mbad", "rewardvideo", "rewardad", "qq.e.ads", "gdt", "appbrand.ad",
            "playablead", "advideo", "videoad", "adcontainer", "adreward",
            "luggage", "xweb", "smtt", "webview", "adunit"
    };

    /** JS 补丁标记，避免重复注入。 */
    private static final String JS_MARKER = "__wcxRewardSkipV14";

    /**
     * v12 早期安装锚点：MB 激励广告控制器（游戏版 QU / App 版 CG）的实例方法
     * postMessage(e,t){return X(e,{ts:+new Date,...t,mbId:this.mbId})}。
     * 所有 JS->native 消息（含最早的 Create/Connect）都经过它，this 即控制器实例；
     * 在方法体开头幂等调用 __wcxRewardFixInstall(this)，保证 playable/播放前被 Destroy
     * 等“视频状态锚点不触发”的场景也能装上 show 自愈与发奖包装。
     */
    private static final Pattern POST_MSG_ANCHOR = Pattern.compile(
            "postMessage\\s*\\(\\s*(\\w+)\\s*,\\s*(\\w+)\\s*\\)\\s*\\{\\s*return\\s+"
            + "([\\w$]+)\\s*\\(\\s*\\1\\s*,\\s*\\{ts:\\s*\\+new Date\\s*,\\.\\.\\.\\2\\s*,"
            + "\\s*mbId:\\s*this\\.mbId\\s*\\}\\s*\\)\\s*\\}");

    /**
     * v11：在 v10 稳定发奖 + 被动重建底座上，新增“自动关闭广告全屏页”，但绝不主动发 Destroy
     * （v8 实证 Destroy 强制中断未看完广告，连续多次后会抑制奖励）。JS 在 emitClose 发奖后经
     * WcxLog 桥发 autoCloseArm；Java 侧 armAutoClose 走纯正常 UI 链：延迟扫描右上角关闭按钮
     * performClick（native View 候选），无效则 dispatchKeyEvent(BACK) 让 native 返回拦截器走正常
     * 返回/关闭链；收到 MbRewardAd_OnClose / StopNavigateBackInterception / Destroy 即 cancel。
     * 所有动作带 AUTO-CLOSE 日志与视图 dump；自动关闭失败不影响 v10 的发奖/复用稳定性。
     */

    /**
     * v10：在 v9 稳定发奖基线（emitClose+resetStatus，不主动 Destroy）上，修复“官方回收实例后
     * 再点免费按钮不出广告”。v9 真机：前两轮跳过发奖正常，用户手动关页后 SDK/游戏在约 13s 后
     * 官方调用 destroy() 回收 mb 实例；QU.destroy 只发 Destroy 并 d$.delete(mbId)，不清
     * mbId/connectPromise/setAdDataPromise，导致下次 show 用残留 mbId 向已销毁通道发 Show，
     * 连续 reject “video-ad has been destroyed”，而 v9 自愈仅在 mbId 为空时重连，无法恢复。
     * v10 做法（被动惰性重建，绝不主动在跳过流程里 Destroy，避免 v8 的发奖退化）：
     *  1) 包装 destroy：官方/游戏调用后标记 __wcxDestroyed，并重置 QU 字段、刷新 weappId；
     *  2) show 包装：调用前若 __wcxDestroyed 或 mbId 为空则先 recover；orig show reject 命中
     *     destroyed/timeout/connect_fail/no_setaddata 等可恢复错误时，recover(重置+connect+
     *     setAdData 缓存) 后重试一次；
     *  3) 跳过发奖链保持 emitClose→260ms resetStatus，不调用 destroy。
     * 已知限制：mb native 激励广告 JS 层除 Destroy 外无关闭全屏容器的接口，跳过发奖后全屏页
     * 仍需手动点关闭（奖励已由 emitClose 发放）。
     */
    private static final String JS_GLOBAL =
            "(function(){"
            + "if(globalThis." + JS_MARKER + ")return;"
            // 顶层日志桥（install 与 skip 共用）
            + "function wcxL(inst,msg,data){"
            + "try{if(inst&&typeof inst.postMessage==='function'){inst.postMessage('WeAppRewardAd_WcxLog',{__wcxLog:1,msg:String(msg),data:data||null});}}catch(e){}"
            + "try{console.log('[WCXREWARD]',msg,data||'');}catch(e){}"
            + "}"
            // 幂等安装：在控制器 postMessage 早期锚点 / videoState 锚点被调用
            + "globalThis.__wcxRewardFixInstall=function(inst){"
            + "try{"
            + "if(!inst||inst.__wcxWrapped)return;"
            + "if(typeof inst.postMessage!=='function'||typeof inst.show!=='function')return;"
            + "inst.__wcxWrapped=1;"
            + "function st(){try{return {mbId:inst.mbId||null,conn:!!inst.connectPromise,setData:!!inst.setAdDataPromise,play:(inst.mbRewardState&&inst.mbRewardState.playState)||null,skipped:!!inst.__wcxSkipped,dead:!!inst.__wcxDestroyed,silent:!!inst.__wcxSilentBlocked};}catch(e){return {};}}"
            // v14 静默模式：拦截 JS->native 的 WeAppRewardAd_Show，native 不拉起全屏广告页；
            // 模拟 native 成功回包让官方 show 流程/Promise 正常走完，随后由 show 包装调度合成发奖。
            + "var SILENT_SHOW=true;"
            + "var __origPost=inst.postMessage;"
            + "if(typeof __origPost==='function'){"
            + "inst.postMessage=function(msg,data){"
            + "try{"
            + "var mn=String((msg&&(msg.name||msg))||msg||'');"
            + "if(SILENT_SHOW&&mn.indexOf('RewardAd_Show')>=0){"
            + "inst.__wcxSilentBlocked=1;"
            + "wcxL(inst,'silent block Show',{mbId:inst.mbId||null});"
            + "return Promise.resolve({ret:0,errMsg:'ok',data:{}});"
            + "}"
            + "}catch(e){wcxL(inst,'postMessage wrap err '+e);}"
            + "return __origPost.apply(this,arguments);"
            + "};"
            + "}"
            + "var __origSetAdData=inst.setAdData;"
            + "if(typeof __origSetAdData==='function'){"
            + "inst.setAdData=function(e){"
            + "try{inst.__wcxLastAdData=e;wcxL(inst,'setAdData call',st());}catch(_){}"
            + "var p=__origSetAdData.apply(this,arguments);"
            + "if(p&&p.then){p.then(function(){wcxL(inst,'setAdData ok',st());},function(err){wcxL(inst,'setAdData reject '+(err&&err.errMsg||err),st());});}"
            + "return p;"
            + "};"
            + "}"
            + "function resetForRebuild(self){"
            + "try{"
            + "self.mbId=null;self.connectPromise=null;self.setAdDataPromise=null;self.bizRecreate=false;self.keepRetryConnect=true;"
            + "try{var base=(self.weappId||'').replace(/_rewardad_[0-9]+$/,'');if(base)self.weappId=base+'_rewardad_'+Date.now();}catch(e){}"
            + "wcxL(self,'rebuild reset',st());"
            + "}catch(e){wcxL(inst,'rebuild reset err '+e);}"
            + "}"
            + "function isDeadErr(e){"
            + "var m=String((e&&(e.errMsg||e.message))||e||'').toLowerCase();"
            + "return m.indexOf('destroyed')>=0||m.indexOf('connect timeout')>=0||m.indexOf('connect_fail')>=0||m.indexOf('no_setaddata')>=0||m.indexOf('not exist')>=0||m.indexOf('not connected')>=0||m.indexOf('connect fail')>=0||m.indexOf('can not find weappservice')>=0;"
            + "}"
            + "function recover(self){"
            + "if(self.__wcxRecovering)return Promise.resolve();"
            + "self.__wcxRecovering=1;"
            + "wcxL(self,'recover begin',st());"
            + "resetForRebuild(self);"
            + "return Promise.resolve().then(function(){"
            + "try{if(typeof self.connect==='function')return self.connect(false);}catch(e){wcxL(self,'recover connect err '+e);}"
            + "}).then(function(){"
            + "try{if(self.__wcxLastAdData&&typeof self.setAdData==='function')return self.setAdData(self.__wcxLastAdData);}catch(e){wcxL(self,'recover setAdData err '+e);}"
            + "}).then(function(){self.__wcxRecovering=0;self.__wcxDestroyed=0;self.__wcxDead=0;wcxL(self,'recover done',st());})"
            + ".catch(function(e){self.__wcxRecovering=0;wcxL(self,'recover fail '+(e&&e.errMsg||e),st());});"
            + "}"
            + "['connect','destroy','resetStatus','onResetStatus','recreate'].forEach(function(nm){"
            + "var orig=inst[nm];"
            + "if(typeof orig!=='function')return;"
            + "inst[nm]=function(){"
            + "try{wcxL(inst,nm+' call',st());}catch(e){}"
            + "var p;"
            + "try{p=orig.apply(this,arguments);}catch(e){wcxL(inst,nm+' throw '+e,st());if(nm==='destroy'){try{inst.__wcxDestroyed=1;resetForRebuild(inst);}catch(_){}}throw e;}"
            + "if(p&&p.then){"
            + "p.then(function(){wcxL(inst,nm+' ok',st());if(nm==='destroy'){try{inst.__wcxDestroyed=1;resetForRebuild(inst);wcxL(inst,'destroy post-reset',st());}catch(e){}}},function(err){wcxL(inst,nm+' reject '+(err&&err.errMsg||err),st());if(nm==='destroy'){try{inst.__wcxDestroyed=1;resetForRebuild(inst);}catch(e){}}});"
            + "}else{try{wcxL(inst,nm+' sync',st());}catch(e){}if(nm==='destroy'){try{inst.__wcxDestroyed=1;resetForRebuild(inst);}catch(e){}}}"
            + "return p;"
            + "};"
            + "});"
            // v14 静默发奖：Show 被拦截、native 无播放，不会有 videoState 锚点，
            // 故在 show 成功后短延迟直接合成 emitClose 发奖（与 videoState 路径共用去重标志）。
            + "function scheduleSilentClose(self){"
            + "try{"
            + "if(self.__wcxSkipScheduled||self.__wcxSkipped)return;"
            + "self.__wcxSkipScheduled=1;"
            + "wcxL(self,'silent schedule close',st());"
            + "setTimeout(function(){"
            + "try{"
            + "if(self.__wcxSkipped)return;"
            + "self.__wcxSkipped=1;"
            + "if(typeof self.emitClose==='function'){"
            + "self.emitClose({isEnded:true,rewardType:1,isRewarded:true,__wcxSkip:true,silent:true});"
            + "wcxL(self,'silent emitClose',{mbId:self.mbId||null});"
            + "}"
            + "setTimeout(function(){try{if(typeof self.resetStatus==='function'){self.resetStatus();wcxL(self,'silent resetStatus',{mbId:self.mbId||null});}}catch(e){}},260);"
            + "}catch(e){wcxL(self,'silent close err '+e);}"
            + "},350);"
            + "}catch(e){wcxL(self,'scheduleSilentClose err '+e);}"
            + "}"
            + "var __origShow=inst.show;"
            + "if(typeof __origShow==='function'){"
            + "inst.show=function(){"
            + "try{inst.__wcxSkipped=0;inst.__wcxSkipScheduled=0;inst.__wcxShowRetried=0;inst.__wcxSilentBlocked=0;}catch(e){}"
            + "var args=arguments;"
            + "wcxL(inst,'show call',st());"
            + "var self=inst;"
            + "function attempt(){"
            + "return Promise.resolve().then(function(){return __origShow.apply(self,args);}).then(function(r){wcxL(self,'show ok',st());if(self.__wcxSilentBlocked){scheduleSilentClose(self);}return r;},function(err){"
            + "wcxL(self,'show reject '+(err&&err.errMsg||err),st());"
            + "if(isDeadErr(err)&&!self.__wcxShowRetried){"
            + "self.__wcxShowRetried=1;"
            + "wcxL(self,'show dead -> recover+retry',st());"
            + "return recover(self).then(function(){return attempt();});"
            + "}"
            + "throw err;"
            + "});"
            + "}"
            + "var pre=Promise.resolve();"
            + "try{"
            // v13：仅在 mbId 缺失（官方 destroy 后被 resetForRebuild 清空）时才 pre-recover；
            // __wcxDestroyed 但 mbId 仍在说明官方/SDK 已自行重建，清标志复用，避免每轮无谓重建。
            + "if(!self.mbId){wcxL(self,'show pre-recover',st());pre=recover(self);}"
            + "else{if(self.__wcxDestroyed){self.__wcxDestroyed=0;self.__wcxDead=0;wcxL(self,'show reuse after destroy',st());}"
            + "if(!self.setAdDataPromise&&self.__wcxLastAdData&&typeof self.setAdData==='function'){wcxL(self,'show heal setAdData',st());pre=Promise.resolve(self.setAdData(self.__wcxLastAdData));}}"
            + "}catch(e){wcxL(self,'show pre err '+e);}"
            + "return pre.then(function(){return attempt();});"
            + "};"
            + "}"
            + "wcxL(inst,'install done',st());"
            + "}catch(e){try{wcxL(inst,'install fatal '+e);}catch(_){}}"
            + "};"
            // videoState 锚点调用：先确保安装，再按播放状态走官方 emitClose+resetStatus 发奖链
            + "globalThis." + JS_MARKER + "=function(inst,vs){"
            + "try{globalThis.__wcxRewardFixInstall(inst);}catch(e){}"
            + "try{"
            + "if(!inst||inst.__wcxSkipped||inst.__wcxSkipScheduled)return;"
            + "var active=vs&&(vs.isStart===true||vs.position>0||vs.isEnded===true);"
            + "if(!active)return;"
            + "inst.__wcxSkipScheduled=1;"
            + "wcxL(inst,'trigger',{vs:vs});"
            // v13：刚开播(position=1/duration=0/isStart=false)时多等一会，让播放状态/时长上报，
            // 提高严格奖励校验广告位的通过率；已开播或时长已知则快速跳过。
            + "var early=vs.isStart!==true&&!(vs.position>=2)&&!(vs.duration>0);"
            + "var delay=early?1300:500;"
            + "setTimeout(function(){"
            + "try{"
            + "if(inst.__wcxSkipped)return;"
            + "inst.__wcxSkipped=1;"
            + "if(typeof inst.emitClose==='function'){"
            + "inst.emitClose({isEnded:true,rewardType:1,isRewarded:true,__wcxSkip:true});"
            + "wcxL(inst,'emitClose',{mbId:inst.mbId||null,early:early});"
            + "try{wcxL(inst,'autoCloseArm',{mbId:inst.mbId||null});}catch(_){}"
            + "}"
            + "setTimeout(function(){"
            + "try{if(typeof inst.resetStatus==='function'){inst.resetStatus();wcxL(inst,'resetStatus',{mbId:inst.mbId||null});}}catch(e){wcxL(inst,'resetStatus err '+e);}"
            + "},260);"
            + "}catch(e){wcxL(inst,'emitClose err '+e);}"
            + "},delay);"
            + "}catch(e){}"
            + "};"
            + "})();";

    /** 匹配 UpdateVideoState 处理器里的整条短路语句：X&&(X.mbRewardState.videoState=Y) */
    private static final Pattern VIDEO_STATE_ASSIGN =
            Pattern.compile("(\\w+)&&\\((\\w+)\\.mbRewardState\\.videoState=(\\w+)\\)");

    private RewardAdFix() {}

    public static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            Application app = AndroidAppHelper.currentApplication();
            ClassLoader hostCl = app != null ? app.getClassLoader() : null;
            String proc = safeProcessName(app);
            boolean appbrandProcess = proc == null || proc.contains("appbrand");
            log("install start proc=" + proc + " hostCl=" + (hostCl != null)
                    + " appbrand=" + appbrandProcess);

            hookBridge(hostCl);
            // v15: 视频通话中解锁聊天语音/视频消息播放（主进程也生效，独立于 appbrand 窗口 hook）
            try {
                CallMediaUnlock.install(hostCl);
            } catch (Throwable t) {
                log("CallMediaUnlock install failed: " + t);
            }
            // v19: 聊天「自动查看原图」打开图片时立即自动点击查看原图按钮（不依赖 DexKit 锚点）
            try {
                AutoOriginalFix.install(hostCl);
            } catch (Throwable t) {
                log("AutoOriginalFix install failed: " + t);
            }
            if (appbrandProcess) {
                hookActivity();
                hookDialog();
                hookClassLoader();
            } else {
                log("skip window/classloader hooks in non-appbrand process: " + proc);
            }
            log("install done");
        } catch (Throwable t) {
            log("install failed: " + t);
        }
    }

    // ------------------------------------------------------------------ bridge

    private static void hookBridge(ClassLoader hostCl) {
        try {
            Class<?> binding = XposedHelpers.findClassIfExists(BRIDGE_CLASS, hostCl);
            if (binding == null) {
                log("bridge class not found: " + BRIDGE_CLASS);
                return;
            }
            XposedBridge.hookAllMethods(binding, "subscribeHandler", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        onBridgeEvent(param);
                    } catch (Throwable t) {
                        log("bridge hook error: " + t);
                    }
                }
            });
            log("bridge hooked: " + BRIDGE_CLASS + ".subscribeHandler");
        } catch (Throwable t) {
            log("hookBridge failed: " + t);
        }
    }

    private static void onBridgeEvent(XC_MethodHook.MethodHookParam param) {
        Object[] args = param.args;
        if (args == null || args.length < 2) return;
        String type = args[0] instanceof String ? (String) args[0] : null;
        String data = args[1] instanceof String ? (String) args[1] : null;
        if (type == null) return;
        String lowerType = type.toLowerCase(Locale.ROOT);

        // v11：JS 发奖后请求自动关页；native 关闭/拦截解除/销毁时取消自动序列
        try {
            if (data != null && data.contains("autoCloseArm")) {
                armAutoClose(extractJsonString(data, "mbId"));
            }
            if (lowerType.contains("mbrewardad_onclose")
                    || lowerType.contains("stopnavigatebackinterception")
                    || lowerType.contains("weapprewardad_destroy")) {
                cancelAutoClose("native-event:" + type);
            }
            if (lowerType.contains("mbad_") && (lowerType.contains("playstate")
                    || lowerType.contains("videostate") || lowerType.contains("_show")
                    || lowerType.contains("onload") || lowerType.contains("onclose")
                    || lowerType.contains("navigateback") || lowerType.contains("destroy")
                    || lowerType.contains("ready"))) {
                LAST_AD_EVENT_AT = System.currentTimeMillis();
            }
        } catch (Throwable t) {
            log("auto-close event hook error: " + t);
        }

        if (isMeaningfulAdEvent(lowerType)) {
            log("evt " + type + " data=" + abbreviate(data, 900));
        }

        String mbId = extractJsonString(data, "mbId");
        if (mbId != null && !mbId.isEmpty()) {
            // 仅用于日志/调度，不做反射调用。
        }

        boolean terminalName = containsAny(lowerType, TERMINAL_NAME_KEYS);
        boolean sessionName = containsAny(lowerType, SESSION_NAME_KEYS);
        boolean rewardData = data != null && looksLikeRewardData(data);

        if (sessionName || rewardData) {
            SESSION_UNTIL.set(System.currentTimeMillis() + SESSION_TTL_MS);
        }

        boolean showLike = lowerType.contains("rewardad_show") || lowerType.endsWith("_show")
                || lowerType.contains("rewardad_onload") || lowerType.endsWith("_onload")
                || (lowerType.contains("updateplaystate") && data != null
                    && (data.contains("\"showing\"") || data.contains("\"ready\"")));
        if (showLike) {
            SESSION_UNTIL.set(System.currentTimeMillis() + SESSION_TTL_MS);
            scheduleActiveDump(mbId);
        }

        boolean rewardContext = terminalName && (rewardData || sessionName || inSession());
        if (!rewardContext) return;

        if (data == null || data.isEmpty()) {
            args[1] = "{\"isEnded\":true,\"__wcxRewardSkip\":true}";
            log("synthesize close event type=" + type);
            return;
        }

        String rewritten = forceRewardPayload(data);
        if (rewritten != null && !rewritten.equals(data)) {
            args[1] = rewritten;
            log("rewrite event type=" + type + " -> " + abbreviate(rewritten, 400));
        }
    }

    private static boolean isMeaningfulAdEvent(String lowerType) {
        if (!lowerType.startsWith("mbad_") && !lowerType.contains("reward")
                && !lowerType.contains("adclose") && !lowerType.contains("adreward")) {
            return false;
        }
        return !lowerType.contains("updatevideostate")
                && !lowerType.contains("onimageviewload")
                && !lowerType.contains("adreportoperate")
                && !lowerType.contains("hostinvoke")
                && !lowerType.contains("comm_callback")
                && !lowerType.contains("getdevice")
                && !lowerType.contains("reportcanvas")
                && !lowerType.contains("beginaudio")
                && !lowerType.contains("setnavigate")
                && !lowerType.contains("getglobalstorage")
                && !lowerType.contains("setglobalstorage")
                && !lowerType.contains("gametransfer")
                && !lowerType.contains("operatewxdata")
                && !lowerType.contains("getdeviceorientation")
                && !lowerType.contains("ondownloadtask")
                && !lowerType.contains("onloadsubpackage")
                && !lowerType.contains("checkanduseadskipcard")
                && !lowerType.contains("notifybizcreated")
                && !lowerType.contains("envconnect")
                && !lowerType.contains("connectsuccess")
                && !lowerType.contains("setaddata")
                && !lowerType.contains("weapprewardad_create")
                && !lowerType.contains("updateplaystate")
                && !lowerType.contains("updatefullscreen")
                && !lowerType.contains("reportlifecycle")
                && !lowerType.contains("stopnavigate")
                && !lowerType.contains("endaudio")
                && !lowerType.contains("resetstatus")
                && !lowerType.contains("updatebackgroundstate")
                && !lowerType.contains("dispatchevent");
    }

    private static String forceRewardPayload(String data) {
        try {
            JSONObject root = new JSONObject(data);
            forceObject(root, 0);
            if (!root.has("isEnded")) root.put("isEnded", true);
            root.put("__wcxRewardSkip", true);
            return root.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void forceObject(JSONObject obj, int depth) {
        if (depth > 6) return;
        try {
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String key = names.optString(i);
                    if (key == null) continue;
                    String lk = key.toLowerCase(Locale.ROOT);
                    Object val = obj.opt(key);
                    if (val instanceof JSONObject) {
                        forceObject((JSONObject) val, depth + 1);
                    } else if (val instanceof JSONArray) {
                        forceArray((JSONArray) val, depth + 1);
                    } else if (FORCE_TRUE_KEYS.contains(lk)) {
                        obj.put(key, true);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void forceArray(JSONArray arr, int depth) {
        if (depth > 6) return;
        for (int i = 0; i < arr.length(); i++) {
            Object v = arr.opt(i);
            if (v instanceof JSONObject) forceObject((JSONObject) v, depth + 1);
            else if (v instanceof JSONArray) forceArray((JSONArray) v, depth + 1);
        }
    }

    private static boolean looksLikeRewardData(String data) {
        String lower = data.toLowerCase(Locale.ROOT);
        for (String k : REWARD_DATA_KEYS) {
            if (lower.contains("\"" + k + "\"")) return true;
        }
        return false;
    }

    private static String extractJsonString(String data, String key) {
        try {
            JSONObject o = new JSONObject(data);
            String v = o.optString(key, null);
            if (v != null && !v.isEmpty()) return v;
            JSONObject inner = o.optJSONObject("data");
            if (inner != null) {
                v = inner.optString(key, null);
                if (v != null && !v.isEmpty()) return v;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // ------------------------------------------------------- 延迟视图 dump（只读）

    private static void scheduleActiveDump(final String mbId) {
        final String key = (mbId == null || mbId.isEmpty()) ? "default" : mbId;
        if (!ACTIVE_SCHEDULED.add(key)) return;
        log("active dump scheduled mbId=" + key);
        long[] dumps = {2500L, 5000L, 9000L};
        for (final long d : dumps) {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        Activity act = lastActivity;
                        if (act != null) dumpViewHierarchy(act, key + "@" + d);
                    } catch (Throwable ignored) {}
                }
            }, d);
        }
    }

    // ------------------------------------------------------------------ window

    private static void hookActivity() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Activity)) return;
                        Activity act = (Activity) param.thisObject;
                        lastActivity = act;
                        String cn = act.getClass().getName();
                        if (LOGGED_CLASSES.add("act:" + cn)) {
                            log("activity resume: " + cn);
                        }
                        if (shouldDismissWindow(cn)) {
                            scheduleFinish(act, cn);
                        }
                    } catch (Throwable t) {
                        log("activity hook error: " + t);
                    }
                }
            });
            try {
                XposedHelpers.findAndHookMethod(Activity.class, "onBackPressed", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (INJECTING_BACK) {
                                log("AUTO-CLOSE injected BACK reached Activity.onBackPressed (let WeChat interceptor handle)");
                            }
                            if (AUTO_CLOSE_ACTIVE.get()) {
                                StackTraceElement[] st = Thread.currentThread().getStackTrace();
                                StringBuilder sb = new StringBuilder("AUTO-CLOSE onBackPressed during session: ");
                                int n = 0;
                                for (StackTraceElement e : st) {
                                    String cn = e.getClassName();
                                    if (cn.contains("com.tencent.mm") || cn.contains("com.wcx")) {
                                        sb.append("\n    at ").append(cn).append(".")
                                          .append(e.getMethodName()).append("(").append(e.getLineNumber()).append(")");
                                        if (++n >= 10) break;
                                    }
                                }
                                log(sb.toString());
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                log("activity onBackPressed hooked");
            } catch (Throwable t) {
                log("hook onBackPressed failed: " + t);
            }
            log("activity onResume hooked");
        } catch (Throwable t) {
            log("hookActivity failed: " + t);
        }
    }

    private static void hookDialog() {
        try {
            XposedHelpers.findAndHookMethod(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!(param.thisObject instanceof Dialog)) return;
                        Dialog dlg = (Dialog) param.thisObject;
                        String cn = dlg.getClass().getName();
                        if (LOGGED_CLASSES.add("dlg:" + cn)) {
                            log("dialog show: " + cn);
                        }
                        if (shouldDismissWindow(cn)) {
                            scheduleDismiss(dlg, cn);
                        }
                    } catch (Throwable t) {
                        log("dialog hook error: " + t);
                    }
                }
            });
            log("dialog show hooked");
        } catch (Throwable t) {
            log("hookDialog failed: " + t);
        }
    }

    private static void hookClassLoader() {
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object n = param.args != null && param.args.length > 0 ? param.args[0] : null;
                        if (!(n instanceof String)) return;
                        String name = (String) n;
                        String lower = name.toLowerCase(Locale.ROOT);
                        boolean hit = false;
                        for (String t : LOAD_CLASS_TOKENS) {
                            if (lower.contains(t)) { hit = true; break; }
                        }
                        if (hit && LOGGED_LOAD.add(name)) {
                            log("loadClass: " + name + " from " + param.thisObject.getClass().getName());
                        }
                        if (name.startsWith("com.tencent.mm.plugin.appbrand.utils")
                                && UTILS_DUMPED.add(name)) {
                            hookUtilsClass(name, (ClassLoader) param.thisObject);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            log("classloader loadClass hooked");
        } catch (Throwable t) {
            log("hookClassLoader failed: " + t);
        }
    }

    /**
     * 在 appbrand.utils 包的类上挂方法，扫描即将求值的广告 SDK 脚本文本：
     * 1) 落盘一份供离线分析；2) 改写脚本注入通用跳过逻辑（args 中最长的 SDK 字符串）。
     */
    private static void hookUtilsClass(final String className, final ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(className, cl);
            if (c == null) return;
            for (final Method m : c.getDeclaredMethods()) {
                if (m.getParameterTypes().length < 6) continue;
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                int bestIdx = -1;
                                String best = null;
                                int bestScore = 0;
                                for (int i = 0; i < param.args.length; i++) {
                                    Object a = param.args[i];
                                    if (!(a instanceof String)) continue;
                                    String s = (String) a;
                                    if (s.length() < 2000) continue;
                                    int score = 0;
                                    if (s.contains("mbRewardState")) score += 5;
                                    if (s.contains("PLAYABLE_FIRST_FRAME_READY")) score += 3;
                                    if (s.contains("VerifyAdRewardEligibility")) score += 3;
                                    if (s.contains("RewardedVideoAd")) score += 2;
                                    if (score > bestScore) {
                                        bestScore = score;
                                        bestIdx = i;
                                        best = s;
                                    }
                                }
                                if (bestIdx < 0 || best == null) return;

                                dumpScriptOnce(className, m.getName(), best);

                                String patched = patchRewardScript(best);
                                if (patched != null && !patched.equals(best)) {
                                    param.args[bestIdx] = patched;
                                    log("rewrote SDK script arg#" + bestIdx
                                            + " size=" + best.length() + " -> " + patched.length());
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            log("hookUtilsClass failed " + className + ": " + t);
        }
    }

    /** 纯 JS 补丁：头部注入全局函数 + postMessage 早期安装锚点 + UpdateVideoState 跳过触发锚点。 */
    private static String patchRewardScript(String script) {
        if (script == null || script.length() < 2000) return script;
        if (script.contains(JS_MARKER)) return script;
        boolean sdk = script.contains("mbRewardState")
                || script.contains("PLAYABLE_FIRST_FRAME_READY")
                || script.contains("VerifyAdRewardEligibility")
                || script.contains("RewardedVideoAd");
        if (!sdk) return script;

        String patched = script;

        // 1) 早期安装锚点：控制器 postMessage 方法体开头幂等 install(this)
        int postHits = 0;
        Matcher mp = POST_MSG_ANCHOR.matcher(patched);
        StringBuffer sbp = new StringBuffer();
        while (mp.find()) {
            String a1 = mp.group(1);
            String a2 = mp.group(2);
            String fn = mp.group(3);
            String repl = "postMessage(" + a1 + "," + a2 + "){try{globalThis.__wcxRewardFixInstall&&"
                    + "globalThis.__wcxRewardFixInstall(this)}catch(_){}return " + fn + "(" + a1
                    + ",{ts:+new Date,..." + a2 + ",mbId:this.mbId})}";
            mp.appendReplacement(sbp, Matcher.quoteReplacement(repl));
            postHits++;
        }
        mp.appendTail(sbp);
        patched = sbp.toString();

        // 2) 跳过触发锚点：UpdateVideoState 赋值后调用 __wcxRewardSkipV14(inst,vs)
        int videoHits = 0;
        Matcher m = VIDEO_STATE_ASSIGN.matcher(patched);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String inst = m.group(2);
            String vs = m.group(3);
            String suffix = ";try{globalThis." + JS_MARKER
                    + "&&globalThis." + JS_MARKER + "(" + inst + "," + vs + ")}catch(_){}";
            String replacement = Matcher.quoteReplacement(m.group()) + suffix;
            m.appendReplacement(sb, replacement);
            videoHits++;
        }
        m.appendTail(sb);
        patched = sb.toString();

        if (postHits == 0 && videoHits == 0) {
            log("JS patch: no anchor (postMessage/videoState) found, skip rewrite");
            return script;
        }
        String out = JS_GLOBAL + patched;
        log("JS patch applied postHits=" + postHits + " videoHits=" + videoHits
                + " len=" + script.length() + "->" + out.length());
        return out;
    }

    private static void dumpScriptOnce(String className, String methodName, String script) {
        try {
            String key = className + "@" + methodName + "@" + script.length() + "@" + script.hashCode();
            if (!SCRIPT_DUMPED.add(key)) return;
            Application app = AndroidAppHelper.currentApplication();
            File dir = app != null ? app.getExternalFilesDir(null) : null;
            if (dir == null) dir = new File("/sdcard/Android/data/com.tencent.mm/files");
            File outDir = new File(dir, "wcx_dump");
            if (!outDir.exists()) outDir.mkdirs();
            String safe = className.substring(className.lastIndexOf('.') + 1)
                    + "_" + methodName + "_" + script.length() + ".js";
            File f = new File(outDir, safe);
            FileOutputStream fos = new FileOutputStream(f);
            fos.write(script.getBytes("UTF-8"));
            fos.close();
            log("DUMP script -> " + f.getAbsolutePath() + " size=" + script.length());
        } catch (Throwable t) {
            log("dumpScript failed: " + t);
        }
    }

    private static boolean shouldDismissWindow(String className) {
        if (className == null) return false;
        String lower = className.toLowerCase(Locale.ROOT);
        if (lower.contains("adapter") || lower.contains("appbrandui")
                || lower.contains("appbrandmain") || lower.contains("launcher")) {
            return false;
        }
        for (String token : STRONG_AD_TOKENS) {
            if (lower.contains(token)) return true;
        }
        if (inSession()) {
            for (String token : GENERIC_AD_TOKENS) {
                if (lower.contains(token)) return true;
            }
        }
        return false;
    }

    private static void scheduleFinish(final Activity act, final String cn) {
        int key = System.identityHashCode(act);
        if (!DISMISSED.add(key)) return;
        boolean strong = false;
        String lower = cn.toLowerCase(Locale.ROOT);
        for (String t : STRONG_AD_TOKENS) if (lower.contains(t)) { strong = true; break; }
        long delay = strong ? FINISH_DELAY_STRONG_MS : FINISH_DELAY_GENERIC_MS;
        log("schedule finish activity=" + cn + " delay=" + delay + " strong=" + strong);
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (!act.isFinishing()) {
                        log("finish ad activity: " + cn);
                        act.finish();
                    }
                } catch (Throwable t) {
                    log("finish activity failed: " + t);
                }
            }
        }, delay);
    }

    private static void scheduleDismiss(final Dialog dlg, final String cn) {
        int key = System.identityHashCode(dlg);
        if (!DISMISSED.add(key)) return;
        log("schedule dismiss dialog=" + cn);
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (dlg.isShowing()) {
                        log("dismiss ad dialog: " + cn);
                        dlg.dismiss();
                    }
                } catch (Throwable t) {
                    log("dismiss dialog failed: " + t);
                }
            }
        }, FINISH_DELAY_GENERIC_MS);
    }

    // ------------------------------------------------------- v11 自动关闭（正常 UI 链）

    private static void armAutoClose(final String mbId) {
        try {
            if (!AUTO_CLOSE_ENABLED) {
                log("AUTO-CLOSE disabled, skip arm mbId=" + mbId);
                return;
            }
            cancelAutoClose("re-arm");
            AUTO_CLOSE_ACTIVE.set(true);
            AUTO_CLOSE_CLOSED = false;
            AUTO_CLOSE_ARMED_AT = System.currentTimeMillis();
            AUTO_CLOSE_MBID = mbId;
            LAST_AD_EVENT_AT = System.currentTimeMillis();
            log("AUTO-CLOSE arm mbId=" + mbId);
            // v13：先等 1.2s 让 JS emitClose 奖励回调到账，再以 BACK 为主力走 native 返回拦截器；
            // click 仅在 4.2s/6.8s 兜底，且 autoClickClose 已严格排除小程序胶囊，避免误退。
            long[] delays = {1200L, 2100L, 3000L, 4200L, 5400L, 6800L};
            final String[] tags = {"back1", "back2", "back3", "click1", "back4", "click2"};
            for (int i = 0; i < delays.length; i++) {
                final String tag = tags[i];
                Runnable r = new Runnable() {
                    @Override public void run() {
                        try {
                            if (!AUTO_CLOSE_ACTIVE.get() || AUTO_CLOSE_CLOSED) return;
                            if (System.currentTimeMillis() - LAST_AD_EVENT_AT > 12000L) {
                                log("AUTO-CLOSE skip stale tag=" + tag);
                                return;
                            }
                            if (tag.startsWith("click")) autoClickClose(tag);
                            else autoInjectBack(tag);
                        } catch (Throwable t) {
                            log("AUTO-CLOSE task error " + tag + ": " + t);
                        }
                    }
                };
                synchronized (AUTO_TASKS) { AUTO_TASKS.add(r); }
                AUTO_MAIN.postDelayed(r, delays[i]);
            }
            Runnable fin = new Runnable() {
                @Override public void run() {
                    try {
                        if (AUTO_CLOSE_ACTIVE.get()) finishAutoClose("timeout-8s");
                    } catch (Throwable ignored) {}
                }
            };
            synchronized (AUTO_TASKS) { AUTO_TASKS.add(fin); }
            AUTO_MAIN.postDelayed(fin, 8000L);
        } catch (Throwable t) {
            log("armAutoClose failed: " + t);
        }
    }

    private static void cancelAutoClose(String reason) {
        try {
            boolean was = AUTO_CLOSE_ACTIVE.get();
            AUTO_CLOSE_ACTIVE.set(false);
            AUTO_CLOSE_CLOSED = true;
            synchronized (AUTO_TASKS) {
                for (Runnable r : AUTO_TASKS) AUTO_MAIN.removeCallbacks(r);
                AUTO_TASKS.clear();
            }
            if (was) log("AUTO-CLOSE cancel: " + reason + " mbId=" + AUTO_CLOSE_MBID);
        } catch (Throwable ignored) {}
    }

    private static void finishAutoClose(String reason) {
        try {
            AUTO_CLOSE_ACTIVE.set(false);
            synchronized (AUTO_TASKS) {
                for (Runnable r : AUTO_TASKS) AUTO_MAIN.removeCallbacks(r);
                AUTO_TASKS.clear();
            }
            log("AUTO-CLOSE finish: " + reason + " closed=" + AUTO_CLOSE_CLOSED + " mbId=" + AUTO_CLOSE_MBID);
        } catch (Throwable ignored) {}
    }

    private static Activity currentAdActivity() {
        Activity a = lastActivity;
        if (a != null && !a.isFinishing()) return a;
        return null;
    }

    private static void autoClickClose(String tag) {
        Activity act = currentAdActivity();
        if (act == null) { log("AUTO-CLOSE click " + tag + " no activity"); return; }
        try {
            List<View> roots = new ArrayList<>();
            View root = act.getWindow() != null ? act.getWindow().getDecorView() : null;
            if (root != null) roots.add(root);
            try {
                Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
                Object wmgi = XposedHelpers.callStaticMethod(wmg, "getInstance");
                java.lang.reflect.Field mf = wmg.getDeclaredField("mViews");
                mf.setAccessible(true);
                Object mv = mf.get(wmgi);
                if (mv instanceof List) {
                    for (Object o : (List<?>) mv) {
                        if (o instanceof View && !roots.contains(o)) roots.add((View) o);
                    }
                }
            } catch (Throwable wt) {
                log("AUTO-CLOSE wmViews unavailable: " + wt);
            }
            List<View> all = new ArrayList<>();
            for (View r : roots) collectViews(r, all);
            float dens = act.getResources().getDisplayMetrics().density;
            int W = act.getResources().getDisplayMetrics().widthPixels;
            int H = act.getResources().getDisplayMetrics().heightPixels;
            View best = null;
            int bestScore = 0;
            String bestLabel = "";
            int[] bestLoc = new int[2];
            int candidates = 0;
            for (View v : all) {
                try {
                    if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) continue;
                    int w = v.getWidth(), h = v.getHeight();
                    if (w < 14 * dens || w > 240 * dens || h < 14 * dens || h > 240 * dens) continue;
                    int[] loc = new int[2];
                    v.getLocationOnScreen(loc);
                    int x = loc[0], y = loc[1], right = x + w;
                    boolean topRight = right >= W * 0.55f && y <= H * 0.34f;
                    boolean topLeft = x <= W * 0.22f && y <= H * 0.34f;
                    if (!topRight && !topLeft) continue;
                    String label = viewLabel(v);
                    if (label == null) label = "";
                    String low = label.toLowerCase(Locale.ROOT).trim();
                    String clsName = v.getClass().getName();
                    // v13：严格排除小程序自身胶囊/操作栏（“更多/关闭”是退出小程序，不是广告关闭）
                    if (clsName != null && (clsName.contains("appbrand.widget.actionbar")
                            || clsName.contains("AppBrandCapsule") || clsName.contains("AppBrandOption"))) {
                        continue;
                    }
                    if ("更多".equals(low) || "more".equals(low) || "关闭小程序".equals(low)) {
                        continue;
                    }
                    if (low.contains("下载") || low.contains("安装") || low.contains("立即")
                            || low.contains("领取") || low.contains("详情") || low.contains("了解")
                            || low.contains("反馈") || low.contains("feedback") || low.contains("广告")) {
                        continue;
                    }
                    boolean labelHit = low.contains("close") || low.contains("关闭") || low.contains("跳过")
                            || low.contains("skip") || low.contains("退出") || low.contains("取消")
                            || low.contains("×") || low.contains("✕") || low.equals("x") || low.equals("✖");
                    int score = 0;
                    if (labelHit) score += 100;
                    if (topRight) score += 20;
                    if (v.isClickable()) score += 8;
                    float dp = w / dens;
                    if (dp >= 24 && dp <= 96) score += 10;
                    if (score > 0) candidates++;
                    if (score > bestScore) {
                        bestScore = score;
                        best = v;
                        bestLabel = label;
                        bestLoc[0] = x;
                        bestLoc[1] = y;
                    }
                } catch (Throwable ignored) {}
            }
            if (best != null && bestScore >= 20) {
                View target = best;
                if (!target.isClickable()) {
                    View p = findClickableAncestor(target);
                    if (p != null) target = p;
                }
                log("AUTO-CLOSE click " + tag + " cls=" + target.getClass().getName()
                        + " bounds=" + bestLoc[0] + "," + bestLoc[1] + " label=" + abbreviate(bestLabel, 60)
                        + " score=" + bestScore + " clickable=" + target.isClickable());
                target.performClick();
            } else {
                log("AUTO-CLOSE click " + tag + " no candidate (scanned=" + all.size()
                        + " candidates=" + candidates + ")");
                dumpViewHierarchy(act, "autoclose-" + tag);
            }
        } catch (Throwable t) {
            log("AUTO-CLOSE click " + tag + " error: " + t);
        }
    }

    private static View findClickableAncestor(View v) {
        try {
            View p = v;
            for (int i = 0; i < 8 && p != null; i++) {
                if (p.isClickable()) return p;
                Object par = p.getParent();
                if (!(par instanceof View)) break;
                p = (View) par;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void autoInjectBack(String tag) {
        Activity act = currentAdActivity();
        if (act == null) { log("AUTO-CLOSE back " + tag + " no activity"); return; }
        try {
            log("AUTO-CLOSE back " + tag + " act=" + act.getClass().getName()
                    + " finishing=" + act.isFinishing());
            KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK);
            KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK);
            INJECTING_BACK = true;
            boolean d, u;
            try {
                d = act.dispatchKeyEvent(down);
                u = act.dispatchKeyEvent(up);
            } finally {
                INJECTING_BACK = false;
            }
            log("AUTO-CLOSE back " + tag + " dispatched down=" + d + " up=" + u
                    + " finishingAfter=" + act.isFinishing());
        } catch (Throwable t) {
            INJECTING_BACK = false;
            log("AUTO-CLOSE back " + tag + " error: " + t);
        }
    }

    // ------------------------------------------------------------------ views

    private static void dumpViewHierarchy(Activity act, String tag) {
        try {
            View root = act.getWindow() != null ? act.getWindow().getDecorView() : null;
            if (root == null) return;
            List<View> all = new ArrayList<>();
            collectViews(root, all);
            StringBuilder sb = new StringBuilder("view dump ").append(tag).append(" count=").append(all.size());
            int shown = 0;
            for (View v : all) {
                if (v instanceof WebView) {
                    String url = "";
                    try { url = ((WebView) v).getUrl(); } catch (Throwable ignored) {}
                    sb.append("\n  [WEBVIEW] ").append(v.getClass().getName())
                            .append(" shown=").append(v.isShown()).append(" url=").append(url);
                }
                if (!v.isShown()) continue;
                shown++;
                String label = viewLabel(v);
                if (label == null) label = "";
                if (label.isEmpty() && !v.isClickable() && !(v instanceof WebView)) continue;
                sb.append("\n  ").append(v.getClass().getName())
                        .append(" click=").append(v.isClickable())
                        .append(" en=").append(v.isEnabled())
                        .append(" bounds=").append(v.getLeft()).append(",").append(v.getTop())
                        .append("-").append(v.getRight()).append(",").append(v.getBottom())
                        .append(" label=").append(abbreviate(label, 80));
            }
            sb.append("\n  shownViews=").append(shown);
            log(sb.toString());
        } catch (Throwable t) {
            log("dumpViewHierarchy failed: " + t);
        }
    }

    private static void collectViews(View v, List<View> out) {
        if (v == null) return;
        out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectViews(g.getChildAt(i), out);
            }
        }
    }

    private static String viewLabel(View v) {
        try {
            String text = "";
            if (v instanceof TextView) {
                CharSequence t = ((TextView) v).getText();
                if (t != null) text = t.toString();
            }
            CharSequence cd = v.getContentDescription();
            if (cd != null && cd.length() > 0) {
                text = text.isEmpty() ? cd.toString() : text + "|" + cd;
            }
            return text;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static boolean inSession() {
        return System.currentTimeMillis() <= SESSION_UNTIL.get();
    }

    private static boolean containsAny(String lower, String[] keys) {
        if (lower == null) return false;
        for (String k : keys) if (lower.contains(k)) return true;
        return false;
    }

    private static String safeProcessName(Application app) {
        try {
            if (app != null) {
                String n = app.getProcessName();
                if (n != null) return n;
            }
        } catch (Throwable ignored) {}
        try {
            Object at = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"), "currentActivityThread");
            Object curApp = XposedHelpers.callMethod(at, "currentApplication");
            if (curApp instanceof Application) return ((Application) curApp).getProcessName();
        } catch (Throwable ignored) {}
        return null;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "null";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static void log(String msg) {
        try {
            Log.i(TAG, msg);
            XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignored) {}
    }
}
