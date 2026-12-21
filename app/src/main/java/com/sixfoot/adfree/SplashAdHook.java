package com.sixfoot.adfree;

import android.app.Activity;
import android.view.ViewGroup;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.lang.reflect.Method;

/**
 * 开屏广告拦截（适配六只脚 v4.40.4 与 v4.51.2+）。
 *
 * 原理与 Hook 点均来自逆向分析（4.40.4 / 4.40.8 / 4.51.2 方法名不同，运行时按签名自动识别）：
 *  - 4.40.4：SplashActivity#m2() → p2(int)；AdsV6Manager#o()；无图片开屏
 *  - 4.40.8：SplashActivity#D2() → G2(int)；AdsV6Manager#o()；图片开屏 SplashImageAd
 *  - 4.51.2：SplashViewModel 先决定状态：
 *        · SplashImageAd.Companion.a(GlobalInfo) 产出服务端图片开屏（GlobalInfo.splash_ad_url/scheme）
 *        · SplashActivity#x2() 加载 GDT 开屏 → G2(int)；AdsV6Manager#i()
 *    （4.40.8 / 4.51.2 的 “延迟进入主页” 分别为 G2(int) / A2(int)）
 *
 * 各层防线（独立安装，互不阻塞；任一命中即可去掉开屏广告）：
 *   1. SplashActivity 的广告加载入口（m2 / x2）：命中时不再加载广告，直接走 App 自带的
 *      “无填充跳过”路径（p2(0) / A2(0)）进入主界面；
 *   2. AdsV6Manager 的开屏广告位 ID 取值器（o / i）：命中时返回空串，使加载入口自然走跳过分支；
 *   3. SplashImageAd.Companion.a(GlobalInfo)（新版新增的图片开屏）：命中时返回 null，
 *      开屏状态机回落到“无图片广告”（再由第 1/2 层跳过 SDK 广告）；
 *   4. GdtAdSplashLoader#e(...)：优量汇加载器，最后一层兜底，直接不发起 SDK 请求。
 *
 * 所有 Hook 在调用时检查开关（{@link Prefs#isEnabled}）：在模块设置里关闭开关并重启六只脚后
 * 恢复原始行为。类名/方法名与各版本混淆结果绑定；找不到时仅记录日志、自动跳过，不影响 App 运行。
 */
public final class SplashAdHook {

    private static final String CLS_SPLASH_ACTIVITY =
            "com.topgether.sixfootPro.biz.splash.SplashActivity";
    private static final String CLS_ADS_MANAGER = "com.six.ads.AdsV6Manager";
    private static final String CLS_SPLASH_IMAGE_AD_COMPANION =
            "com.topgether.sixfootPro.biz.splash.SplashImageAd$Companion";
    private static final String CLS_GLOBAL_INFO =
            "com.topgether.sixfoot.lib.bean.GlobalInfo";
    private static final String CLS_GDT_SPLASH_LOADER =
            "com.example.gdt_lib.splash.GdtAdSplashLoader";
    private static final String CLS_MY_SPLASH_LISTENER =
            "com.example.gdt_lib.splash.MySplashAdListener";

    private static volatile boolean sSkipLogged;

    private SplashAdHook() {
    }

    static void install(ClassLoader cl) {
        installSplashActivitySkip(cl);
        installAdsManagerEmptyId(cl);
        installImageAdSkip(cl);
        installLoaderSkip(cl);
    }

