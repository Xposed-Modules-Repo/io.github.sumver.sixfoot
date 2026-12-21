package com.sixfoot.adfree;

import android.app.Dialog;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.lang.reflect.Method;

/**
 * VIP 推广弹窗拦截（适配六只脚 v4.40.4 与 v4.51.2+）。
 *
 * 现象：打开 App 进入首页后（约 1 秒），有时会弹出一张"开通会员 / 立即开通"的图片弹窗。
 * 这是服务端下发（GlobalInfo.dialogInfo，showType="vip_pay"，默认 96 小时展示间隔、
 * 非 VIP 且非首次安装才展示）的推广图弹窗，与是否点击过无关，属于常驻变现位。
 *
 * 原理与 Hook 点均来自逆向分析（4.40.4 / 4.40.8 / 4.51.2 方法名不同，运行时按签名自动识别）：
 *   ProMainActivity.e(VipInfoBean)         // 首页 VIP 信息加载完成回调
 *     → 弹窗调度器：4.40.4 t2 / 4.40.8 y2 / 4.51.2 o2（入参均为 VipInfoBean）
 *       → 唯一 show 点：4.40.4 I2() / 4.40.8 O2() / 4.51.2 E2() → new VipDialog(this).show()
 *          VipDialog = 图片弹窗（dialog_vip.xml：iv_pay_vip 推广图 + iv_close 关闭钮）。
 *
 * 注意：4.51.2 中旧方法名被复用到了无关功能上——I2() 变成了“停止队伍定位/定位服务”、
 * t2(GifImageView, BadgeBeanItem) 变成了角标绑定；4.40.8 中 I2/t2 同样与弹窗无关。
 * 因此必须严格按“展示点 + 调度器”成对签名识别版本，找不到时宁可不装也不误 Hook。
 *
 * 三层防线（独立安装，互不阻塞；任一命中即可不弹窗）：
 *   1. ProMainActivity 的弹窗展示唯一入口（I2 / O2 / E2）——命中时直接不展示；
 *   2. ProMainActivity 的弹窗调度器（t2 / y2 / o2，入参 VipInfoBean）——命中时不再 postDelayed；
 *   3. Dialog#show()（按实例类名精确过滤）——兜底：任何代码路径展示 VipDialog 都会被拦下
 *      （全局方法上挂 hook，但仅对 com.topgether.sixfootPro.ui.VipDialog 实例生效，
 *        其他弹窗完全不受影响）。
 *
 * 所有 Hook 在调用时检查开关（{@link Prefs#isEnabled}）：在模块设置里关闭开关并重启六只脚后
 * 恢复原始行为。类名/方法名与各版本混淆结果绑定；找不到时仅记录日志、自动跳过，不影响 App 运行。
 */
public final class VipPopupHook {

    private static final String CLS_MAIN_ACTIVITY =
            "com.topgether.sixfootPro.biz.home.ProMainActivity";
    private static final String CLS_VIP_INFO_BEAN =
            "com.topgether.sixfoot.lib.net.response.VipInfoBean";
    private static final String CLS_VIP_DIALOG = "com.topgether.sixfootPro.ui.VipDialog";

    private static volatile boolean sSkipLogged;

    private VipPopupHook() {
    }

    static void install(ClassLoader cl) {
        installShowAndSchedule(cl);
        installDialogShowGuard(cl);
    }

