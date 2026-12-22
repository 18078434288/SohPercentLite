package io.github.wb.sohpercent;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 电池健康度百分比（精简版）
 *
 * 参考 MeowPower 的 hook 点重写，只保留「把电池保护页的健康等级换成 SOH 百分比」这一件事：
 *   1. 入口类继承 XposedModule（libxposed API 102），由 java_init.list 声明；
 *   2. onPackageReady 里只处理 com.miui.securitycenter；
 *   3. hook ChargerProtectActivity.onCreate 追踪页面（MeowPower 的 Ljm0）；
 *   4. hook TextView.setText / getText（MeowPower 的 cf_ui_health_settext / gettext），
 *      在 Lhm0 同款的三重限定下替换文案：等级词 + 充电保护页 Context + text_right 控件；
 *   5. 数值来自 SohReader 的取值链，全部读不到就保留原文，绝不显示假数字。
 */
public final class SohModule extends XposedModule {

    static final String TAG = "SohPercentLite";

    private static final String HOST = "com.miui.securitycenter";
    private static final String PAGE = "com.miui.powercenter.nightcharge.ChargerProtectActivity";

    /** 只对这些等级词动手，避免误伤同页的「正常充满」等文案 */
    private static final Set<String> GRADES = new HashSet<>(Arrays.asList(
            "极佳", "良好", "正常", "一般", "较差", "差", "优秀", "需更换",
            "Good", "Normal", "Excellent", "Fair", "Poor", "Unknown"));

