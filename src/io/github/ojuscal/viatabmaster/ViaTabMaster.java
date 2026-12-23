package io.github.ojuscal.viatabmaster;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Toast;

import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Via Tab Master v1 —— 标签长按菜单加入「锁定/解锁标签页」
 * 菜单组装点：d8.l0.r3(View, r4.a, int)
 * 关闭汇聚点：p8.z0(r4.g, boolean, int)，按 url 锁定
 * 日志写文件 /sdcard/vtm.log（避开 logcat 抓时机问题）
 */
public class ViaTabMaster implements IXposedHookLoadPackage {
    private static final String TAG = "[ViaTabMaster] ";
    private static final String LOG = "/data/local/tmp/vtm.log";
    private static final String[] PACKAGES = {"mark.via", "mark.via.gp"};

    private static final int LOCK_ID = 100001;
    private static final int NEW_FOLDER_ID = 100002;
    private static final String PREFS = "viatabmaster_prefs";
    private static final String KEY_LOCKED = "locked_urls";

    private static Context appCtx = null;
    private static final Set<String> lockedUrls = new HashSet<String>();
    private static final ThreadLocal<String> CURRENT_URL = new ThreadLocal<String>();
    private static final ThreadLocal<Boolean> DELETING_GROUP = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> DELETING_CLOSE = new ThreadLocal<Boolean>();
    // holder(w5.g) -> url 缓存，供关闭按钮hook判定用（图标渲染时填充）
    private static final java.util.Map<Object, String> HOLDER_URL =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, String>());
    // 最近的标签面板实例 d8.l0，拦截删除/锁定后用来强制刷新列表和图标
    private static volatile Object LAST_L0 = null;
    // Via 原始标签列表（未注入文件夹、未过滤成员），展开时从这里取回成员
    private static volatile java.util.List<Object> ORIGINAL_TABS = null;
    private static volatile Object LAST_P8 = null;   // p8 标签管理器实例，用于按 url 删除成员

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!isTarget(lp.packageName)) return;
        log("加载于 " + lp.packageName);
        try {
            hookTabMenu(lp.classLoader);
            hookMenuD(lp.classLoader);
            hookClose(lp.classLoader);
            try { hookFolderInject(lp.classLoader); log("文件夹注入 hook OK：d8.l0.q3"); }
            catch (Throwable t) { log("文件夹注入 hook 失败: " + t); }
            try { hookFolderDrop(lp.classLoader); log("文件夹拖放 hook OK：d8.l0$a.y/B"); }
            catch (Throwable t) { log("文件夹拖放 hook 失败: " + t); }
            try { hookClickFix(lp.classLoader); log("点击修正 hook OK：d8.l0.b3"); }
            catch (Throwable t) { log("点击修正 hook 失败: " + t); }
            // hook p8.S0()：任何调用都记录 p8 实例（点击修正/删组成员都靠它）
            try {
                Class<?> p8cls = XposedHelpers.findClass("mark.via.browser.p8", lp.classLoader);
                XposedHelpers.findAndHookMethod(p8cls, "S0", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                        if (LAST_P8 == null) LAST_P8 = p.thisObject;
                    }
                });
                log("p8.S0 hook OK");
            } catch (Throwable t) { log("p8.S0 hook 失败: " + t); }
            log("核心 hook 完成：d8.l0.r3 + q5.k.D + q4.g + q3");
            try {
                hookIcon(lp.classLoader);
                log("图标 hook 完成：d8.y.b");
            } catch (Throwable t) {
                log("图标 hook 失败（不影响锁定）: " + t);
            }
            try {
                hookDualFingerScroll(lp.classLoader);
                log("双指滚动 hook 完成：androidx.recyclerview.widget.j$b.a");
            } catch (Throwable t) {
                log("双指滚动 hook 失败: " + t);
            }
        } catch (Throwable t) {
            log("hook 失败: " + t);
        }
    }

    private static boolean isTarget(String p) {
        for (String s : PACKAGES) if (s.equals(p)) return true;
        return false;
    }

    private static void log(String s) {
        XposedBridge.log(TAG + s);
        try {
            java.io.File dir = new java.io.File(LOG).getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            PrintWriter pw = new PrintWriter(new FileWriter(LOG, true));
            pw.println(new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date()) + " " + s);
            pw.close();
        } catch (Throwable ignored) {}
    }

    /** hook d8.l0.r3(View, r4.a, int)：记录被长按标签的 url */
    private void hookTabMenu(ClassLoader cl) {
        XposedHelpers.findAndHookMethod("d8.l0", cl, "r3",
                View.class, XposedHelpers.findClass("r4.a", cl), int.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            LAST_L0 = p.thisObject;   // 记住当前标签面板实例，供刷新用
                            String url = (String) XposedHelpers.callMethod(p.args[1], "getUrl");
                            CURRENT_URL.set(url);
                            log("d8.l0.r3 长按标签 url=" + url);
                        } catch (Throwable t) {
                            CURRENT_URL.set(null);
                            log("d8.l0.r3 取url失败: " + t);
                        }
                    }
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                        CURRENT_URL.remove();
                    }
                });
    }

    /** hook q5.k.D(List, OnItemClickListener)：插入锁定项 */
    private void hookMenuD(ClassLoader cl) {
        final Class<?> itemCls = XposedHelpers.findClass("q5.k$l", cl);
        XposedHelpers.findAndHookMethod("q5.k", cl, "D", List.class,
                AdapterView.OnItemClickListener.class, new XC_MethodHook() {
                    @Override
                    @SuppressWarnings("unchecked")
                    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            final String url = CURRENT_URL.get();
                            if (url == null) return;   // 不是标签长按菜单
                            List list = (List) p.args[0];
                            final AdapterView.OnItemClickListener origin =
                                    (AdapterView.OnItemClickListener) p.args[1];
                            final int lockPosition = list.size();

                            loadLocked();
                            boolean locked = lockedUrls.contains(url);
                            String title = locked ? "\uD83D\uDD13 解锁标签页" : "\uD83D\uDD12 锁定标签页";
                            list.add(XposedHelpers.newInstance(itemCls, LOCK_ID, title));
                            final int folderPosition = list.size();
                            list.add(XposedHelpers.newInstance(itemCls, NEW_FOLDER_ID, "📁 新建文件夹"));

                            p.args[1] = new AdapterView.OnItemClickListener() {
                                @Override
                                public void onItemClick(AdapterView<?> parent, View v, int position, long id) {
                                    if (position == lockPosition) { toggleLock(url); return; }
                                    if (position == folderPosition) { createFolder(); return; }
                                    if (position > folderPosition) position -= 2;
                                    else if (position > lockPosition) position -= 1;
                                    if (origin != null) origin.onItemClick(parent, v, position, id);
                                }
                            };
                            log("菜单已插入锁定项: " + title + " (位置" + lockPosition + ") url=" + url);
                        } catch (Throwable t) {
                            log("hookMenuD 异常: " + t);
                        }
                    }
                });
    }

    /** 通用的"删除拦截"回调：第一个参数是 r4.g（有 getUrl）就检查锁定 */
    private XC_MethodHook deleteGuard = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
            try {
                if (Boolean.TRUE.equals(DELETING_GROUP.get())) return;   // 删组时放行
                for (Object a : p.args) {
                    if (a == null) continue;
                    String url = null;
                    try { url = (String) XposedHelpers.callMethod(a, "getUrl"); } catch (Throwable ignored) {}
                    if (url == null) continue;
                    loadLocked();
                    if (lockedUrls.contains(url)) {
                        StringBuilder sb = new StringBuilder("拦截删除 url=" + url + " 方法=" + p.method.getName() + " 栈:");
                        StackTraceElement[] st = new Throwable().getStackTrace();
                        for (int si = 0; si < st.length && si < 12; si++) {
                            sb.append(" ").append(st[si].getClassName()).append(".").append(st[si].getMethodName());
                        }
                        log(sb.toString());
                        p.setResult(null);
                        return;
                    }
                }
            } catch (Throwable t) {
                log("deleteGuard 异常: " + t);
            }
        }
    };

    /** hook 所有可能的删除入口：q4.g + p8 的 J/K/c0/u/x/z0 */
    private void hookClose(ClassLoader cl) {
        Class<?> r4g = XposedHelpers.findClass("r4.g", cl);
        Class<?> p8cls = XposedHelpers.findClass("mark.via.browser.p8", cl);
        Class<?> q4cls = XposedHelpers.findClass("mark.via.browser.q4", cl);
        // 非合成（实例）方法
        XposedHelpers.findAndHookMethod(q4cls, "g", r4g, int.class, boolean.class, deleteGuard);
        XposedHelpers.findAndHookMethod(p8cls, "z0", r4g, boolean.class, int.class, deleteGuard);
        // p8.D0(int)：关闭按钮/滑动删除真正走这里（栈已证实），按位置取标签 url 判定
        XposedHelpers.findAndHookMethod(p8cls, "D0", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    int pos = (Integer) p.args[0];
                    Object mgr = p.thisObject;
                    LAST_P8 = mgr;   // 记录 p8 实例，供删组时删除成员标签
                    if (Boolean.TRUE.equals(DELETING_GROUP.get()) || Boolean.TRUE.equals(DELETING_CLOSE.get())) return;   // 删组/自删时放行
                    java.util.List tabs = (java.util.List) XposedHelpers.callMethod(mgr, "S0");
                    if (tabs == null || pos < 0 || pos >= tabs.size()) return;
                    String url = (String) XposedHelpers.callMethod(tabs.get(pos), "getUrl");
                    if (url == null) return;
                    loadLocked();
                    if (lockedUrls.contains(url)) {
                        log("拦截D0删除锁定标签 pos=" + pos + " url=" + url);
                        p.setResult(null);   // 阻止删除
                        refreshLater();
                    }
                } catch (Throwable t) { log("D0 hook异常: " + t); }
            }
            @Override
            protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                // 删除成功后，清理缓存并即时重建列表（消除"无标题"残留）
                try {
                    if (Boolean.TRUE.equals(p.getResult())) return;  // 被我们拦掉的返回 null
                    refreshFoldersNow();
                } catch (Throwable ignored) {}
            }
        });
        log("删除hook OK: q4.g + p8.z0 + p8.D0");
        // 合成方法（签名第一参数是 p8 自身），用反射遍历按参数类型 hook
        hookByParams(p8cls, r4g, deleteGuard);
        // q4 里所有带 r4.a / r4.g 参数的方法（滑动删除可能走 Y(I,V)/f(r4.a,int)/a7 等）
        hookByParams(q4cls, r4g, deleteGuard);
        hookByParams(q4cls, XposedHelpers.findClass("r4.a", cl), deleteGuard);
        // 关闭按钮：d8.y$a.a(View) —— 用 holder→url 缓存判定
        try {
            final Class<?> closeCls = XposedHelpers.findClass("d8.y$a", cl);
            XposedHelpers.findAndHookMethod(closeCls, "a", View.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        // d8.y$a 真实字段名是 'c'（jadx 别名 f4006c 不存在）
                        Object holder = XposedHelpers.getObjectField(p.thisObject, "c");
                        String url = HOLDER_URL.get(holder);
                        log("关闭按钮点击 url=" + url);
                        if (url != null) {
                            // 删除标签组：从 SharedPreferences 移除组名+成员，拦截原删除
                            if (url.startsWith(FolderProxy.URL_PREFIX)) {
                                String gname = FolderProxy.folderNameFromUrl(url);
                                deleteFolder(gname);
                                p.setResult(null);
                                return;
                            }
                            loadLocked();
                            if (lockedUrls.contains(url)) {
                                log("拦截关闭按钮删除锁定标签 url=" + url);
                                p.setResult(null);
                                refreshLater();
                                return;
                            }
                            // 普通标签：自己按真实位置删除，避免显示位置错位关错页面
                            try {
                                Object p8 = LAST_P8;
                                if (p8 == null && LAST_L0 != null) {
                                    Object q4i = XposedHelpers.getObjectField(LAST_L0, "y0");
                                    Object q4 = XposedHelpers.getObjectField(q4i, "a");
                                    p8 = XposedHelpers.getObjectField(q4, "o0");
                                    if (p8 != null) LAST_P8 = p8;
                                }
                                java.util.List tabs = p8 == null ? null : (java.util.List) XposedHelpers.callMethod(p8, "S0");
                                if (tabs != null) {
                                    for (int i = tabs.size() - 1; i >= 0; i--) {
                                        String u = (String) XposedHelpers.callMethod(tabs.get(i), "getUrl");
                                        if (url.equals(u)) {
                                            DELETING_CLOSE.set(Boolean.TRUE);
                                            XposedHelpers.callMethod(p8, "D0", i);
                                            DELETING_CLOSE.remove();
                                            log("关闭按钮按真实位置删除 pos=" + i + " url=" + url);
                                            break;
                                        }
                                    }
                                }
                            } catch (Throwable t) { log("关闭按钮真实删除失败: " + t); }
                            p.setResult(null);   // 拦截 Via 原本错位的删除
                        }
                    } catch (Throwable t) { log("关闭按钮hook异常: " + t); }
                }
            });
            log("关闭按钮hook OK: d8.y$a.a");
        } catch (Throwable e) { log("关闭按钮hook 失败: " + e); }

        // 滑动删除：d8.y.l(icon touch DOWN) -> d8.e0.a(holder) -> l0.Z2(l0, holder) 启动拖动。
        // 锁定标签在 Z2 直接拦掉，不允许进入滑动删除流程。
        try {
            final Class<?> l0cls = XposedHelpers.findClass("d8.l0", cl);
            final Class<?> d0cls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl);
            XposedHelpers.findAndHookMethod(l0cls, "Z2", l0cls, d0cls, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        Object holder = p.args[1];
                        String url = HOLDER_URL.get(holder);
                        if (url != null) {
                            loadLocked();
                            if (lockedUrls.contains(url)) {
                                log("锁定标签进入拖动流程 url=" + url + "（不拦截，由D0最终拦删除，保留拖动排序）");
                                // 不拦 Z2：否则锁定标签无法拖动排序；删除由 p8.D0 统一拦截
                            }
                        }
                    } catch (Throwable t) { log("滑动hook异常: " + t); }
                }
            });
            log("滑动hook OK: d8.l0.Z2");
        } catch (Throwable e) { log("滑动hook 失败: " + e); }
    }

    /** hook d8.y.b(w5.g holder, r4.a tab)：锁定标签把图标换成🔒 */
    private void hookIcon(ClassLoader cl) {
        // dex 真实签名：b(RecyclerView$d0, Object)（泛型擦除）
        XposedHelpers.findAndHookMethod("d8.y", cl, "b",
                XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl),
                Object.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            String url = (String) XposedHelpers.callMethod(p.args[1], "getUrl");
                            if (url == null) return;
                            Object holder = p.args[0];
                            HOLDER_URL.put(holder, url);   // 缓存供关闭按钮判定
                            View item = itemViewOf(holder);
                            if (item == null) return;
                            java.lang.reflect.Method gim = item.getClass().getMethod("getIconView");
                            java.lang.reflect.Method gtm = item.getClass().getMethod("getTextView");
                            Object icon = gim.invoke(item);
                            Object titleView = gtm.invoke(item);

                            // ===== 文件夹标签：画数字图标 + 标题点击折叠 =====
                            if (FolderProxy.isFolder(p.args[1])) {
                                String fname = FolderProxy.folderName(p.args[1]);
                                int count = folderMemberCount(fname);
                                final boolean collapsed = isFolderCollapsed(fname);
                                if (icon instanceof android.widget.ImageView) {
                                    ((android.widget.ImageView) icon).setImageBitmap(folderBitmap());
                                    ((android.widget.ImageView) icon).setOnClickListener(null); // 图标只拖动，不响应点击
                                }
                                if (titleView instanceof android.widget.TextView) {
                                    final String ff = fname;
                                    ((android.widget.TextView) titleView).setText(
                                            (collapsed ? "▸ " : "▾ ") + fname + " (" + count + ")");
                                    ((android.widget.TextView) titleView).setTextColor(0xFF888888);   // 非焦点灰色
                                    ((android.widget.TextView) titleView).setOnClickListener(new View.OnClickListener() {
                                        @Override public void onClick(View v) { toggleFolderCollapse(ff); }
                                    });
                                }
                                // 文件夹行加统一的淡黄色背景凸显属性（设整行 item，撑满宽度）
                                // 延迟重设，避免被 Via 的点击 selector 覆盖
                                if (item != null) {
                                    final View fit = item;
                                    fit.setBackgroundColor(0x22F5D76E);
                                    fit.post(new Runnable() {
                                        @Override public void run() { fit.setBackgroundColor(0x22F5D76E); }
                                    });
                                }
                                log("文件夹渲染: " + fname + " 成员=" + count + " 折叠=" + collapsed);
                                return;
                            }

                            // 普通标签：清除可能残留的文件夹行背景
                            if (item != null) item.setBackground(null);
                            loadLocked();
                            String tabId = "?";
                            try { tabId = String.valueOf(XposedHelpers.callMethod(p.args[1], "getId")); } catch (Throwable ignored) {}
                            log("图标渲染 id=" + tabId + " url=" + url + " 锁定=" + lockedUrls.contains(url));
                            if (!lockedUrls.contains(url)) return;
                            if (icon instanceof android.widget.ImageView) {
                                ((android.widget.ImageView) icon).setImageBitmap(lockBitmap());
                                log("锁定标签图标已设为🔒 url=" + url);
                            }
                        } catch (Throwable t) {
                            log("hookIcon 异常: " + t);
                        }
                    }
                });
    }

    // ================= 分组文件夹辅助 =================

    private static int folderMemberCount(String name) {
        SharedPreferences sp = prefs();
        if (sp == null) return 0;
        String s = sp.getString("folder_members_" + name, "");
        return s == null || s.isEmpty() ? 0 : s.split("\\|").length;
    }

    private static boolean isFolderCollapsed(String name) {
        SharedPreferences sp = prefs();
        return sp != null && sp.getBoolean("folder_collapsed_" + name, false);
    }

    private static void toggleFolderCollapse(String name) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        boolean now = !sp.getBoolean("folder_collapsed_" + name, false);
        sp.edit().putBoolean("folder_collapsed_" + name, now).commit();   // 同步写，确保紧接着的刷新读到最新值
        log("文件夹 " + name + (now ? " 已折叠" : " 已展开"));
        refreshFoldersNow();   // 立即重建列表，折叠/展开立刻生效（滚动位置交给 Via 原生策略）
    }

    /** 文件夹图标 = 📂（数量已在标题括号里显示） */
    private static android.graphics.Bitmap folderBitmap() {
        int size = 64;
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(44);
        p.setTextAlign(android.graphics.Paint.Align.CENTER);
        c.drawText("📂", size / 2, size / 2 + 16, p);
        return bmp;
    }

    private static android.graphics.Bitmap lockBitmap() {
        if (LOCK_BITMAP != null) return LOCK_BITMAP;
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setTextSize(52);
        paint.setColor(0xFFFFCC00);
        paint.setTextAlign(android.graphics.Paint.Align.CENTER);
        c.drawText("\uD83D\uDD12", 32, 46, paint);
        LOCK_BITMAP = bmp;
        return bmp;
    }
    private static android.graphics.Bitmap LOCK_BITMAP = null;

    private static View itemViewOf(Object holder) {
        // androidx RecyclerView.ViewHolder 的 itemView 在这版 dex 里真实字段名是 'a'
        try { return (View) XposedHelpers.getObjectField(holder, "a"); }
        catch (Throwable ignored) {}
        try { return (View) XposedHelpers.getObjectField(holder, "itemView"); }
        catch (Throwable ignored) {}
        try { return (View) XposedHelpers.callMethod(holder, "getItemView"); }
        catch (Throwable t) { return null; }
    }

    /** 对 p8 里所有"参数是 r4.g"的合成方法挂 deleteGuard（滑动删除很可能走这些） */
    private void hookByParams(Class<?> p8cls, Class<?> r4g, XC_MethodHook guard) {
        int n = 0;
        java.lang.reflect.Method[] ms = p8cls.getDeclaredMethods();
        for (java.lang.reflect.Method m : ms) {
            Class<?>[] pts = m.getParameterTypes();
            boolean hit = false;
            for (Class<?> pt : pts) if (pt == r4g) { hit = true; break; }
            if (!hit) continue;
            Object[] sig = new Object[pts.length + 1];
            System.arraycopy(pts, 0, sig, 0, pts.length);
            sig[pts.length] = guard;
            try {
                XposedHelpers.findAndHookMethod(p8cls, m.getName(), sig);
                n++;
            } catch (Throwable ignored) {}
        }
        log("删除hook(合成) OK: " + n + " 个方法");
    }

    // 双指滚动：记录第二根手指上一次的 Y
    private static float SECOND_FINGER_LAST_Y = -1f;
    private static int SECOND_FINGER_ID = -1;

    /**
     * 文件夹注入：hook d8.l0.q3(List, int)，往显示列表尾部插一个假文件夹标签。
     * 用新 ArrayList 复制，避免污染 Via 的业务列表(p8)。
     */
    private void hookFolderInject(ClassLoader cl) {
        XposedHelpers.findAndHookMethod("d8.l0", cl, "q3", java.util.List.class, int.class, new XC_MethodHook() {
            @Override
            @SuppressWarnings("unchecked")
            protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                try {
                    LAST_L0 = p.thisObject;   // q3 每次打开面板都会调用，记录当前面板实例
                    java.util.List orig = (java.util.List) p.args[0];
                    // 保存原始列表（去掉旧的假文件夹），供展开时取回被折叠隐藏的成员
                    ORIGINAL_TABS = new java.util.ArrayList<Object>();
                    for (Object o : orig) if (!FolderProxy.isFolder(o)) ORIGINAL_TABS.add(o);
                    java.util.List copy = new java.util.ArrayList(orig);
                    android.content.SharedPreferences sp = prefs();
                    if (sp == null) return;
                    String names = sp.getString("folder_names", "");
                    if (names == null || names.isEmpty()) { p.args[0] = copy; return; }
                    String[] arr = names.split("\\|");

                    // 折叠组成员从显示里移除；展开组成员记下（稍后移到文件夹后）
                    java.util.Set<String> foldedMembers = new java.util.HashSet<String>();
                    java.util.Map<String, java.util.List<String>> expandedMembers =
                            new java.util.LinkedHashMap<String, java.util.List<String>>();
                    for (String fname : arr) {
                        if (fname.isEmpty()) continue;
                        String ms = sp.getString("folder_members_" + fname, "");
                        if (ms == null || ms.isEmpty()) continue;
                        java.util.List<String> members = java.util.Arrays.asList(ms.split("\\|"));
                        if (isFolderCollapsed(fname)) foldedMembers.addAll(members);
                        else expandedMembers.put(fname, members);
                    }
                    for (int i = copy.size() - 1; i >= 0; i--) {
                        try {
                            String u = (String) XposedHelpers.callMethod(copy.get(i), "getUrl");
                            if (u != null && foldedMembers.contains(u)) copy.remove(i);
                        } catch (Throwable ignored) {}
                    }

                    // 插文件夹标签；按持久化的显示位置插入（默认末尾）；展开组把成员移到文件夹后面
                    for (int i = 0; i < arr.length; i++) {
                        if (arr[i].isEmpty()) continue;
                        Object folder = FolderProxy.create(cl, arr[i], 100000 + i);
                        if (folder == null) continue;
                        int pos = sp.getInt("folder_pos_" + arr[i], -1);
                        if (pos < 0 || pos > copy.size()) pos = copy.size();
                        copy.add(pos, folder);
                        java.util.List<String> members = expandedMembers.get(arr[i]);
                        if (members != null) {
                            int after = pos;   // 从文件夹后面开始放成员
                            for (String mu : members) {
                                int from = -1;
                                for (int j = 0; j < copy.size(); j++) {
                                    try {
                                        String u = (String) XposedHelpers.callMethod(copy.get(j), "getUrl");
                                        if (mu.equals(u)) { from = j; break; }
                                    } catch (Throwable ignored) {}
                                }
                                if (from >= 0) {
                                    Object m = copy.remove(from);
                                    if (from < after) after--;
                                    if (after > copy.size()) after = copy.size();
                                    copy.add(after, m);
                                    after++;
                                }
                            }
                        }
                    }
                    p.args[0] = copy;
                    // 修正 i10：原本指向旧列表位置，插入/过滤后错位；夹到新列表范围内
                    if (p.args[1] instanceof Integer) {
                        int sel = (Integer) p.args[1];
                        if (sel >= copy.size()) sel = Math.max(0, copy.size() - 1);
                        p.args[1] = sel;
                    }
                    log("已注入 " + arr.length + " 个文件夹；折叠隐藏=" + foldedMembers.size() + " 展开组=" + expandedMembers.size());
                } catch (Throwable t) {
                    log("folder inject 异常: " + t);
                }
            }
        });
    }

    /**
     * 点击位置修正：d8.l0.b3(l0, view, pos, r4.a tab) 的 pos 是显示列表位置，
     * 因我们插入/重排了显示列表，它和 Via 真实列表位置不符，导致点A开B。
     * 用参数里的真实 tab 对象，去 p8.S0() 找它的真实位置，替换 pos。
     */
    private void hookClickFix(ClassLoader cl) {
        XposedHelpers.findAndHookMethod("d8.l0", cl, "b3",
                XposedHelpers.findClass("d8.l0", cl), View.class, int.class,
                XposedHelpers.findClass("r4.a", cl), new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            Object tab = p.args[3];   // 被点击的真实标签对象
                            String url = tab == null ? "null" : String.valueOf(XposedHelpers.callMethod(tab, "getUrl"));
                            log("b3点击 pos=" + p.args[2] + " url=" + url + " isFolder=" + FolderProxy.isFolder(tab));
                            if (tab == null || FolderProxy.isFolder(tab)) return;
                            // 从显示列表 l0 反查 p8：l0.y0(q4$i) -> q4$i.a(q4) -> q4.o0(p8)
                            Object l0 = p.args[0];
                            Object p8 = null;
                            try {
                                Object cb = XposedHelpers.getObjectField(l0, "y0");
                                Object q4 = XposedHelpers.getObjectField(cb, "a");
                                p8 = XposedHelpers.getObjectField(q4, "o0");
                                if (p8 != null) LAST_P8 = p8;
                            } catch (Throwable ignored) {}
                            if (p8 == null) p8 = LAST_P8;
                            if (p8 == null) { log("点击修正: p8=null，跳过"); return; }
                            java.util.List tabs = (java.util.List) XposedHelpers.callMethod(p8, "S0");
                            log("点击修正: S0=" + (tabs == null ? "null" : tabs.size()) + " 显示pos=" + p.args[2]);
                            if (tabs == null) return;
                            boolean found = false;
                            for (int i = 0; i < tabs.size(); i++) {
                                if (tabs.get(i) == tab) {
                                    found = true;
                                    if (i != (Integer) p.args[2]) {
                                        p.args[2] = i;
                                        log("点击位置修正: -> " + i);
                                    }
                                    break;
                                }
                            }
                            if (!found) log("点击tab未在S0找到，尝试按url匹配");
                            if (!found) {
                                for (int i = 0; i < tabs.size(); i++) {
                                    String u = String.valueOf(XposedHelpers.callMethod(tabs.get(i), "getUrl"));
                                    if (u.equals(url)) { p.args[2] = i; log("点击按url修正 -> " + i); break; }
                                }
                            }
                        } catch (Throwable t) { log("点击修正异常: " + t); }
                    }
                });
    }

    /** 拖放判定：目标 holder 是文件夹时，拦截交换并加入组 */
    private static String LAST_JOIN_KEY = null;   // 防止同一次拖动重复加入

    private void hookFolderDrop(ClassLoader cl) {
        final Class<?> d0cls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl);
        final Class<?> acl = XposedHelpers.findClass("d8.l0$a", cl);
        // y(): 返回 false 阻止交换；若为文件夹则记下"谁要加入哪个组"
        XposedHelpers.findAndHookMethod(acl, "y",
                XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView", cl), d0cls, d0cls,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            Object from = p.args[1], to = p.args[2];
                            String srcUrl = HOLDER_URL.get(from);
                            String dstUrl = HOLDER_URL.get(to);
                            if (srcUrl == null || dstUrl == null) return;
                            boolean srcFolder = srcUrl.startsWith(FolderProxy.URL_PREFIX);
                            boolean dstFolder = dstUrl.startsWith(FolderProxy.URL_PREFIX);
                            if (!srcFolder && dstFolder) {
                                String target = FolderProxy.URL_PREFIX.length() <= dstUrl.length()
                                        ? dstUrl.substring(FolderProxy.URL_PREFIX.length()).split("#")[0] : "文件夹";
                                // 直接在这里加入（y 返回 false 后 B 不会触发，不能等 B）
                                String key = target + "||" + srcUrl;
                                if (!key.equals(LAST_JOIN_KEY)) {
                                    LAST_JOIN_KEY = key;
                                    addToFolder(target, srcUrl);
                                }
                                p.setResult(false);   // 阻止原有位置交换
                            }
                        } catch (Throwable t) { log("folder y hook异常: " + t); }
                    }
                });
        // B(holder, pos)：拖放结束。若拖的是文件夹，记录新位置，避免展开时瞬移到底部
        try {
            XposedHelpers.findAndHookMethod(acl, "B", d0cls, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        String url = HOLDER_URL.get(p.args[0]);
                        log("B hook: pos=" + p.args[1] + " url=" + url);
                        if (url == null || !url.startsWith(FolderProxy.URL_PREFIX)) return;
                        String gname = FolderProxy.folderNameFromUrl(url);
                        int newPos = (Integer) p.args[1];
                        SharedPreferences sp = prefs();
                        if (sp == null) return;
                        sp.edit().putInt("folder_pos_" + gname, newPos).apply();
                        log("标签组位置已保存: " + gname + " -> " + newPos);
                    } catch (Throwable t) { log("B hook异常: " + t); }
                }
            });
        } catch (Throwable ignored) {}
        // 备用：q4$i.b(int from,int to) 是拖动结束后的真实数据移动，记录文件夹新位置
        try {
            final Class<?> q4icls = XposedHelpers.findClass("mark.via.browser.q4$i", cl);
            XposedHelpers.findAndHookMethod(q4icls, "b", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        int from = (Integer) p.args[0], to = (Integer) p.args[1];
                        Object l0 = LAST_L0;
                        if (l0 == null) return;
                        java.util.List<?> list = (java.util.List<?>) XposedHelpers.getObjectField(l0, "z0");
                        if (list == null) return;
                        // 找被移动的文件夹（from 或 to 位置）
                        for (int pos : new int[]{from, to}) {
                            if (pos < 0 || pos >= list.size()) continue;
                            Object o = list.get(pos);
                            String u = (String) XposedHelpers.callMethod(o, "getUrl");
                            if (u != null && u.startsWith(FolderProxy.URL_PREFIX)) {
                                String gname = FolderProxy.folderNameFromUrl(u);
                                prefs().edit().putInt("folder_pos_" + gname, to).apply();
                                log("标签组位置已保存(备用): " + gname + " from=" + from + " to=" + to);
                                break;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            log("位置备用hook OK: q4$i.b");
        } catch (Throwable ignored) {}
    }

    /** 删除标签组：移除组名与成员配置（成员标签本身仍留在 Via 列表里，作为普通标签） */
    private static void deleteFolder(String name) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        android.content.SharedPreferences.Editor ed = sp.edit();
        String names = sp.getString("folder_names", "");
        java.util.List<String> list = new java.util.ArrayList<String>();
        if (names != null) {
            for (String n : names.split("\\|")) if (!n.isEmpty() && !n.equals(name)) list.add(n);
        }
        StringBuilder sb = new StringBuilder();
        for (String n : list) { if (sb.length() > 0) sb.append("|"); sb.append(n); }
        ed.putString("folder_names", sb.toString());
        // 成员的分组关系也要清掉（标签回归普通标签）
        String mem = sp.getString("folder_members_" + name, "");
        if (mem != null && !mem.isEmpty()) {
            for (String other : names == null ? new String[0] : names.split("\\|")) {
                if (other.isEmpty() || other.equals(name)) continue;
                String om = sp.getString("folder_members_" + other, "");
                if (om != null && om.contains(mem)) {
                    java.util.List<String> ol = new java.util.ArrayList<String>(java.util.Arrays.asList(om.split("\\|")));
                    for (String mu : mem.split("\\|")) ol.remove(mu);
                    StringBuilder ob = new StringBuilder();
                    for (String s3 : ol) { if (ob.length() > 0) ob.append("|"); ob.append(s3); }
                    ed.putString("folder_members_" + other, ob.toString());
                }
            }
        }
        ed.remove("folder_members_" + name);
        ed.remove("folder_collapsed_" + name);
        ed.apply();
        // 连同组内标签一起删除（异步延迟，避免和刷新竞争）
        final Object p8 = LAST_P8;
        final String members = mem;
        final String gname = name;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                if (members != null && !members.isEmpty() && p8 != null) {
                    // 按位置删除（Via 真实方法 D0），从后往前避免索引错位
                    DELETING_GROUP.set(Boolean.TRUE);
                    try {
                        java.util.List<String> mus = new java.util.ArrayList<String>(java.util.Arrays.asList(members.split("\\|")));
                        java.util.List<Integer> positions = new java.util.ArrayList<Integer>();
                        java.util.List tabs = (java.util.List) XposedHelpers.callMethod(p8, "S0");
                        for (String mu : mus) {
                            for (int i = 0; tabs != null && i < tabs.size(); i++) {
                                try {
                                    String u = (String) XposedHelpers.callMethod(tabs.get(i), "getUrl");
                                    if (mu.equals(u) && !positions.contains(i)) { positions.add(i); break; }
                                } catch (Throwable ignored) {}
                            }
                        }
                        java.util.Collections.sort(positions, java.util.Collections.reverseOrder());
                        for (Integer pos : positions) {
                            try {
                                XposedHelpers.callMethod(p8, "D0", pos);
                                log("已按位置删除组内标签 pos=" + pos);
                            } catch (Throwable t) { log("D0删除失败 pos=" + pos + ": " + t); }
                        }
                    } finally {
                        DELETING_GROUP.remove();
                    }
                }
                log("标签组已删除: " + gname);
                refreshFoldersNow();
            }
        }, 200L);
        try { Toast.makeText(safeCtx(), "已删除标签组 " + name, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
    }

    private static void addToFolder(String folder, String url) {
        SharedPreferences sp = prefs();
        if (sp == null) return;
        String key = "folder_members_" + folder;
        String cur = sp.getString(key, "");
        if (cur == null) cur = "";
        if (cur.contains(url)) return;   // 已在组内
        // 折中方案：同名 url 无法区分标签身份，一个 url 只允许属于一个组；已属于别组则拒绝
        String names = sp.getString("folder_names", "");
        if (names != null) {
            for (String other : names.split("\\|")) {
                if (other.isEmpty() || other.equals(folder)) continue;
                String om = sp.getString("folder_members_" + other, "");
                if (om != null && om.contains(url)) {
                    log("拒绝加入：url 已在其它组 " + other + " url=" + url);
                    try { Toast.makeText(safeCtx(), "该网址已在「" + other + "」中", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
                    return;
                }
            }
        }
        sp.edit().putString(key, cur.isEmpty() ? url : cur + "|" + url).apply();
        log("标签已加入文件夹 " + folder + ": " + url);
        try { Toast.makeText(safeCtx(), "📁 已加入 " + folder, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        refreshFoldersNow();   // 加入后即时更新位置
    }

    /**
     * 双指协同滚动：拖着一个标签排序时，另一根手指滑动列表。
     * ItemTouchHelper(j) 的 onTouchEvent(j$b.a) 只跟踪拖动手指(j.l)，第二指事件被吞。
     * 这里在拖动中取第二指的 MOVE 位移，直接 recyclerView.scrollBy，实现"一指拖、一指滚"。
     */
    private void hookDualFingerScroll(ClassLoader cl) {
        final Class<?> jbCls = XposedHelpers.findClass("androidx.recyclerview.widget.j$b", cl);
        XposedHelpers.findAndHookMethod(jbCls, "a",
                XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView", cl),
                android.view.MotionEvent.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            Object itemTouchHelper = XposedHelpers.getObjectField(p.thisObject, "a");
                            int dragPointer = XposedHelpers.getIntField(itemTouchHelper, "l");
                            android.view.MotionEvent ev = (android.view.MotionEvent) p.args[1];
                            int action = ev.getActionMasked();

                            if (dragPointer == -1) {   // 没在拖动，重置
                                SECOND_FINGER_LAST_Y = -1f;
                                SECOND_FINGER_ID = -1;
                                return;
                            }

                            // 找第二根手指（不是拖动手指）的 index
                            int secondIdx = -1;
                            int count = ev.getPointerCount();
                            for (int i = 0; i < count; i++) {
                                if (ev.getPointerId(i) != dragPointer) { secondIdx = i; break; }
                            }
                            if (secondIdx < 0) { SECOND_FINGER_LAST_Y = -1f; return; }

                            int pid = ev.getPointerId(secondIdx);
                            float y = ev.getY(secondIdx);
                            if (action == android.view.MotionEvent.ACTION_POINTER_DOWN || SECOND_FINGER_ID != pid) {
                                SECOND_FINGER_ID = pid;
                                SECOND_FINGER_LAST_Y = y;   // 第二指刚按下，记起点
                                return;
                            }
                            if (SECOND_FINGER_ID == pid && SECOND_FINGER_LAST_Y >= 0f && action == android.view.MotionEvent.ACTION_MOVE) {
                                float delta = SECOND_FINGER_LAST_Y - y;   // 手指向上滑 → 内容向下滚
                                SECOND_FINGER_LAST_Y = y;
                                if (Math.abs(delta) > 0.1f) {
                                    Object recyclerView = p.args[0];
                                    XposedHelpers.callMethod(recyclerView, "scrollBy", 0, (int) delta);
                                }
                            }
                        } catch (Throwable t) {
                            // 静默：这是增强功能，出错不影响锁定
                        }
                    }
                });
    }

    /**
     * 文件夹专用即时刷新：直接改 adapter 的数据源(t5.f.d)，按最新折叠状态重建后 notify。
     * 不依赖 q3，避免替换入参导致的刷新时序错乱。
     */
    private static void refreshFoldersNow() {
        XposedBridge.log(TAG + "refreshFoldersNow 开始 l0=" + (LAST_L0 != null));
        try {
            Object l0 = LAST_L0;
            if (l0 == null) return;
            Object adapter = XposedHelpers.getObjectField(l0, "u0");
            XposedBridge.log(TAG + "adapter=" + (adapter == null ? "null" : adapter.getClass().getName()));
            java.util.List cur = (java.util.List) XposedHelpers.getObjectField(adapter, "d");
            XposedBridge.log(TAG + "cur list=" + (cur == null ? "null" : cur.size()));
            if (cur == null) return;
            SharedPreferences sp = prefs();
            // 1) 真实标签列表：优先用 p8.S0()（删除已生效），退回缓存
            java.util.List<Object> base = null;
            try {
                if (LAST_P8 != null) {
                    java.util.List t = (java.util.List) XposedHelpers.callMethod(LAST_P8, "S0");
                    if (t != null) base = new java.util.ArrayList<Object>(t);
                }
            } catch (Throwable ignored) {}
            if (base == null) base = ORIGINAL_TABS != null ? ORIGINAL_TABS : cur;
            java.util.List clean = new java.util.ArrayList<Object>();
            for (Object o : base) if (!FolderProxy.isFolder(o)) clean.add(o);
            // 2) 计算折叠/展开成员
            java.util.Set<String> folded = new java.util.HashSet<String>();
            java.util.Map<String, java.util.List<String>> expanded = new java.util.LinkedHashMap<String, java.util.List<String>>();
            String names = sp == null ? "" : sp.getString("folder_names", "");
            if (names == null) names = "";
            for (String fname : names.split("\\|")) {
                if (fname.isEmpty()) continue;
                String ms = sp.getString("folder_members_" + fname, "");
                if (ms == null || ms.isEmpty()) continue;
                java.util.List<String> mem = java.util.Arrays.asList(ms.split("\\|"));
                if (isFolderCollapsed(fname)) folded.addAll(mem); else expanded.put(fname, mem);
            }
            // 3) 建新列表：折叠成员不显示，展开成员跟在文件夹后
            java.util.List<Object> show = new java.util.ArrayList<Object>(clean);
            for (int i = show.size() - 1; i >= 0; i--) {
                try {
                    String u = (String) XposedHelpers.callMethod(show.get(i), "getUrl");
                    if (u != null && folded.contains(u)) show.remove(i);
                } catch (Throwable ignored) {}
            }
            ClassLoader cl = adapter.getClass().getClassLoader();
            int idx = 0;
            for (String fname : names.split("\\|")) {
                if (fname.isEmpty()) continue;
                Object folder = FolderProxy.create(cl, fname, 100000 + idx++);
                if (folder == null) continue;
                int pos = sp.getInt("folder_pos_" + fname, -1);
                if (pos < 0 || pos > show.size()) pos = show.size();
                show.add(pos, folder);
                java.util.List<String> mem = expanded.get(fname);
                if (mem != null) {
                    int after = pos;
                    for (String mu : mem) {
                        int from = -1;
                        for (int j = 0; j < show.size(); j++) {
                            try {
                                String u = (String) XposedHelpers.callMethod(show.get(j), "getUrl");
                                if (mu.equals(u)) { from = j; break; }
                            } catch (Throwable ignored) {}
                        }
                        if (from >= 0) {
                            Object m = show.remove(from);
                            if (from < after) after--;
                            if (after > show.size()) after = show.size();
                            show.add(after, m);
                            after++;
                        }
                    }
                }
            }
            // 4) 替换 adapter 数据源并通知
            XposedHelpers.setObjectField(adapter, "d", show);
            XposedHelpers.setObjectField(l0, "z0", show);
            XposedHelpers.callMethod(adapter, "l");
            // 重算面板高度，避免折叠后黑底空一大片（n3 内部按 l3() 重新 setLayoutParams）
            try { XposedHelpers.callMethod(l0, "n3", false); } catch (Throwable ignored) {}
            XposedBridge.log(TAG + "文件夹列表即时刷新完成 条目=" + show.size());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "refreshFoldersNow 异常: " + t);
        }
    }

    /** 延迟一点再刷新，避免和 Via 的删除动画/触摸事件冲突 */
    private static void refreshLater() {
        try {
            Object l0 = LAST_L0;
            if (l0 != null) {
                Object adapter = XposedHelpers.getObjectField(l0, "u0");
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() {
                        try { adapter.getClass().getMethod("l").invoke(adapter); XposedBridge.log(TAG + "已刷新标签列表"); }
                        catch (Throwable t) { XposedBridge.log(TAG + "刷新失败: " + t); }
                    }
                }, 150L);
            }
        } catch (Throwable t) { XposedBridge.log(TAG + "refreshLater 异常: " + t); }
    }

    /** 强制刷新标签列表（让拦截/锁定后的图标与顺序立即恢复） */
    private static void refreshTabs() {
        try {
            Object l0 = LAST_L0;
            if (l0 == null) return;
            // d8.l0.f3969u0 是 t5.f adapter，调 l() 触发 notifyDataSetChanged
            // d8.l0 的 adapter 真实字段名是 u0（类型 t5.f），f3969u0 是 jadx 别名
            Object adapter = XposedHelpers.getObjectField(l0, "u0");
            XposedHelpers.callMethod(adapter, "l");   // t5.f.l() = notifyDataSetChanged
            XposedBridge.log(TAG + "已刷新标签列表");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "刷新失败: " + t);
        }
    }

    /** 新建文件夹：把名字存进 SharedPreferences，下次 q3 重建列表时会注入假标签 */
    private static void createFolder() {
        try {
            SharedPreferences sp = prefs();
            if (sp == null) return;
            String names = sp.getString("folder_names", "");
            String[] arr = names.isEmpty() ? new String[0] : names.split("\\|");
            String name = "标签组" + (arr.length + 1);
            sp.edit().putString("folder_names", names.isEmpty() ? name : names + "|" + name).apply();
            log("已新建文件夹: " + name);
            try { Toast.makeText(safeCtx(), "📁 已创建 " + name, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
            // 立刻往当前显示列表加假标签（否则要等下次 q3）
            try {
                Object l0 = LAST_L0;
                if (l0 != null) {
                    java.util.List list = (java.util.List) XposedHelpers.getObjectField(l0, "z0"); // 真实字段名 z0
                    Context ctx = (Context) XposedHelpers.callMethod(l0, "G");
                    Object folder = FolderProxy.create(ctx.getClassLoader(), name, 100000 + arr.length);
                    if (list != null && folder != null) {
                        list.add(folder);
                        log("已往显示列表注入文件夹: " + name);
                    }
                }
            } catch (Throwable t) { log("注入新文件夹异常: " + t); }
            refreshLater();
        } catch (Throwable t) { log("createFolder 异常: " + t); }
    }

    private static void toggleLock(String url) {
        loadLocked();
        boolean now;
        if (lockedUrls.contains(url)) { lockedUrls.remove(url); now = false; }
        else { lockedUrls.add(url); now = true; }
        saveLocked();
        log("标签 " + (now ? "已锁定" : "已解锁") + " url=" + url);
        refreshLater();   // 立即刷新图标🔒
        try { Toast.makeText(safeCtx(), now ? "🔒 标签已锁定" : "🔓 标签已解锁", Toast.LENGTH_SHORT).show(); }
        catch (Throwable ignored) {}
    }

    private static void loadLocked() {
        SharedPreferences p = prefs();
        if (p == null) return;
        lockedUrls.clear();
        lockedUrls.addAll(p.getStringSet(KEY_LOCKED, new HashSet<String>()));
    }

    private static void saveLocked() {
        SharedPreferences p = prefs();
        if (p == null) return;
        p.edit().putStringSet(KEY_LOCKED, new HashSet<String>(lockedUrls)).apply();
    }

    private static SharedPreferences prefs() {
        Context c = safeCtx();
        return c == null ? null : c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Context safeCtx() {
        if (appCtx != null) return appCtx;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object cur = at.getMethod("currentActivityThread").invoke(null);
            appCtx = (Context) at.getMethod("getApplication").invoke(cur);
            return appCtx;
        } catch (Throwable t) { return null; }
    }
}