    /**
     * 第 1 层：SplashActivity 开屏广告加载入口替换为直接跳过。
     *  - 4.51.2+：x2()，延迟进入主界面方法为 A2(int)；
     *  - 4.40.8 ：D2()，延迟进入主界面方法为 G2(int)；
     *  - 4.40.4 ：m2()，延迟进入主界面方法为 p2(int)。
     * 预先解析“延迟进入主界面”方法引用，替换体内直接调用；调用失败时回退原实现
     * （此时第 2 层会把广告位 ID 置空，原实现同样走跳过分支）。
     */
    private static void installSplashActivitySkip(ClassLoader cl) {
        try {
            final Class<?> splash = XposedHelpers.findClass(CLS_SPLASH_ACTIVITY, cl);
            final String loadMethod;
            final String enterMethod;
            final String tag;
            if (hasMethod(splash, "A2", int.class) && hasMethod(splash, "x2")) {
                loadMethod = "x2";
                enterMethod = "A2";
                tag = "4.51.2+";
            } else if (hasMethod(splash, "G2", int.class) && hasMethod(splash, "D2")) {
                loadMethod = "D2";
                enterMethod = "G2";
                tag = "4.40.8";
            } else if (hasMethod(splash, "m2") && hasMethod(splash, "p2", int.class)) {
                loadMethod = "m2";
                enterMethod = "p2";
                tag = "4.40.4";
            } else {
                throw new NoSuchMethodException("unrecognized SplashActivity layout");
            }
            final Method enterMain = splash.getDeclaredMethod(enterMethod, int.class);
            final String from = "SplashActivity." + loadMethod;
            XposedHelpers.findAndHookMethod(splash, loadMethod, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
                    if (!Prefs.isEnabled(Prefs.K_SPLASH)) {
                        return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                    }
                    XposedInit.logTargetVersionOnce();
                    if (!sSkipLogged) {
                        sSkipLogged = true;
                        XposedInit.log("splash ad skipped (" + from + " -> no-ad path)");
                    }
                    try {
                        // enterMethod(0)：与“接口并没有返回广告，直接进首页”完全相同的路径
                        enterMain.invoke(param.thisObject, 0);
                    } catch (Throwable t) {
                        XposedInit.log(loadMethod + " skip failed, fallback to original: " + t);
                        return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                    }
                    return null;
                }
            });
            XposedInit.log("hooked SplashActivity." + loadMethod + " (splash ad load entry, "
                    + tag + ", enter=" + enterMethod + ")");
        } catch (Throwable t) {
            XposedInit.log("hook SplashActivity load entry failed: " + t);
        }
    }

    /**
     * 第 2 层：AdsV6Manager 开屏广告位 ID 取值器置空。
     *  - 4.40.x：o()（String，开屏广告位 ID）
     *  - 4.51.2+：i()（String，开屏广告位 ID；旧版 i() 返回 List，故以 o() 是否存在区分版本）
     * 置空后加载入口会走“接口并没有返回广告，直接进首页”，全程不触碰页面调用顺序。
     */
    private static void installAdsManagerEmptyId(ClassLoader cl) {
        try {
            Class<?> mgr = XposedHelpers.findClass(CLS_ADS_MANAGER, cl);
            final boolean legacy = hasMethod(mgr, "o");
            final String methodName = legacy ? "o" : "i";
            XposedHelpers.findAndHookMethod(mgr, methodName, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Prefs.isEnabled(Prefs.K_SPLASH)) {
                        param.setResult("");
                    }
                }
            });
            XposedInit.log("hooked AdsV6Manager." + methodName
                    + " (splash ad unit id -> \"\", " + (legacy ? "4.40.x" : "4.51.2+") + ")");
        } catch (Throwable t) {
            XposedInit.log("hook AdsV6Manager splash id failed: " + t);
        }
    }

    /**
     * 第 3 层（4.51.2+ 新增的图片开屏）：SplashImageAd$Companion#a(GlobalInfo) 返回 null。
     * 该图片来自服务端 GlobalInfo.splash_ad_url / splash_ad_scheme，返回 null 后
     * SplashViewModel 不会构造 ImageAd 状态，回落为 NoAd / SdkAd（再由第 1/2/4 层处理）。
     */
    private static void installImageAdSkip(ClassLoader cl) {
        Class<?> companion;
        try {
            companion = XposedHelpers.findClass(CLS_SPLASH_IMAGE_AD_COMPANION, cl);
        } catch (Throwable ignored) {
            // 旧版没有图片开屏类：正常跳过，不记录错误
            return;
        }
        try {
            Class<?> globalInfo = XposedHelpers.findClass(CLS_GLOBAL_INFO, cl);
            XposedHelpers.findAndHookMethod(companion, "a", globalInfo, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Prefs.isEnabled(Prefs.K_SPLASH)) {
                        param.setResult(null);
                    }
                }
            });
            XposedInit.log("hooked SplashImageAd.a (splash image ad -> null)");
        } catch (Throwable t) {
            XposedInit.log("hook SplashImageAd.a failed: " + t);
        }
    }

    /**
     * 第 4 层（兜底）：GdtAdSplashLoader#e(Activity, String, ViewGroup, MySplashAdListener, int)
     * ——优量汇开屏加载器，命中时直接不发起 SDK 请求（页面靠 App 自身超时或第 1/2 层进入主界面）。
     */
    private static void installLoaderSkip(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(CLS_GDT_SPLASH_LOADER, cl, "e",
                    Activity.class, String.class, ViewGroup.class, CLS_MY_SPLASH_LISTENER, int.class,
                    new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
                            if (!Prefs.isEnabled(Prefs.K_SPLASH)) {
                                return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                            }
                            XposedInit.log("splash ad skipped (GdtAdSplashLoader.e not called)");
                            return null;
                        }
                    });
            XposedInit.log("hooked GdtAdSplashLoader.e (gdt splash loader)");
        } catch (Throwable t) {
            XposedInit.log("hook GdtAdSplashLoader.e failed: " + t);
        }
    }

    private static boolean hasMethod(Class<?> clazz, String name, Class<?>... params) {
        try {
            clazz.getDeclaredMethod(name, params);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