    private static SohModule sInstance;
    private static volatile boolean sOnProtectPage;
    private static volatile int sTextRightId = -1;   // -1 = 还没查过
    private static volatile String sCustomText = "";  // 与 MeowPower 同名的可选覆盖键

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!HOST.equals(param.getPackageName())) return;
        sInstance = this;
        try {
            readConfig();
            hookTextView();
            hookProtectPage(param.getClassLoader());
            log("模块就绪 | " + getFrameworkName() + " " + getFrameworkVersion()
                    + " | api=" + getApiVersion());
        } catch (Throwable t) {
            log("初始化失败", t);
        }
    }

    /** 配置走 libxposed 的远程偏好，MeowPower 用的是同形态的 SharedPreferences */
    private void readConfig() {
        try {
            SharedPreferences p = getRemotePreferences("soh_config");
            sCustomText = p.getString("ui_health_text", "");
            if (sCustomText == null) sCustomText = "";
        } catch (Throwable t) {
            log("远程偏好不可用，使用自动取值", t);
        }
    }

    private void hookTextView() {
        try {
            hook(TextView.class.getDeclaredMethod("setText", CharSequence.class))
                    .setId("soh_settext")
                    .intercept(new SetTextHooker());
        } catch (Throwable t) {
            log("Hook TextView.setText 失败", t);
            return;                       // 主 hook 没装上就没必要继续
        }
        try {
            hook(TextView.class.getDeclaredMethod("setText", CharSequence.class, TextView.BufferType.class))
                    .setId("soh_settext_bt")
                    .intercept(new SetTextHooker());
            // 少数版本从 getText() 取等级文案再显示，MeowPower 也 hook 了 getText
            hook(TextView.class.getDeclaredMethod("getText"))
                    .setId("soh_gettext")
                    .intercept(new GetTextHooker());
        } catch (Throwable t) {
            log("附加 TextView hook 失败（主 hook 仍有效）", t);
        }
    }

    /** MeowPower 的 cf_ui_health_act：目标页不存在就跳过页面追踪 */
    private void hookProtectPage(ClassLoader cl) {
        try {
            Class<?> act = Class.forName(PAGE, false, cl);
            hook(findMethod(act, "onCreate", Bundle.class))
                    .setId("soh_page_oncreate")
                    .intercept(new PageHooker());
            try {
                hook(findMethod(act, "onDestroy"))
                        .setId("soh_page_ondestroy")
                        .intercept(new PageLeaveHooker());
            } catch (NoSuchMethodException ignored) { }
        } catch (Throwable t) {
            log("充电保护页不存在，跳过页面追踪: " + t);
        }
    }

    /** 沿父类链找被重写/继承的方法，避免 getDeclaredMethod 因方法定义在父类而落空 */
    private static Method findMethod(Class<?> start, String name, Class<?>... params)
            throws NoSuchMethodException {
        for (Class<?> k = start; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                return k.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) { }
        }
        throw new NoSuchMethodException(name);
    }

    // ------------------------------------------------------------------ 判定

    /** 沿 ContextWrapper 链找 ChargerProtectActivity（MeowPower Lhm0 的做法） */
    private static boolean onProtectPage(View v) {
        Context c = v.getContext();
        boolean sawOtherActivity = false;
        for (int i = 0; i < 6 && c != null; i++) {
            String n = c.getClass().getName();
            if (n.contains("ChargerProtectActivity")) return true;
            if (n.contains("Activity")) sawOtherActivity = true;
            c = (c instanceof ContextWrapper) ? ((ContextWrapper) c).getBaseContext() : null;
        }
        // Context 链里明确是别的 Activity 时不认页面追踪标志，避免误伤
        return !sawOtherActivity && sOnProtectPage;
    }

    /** 目标控件：com.miui.securitycenter:id/text_right */
    private static boolean isHealthRow(TextView v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID) return false;
            if (sTextRightId < 0) {
                sTextRightId = v.getResources().getIdentifier("text_right", "id", HOST);
            }
            if (sTextRightId > 0 && id == sTextRightId) return true;
            return "text_right".equals(v.getResources().getResourceEntryName(id));
        } catch (Throwable t) {
            return false;
        }
    }

    private static String resolvePercent(Context c) {
        if (!sCustomText.isEmpty()) return sCustomText;   // 允许手动指定显示文本
        SohReader.Result r = SohReader.read(c);
        if (r == null) {
            log("SOH 全部来源不可读，保留原等级文案");
            return null;
        }
        log("[SOH] " + r.percent + "% <- " + r.source);
        double p = r.percent;
        if (Math.abs(p - Math.round(p)) < 0.05) return Math.round(p) + "%";
        return String.format(Locale.US, "%.1f%%", p);
    }

    // ------------------------------------------------------------------ Hooker

    static final class PageHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            sOnProtectPage = true;
            return chain.proceed();
        }
    }

    static final class PageLeaveHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            sOnProtectPage = false;
            return chain.proceed();
        }
    }

    static final class SetTextHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            Object[] next = null;
            try {
                Object self = chain.getThisObject();
                if (self instanceof TextView) {
                    TextView v = (TextView) self;
                    List<?> args = chain.getArgs();
                    Object first = args.isEmpty() ? null : args.get(0);
                    String text = (first instanceof CharSequence) ? first.toString() : null;
                    if (text != null && GRADES.contains(text)
                            && onProtectPage(v) && isHealthRow(v)) {
                        String replacement = resolvePercent(v.getContext());
                        if (replacement != null) {
                            next = args.toArray();
                            next[0] = replacement;
                            log("[修改UI健康度] 命中 [" + text + "] @ " + PAGE
                                    + " : " + text + " ==> " + replacement);
                        }
                    }
                }
            } catch (Throwable t) {
                log("setText 拦截异常，放行", t);
            }
            return next == null ? chain.proceed() : chain.proceed(next);
        }
    }

    static final class GetTextHooker implements XposedInterface.Hooker {
        @Override
        public Object intercept(XposedInterface.Chain chain) throws Throwable {
            Object result = chain.proceed();
            try {
                Object self = chain.getThisObject();
                if (!(self instanceof TextView) || !(result instanceof CharSequence)) return result;
                TextView v = (TextView) self;
                String text = result.toString();
                if (GRADES.contains(text) && onProtectPage(v) && isHealthRow(v)) {
                    String replacement = resolvePercent(v.getContext());
                    if (replacement != null) return replacement;
                }
            } catch (Throwable t) {
                log("getText 拦截异常，放行", t);
            }
            return result;
        }
    }

    // ------------------------------------------------------------------ 日志

    static void log(String msg) {
        try {
            if (sInstance != null) sInstance.log(Log.INFO, TAG, msg);
        } catch (Throwable ignored) { }
    }

    static void log(String msg, Throwable t) {
        try {
            if (sInstance != null) sInstance.log(Log.WARN, TAG, msg, t);
        } catch (Throwable ignored) { }
    }
}