    /**
     * 按“展示点 + 调度器”成对签名精确识别版本：
     *  - 4.51.2+：展示点 E2()、调度器 o2(VipInfoBean)
     *  - 4.40.8 ：展示点 O2()、调度器 y2(VipInfoBean)
     *  - 4.40.4 ：展示点 I2()、调度器 t2(VipInfoBean)
     */
    private static void installShowAndSchedule(ClassLoader cl) {
        final Class<?> mainActivity;
        final Class<?> vipInfoBean;
        try {
            mainActivity = XposedHelpers.findClass(CLS_MAIN_ACTIVITY, cl);
            vipInfoBean = XposedHelpers.findClass(CLS_VIP_INFO_BEAN, cl);
        } catch (Throwable t) {
            XposedInit.log("hook ProMainActivity vip popup failed: " + t);
            return;
        }
        final String showMethod;
        final String scheduleMethod;
        final String tag;
        if (hasMethod(mainActivity, "E2") && hasMethod(mainActivity, "o2", vipInfoBean)) {
            showMethod = "E2";
            scheduleMethod = "o2";
            tag = "4.51.2+";
        } else if (hasMethod(mainActivity, "O2") && hasMethod(mainActivity, "y2", vipInfoBean)) {
            showMethod = "O2";
            scheduleMethod = "y2";
            tag = "4.40.8";
        } else if (hasMethod(mainActivity, "I2") && hasMethod(mainActivity, "t2", vipInfoBean)) {
            showMethod = "I2";
            scheduleMethod = "t2";
            tag = "4.40.4";
        } else {
            XposedInit.log("unrecognized ProMainActivity vip popup methods; only Dialog.show guard active");
            return;
        }

        try {
            XposedHelpers.findAndHookMethod(mainActivity, showMethod, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
                    if (!Prefs.isEnabled(Prefs.K_VIP_POPUP)) {
                        return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                    }
                    logSkipOnce("vip popup skipped (ProMainActivity." + showMethod + ")");
                    return null;
                }
            });
            XposedInit.log("hooked ProMainActivity." + showMethod + " (vip popup show point, " + tag + ")");
        } catch (Throwable t) {
            XposedInit.log("hook ProMainActivity." + showMethod + " failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(mainActivity, scheduleMethod, vipInfoBean,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (Prefs.isEnabled(Prefs.K_VIP_POPUP)) {
                                logSkipOnce("vip popup skipped (ProMainActivity." + scheduleMethod + ")");
                                param.setResult(null);
                            }
                        }
                    });
            XposedInit.log("hooked ProMainActivity." + scheduleMethod
                    + " (vip popup scheduler, " + tag + ")");
        } catch (Throwable t) {
            XposedInit.log("hook ProMainActivity." + scheduleMethod + " failed: " + t);
        }
    }

    /**
     * 第 3 层（兜底）：Dialog#show() 全局方法上挂 hook，仅当实例是 VipDialog 且开关开启时
     * 直接跳过展示；其他 Dialog 完全不受影响。
     */
    private static void installDialogShowGuard(ClassLoader cl) {
        try {
            Class<?> vipDialogClass = XposedHelpers.findClass(CLS_VIP_DIALOG, cl);
            // show() 未在 VipDialog 中重写，沿继承链找到声明处（android.app.Dialog）
            Method show = null;
            for (Class<?> c = vipDialogClass; c != null && show == null; c = c.getSuperclass()) {
                try {
                    show = c.getDeclaredMethod("show");
                } catch (NoSuchMethodException ignored) {
                    // 继续向父类查找
                }
            }
            if (show == null) {
                XposedInit.log("hook Dialog.show guard failed: show() not found");
                return;
            }
            XposedBridge.hookMethod(show, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object self = param.thisObject;
                    // 只拦 VipDialog 实例；其余 Dialog 一律放行（不改变默认行为）
                    if (self == null || !CLS_VIP_DIALOG.equals(self.getClass().getName())) {
                        return;
                    }
                    if (Prefs.isEnabled(Prefs.K_VIP_POPUP)) {
                        logSkipOnce("vip popup skipped (VipDialog.show guard)");
                        param.setResult(null);
                    }
                }
            });
            XposedInit.log("hooked Dialog.show (vip dialog guard, " + show.getDeclaringClass().getName() + ")");
        } catch (Throwable t) {
            XposedInit.log("hook Dialog.show guard failed: " + t);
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

    /** 跳过日志只输出一次（多个拦截点重复触发时不刷屏）。 */
    private static void logSkipOnce(String msg) {
        if (!sSkipLogged) {
            sSkipLogged = true;
            XposedInit.log(msg);
        }
    }
}
