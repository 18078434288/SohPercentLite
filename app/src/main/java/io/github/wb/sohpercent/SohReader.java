package io.github.wb.sohpercent;

import android.content.Context;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;

/**
 * SOH 取值链，按「厂商接口优先」的口径：
 *   1. 宿主内部 BatteryHealthUtils（MeowPower 的 cls_health，内部封装 IMiCharge.getBatterySoh）
 *   2. BatteryManager.getIntProperty(10)  = BATTERY_PROPERTY_STATE_OF_HEALTH
 *   3. sysfs 明确的 soh 节点
 *   4. charge_full / charge_full_design（物理容量比，本机实测 3924/5000 = 78.5%）
 *
 * 全部读不到返回 null，由调用方保留系统原文案，绝不显示假数字。
 */
final class SohReader {

    static final class Result {
        final double percent;
        final String source;
        Result(double percent, String source) {
            this.percent = percent;
            this.source = source;
        }
    }

    private static final long TTL_MS = 30_000L;
    private static volatile Result sCache;
    private static volatile long sCacheAt;

    private static final String[] SOH_NODES = {
            "/sys/class/power_supply/battery/soh",
            "/sys/class/power_supply/battery/fg1_soh",
            "/sys/class/power_supply/bms/soh",
            "/sys/class/power_supply/battery/battery_health",
    };

    private SohReader() { }

    static Result read(Context c) {
        long now = System.currentTimeMillis();
        Result r = sCache;
        if (r != null && now - sCacheAt < TTL_MS) return r;
        r = compute(c);
        if (r != null) {
            sCache = r;
            sCacheAt = now;
        }
        return r;
    }

    private static Result compute(Context c) {
        Result r = fromHostUtils(c);
        if (r != null) return r;
        r = fromBatteryManager(c);
        if (r != null) return r;
        r = fromSysfsSoh();
        if (r != null) return r;
        return fromCapacity();
    }

    /** MeowPower 的 cls_health -> BatteryHealthUtils；只挑无参静态、名字含 soh/health 的数值方法 */
    private static Result fromHostUtils(Context c) {
        for (String cls : new String[]{
                "com.miui.powercenter.BatteryHealthUtils",
                "com.miui.powercenter.utils.BatteryHealthUtils"}) {
            try {
                Class<?> k = Class.forName(cls, false, c.getClassLoader());
                for (Method m : k.getDeclaredMethods()) {
                    String n = m.getName().toLowerCase(Locale.US);
                    if (!Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) continue;
                    if (!n.contains("soh") && !n.contains("health")) continue;
                    Class<?> rt = m.getReturnType();
                    if (rt != int.class && rt != long.class
                            && rt != float.class && rt != double.class) continue;
                    m.setAccessible(true);
                    Object v = m.invoke(null);
                    if (!(v instanceof Number)) continue;
                    double p = ((Number) v).doubleValue();
                    if (inRange(p)) return new Result(p, cls + "." + m.getName() + "()");
                    SohModule.log("宿主 SOH 候选超范围: " + cls + "." + m.getName() + " = " + p);
                }
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable t) {
                SohModule.log("宿主 SOH 读取失败 " + cls + ": " + t);
            }
        }
        return null;
    }

    private static Result fromBatteryManager(Context c) {
        try {
            Object bm = c.getSystemService(Context.BATTERY_SERVICE);
            if (bm == null) return null;
            Method m = bm.getClass().getMethod("getIntProperty", int.class);
            int v = (Integer) m.invoke(bm, 10);
            if (inRange(v)) return new Result(v, "BatteryManager.getIntProperty(10)");
            SohModule.log("BatteryManager SOH = " + v + "（无效，继续回退）");
        } catch (Throwable t) {
            SohModule.log("BatteryManager SOH 不可用: " + t);
        }
        return null;
    }

    private static Result fromSysfsSoh() {
        for (String path : SOH_NODES) {
            Double v = readNumber(path);
            if (v != null && inRange(v)) return new Result(v, path);
        }
        return null;
    }

    private static Result fromCapacity() {
        for (String base : new String[]{
                "/sys/class/power_supply/battery", "/sys/class/power_supply/bms"}) {
            Double full = readNumber(base + "/charge_full");
            Double design = readNumber(base + "/charge_full_design");
            if (full != null && design != null && design > 0) {
                double p = full * 100.0 / design;
                if (inRange(p)) return new Result(p, base + "/charge_full / charge_full_design");
            }
        }
        return null;
    }

    private static boolean inRange(double p) {
        return p > 0 && p <= 100;
    }

    private static Double readNumber(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path), 64)) {
            String s = br.readLine();
            return s == null ? null : Double.parseDouble(s.trim());
        } catch (Throwable t) {
            return null;
        }
    }
}
