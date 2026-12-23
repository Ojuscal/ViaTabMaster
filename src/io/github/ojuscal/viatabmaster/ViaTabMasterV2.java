package io.github.ojuscal.viatabmaster;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Via Tab Master V2 —— 真标签方案 + 锁定 + 标签组菜单
 *
 * 核心：文件夹 = 一个真实的 Via 标签（r4.a），用它的 int id 标识。
 * - folder_ids         : Set<Integer> 文件夹标签的 id（存成字符串 "|" 分隔）
 * - folder_members_<id>: Set<Integer> 组内成员标签 id
 * - folder_collapsed_<id>: boolean
 * - folder_name_<id>   : String 组名（重命名用）
 * - locked_ids         : Set<Integer> 锁定的标签 id（按 id 锁定，跨重启稳定）
 *
 * 因为文件夹是真实标签，Via 原生的拖动排序/位置持久化/删除全部天然生效。
 * int id 已验证跨 Via 重启稳定（同一时刻唯一）。
 */
public class ViaTabMasterV2 implements IXposedHookLoadPackage {
    private static final String TAG = "[VTM2] ";
    private static final String[] PACKAGES = {"mark.via", "mark.via.gp"};
    private static final String PREFS = "viatabmaster_v2";
    private static final String K_FOLDER_IDS = "folder_ids";
    private static final String K_LOCKED_IDS = "locked_ids";

    // 菜单项 id（q5.k$l 的 id 字段，避开 Via 原生 1~6）
    private static final int MENU_MAKE_FOLDER = 100003;
    private static final int MENU_RENAME_GROUP = 100004;
    private static final int MENU_LOCK_GROUP = 100005;
    private static final int MENU_UNLOCK_GROUP = 100006;
    private static final int MENU_DISSOLVE_GROUP = 100007;
    private static final int MENU_LOCK_TAB = 100008;
    private static final int MENU_UNLOCK_TAB = 100009;
    private static final int MENU_LEAVE_GROUP = 100010;

    private static Context appCtx = null;
    private static volatile Object LAST_L0 = null;
    private static volatile Object LAST_P8 = null;
    private static final ThreadLocal<String> CURRENT_URL = new ThreadLocal<String>();
    private static volatile String PENDING_FOLDER_URL = null;   // r3 设置，菜单点击异步读取
    private static volatile int PENDING_FOLDER_ID = -1;         // r3 解析，当前长按的标签 id
    // holder -> tab id（渲染时填充，删除/点击判定用）
    private static final java.util.Map<Object, Integer> HOLDER_ID =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<Object, Integer>());
    // 删组/自删时放行删除拦截
    private static final ThreadLocal<Boolean> DELETING_GROUP = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> DELETING_CLOSE = new ThreadLocal<Boolean>();
    // 创建组壳期间：抑制 Via 自动收起标签面板 + 防止重复创建
    // ★ 必须是普通静态变量，不能用 ThreadLocal！
    //   建壳在 UI 线程发起，但 q4.D7() 可能在其他线程被调用，
    //   ThreadLocal 在那个线程读到 null → 抑制失效 → 面板再也打不开。
    private static volatile boolean CREATING_SHELL = false;
    // ★ 重建组壳的全局锁：同时只允许一个重建流程在跑。
    //   否则两个重建的对象差集会把对方新建的标签认成自己的 → 成员被复制到两个组（实测）。
    private static volatile boolean RECREATING_SHELL = false;
    // ★ 重建窗口：从启动维护开始到所有重建完成，这段时间禁止打开标签列表。
    //   否则用户会看到"组还没重建好"的中间态，以为组丢了。
    // ★ 正在播展开动画的组 id：渲染层看到它时把成员行高度设成 0，
    //   避免"先闪完整高度再动画"（用户实测：成员一下就全弹出来了）。
    private static volatile int EXPANDING_GID = -1;
    // ★ membersOf 缓存：渲染路径会高频调用，每次遍历列表做 URL 匹配太重（实测 26792 次调用）。
    //   用"时间戳 + 失效标记"控制：同一帧内只算一次。
    private static final java.util.Map<Integer, java.util.Set<Integer>> MEMBERS_CACHE =
            new java.util.HashMap<Integer, java.util.Set<Integer>>();
    private static volatile long MEMBERS_CACHE_AT = 0L;
    // ★ visibleRowCount 缓存：l3() 是高频方法（每帧几十次），里面遍历+扫列表太重 → 卡顿
    private static volatile long VISIBLE_COUNT_AT = 0L;
    // getUrl() 结果短缓存（50ms），只缓存反射调用，不缓存动态字段
    private static final java.util.WeakHashMap<Object, String> GETURL_CACHE =
            new java.util.WeakHashMap<Object, String>();
    private static volatile long GETURL_CACHE_AT = 0L;
    // ★ 折叠动画窗口：只有"刚执行折叠操作"时才允许 r3 播收缩动画；
    //   打开列表/普通刷新触发的 r3 静默设高度（不播动画，避免每次打开都收缩一下）
    private static volatile long COLLAPSE_ANIM_UNTIL = 0L;
    // ★ 面板刚打开的时间戳：只在此时窗口内吞掉 r3（高度已由 l3 保证正确，
    //   放行 r3 会引发"变矮核对"）。窗口外必须放行 —— 关标签/折叠都靠 r3 收缩高度。
    private static volatile long PANEL_OPENED_AT = 0L;
    private static volatile boolean PANEL_REOPEN_POSTED = false;
    private static volatile boolean L3_SET_BY_BEFORE = false;
    private static volatile int VISIBLE_COUNT_VAL = -1;
    // ★ folderIds 缓存：渲染路径每行多次调用 folderIds，每次全表扫描 → O(N²) 卡顿
    private static volatile long FOLDER_IDS_AT = 0L;
    private static volatile java.util.Set<Integer> FOLDER_IDS_CACHE = null;
    private static final long MEMBERS_CACHE_TTL = 120L;   // ms

    /** 让 membersOf 缓存失效（成员变更后必须调用） */
    private static void invalidateMembersCache() {
        MEMBERS_CACHE_AT = 0L;
        VISIBLE_COUNT_AT = 0L;
        FOLDER_IDS_AT = 0L;
        GETURL_CACHE.clear();
        try { MEMBERS_CACHE.clear(); } catch (Throwable ignored) {}
    }
    // 拖动期间+松手后 500ms 内禁止结构重排（避免覆盖 Via 的拖动结果）
    private static volatile long DRAG_SUPPRESS_UNTIL = 0L;
    // 双指分工：拖动时第二根手指用于滚动列表
    private static volatile int SECOND_FINGER_ID = -1;
    private static volatile float SECOND_FINGER_LAST_Y = -1f;
    // 抑制的时间窗（毫秒时间戳）。只在 [now, SHELL_SUPPRESS_UNTIL] 之间拦截 D7，
    // 这样既不会漏拦（z0 可能延后触发 D7），也不会永久挂住（导致面板打不开）。
    private static volatile long SHELL_SUPPRESS_UNTIL = 0L;
    private static volatile boolean CREATING_GROUP = false;
    // 锁定提示节流（滑动删除可能多次回调，避免 Toast 刷屏）
    private static volatile long LOCK_TOAST_AT = 0L;
    // 拖动中：当前悬停的组、正在拖的标签。松手时才真正并入，避免"一碰就吸进去"
    private static volatile int HOVER_GROUP = -1;
    private static volatile int ARMED_GROUP = -1;   // 震动已触发 → 松手才允许归组
    private static volatile Object DRAG_HOLDER = null;   // 正在拖的那一行
    // 刚拖完的是"组本身"：此时不能再做原生归位（会把组拉回/推走，表现为跳行）
    private static volatile boolean JUST_DRAGGED_FOLDER = false;
    // 折叠/展开时跳过原生归位（成员位置早已排好，重排只会连锁错乱）
    private static volatile boolean COLLAPSE_ONLY = false;
    // 只有"新成员加入/新建组"时才需要把成员排到组下方。
    // 每次 refresh 都归位会造成连锁移动、索引越滚越大（成员被移到 31、33 这种越界位置）。
    private static volatile boolean NEED_FOLD = false;
    // true 时才重排显示层（建组/加成员/折叠切换）；普通刷新不重排
    private static volatile boolean NEED_STRUCT_REFRESH = false;
    // 建组时定的名字（避免 SP 时序问题把真名丢掉，跨 try 块传递）
    private static volatile String PENDING_NEW_NAME = null;
    // SAFE_MODE=true：refresh 绝不移动真实列表（只在加入成员那一刻归位一次）
    private static volatile boolean SAFE_MODE = true;
    // itemView -> holder（用于反查"哪一行被拖起"）
    private static final java.util.Map<View, Object> HOLDER_BY_VIEW =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Object>());

    // itemView -> 组 id（渲染时登记，拖动采样时查表；避免依赖被混淆的 getChildAdapterPosition）
    private static final java.util.Map<View, Integer> FOLDER_ROW =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Integer>());
    private static volatile boolean HOVER_POLLING = false;
    private static volatile boolean IN_ZONE = false;
    private static volatile int HIT_GROUP = -1;       // 最近一次"重叠达阈值"的组
    private static volatile long HIT_AT = 0L;         // 对应时间戳
    private static volatile int RELEASE_GROUP = -1;   // 松手瞬间所在组
    private static volatile int RELEASE_SRC = -1;   // 是否已在触发区内（区内不重复震，退出再进才震）
    // 记住每一行被我们改之前的原始高度（硬编码 56dp 会和 Via 实际行高不一致 → 列表出现滑动虚位）
    private static final java.util.Map<View, Integer> ORIG_H =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, Integer>());

    private static int rowDefaultHeight(View item) {
        try {
            Integer h = ORIG_H.get(item);
            int minGood = (int) (item.getResources().getDisplayMetrics().density * 20);
            if (h != null && h >= minGood) return h;     // 太小的值视为脏数据，忽略
        } catch (Throwable ignored) {}
        return (int) (item.getResources().getDisplayMetrics().density * 56);
    }
    private static volatile int DRAG_SRC = -1;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) throws Throwable {
        if (!isTarget(lp.packageName)) return;
        log("加载于 " + lp.packageName + " (V2真标签方案+锁定+组菜单)");
        // ★ 每个 hook 独立保护：适配新版时某个类找不到，不影响其他功能加载
        hookSafe("Render",    new Runnable() { public void run() { hookRender(lp.classLoader); } });
        hookSafe("Menu",      new Runnable() { public void run() { hookMenu(lp.classLoader); } });
        hookSafe("P8",        new Runnable() { public void run() { hookP8(lp.classLoader); } });
        hookSafe("Drop",      new Runnable() { public void run() { hookDrop(lp.classLoader); } });
        hookSafe("DeleteGuard", new Runnable() { public void run() { hookDeleteGuard(lp.classLoader); } });
        hookSafe("CloseButton", new Runnable() { public void run() { hookCloseButton(lp.classLoader); } });
        hookSafe("Click",     new Runnable() { public void run() { hookClick(lp.classLoader); } });
        hookSafe("PanelCtor", new Runnable() { public void run() { hookPanelCtor(lp.classLoader); } });
        hookSafe("SuppressPanelHide", new Runnable() { public void run() { hookSuppressPanelHide(lp.classLoader); } });
        hookSafe("TabSize",   new Runnable() { public void run() { hookTabSize(lp.classLoader); } });
        hookSafe("PanelTopPadding", new Runnable() { public void run() { hookPanelTopPadding(lp.classLoader); } });
        hookSafe("GetUrl",    new Runnable() { public void run() { hookGetUrl(lp.classLoader); } });
        hookSafe("VisibleMapping", new Runnable() { public void run() { hookVisibleMapping(lp.classLoader); } });
        hookSafe("DragHaptic", new Runnable() { public void run() { hookDragHaptic(lp.classLoader); } });
        hookSafe("DualFingerScroll", new Runnable() { public void run() { hookDualFingerScroll(lp.classLoader); } });
        hookSafe("SuppressDragBg", new Runnable() { public void run() { hookSuppressDragBg(lp.classLoader); } });
        hookSafe("GapProbe",  new Runnable() { public void run() { hookGapProbe(lp.classLoader); } });
        log("V2 hook 完成");
    }

    /** 单个 hook 的异常保护：适配新版时某个类/方法找不到，不影响其他 hook。 */
    private static void hookSafe(String name, Runnable r) {
        try { r.run(); }
        catch (Throwable t) { log("hook " + name + " 异常: " + t); }
    }

    private static boolean isTarget(String p) {
        for (String s : PACKAGES) if (s.equals(p)) return true;
        return false;
    }

    private static void log(String s) {
        XposedBridge.log(TAG + s);
    }

    // ================= SP 辅助 =================

    private static SharedPreferences sp() {
        if (appCtx != null) return appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object cur = at.getMethod("currentActivityThread").invoke(null);
            appCtx = (Context) at.getMethod("getApplication").invoke(cur);
            return appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) { return null; }
    }

    private static Set<Integer> folderIds() {
        if(uuidMode())return uuidReady?registered(sp()):new java.util.LinkedHashSet<Integer>();
        // ★ 缓存 150ms：渲染路径高频调用，避免每行全表扫描
        long nowF = System.currentTimeMillis();
        if (FOLDER_IDS_CACHE != null && nowF - FOLDER_IDS_AT < 150) {
            return new java.util.LinkedHashSet<Integer>(FOLDER_IDS_CACHE);
        }
        Set<Integer> out = new java.util.LinkedHashSet<Integer>();
        SharedPreferences p = sp();
        if (p != null) {
            String s0 = p.getString(K_FOLDER_IDS, "");
            if (s0 != null && !s0.isEmpty()) {
                for (String x : s0.split("\\|")) {
                    try { out.add(Integer.parseInt(x)); } catch (Throwable ignored) {}
                }
            }
        }
        // ★ 权威来源：直接扫真实标签里的"组壳 URL"。
        //   SP 只作缓存，真正的组身份由 URL 决定，避免 SP 竞态/丢失导致组消失。
        java.util.Set<Integer> shells = new java.util.HashSet<Integer>();
        try {
            if (LAST_P8 != null) {
                java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                if (real != null) {
                    for (Object o : real) {
                        int id = tabId(o);
                        if (id < 0) continue;
                        if (isShellUrl(tabUrl(o))) shells.add(id);
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (shells.isEmpty()) return out;   // 列表还没就绪时保留 SP 结果
        out.retainAll(shells);
        out.addAll(shells);
        FOLDER_IDS_CACHE = new java.util.LinkedHashSet<Integer>(out);
        FOLDER_IDS_AT = System.currentTimeMillis();
        return out;
    }

    /** 已解散组黑名单：组壳标签还没被 Via 删掉前，防止被重新认领。 */
    private static java.util.Set<Integer> dissolvedIds() {
        java.util.Set<Integer> out = new java.util.HashSet<Integer>();
        try {
            SharedPreferences p = sp();
            if (p == null) return out;
            String raw = p.getString("dissolved_ids", "");
            if (raw != null && !raw.isEmpty()) {
                for (String x : raw.split("\\|")) {
                    try { out.add(Integer.parseInt(x.trim())); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static void addDissolvedId(int id) {
        try {
            java.util.Set<Integer> d = dissolvedIds();
            d.add(id);
            StringBuilder sb = new StringBuilder();
            for (int x : d) { if (sb.length() > 0) sb.append('|'); sb.append(x); }
            SharedPreferences p = sp();
            if (p != null) p.edit().putString("dissolved_ids", sb.toString()).commit();
        } catch (Throwable ignored) {}
    }

    private static void saveFolderIds(Set<Integer> ids) {
        SharedPreferences p = sp();
        if (p == null) return;
        StringBuilder sb = new StringBuilder();
        for (Integer id : ids) { if (sb.length() > 0) sb.append("|"); sb.append(id); }
        p.edit().putString(K_FOLDER_IDS, sb.toString()).commit();
        queueUuid();
    }

    private static boolean isFolderId(int id) {
        if(uuidMode())return folderIds().contains(id);
        if (id < 0) return false;
        if (folderIds().contains(id)) return true;
        // ★ 兜底：SP 还没恢复时，直接看这个标签的 URL 是不是组壳页。
        //   重启后渲染可能早于 restoreFromShellUrls，只靠 SP 会认不出组。
        try {
            String u = urlOfId(id);
            if (isShellUrl(u)) {
                Set<Integer> f = folderIds();
                if (!f.contains(id)) { f.add(id); saveFolderIds(f); log("渲染时补登记组 id=" + id); }
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // ---------- 锁定（按 id） ----------

    private static Set<Integer> lockedIds() {
        Set<Integer> out = new HashSet<Integer>();
        SharedPreferences p = sp();
        if (p == null) return out;
        String s = p.getString(K_LOCKED_IDS, "");
        if (s == null || s.isEmpty()) return out;
        for (String id : s.split("\\|")) {
            try { out.add(Integer.parseInt(id)); } catch (Throwable ignored) {}
        }
        return out;
    }

    private static void saveLockedIds(Set<Integer> ids) {
        SharedPreferences p = sp();
        if (p == null) return;
        StringBuilder sb = new StringBuilder();
        for (Integer id : ids) { if (sb.length() > 0) sb.append("|"); sb.append(id); }
        p.edit().putString(K_LOCKED_IDS, sb.toString()).apply();
    }

    private static boolean isLocked(int id) { return lockedIds().contains(id); }

    private static void toggleLock(int id) {
        Set<Integer> ids = lockedIds();
        if (ids.contains(id)) { ids.remove(id); } else { ids.add(id); }
        saveLockedIds(ids);
        log("锁定切换 id=" + id + " 现在=" + ids.contains(id));
        refresh();
    }

    /** 锁定整组：组本身 + 全部成员 id */
    private static void lockGroup(int gid, boolean lock) {
        Set<Integer> ids = lockedIds();
        if (lock) {
            ids.add(gid);
            ids.addAll(membersOf(gid));
        } else {
            ids.remove(gid);
            ids.removeAll(membersOf(gid));
        }
        saveLockedIds(ids);
        log((lock ? "锁定整组" : "解锁整组") + " gid=" + gid + " 成员数=" + membersOf(gid).size());
        refresh();
        forceRebind(120);   // ★ 锁图标由渲染层按 isLocked 绘制，必须重绑才即时显示/消失
    }

    private static boolean isGroupLocked(int gid) {
        if (!isLocked(gid)) return false;
        Set<Integer> m = membersOf(gid);
        if (m.isEmpty()) return true;
        for (int mid : m) if (!isLocked(mid)) return false;
        return true;
    }

    // ---------- 组名 ----------

    private static String folderName(int id) {
        // ★ 只有"确实是组壳标签"才认它是组。否则 id 被 Via 复用（旧组解散后新标签拿到同一 id）
        //   会继承残留组名，导致凭空冒出一个同名的空组。
        try {
            // ★★ 绝不在这里删记录！
            //   原来这里会 remove(folder_name_/members_/collapsed_/url_)，
            //   但 urlOfId(id) 在某些时刻读不到组壳 URL（标签懒加载、WebView 覆盖），
            //   一读不到就把整个组记录删光 → 名字丢失、成员丢失（实测反复出现）。
            //   folderName 是"读"函数，绝不能有破坏性副作用。
            //   真正的清理只放在 clearGroupState（用户主动解散组）里。
            if (!shellKeys.containsKey(id) && !isShellUrl(urlOfId(id))) {
                return null;      // 只返回 null，不动数据
            }
        } catch (Throwable ignored) {}
        SharedPreferences p = sp();
        String n = (p == null) ? null : p.getString("folder_name_" + id, null);
        if (n != null && !n.isEmpty()) return n;
        // ★ SP 没有时，先看有没有"编号版"记录（防止被覆盖成裸名"标签组"）
        //   如果只找到"标签组"，视为无效，继续从 URL 恢复。
        // ★ SP 没有时从组壳 URL 读（组名也在 URL 里，不怕 SP 被清）
        try {
            String[] info = parseShellUrl(urlOfId(id));
            if (info != null && info.length > 0 && info[0] != null && !info[0].isEmpty()
                    && !"标签组".equals(info[0])) {
                // ★★ 绝不回写 SP！
                //   组壳 URL 里的名字可能还是旧的（syncShellUrl 有延迟/失败），
                //   回写会把用户刚改的新名覆盖成旧名（实测：改名 PIXIV 后变回标签组2）。
                //   folderName 只负责"读"，写名字只能走 setFolderName。
                return info[0];
            }
        } catch (Throwable ignored) {}
        return n;
    }

    /** ★ 启动时按 payload 重新绑定组 id。
     *  Via 重启会重分配 tab id，也可能丢掉组壳 URL。
     *  payload（组名+成员+折叠）存在 SP 里，是稳定身份：
     *  拿每个 tab 的 URL 里的 payload 去匹配 SP 里的记录，命中就把组迁到新 id。 */
    private static void remapByPayload() {
        try {
            if (LAST_P8 == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null || real.isEmpty()) return;
            SharedPreferences p = sp();
            if (p == null) return;

            // 当前列表里所有组壳
            java.util.List<Integer> shells = new java.util.ArrayList<Integer>();
            for (Object o : real) {
                int tid = tabId(o);
                if (tid < 0) continue;
                if (isShellUrl(tabUrl(o))) shells.add(tid);
            }
            if (shells.isEmpty()) { log("重绑：列表里没有组壳"); return; }

            Set<Integer> f = folderIds();
            java.util.List<Integer> candidates = new java.util.ArrayList<Integer>(f);
            java.util.Set<Integer> orphans = orphanGroupIds();
            for (int og : orphans) if (!candidates.contains(og)) candidates.add(og);
            log("重绑候选 " + candidates + "（孤儿 " + orphans + " 组壳 " + shells + "）");

            // ★★ 止血：如果"每个在册的组 id 都还是列表里的组壳"，说明组壳都在、没有丢失，
            //   就完全不做重绑。重绑靠成员URL打分，一旦历史数据有串组，打分会把组绑错
            //   → 越重开越乱。组壳都在时保持 SP 原样，从根上避免重开串组/丢组。
            boolean allGroupsIntact = true;
            for (int gid : f) {
                if (!shells.contains(gid)) { allGroupsIntact = false; break; }
            }
            if (allGroupsIntact && orphans.isEmpty()) {
                log("所有组壳都在原位，跳过重绑（保护组数据）");
                return;
            }

            // ★ 一个组壳只能被一个组认领：先给所有 (gid, shell) 组合打分，按分数降序贪心分配。
            //   否则多个孤儿会抢同一个组壳，互相覆盖成"大杂烩"（实测：X组和PIXIV都抢 id=6）。
            final java.util.Map<Integer, Integer> shellScore = new java.util.HashMap<Integer, Integer>();
            java.util.List<int[]> pairs = new java.util.ArrayList<int[]>();   // {gid, shell, score}
            for (int gid : candidates) {
                for (int sh : shells) {
                    int sc = scoreGroupShell(p, gid, sh, real);
                    if (sc > 0) pairs.add(new int[]{gid, sh, sc});
                }
            }
            java.util.Collections.sort(pairs, new java.util.Comparator<int[]>() {
                @Override public int compare(int[] a, int[] b) { return b[2] - a[2]; }
            });

            java.util.Set<Integer> claimedShell = new java.util.HashSet<Integer>();
            java.util.Set<Integer> claimedGroup = new java.util.HashSet<Integer>();
            java.util.List<Integer> toRemove = new java.util.ArrayList<Integer>();
            for (int[] pr : pairs) {
                int gid = pr[0], sh = pr[1], sc = pr[2];
                if (claimedShell.contains(sh) || claimedGroup.contains(gid)) continue;
                if (sc < 6) continue;                     // 门槛从 8 降到 6（名字对上就够）
                claimedShell.add(sh);
                claimedGroup.add(gid);
                if (gid == sh) continue;                  // 已经对上
                migrateGroup(gid, sh, p);
                toRemove.add(gid);
                log("重绑组 " + gid + " -> " + sh + " 得分=" + sc);
            }
            // 只把成功认领的写进 folder_ids；没认领的孤儿清掉（避免越积越多）
            Set<Integer> nf = folderIds();
            for (int rm : toRemove) nf.remove(rm);
            nf.addAll(claimedShell);
            // ★ 绝不删除未认领的孤儿记录！
            //   之前这里会 clearGroupState(og)，结果把还没恢复的组数据全删了
            //   （实测：folder_member_urls_* 全被清空，之后再也恢复不了）。
            //   孤儿记录留着无害，下次启动还能再尝试认领。
            saveFolderIds(nf);
        } catch (Throwable t) { log("remapByPayload 失败: " + t); }
    }

    /** 给"SP 里的组 gid"和"列表里的组壳 sh"打分，越高越可能是同一个组。 */
    private static int scoreGroupShell(SharedPreferences p, int gid, int sh, java.util.List real) {
        try {
            // ① 名字一致 +30
            String spName = p.getString("folder_name_" + gid, null);
            String shellUrl = null;
            for (Object o : real) if (tabId(o) == sh) { shellUrl = tabUrl(o); break; }
            if (shellUrl == null) return 0;
            String[] info = parseShellUrl(shellUrl);
            if (info == null) return 0;
            int score = 0;
            // ★ 名字权重必须低！Via 重启会把组名重置成"标签组1"，
            //   一个空壳靠名字就能拿到 30 分抢走组壳（实测：真组 22 分输给空壳 31 分）。
            if (spName != null && info[0] != null && spName.equals(info[0])) score += 5;

            // ② 成员 URL 重合度
            java.util.Set<String> spUrls = new java.util.HashSet<String>();
            String raw = p.getString("folder_member_urls_" + gid, null);
            if (raw != null && !raw.isEmpty()) {
                for (String u : raw.split("\u0001")) if (u != null && !u.isEmpty()) spUrls.add(u);
            }
            java.util.Set<String> shellUrls = new java.util.HashSet<String>();
            if (info[1] != null && !info[1].isEmpty()) {
                for (String u : info[1].split("\u0001")) if (u != null && !u.isEmpty()) shellUrls.add(u);
            }
            java.util.Set<String> live = new java.util.HashSet<String>();
            for (Object o : real) { String u = tabUrl(o); if (u != null && !u.isEmpty()) live.add(u); }

            // ★ 成员 URL 才是组的本质身份，权重必须最高
            for (String u : spUrls) {
                if (shellUrls.contains(u)) score += 10;   // 组壳里也有 → 强证据
                if (live.contains(u)) score += 5;         // 标签还在 → 中等证据
            }
            // ★ 空壳（SP 里没有任何成员 URL）不能抢有成员的组
            if (spUrls.isEmpty() && !shellUrls.isEmpty()) score -= 20;
            for (String u : shellUrls) {
                if (live.contains(u)) score += 1;
            }
            // 诊断：把打分依据打出来
            try {
                int hitShell = 0, hitLive = 0;
                for (String u : spUrls) {
                    if (shellUrls.contains(u)) hitShell++;
                    if (live.contains(u)) hitLive++;
                }
                log("打分 gid=" + gid + " 壳=" + sh + " 名[" + spName + " vs " + info[0] + "]"
                    + " SP成员URL=" + spUrls.size() + " 壳成员URL=" + shellUrls.size()
                    + " 重合壳=" + hitShell + " 重合列表=" + hitLive + " 分=" + score);
            } catch (Throwable ignored) {}
            return score;
        } catch (Throwable t) { return 0; }
    }

    /** ★ 保底重绑：SP 里记的组，如果当前 id 已经不是组壳，
     *  就在列表里找一个"URL 是组壳、且成员 URL 与 SP 记录有交集"的标签，
     *  把它认作这个组。这样即使 Via 完全重置了组壳 URL，也能靠成员找回来。 */
    private static void rebindByMemberUrls() {
        try {
            if (LAST_P8 == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null || real.isEmpty()) return;
            SharedPreferences p = sp();
            if (p == null) return;

            // 当前所有真实标签的 URL 集合
            java.util.Set<String> liveUrls = new java.util.HashSet<String>();
            for (Object o : real) {
                String u = tabUrl(o);
                if (u != null && !u.isEmpty()) liveUrls.add(u);
            }

            Set<Integer> f = folderIds();
            boolean changed = false;
            for (int gid : new java.util.ArrayList<Integer>(f)) {
                // 这个 id 现在还是组壳吗？
                if (isShellUrl(urlOfId(gid))) continue;

                String urls = p.getString("folder_member_urls_" + gid, null);
                if (urls == null || urls.isEmpty()) continue;
                int hit = 0, total = 0;
                for (String u : urls.split("\u0001")) {
                    if (u == null || u.isEmpty()) continue;
                    total++;
                    if (liveUrls.contains(u)) hit++;
                }
                if (total == 0 || hit < total) {
                    log("保底重绑跳过 gid=" + gid + " 成员URL命中 " + hit + "/" + total);
                    continue;
                }
                // 全部成员都还在 → 找一个"未被占用、URL 是空白/组壳"的标签当新组壳
                java.util.Set<Integer> used = new java.util.HashSet<Integer>();
                for (int g2 : folderIds()) { used.add(g2); used.addAll(membersOfSp(g2)); }
                int newId = -1;
                for (Object o : real) {
                    int tid = tabId(o);
                    if (tid < 0 || used.contains(tid)) continue;
                    String u = tabUrl(o);
                    if (!isShellUrl(u)) continue;
                    // ★★ 绝不能抢"别的组"的组壳！
                    //   之前的 bug：这里只要看到是组壳就抢，导致
                    //   标签组2 把标签组1 的成员迁走（实测：25 的成员被迁到 26）。
                    //   只认"没有任何组认领、且 payload 里也没成员"的真空壳。
                    if (folderIds().contains(tid)) continue;
                    String[] inf = parseShellUrl(u);
                    boolean emptyShell = (inf == null)
                            || (inf.length > 1 && (inf[1] == null || inf[1].isEmpty()));
                    if (!emptyShell) continue;
                    // 该壳的 payload 里如果有成员，说明它属于别的组，跳过
                    java.util.Set<Integer> own = membersOfSp(tid);
                    if (!own.isEmpty()) continue;
                    newId = tid;
                    break;
                }
                if (newId < 0) {
                    log("保底重绑：gid=" + gid + " 成员齐全但没有可用组壳，等下次");
                    continue;
                }
                migrateGroup(gid, newId, p);
                f.remove(gid); f.add(newId);
                changed = true;
                log("保底重绑组 " + gid + " -> " + newId + "（成员URL全命中）");
            }
            if (changed) saveFolderIds(f);
        } catch (Throwable t) { log("rebindByMemberUrls 失败: " + t); }
    }

    /** 按"成员 URL 集合"给 SP 里的组找当前列表中的组壳。
     *  SP 记的成员 URL 全部能在列表里找到，且组壳 payload 里的成员 URL 也在这个集合里 → 认为是同一个组。 */
    private static Integer matchShellByMemberUrls(SharedPreferences p, int gid, java.util.List real) {
        try {
            String urls = p.getString("folder_member_urls_" + gid, null);
            if (urls == null || urls.isEmpty()) return null;
            java.util.Set<String> want = new java.util.HashSet<String>();
            for (String u : urls.split("\u0001")) {
                if (u != null && !u.isEmpty()) want.add(u);
            }
            if (want.isEmpty()) return null;

            // 当前列表里真实存在的 URL
            java.util.Set<String> live = new java.util.HashSet<String>();
            for (Object o : real) {
                String u = tabUrl(o);
                if (u != null && !u.isEmpty()) live.add(u);
            }

            Integer best = null;
            int bestScore = 0;
            for (Object o : real) {
                int tid = tabId(o);
                if (tid < 0) continue;
                String u = tabUrl(o);
                if (!isShellUrl(u)) continue;
                String[] info = parseShellUrl(u);
                if (info == null) continue;
                // 组壳 payload 里的成员 URL
                java.util.Set<String> shellMem = new java.util.HashSet<String>();
                if (info[1] != null && !info[1].isEmpty()) {
                    for (String mu : info[1].split("\u0001")) {
                        if (mu != null && !mu.isEmpty()) shellMem.add(mu);
                    }
                }
                // 打分：SP 的成员 URL 有多少还在列表里 + 有多少出现在组壳 payload 里
                int score = 0;
                for (String w : want) {
                    if (live.contains(w)) score += 2;
                    if (shellMem.contains(w)) score += 3;
                }
                if (score > bestScore) { bestScore = score; best = tid; }
            }
            // 至少要有一定把握才认（避免乱认）
            if (best != null && bestScore >= 4) {
                log("成员URL匹配 gid=" + gid + " -> " + best + " 得分=" + bestScore);
                return best;
            }
            return null;
        } catch (Throwable t) { return null; }
    }

    /** 扫出 SP 里所有"孤儿"组记录：有成员/URL 记录但不在 folder_ids 里。
     *  Via 重启后组壳 id 会变，旧 id 的记录就成了孤儿，必须靠它们找回成员。 */
    private static java.util.Set<Integer> orphanGroupIds() {
        java.util.Set<Integer> out = new java.util.LinkedHashSet<Integer>();
        try {
            SharedPreferences p = sp();
            if (p == null) return out;
            java.util.Set<Integer> known = folderIds();
            java.util.Set<Integer> usedByOthers = new java.util.HashSet<Integer>();
            for (int g : known) usedByOthers.addAll(membersOfSp(g));

            for (java.util.Map.Entry<String, ?> e : p.getAll().entrySet()) {
                String k = e.getKey();
                int gid = -1;
                if (k.startsWith("folder_members_")) {
                    try { gid = Integer.parseInt(k.substring("folder_members_".length())); }
                    catch (Throwable ignored) {}
                } else if (k.startsWith("folder_member_urls_")) {
                    try { gid = Integer.parseInt(k.substring("folder_member_urls_".length())); }
                    catch (Throwable ignored) {}
                }
                if (gid < 0) continue;
                if (known.contains(gid)) continue;          // 已在册，跳过
                if (usedByOthers.contains(gid)) continue;   // 是别的组的成员，不是组
                out.add(gid);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 组签名 = 名字 + 排序后的成员URL集合（用于跨重启匹配同一个组） */
    private static String shellSignature(String name, String memberUrls) {
        try {
            if (name == null || name.isEmpty()) return null;
            java.util.List<String> us = new java.util.ArrayList<String>();
            if (memberUrls != null && !memberUrls.isEmpty()) {
                for (String u : memberUrls.split("\u0001")) {
                    if (u != null && !u.isEmpty()) us.add(u);
                }
            }
            java.util.Collections.sort(us);
            return name + "#" + us.toString();
        } catch (Throwable t) { return null; }
    }

    /** 从组壳 URL 里抽出 base64 payload */
    private static String extractPayloadB64(String url) {
        try {
            if (url == null) return null;
            int i = url.lastIndexOf("vtm_");
            if (i < 0) return null;
            String b64 = url.substring(i + 4);
            int dot = b64.indexOf(".html");
            if (dot > 0) b64 = b64.substring(0, dot);
            int q = b64.indexOf('?');
            if (q > 0) b64 = b64.substring(0, q);
            if (b64.isEmpty()) return null;
            // ★ 新格式文件名是短哈希 → 去 SP 查真正的 payload
            try {
                SharedPreferences pp = sp();
                String real = (pp == null) ? null : pp.getString("shell_payload_" + b64, null);
                if (real != null && !real.isEmpty()) return real;
            } catch (Throwable ignored) {}
            return b64;
        } catch (Throwable ignored) { return null; }
    }

    /** 把组的所有记录从 oldId 迁到 newId */
    private static void migrateGroup(int oldId, int newId, SharedPreferences p) {
        try {
            android.content.SharedPreferences.Editor e = p.edit();
            String name = p.getString("folder_name_" + oldId, null);
            String mem = p.getString("folder_members_" + oldId, null);
            String urls = p.getString("folder_member_urls_" + oldId, null);
            boolean col = p.getBoolean("folder_collapsed_" + oldId, false);
            String url = p.getString("folder_url_" + oldId, null);
            String pay = p.getString("folder_payload_" + oldId, null);
            int idx = p.getInt("folder_index_" + oldId, -1);

            if (name != null) e.putString("folder_name_" + newId, name);
            if (mem != null) e.putString("folder_members_" + newId, mem);
            if (urls != null) e.putString("folder_member_urls_" + newId, urls);
            e.putBoolean("folder_collapsed_" + newId, col);
            if (url != null) e.putString("folder_url_" + newId, url);
            if (pay != null) e.putString("folder_payload_" + newId, pay);
            if (idx >= 0) e.putInt("folder_index_" + newId, idx);

            e.remove("folder_name_" + oldId).remove("folder_members_" + oldId)
             .remove("folder_member_urls_" + oldId).remove("folder_collapsed_" + oldId)
             .remove("folder_url_" + oldId).remove("folder_payload_" + oldId)
             .remove("folder_index_" + oldId);
            e.commit();
        } catch (Throwable t) { log("migrateGroup 失败: " + t); }
    }

    /** 启动时如果 folder_ids 为空但列表里有组壳 URL → 直接从 URL 重建组记录。
     *  解决"SP 被清 / 重启后认不出组"。 */
    private static void rebuildFoldersFromList() {
        try {
            if (!folderIds().isEmpty()) return;
            if (LAST_P8 == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null || real.isEmpty()) return;
            Set<Integer> f = folderIds();
            for (Object o : real) {
                int id = tabId(o);
                if (id < 0) continue;
                String u = tabUrl(o);
                if (!isShellUrl(u)) continue;
                String[] info = parseShellUrl(u);
                if (info == null) continue;
                f.add(id);
                SharedPreferences p = sp();
                if (p != null) {
                    if (info[0] != null && !info[0].isEmpty()) {
                        p.edit().putString("folder_name_" + id, info[0]).apply();
                    }
                    p.edit().putString("folder_url_" + id, u).apply();
                }
                log("从列表重建组记录 id=" + id + " 名=" + info[0]);
            }
            if (!f.isEmpty()) saveFolderIds(f);
        } catch (Throwable t) { log("rebuildFoldersFromList 失败: " + t); }
    }

    /** 下一个默认组名：取"第一个没被占用的编号"。
     *  已有 标签组1 → 标签组2；只有用户自定义名（如 X）→ 标签组1；
     *  解散掉 标签组2 后再建 → 又回到 标签组2（编号可回收，不累加）。 */
    /** 判断一个名字是否是"裸标签组"（没有编号）——这种不算合法组名 */
    private static boolean isBareFolderName(String n) {
        return n != null && "标签组".equals(n.trim());
    }

    private static String nextFolderName() {
        Set<String> used = new HashSet<String>();
        // ★ 不再用 aliveIds() 过滤！
        //   组壳在列表重建的瞬间可能读不到，导致"标签组1"被误判为未占用，
        //   于是分配出重复的"标签组1" → 新空壳和老组撞名，接管老组成员（实测）。
        //   宁可编号保守占用（跳过已用过的），也绝不重复。
        for (int fid : folderIds()) {
            String n = folderName(fid);
            if (n != null) used.add(n.trim());
        }
        for (int i = 1; i < 10000; i++) {
            String cand = "标签组" + i;
            if (!used.contains(cand)) return cand;
        }
        return "标签组";
    }

    private static void setFolderName(int id, String name) {
        SharedPreferences p = sp();
        if (p == null) return;
        // ★ 保护：不允许把"标签组N"覆盖成裸"标签组"。
        //   组名一丢编号，成员归属就认不出来了（用户实测：标签组1 → 标签组 → 丢组）。
        try {
            String old = p.getString("folder_name_" + id, null);
            if (old != null && old.matches("标签组\\d+") && "标签组".equals(name)) {
                log("拒绝把组名 " + old + " 覆盖成裸名，保持原样");
                return;
            }
        } catch (Throwable ignored) {}
        p.edit().putString("folder_name_" + id, name).commit();   // ★ commit 同步写
        // ★ 立刻同步组壳 URL（payload 里的名字也要更新，否则下次从 URL 恢复会拿到旧名）
        syncShellUrl(id);
        try {
            String u = urlOfId(id);
            String[] inf = parseShellUrl(u);
            log("改名后校验 id=" + id + " SP名=" + name
                + " URL名=" + (inf != null && inf.length > 0 ? inf[0] : "null"));
        } catch (Throwable ignored) {}
        // ★ 改名会改变 payload → 文件名(短哈希)也会变。
        //   必须把新的 URL 记进 folder_url_，否则重启后按旧 URL 找不到组壳
        //   → 系统会重建一个"标签组1"把成员接走（实测：一改名就冒出新组）。
        try {
            String newUrl = urlOfId(id);
            if (newUrl != null && isShellUrl(newUrl)) {
                p.edit().putString("folder_url_" + id, newUrl).commit();
                log("重命名后更新 folder_url_ id=" + id);
            }
        } catch (Throwable ignored) {}
        log("重命名 id=" + id + " -> " + name);
        refresh();
    }

    // ================= 工具 =================

    /** 排序用：不在真实列表里的项排到最后（用大数保证稳定） */
    private static int rankVal(java.util.Map<Integer, Integer> rank, int id) {
        Integer v = rank.get(id);
        return v == null ? 100000 : v;
    }

    private static int tabId(Object tab) {
        if (tab == null) return -1;   // Via 列表里可能有 null 占位项，不判空会让整个 refresh 崩掉
        try { return (Integer) XposedHelpers.callMethod(tab, "getId"); }
        catch (Throwable t) { return -1; }
    }

    private static String tabUrl(Object tab) {
        if (tab == null) return null;
        // ★ 字段 i 每次都读（可能被动态写入组壳 URL），不缓存这部分；
        //   只有 getUrl() 反射调用的结果缓存 50ms（渲染路径高频）。
        String fieldUrl = null;
        for (String f : new String[]{"i", "f11984i"}) {
            try {
                Object v = XposedHelpers.getObjectField(tab, f);
                if (v instanceof String && !((String) v).isEmpty()) { fieldUrl = (String) v; break; }
            } catch (Throwable ignored) {}
        }
        if (fieldUrl != null && isShellUrl(fieldUrl)) return fieldUrl;
        // getUrl() 反射结果缓存 50ms（普通标签的 URL 不会频繁变）
        String cached = GETURL_CACHE.get(tab);
        if (cached != null && System.currentTimeMillis() - GETURL_CACHE_AT < 50) return cached;
        try {
            String u = (String) XposedHelpers.callMethod(tab, "getUrl");
            if (u != null && !u.isEmpty()) {
                GETURL_CACHE.put(tab, u);
                GETURL_CACHE_AT = System.currentTimeMillis();
                return u;
            }
        } catch (Throwable ignored) {}
        for (String f : new String[]{"h", "f11983h", "j", "f11985j"}) {
            try {
                Object v = XposedHelpers.getObjectField(tab, f);
                if (v instanceof String && !((String) v).isEmpty()) return (String) v;
            } catch (Throwable ignored) {}
        }
        return fieldUrl;
    }

    private static View itemViewOf(Object holder) {
        try { return (View) XposedHelpers.getObjectField(holder, "a"); }
        catch (Throwable ignored) {}
        try { return (View) XposedHelpers.callMethod(holder, "getItemView"); }
        catch (Throwable t) { return null; }
    }

    // ================= 渲染：真实标签按 id 识别为文件夹 + 锁定图标 =================

    private void hookRender(ClassLoader cl) {
        log("hookRender 开始");
        // ★ 7.6：hook adapter 的 x(holder, position, payload) 代替行渲染器 ah3.b
        //   ah3.b(n53,a6) 因混淆类匹配问题 hook 不上，但 ry1.x 是标准签名。
        //   从 holder 反查 itemView，从 adapter.d 按 position 取 tab。
        XposedHelpers.findAndHookMethod("st1", cl, "x",
                XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl),
                int.class, java.util.List.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            refreshOnPanelOpen();
                            // 从 adapter.d 的 position 取 tab（7.6 hook 点在 adapter.x）
                            Object tab = null;
                            int pos = (Integer) p.args[1];
                            try {
                                java.util.List d = (java.util.List) XposedHelpers.getObjectField(p.thisObject, "d");
                                if (d != null && pos >= 0 && pos < d.size()) tab = d.get(pos);
                            } catch (Throwable ignored) {}
                            if (tab == null) return;
                            int id = tabId(tab);
                            if (id < 0) return;
                            HOLDER_ID.put(p.args[0], id);
                            try { HOLDER_BY_VIEW.put(itemViewOf(p.args[0]), p.args[0]); } catch (Throwable ignored) {}
                            View item = itemViewOf(p.args[0]);
                            if (item == null) return;

                            // ★★ 行复用重置（关键）：RecyclerView 会把"折叠成员行"（height=0 /
                            //   INVISIBLE / alpha=0）回收给普通标签用。不重置的话，
                            //   普通标签滚进来就是 0 高度、看不见、位置错乱 → 用户看到"滚动时乱动"。
                            //   必须在任何分支判断之前统一恢复到"正常完整一行"。
                            try {
                                android.view.ViewGroup.LayoutParams rlp = item.getLayoutParams();
                                int defH = (int) (item.getResources().getDisplayMetrics().density * 56);
                                if (rlp != null && rlp.height <= 0) {
                                    rlp.height = defH;
                                    item.setLayoutParams(rlp);
                                }
                                if (item.getVisibility() != View.VISIBLE) item.setVisibility(View.VISIBLE);
                                if (item.getAlpha() != 1f) item.setAlpha(1f);
                                if (item.getTranslationY() != 0f) item.setTranslationY(0f);
                                if (item.getScaleX() != 1f) item.setScaleX(1f);
                            } catch (Throwable ignored) {}

                            // 成员标签：折叠时在视图层隐藏（高度0 + GONE + 透明背景），
                            // 因为模式3不重排显示列表，只能靠视图隐藏来"折"。
                            // 诊断：打印含 vtm 特征的行（渲染时组壳识别情况）
                            int owner = groupOfId(id);
                            if (owner < 0) {
                                FOLDER_ROW.remove(item);
                                item.setForeground(null);   // 清掉复用残留的组黄色前景
                                // holder 复用可能残留"文件夹行"的长按监听 → 长按会弹组菜单。
                                // 普通行必须清掉，回到 Via 原生长按。
                                try {
                                    TextView t0 = (TextView) invokeGet(item, "getTextView");
                                    if (t0 != null) {
                                        final Object tabRef = tab;
                                        final View itemRef = item;
                                        // ★ 7.6：TextView 设了长按监听会消费单击，
                                        //   加个单击转交给整行 itemView 的 performClick
                                        t0.setOnClickListener(new View.OnClickListener() {
                                            @Override public void onClick(View v) { itemRef.performClick(); }
                                        });
                                        t0.setOnLongClickListener(new View.OnLongClickListener() {
                                            @Override public boolean onLongClick(View v) {
                                                try {
                                                    if (LAST_L0 == null) return false;
                                                    int idx = adapterIndexOf(tabRef);
                                                    XposedHelpers.callMethod(LAST_L0, "m3", itemRef, tabRef, idx);
                                                    return true;
                                                } catch (Throwable e) { log("转交长按失败: " + e); return false; }
                                            }
                                        });
                                    }
                                } catch (Throwable ignored) {}
                                // 组已经没了：之前被隐藏的行平滑显形
                                int targetH = rowDefaultHeight(item);
                                android.view.ViewGroup.LayoutParams lp0 = item.getLayoutParams();
                                if (lp0 != null && lp0.height == 0) {
                                    if (ORIG_H.containsKey(item)) {
                                        ORIG_H.remove(item);
                                        animateRowHeight(item, 0, targetH, 220);
                                    } else {
                                        lp0.height = targetH;
                                        item.setLayoutParams(lp0);
                                        item.setVisibility(View.VISIBLE);
                                    }
                                } else if (item.getVisibility() != View.VISIBLE) {
                                    item.setVisibility(View.VISIBLE);
                                }
                            }
                            if (owner >= 0) {
                                // ★ 成员行必须从"组行登记表"移除！
                                //   行复用时如果还留着登记，成员行会被当组行 → 也获得黄色背景。
                                FOLDER_ROW.remove(item);
                                item.setBackground(null);   // 清掉复用残留的组背景
                                item.setForeground(null);   // 清掉复用残留的组黄色前景（否则成员也发黄）
                                try {
                                    TextView t1 = (TextView) invokeGet(item, "getTextView");
                                    if (t1 != null) {
                                        final Object tabRef2 = tab;
                                        final View itemRef2 = item;
                                        // ★ 7.6：单击转交整行
                                        t1.setOnClickListener(new View.OnClickListener() {
                                            @Override public void onClick(View v) { itemRef2.performClick(); }
                                        });
                                        t1.setOnLongClickListener(new View.OnLongClickListener() {
                                            @Override public boolean onLongClick(View v) {
                                                try {
                                                    if (LAST_L0 == null) return false;
                                                    int idx = adapterIndexOf(tabRef2);
                                                    XposedHelpers.callMethod(LAST_L0, "m3", itemRef2, tabRef2, idx);
                                                    return true;
                                                } catch (Throwable e) { log("转交长按失败: " + e); return false; }
                                            }
                                        });
                                    }
                                } catch (Throwable ignored) {}
                                // ★ 行复用会把"当前标签"的蓝色标题残留到别的行上（尤其从组内切到组外时）。
                                //   这里按"这一行是不是当前标签"统一重置标题颜色。
                                try {
                                    TextView tc = (TextView) invokeGet(item, "getTextView");
                                    if (tc != null) {
                                        boolean isCur = false;
                                        try {
                                            if (LAST_P8 != null) {
                                                // ★ 7.6.1: 当前标签用 I0()（返回 a6 对象），
                                                //   之前调的 M0 不存在 → 抛异常被吞 → isCur 永远 false
                                                //   → 所有成员行都变灰，包括当前焦点标签（用户实测）。
                                                Object curTab = XposedHelpers.callMethod(LAST_P8, "H0");
                                                if (curTab != null) isCur = (tabId(curTab) == id);
                                            }
                                        } catch (Throwable ignored) {}
                                        // 只把"非当前标签"重置为灰；当前标签保持 Via 自己的蓝色，
                                        // 不要写死颜色（否则组内标题会比普通标签更亮，肉眼可见差异）。
                                        if (!isCur) tc.setTextColor(0xFF888888);
                                    }
                                } catch (Throwable ignored) {}
                                // ★ 组内成员如果单独锁定了，也要显示锁头（之前漏了这个分支）
                                try {
                                    if (isLocked(id)) {
                                        ImageView iconM = (ImageView) invokeGet(item, "getIconView");
                                        if (iconM != null) addLockBadge(iconM);
                                    }
                                } catch (Throwable ignored) {}
                                boolean hide = isCollapsed(owner);
                                if (hide) log("渲染隐藏成员 id=" + id + " owner=" + owner
                                    + " h=" + (item.getLayoutParams() == null ? -1 : item.getLayoutParams().height)
                                    + " vis=" + item.getVisibility());
                                android.view.ViewGroup.LayoutParams lp = item.getLayoutParams();
                                if (hide) {
                                    // ★ 用 INVISIBLE + height=0，不用 GONE：
                                    //   GONE 会让 RecyclerView 跳过这一项的布局，
                                    //   导致"显示位置"和"数据位置"错开 →
                                    //   折叠时拖动别的标签就错位（用户实测：折叠后拖不动/回原位）。
                                    //   INVISIBLE + 0 高度：仍占位置编号，但不占像素，且看不见。
                                    if (lp != null) {
                                        // ★ 只记录"合理"的高度（≥20dp）。动画中间值（比如 3px）不能被当成原始高度，
                                        //   否则展开时按它恢复 → 成员被压得细细的（用户实测现象）。
                                        int minGood = (int) (item.getResources().getDisplayMetrics().density * 20);
                                        if (lp.height >= minGood) ORIG_H.put(item, lp.height);
                                        if (lp.height != 0) { lp.height = 0; item.setLayoutParams(lp); }
                                    }
                                    item.setVisibility(View.GONE);
                                    item.setBackground(null);
                                    item.setForeground(null);
                                    log("隐藏后 id=" + id + " vis=" + item.getVisibility());
                                } else {
                                    int targetH = rowDefaultHeight(item);
                                    // ★ 该组正在播展开动画：行先给"正常高度"，
                                    //   动画只对【屏幕可见】的行做 0→正常 的视觉过渡。
                                    //   屏幕外的行保持正常高度 → 滚下去就是展开好的，
                                    //   不会出现"先开 5 个、再全部铺开"的两段感（用户实测）。
                                    if (EXPANDING_GID == owner) {
                                        if (lp != null) { lp.height = targetH; item.setLayoutParams(lp); }
                                        item.setVisibility(View.VISIBLE);
                                        item.setAlpha(1f);
                                        item.setTranslationY(0f);
                                        item.setScaleX(1f);
                                        return;
                                    }
                                    if (lp != null && lp.height == 0) {
                                        // ★ 渲染层不播动画！展开动画统一由 playExpandAnimation 负责。
                                        //   之前这里也播一次 → 用户看到"蹦两下"（实测）。
                                        ORIG_H.remove(item);
                                        lp.height = targetH;
                                        item.setLayoutParams(lp);
                                        item.setVisibility(View.VISIBLE);
                                    } else {
                                        item.setVisibility(View.VISIBLE);
                                    }
                                }
                                return;
                            }

                            if (!isFolderId(id)) {
                                // 普通标签：恢复可见性 + 清除复用残留的文件夹背景/前景
                                item.setVisibility(View.VISIBLE);
                                item.setBackground(null);
                                item.setForeground(null);
                                android.view.ViewGroup.LayoutParams nlp = item.getLayoutParams();
                                if (nlp != null && nlp.height == 0) {
                                    nlp.height = (int) (item.getResources().getDisplayMetrics().density * 56);
                                    item.setLayoutParams(nlp);
                                }
                                // 锁定标签：保留原图标，右下角叠加🔒（和标签组统一模式）
                                if (isFolderId(id)) {
                                    if (isLocked(id)) {
                                        ImageView iconL = (ImageView) invokeGet(item, "getIconView");
                                        if (iconL != null) addLockBadge(iconL);
                                    }
                                    return;
                                }
                                if (isLocked(id)) {
                                    ImageView icon = (ImageView) invokeGet(item, "getIconView");
                                    if (icon != null) addLockBadge(icon);
                                }
                                return;
                            }
                            // 文件夹本身：无条件恢复可见性与高度
                            item.setVisibility(View.VISIBLE);
                            android.view.ViewGroup.LayoutParams flp = item.getLayoutParams();
                            if (flp != null && flp.height == 0) {
                                flp.height = (int) (item.getResources().getDisplayMetrics().density * 56);
                                item.setLayoutParams(flp);
                            }
                            ImageView icon = (ImageView) invokeGet(item, "getIconView");
                            TextView title = (TextView) invokeGet(item, "getTextView");
                            boolean glocked = isGroupLocked(id);
                            if (icon != null) icon.setImageBitmap(glocked ? folderIconLocked() : folderIcon());
                            FOLDER_ROW.put(item, id);   // 登记"这一行是组"
                            if (icon != null) {
                                // 图标也能点：点=展开/收纳，长按=组菜单（和标题一致）
                                final int fidI = id;
                                // 图标：Via 在图标上绑了 OnTouchListener，会把点击派发给整行
                                // （y.l → c.a → 打开空白页壳）。这里把图标的触摸监听彻底清掉，
                                // 并且延后一帧再清一次（Via 渲染时可能又绑回去）。
                                clearIconTouch(icon);
                                final ImageView iconRef = icon;
                                try {
                                    new android.os.Handler(android.os.Looper.getMainLooper())
                                        .postDelayed(new Runnable() {
                                            @Override public void run() { clearIconTouch(iconRef); }
                                        }, 60);
                                } catch (Throwable ignored) {}
                            }
                            if (title != null) {
                                int count = memberCount(id);
                                boolean collapsed = isCollapsed(id);
                                String name = folderName(id);
                                if (name == null || name.isEmpty()) name = "标签组";
                                final int fid = id;
                                title.setText((collapsed ? "▸ " : "▾ ") + (glocked ? "🔒" : "") + name + " (" + count + ")");
                                title.setTextColor(0xFF888888);
                                // 点标题 = 折叠/展开（保留）
                                title.setOnClickListener(new View.OnClickListener() {
                                    @Override public void onClick(View v) { toggleCollapse(fid); }
                                });
                                // 长按标题 = 弹组菜单（重命名/锁定整组/解散组）
                                // 注意：标题绑了 OnClick 会吞掉 Via 原生长按(r3)，所以这里必须自己弹菜单
                                title.setOnLongClickListener(new View.OnLongClickListener() {
                                    @Override public boolean onLongClick(View v) {
                                        showGroupMenu(fid, v.getContext());
                                        return true;
                                    }
                                });
                            }
                            // 用 foreground 画淡黄：Via 的 Ripple/高亮只改 background，
                            // 不会动 foreground，所以黄色永远不会被覆盖（也就不会闪）。
                            applyFolderForeground(item);
                            // 组行整行点击：Via 会给行加 pressed 高亮并切到空白页壳。
                            // 装一个消费型 OnClickListener（不碰触摸事件，拖动照常），
                            // 点击时只把背景恢复成淡黄，既不切页也不留变色。
                            final View grpItem = item;
                            item.setOnClickListener(new View.OnClickListener() {
                                @Override public void onClick(View v) {
                                    // 点击组行/图标后，Via 的 t0 会在 300ms 后 setAlpha(0.5)，
                                    // 这里在多个时间点恢复背景，覆盖它。
                                    android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                                    Runnable restore = new Runnable() {
                                        @Override public void run() {
                                            try {
                                                grpItem.setBackgroundColor(0x22F5D76E);
                                                grpItem.setAlpha(1.0f);
                                            } catch (Throwable ignored) {}
                                        }
                                    };
                                    restore.run();
                                    h.postDelayed(restore, 100);
                                    h.postDelayed(restore, 320);
                                    h.postDelayed(restore, 500);
                                }
                            });
                            // 高频渲染路径不打日志（378次/次操作 → 卡顿）
                        } catch (Throwable t) { log("渲染异常: " + t); }
                    }
                });
    }

    private static Object invokeGet(View item, String method) {
        try { return item.getClass().getMethod(method).invoke(item); }
        catch (Throwable t) { return null; }
    }

    private static Bitmap folderIcon() {
        Bitmap b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(44); p.setTextAlign(Paint.Align.CENTER);
        c.drawText("📂", 32, 46, p);
        return b;
    }

    /** 锁定的标签组：📂 + 右下角🔒（与普通标签角标完全同参数，保证视觉一致） */
    private static Bitmap folderIconLocked() {
        Bitmap b = folderIcon();
        Canvas c = new Canvas(b);
        final int S = 64;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(26);
        p.setTextAlign(Paint.Align.CENTER);
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3f); p.setColor(0xFFFFFFFF);
        c.drawText("🔒", S - 12, S - 4, p);
        p.setStyle(Paint.Style.FILL);
        c.drawText("🔒", S - 12, S - 4, p);
        return b;
    }

    /** 两个 itemView 的重叠比例（相对被拖行高度） */
    private static float overlapRatio(Object dragHolder, Object targetHolder) {
        try {
            View a = itemViewOf(dragHolder);
            View b = itemViewOf(targetHolder);
            if (a == null || b == null) return 0f;
            int aTop = a.getTop(), aBottom = a.getBottom();
            int overlap = Math.min(aBottom, b.getBottom()) - Math.max(aTop, b.getTop());
            if (overlap <= 0) return 0f;
            int h = Math.max(1, aBottom - aTop);
            return Math.min(1f, overlap / (float) h);
        } catch (Throwable t) { return 0f; }
    }

    /** 找出正在被拖的那一行：ItemTouchHelper 拖动时会给它 translationY（或抬高 elevation） */
    private static Object findDraggingHolder() {
        try {
            if (LAST_L0 == null) return null;
            android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            if (!(rv instanceof android.view.ViewGroup)) return null;
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (Math.abs(c.getTranslationY()) > 2f || Math.abs(c.getTranslationX()) > 2f) {
                    if (HOLDER_BY_VIEW != null) {
                        Object hid = HOLDER_BY_VIEW.get(c);
                        if (hid != null) return hid;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 延迟强制重绑一次（让列表标题计数等立刻刷新） */
    private static void forceRebind(long delay) {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (LAST_L0 == null) return;
                        Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                        if (ad != null) notifyAdapter(ad);
                        // 不调 r3：forceRebind 只刷计数，不该播面板动画
                    } catch (Throwable ignored) {}
                }
            }, delay);
        } catch (Throwable ignored) {}
    }

    /** 给定正在拖的行 view，求它覆盖的组（重叠 >=1/4） */
    private static int folderUnderView(View dragV) {
        try {
            if (dragV == null || LAST_L0 == null) return -1;
            android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            if (!(rv instanceof android.view.ViewGroup)) return -1;
            int ty = (int) dragV.getTranslationY();
            int dTop = dragV.getTop() + ty, dBottom = dragV.getBottom() + ty;
            int dh = Math.max(1, dragV.getHeight());
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child == dragV) continue;
                Integer cid = FOLDER_ROW.get(child);
                if (cid == null || !isFolderId(cid)) continue;
                int cTop = child.getTop() + (int) child.getTranslationY();
                int cBottom = child.getBottom() + (int) child.getTranslationY();
                int overlap = Math.min(dBottom, cBottom) - Math.max(dTop, cTop);
                if (overlap <= 0) continue;
                if (overlap / (float) dh >= 0.2f) return cid;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    /** 当前拖动行覆盖到的组（重叠 >=1/4 才算），松手时用它判定是否归组 */
    private static int folderUnderPoint() {
        try {
            Object dh = DRAG_HOLDER;
            if (dh == null || LAST_L0 == null) return HOVER_GROUP;
            View dragV = itemViewOf(dh);
            android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            if (dragV == null || !(rv instanceof android.view.ViewGroup)) return HOVER_GROUP;
            int ty = (int) dragV.getTranslationY();
            int dTop = dragV.getTop() + ty, dBottom = dragV.getBottom() + ty;
            int dh2 = Math.max(1, dragV.getHeight());
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child == dragV) continue;
                Integer cid = FOLDER_ROW.get(child);
                if (cid == null || !isFolderId(cid)) continue;
                int cTop = child.getTop() + (int) child.getTranslationY();
                int cBottom = child.getBottom() + (int) child.getTranslationY();
                int overlap = Math.min(dBottom, cBottom) - Math.max(dTop, cTop);
                if (overlap <= 0) continue;
                if (overlap / (float) dh2 >= 0.25f) return cid;
            }
        } catch (Throwable ignored) {}
        return HOVER_GROUP;
    }

    /** 拖动期间持续采样：拖动行与哪一行重叠，重叠到 1/4 就进入候选 */
    private static void startHoverPolling() {
        if (HOVER_POLLING) return;
        HOVER_POLLING = true;
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (LAST_L0 == null) { HOVER_POLLING = false; return; }
                try {
                    if (DRAG_HOLDER == null) DRAG_HOLDER = findDraggingHolder();
                    if (DRAG_HOLDER == null) {
                        HOVER_GROUP = -1;
                        h.postDelayed(this, 80);
                        return;
                    }
                    View dragV = itemViewOf(DRAG_HOLDER);
                    android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
                    Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                    java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
                    if (dragV != null && rv instanceof android.view.ViewGroup && d != null) {
                        // 拖动中的行是"用 translationY 平移"的，getTop/getBottom 仍是原始位置，
                        // 必须加上位移量，否则要等它真正换位才检测得到（表现为"要整行盖住才震"）。
                        int ty = (int) dragV.getTranslationY();
                        int dTop = dragV.getTop() + ty;
                        int dBottom = dragV.getBottom() + ty;
                        int dh = Math.max(1, dragV.getHeight());
                        android.view.ViewGroup vg = (android.view.ViewGroup) rv;
                        int found = -1;
                        float bestRatio = 0f;
                        for (int i = 0; i < vg.getChildCount(); i++) {
                            View child = vg.getChildAt(i);
                            if (child == dragV) continue;
                            int cTop = child.getTop() + (int) child.getTranslationY();
                            int cBottom = child.getBottom() + (int) child.getTranslationY();
                            int overlap = Math.min(dBottom, cBottom) - Math.max(dTop, cTop);
                            if (overlap <= 0) continue;
                            float ratio = overlap / (float) dh;
                            Integer cid = FOLDER_ROW.get(child);
                            if (cid != null && isFolderId(cid) && ratio > bestRatio) {
                                bestRatio = ratio; found = cid;
                            }
                        }
                        if (found >= 0 && bestRatio >= 0.25f) {
                            HOVER_GROUP = found;
                            HIT_GROUP = found; HIT_AT = System.currentTimeMillis();
                            if (!IN_ZONE) {                       // 刚进入触发区 → 震一次
                                IN_ZONE = true;
                                try {
                                    View hv = itemViewOf(DRAG_HOLDER);
                                    if (hv != null) hv.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                                } catch (Throwable ignored) {}
                                log("进入触发区 组" + found + " 重叠" + String.format("%.2f", bestRatio) + "，震动");
                            }
                        } else {
                            HOVER_GROUP = -1;
                            IN_ZONE = false;                      // 退出触发区，下次再进才震
                        }
                    }
                } catch (Throwable ignored) {}
                h.postDelayed(this, 60);
            }
        }, 30);
    }

    /** 重叠稳定停留一段时间后震动，并把该组标记为"已提示可归组" */
    private static void armHaptic(final int gid, final Object dragHolder) {
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    if (HOVER_GROUP == gid && DRAG_SRC >= 0) {
                        ARMED_GROUP = gid;
                        try {
                            View hv = itemViewOf(dragHolder);
                            if (hv != null) hv.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                        } catch (Throwable ignored) {}
                        log("停留确认组 " + gid + "，震动提示可归组");
                    }
                }
            }, 180);
        } catch (Throwable ignored) {}
    }

    /** 按 id 取 url（从真实列表里找） */
    private static String urlOfId(int id) {
        try {
            if (LAST_P8 == null) return null;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null) return null;
            for (Object t : real) if (tabId(t) == id) return tabUrl(t);
        } catch (Throwable ignored) {}
        return null;
    }

    /** 保存成员 URL 列表（重启后 id 会变，只能靠 URL 认回来） */
    private static void saveMemberUrls(int gid, Set<Integer> members) {
        invalidateMembersCache();
        try {
            SharedPreferences p = sp();
            if (p == null) return;

            // UUID 版按成员顺序保留每个位置，两个标签可以打开同一个 URL。
            // 暂时无法读取时留空，避免拿重排前的旧 ID 或地址补位。
            if (uuidMode()) {
                StringBuilder ordered = new StringBuilder();
                int pos = 0;
                for (int mid : members) {
                    if (pos++ > 0) ordered.append((char) 1);
                    String url = urlOfId(mid);
                    if (url != null) ordered.append(url);
                }
                p.edit().putString("folder_member_urls_" + gid, ordered.toString()).apply();
                return;
            }

            // ★ 把旧记录读进来：有些标签的 URL 这一刻读不到（懒加载），
            //   如果直接用新算的结果覆盖，就会把好的 URL 记录冲成空
            //   → 组壳 payload 里成员为空 → dropEmptyShells 把组删掉（实测灾难）。
            java.util.Set<String> keep = new java.util.LinkedHashSet<String>();
            String old = p.getString("folder_member_urls_" + gid, "");
            if (old != null && !old.isEmpty()) {
                for (String u : old.split("\u0001")) if (u != null && !u.isEmpty()) keep.add(u);
            }

            int resolved = 0;
            for (int m : members) {
                String u = urlOfId(m);
                if (u == null) continue;
                resolved++;
                keep.add(u);
            }

            // 一个都没解析出来 → 完全不动旧记录（保住已有数据）
            if (resolved == 0 && !keep.isEmpty()) {
                log("saveMemberUrls gid=" + gid + " URL 全部读不到，保留旧记录 " + keep.size() + " 条");
                return;
            }
            // 保留的旧 URL 里，如果对应标签已不在组里，就剔掉
            if (resolved > 0) {
                java.util.Set<String> cur = new java.util.HashSet<String>();
                for (int m : members) {
                    String u = urlOfId(m);
                    if (u != null) cur.add(u);
                }
                if (!cur.isEmpty()) {
                    java.util.Set<String> merged = new java.util.LinkedHashSet<String>();
                    merged.addAll(cur);
                    for (String u : keep) if (cur.contains(u)) merged.add(u);
                    keep = merged;
                }
            }

            StringBuilder sb = new StringBuilder();
            for (String u : keep) { if (sb.length() > 0) sb.append('\u0001'); sb.append(u); }
            p.edit().putString("folder_member_urls_" + gid, sb.toString()).apply();
            log("saveMemberUrls gid=" + gid + " 成员=" + members.size() + " URL=" + keep.size());
        } catch (Throwable ignored) {}
    }

    /** 重启后按 URL 把成员 id 重新对应回来。
     *  ★ 极保守：只要还能对上就完全不动；只有在"当前成员一个都对不上"时才尝试重建。
     *  并且全局一对一分配（一个标签只能属于一个组），避免多个组抢同一个标签。 */
    private static void remapMembersByUrl() {
        try {
            Set<Integer> alive = aliveIds();
            if (alive == null) { log("成员重对应跳过：列表不可用"); return; }
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null || real.isEmpty()) return;
            SharedPreferences p = sp();
            if (p == null) return;

            // 全局已分配：组壳 + 各组现有成员
            Set<Integer> assigned = new HashSet<Integer>();
            for (int gid : folderIds()) { assigned.add(gid); assigned.addAll(membersOf(gid)); }

            for (int gid : folderIds()) {
                Set<Integer> cur = membersOf(gid);
                String raw = p.getString("folder_member_urls_" + gid, "");
                if (raw == null || raw.isEmpty()) continue;
                String[] urls = raw.split("\u0001");

                // 先看现有成员还能对上几个 URL（对得上就一个都不动）
                int matchedCur = 0;
                for (int m : cur) {
                    String u = urlOfId(m);
                    if (u == null) continue;
                    for (String x : urls) if (u.equals(x)) { matchedCur++; break; }
                }
                if (matchedCur >= cur.size() && !cur.isEmpty()) continue;   // 全部对得上 → 不动
                if (matchedCur > 0) { log("组" + gid + " 部分成员仍有效(" + matchedCur + "/" + cur.size() + ")，保守不动"); continue; }

                // 一个都对不上 → 按 URL 重建（严格一对一）
                Set<Integer> keep = new java.util.LinkedHashSet<Integer>();
                java.util.Set<String> usedUrl = new HashSet<String>();
                for (String u : urls) {
                    if (u == null || u.isEmpty() || usedUrl.contains(u)) continue;
                    int found = -1;
                    for (Object t : real) {
                        int tid = tabId(t);
                        if (tid < 0 || isFolderId(tid)) continue;
                        if (assigned.contains(tid)) continue;      // 已被任何组占用
                        if (!u.equals(tabUrl(t))) continue;
                        found = tid; break;
                    }
                    if (found >= 0) { keep.add(found); usedUrl.add(u); assigned.add(found); }
                }
                if (!keep.isEmpty() && !keep.equals(cur)) {
                    saveMembers(gid, keep);
                    log("组" + gid + " 按URL重建 " + cur + " -> " + keep);
                }
            }
        } catch (Throwable t) { log("remapMembersByUrl 失败: " + t); }
    }


    /** 某个标签对象在当前显示列表里的位置（-1 表示没有） */
    private static int adapterIndexOf(Object tab) {
        try {
            if (LAST_L0 == null || tab == null) return -1;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (ad == null) return -1;
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            if (d == null) return -1;
            for (int i = 0; i < d.size(); i++) if (d.get(i) == tab) return i;
            return -1;
        } catch (Throwable t) { return -1; }
    }

    /** 行高平滑变化：用于折叠/展开/释放成员时的显形动画 */
    private static void animateRowHeight(final View item, int from, final int to, long dur) {
        animateRowHeight(item, from, to, dur, null);
    }

    private static void animateRowHeight(final View item, int from, final int to, long dur,
                                         final Runnable onEnd) {
        try {
            android.view.ViewGroup.LayoutParams lp = item.getLayoutParams();
            if (lp == null) return;
            lp.height = from;
            item.setLayoutParams(lp);
            item.setVisibility(View.VISIBLE);
            android.animation.ValueAnimator va = android.animation.ValueAnimator.ofInt(from, to);
            va.setDuration(dur);
            va.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(android.animation.ValueAnimator a) {
                    try {
                        android.view.ViewGroup.LayoutParams l = item.getLayoutParams();
                        if (l == null) return;
                        l.height = (Integer) a.getAnimatedValue();
                        item.setLayoutParams(l);
                    } catch (Throwable ignored) {}
                }
            });
            if (onEnd != null) {
                va.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(android.animation.Animator a) {
                        try { onEnd.run(); } catch (Throwable ignored) {}
                    }
                });
            }
            va.start();
        } catch (Throwable t) {
            try {
                android.view.ViewGroup.LayoutParams l2 = item.getLayoutParams();
                if (l2 != null) { l2.height = to; item.setLayoutParams(l2); }
                item.setVisibility(View.VISIBLE);
            } catch (Throwable ignored) {}
        }
    }

    /** 在 ImageView 当前图标右下角叠加一个小🔒（保留原网页图标；统一 64x64 画布保证角标大小一致） */
    private static void addLockBadge(ImageView icon) {
        try {
            android.graphics.drawable.Drawable d = icon.getDrawable();
            // 统一画布尺寸：不同网站 favicon 原图大小不一，直接在上面画会导致🔒大小忽大忽小
            final int S = 64;
            Bitmap b = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            if (d != null) {
                android.graphics.Rect old = d.copyBounds();
                d.setBounds(0, 0, S, S);
                d.draw(c);
                d.setBounds(old);
            }
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setTextSize(26);
            p.setTextAlign(Paint.Align.CENTER);
            // 白描边让🔒在任何底色上都看得清
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3f); p.setColor(0xFFFFFFFF);
            c.drawText("🔒", S - 12, S - 4, p);
            p.setStyle(Paint.Style.FILL);
            c.drawText("🔒", S - 12, S - 4, p);
            icon.setImageBitmap(b);
        } catch (Throwable t) {
            icon.setImageBitmap(lockIcon());   // 兜底：整个换成锁
        }
    }

    private static Bitmap lockIcon() {
        Bitmap b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTextSize(52); p.setColor(0xFFFFCC00); p.setTextAlign(Paint.Align.CENTER);
        c.drawText("🔒", 32, 46, p);
        return b;
    }

    // ================= 组数据辅助（按 id） =================

    /** 纯读 SP 的成员集合（写路径专用）。
     *  ★ membersOf() 会优先用组壳 URL 里的 URL 列表算成员，
     *    但"刚加进来的成员"还没进 URL → 用 membersOf() 建 URL 会死锁（永远加不上）。
     *    所以重建 URL 时必须用这个纯 SP 版本。 */
    private static Set<Integer> membersOfSp(int id) {
        Set<Integer> out = new java.util.LinkedHashSet<Integer>();
        try {
            SharedPreferences p = sp();
            if (p == null) return out;
            String s = p.getString("folder_members_" + id, "");
            if (s != null && !s.isEmpty()) {
                for (String x : s.split("\\|")) {
                    try { out.add(Integer.parseInt(x.trim())); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static Set<Integer> membersOf(int id) {
        if(uuidMode()){
            if(!uuidReady)return new java.util.LinkedHashSet<Integer>();
            return membersOfSp(id);
        }
        // ★ 缓存命中直接返回（渲染路径高频调用，必须缓存）
        long now = System.currentTimeMillis();
        if (now - MEMBERS_CACHE_AT < MEMBERS_CACHE_TTL) {
            java.util.Set<Integer> cached = MEMBERS_CACHE.get(id);
            if (cached != null) return new java.util.LinkedHashSet<Integer>(cached);
        }
        Set<Integer> out = new java.util.LinkedHashSet<Integer>();
        SharedPreferences p = sp();
        if (p == null) return out;

        // ★ 空壳保护：名字是裸"标签组"且自己没有 member_urls 记录 → 不认任何成员。
        //   否则它会把别的组的成员"接管"过来（实测：裸名空壳抢走 X 组 5 个成员）。
        try {
            String myName = p.getString("folder_name_" + id, null);
            String myUrls = p.getString("folder_member_urls_" + id, null);
            if (isBareFolderName(myName) && (myUrls == null || myUrls.isEmpty())) {
                return out;
            }
        } catch (Throwable ignored) {}

        // ★★ 以 SP 的 folder_member_urls_ 为唯一权威：
        //   组壳 URL 里的 payload 会被 Via 覆盖（实测：写入 2 个成员，回读只剩 1 个），
        //   而 SP 是我们自己写的，稳定可靠。
        //   拿到成员 URL 集合后，去当前列表里按 URL 找对应标签 id（id 会变，URL 不会）。
        try {
            String raw = p.getString("folder_member_urls_" + id, null);
            if (raw != null && !raw.isEmpty()) {
                java.util.LinkedHashSet<String> urls = new java.util.LinkedHashSet<String>();
                for (String u : raw.split("\u0001")) {
                    if (u != null && !u.isEmpty()) urls.add(u);
                }
                if (!urls.isEmpty() && LAST_P8 != null) {
                    java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                    if (real != null && !real.isEmpty()) {
                        for (String mu : urls) {
                            for (Object t : real) {
                                int tid = tabId(t);
                                if (tid < 0 || tid == id) continue;
                                if (mu.equals(tabUrl(t))) { out.add(tid); break; }
                            }
                        }
                        // ★★ 补上"浏览后 URL 变化"的成员：
                        //   SP 的 folder_members_<gid> 记录的是本组成员 id（每组独立）。
                        //   成员浏览后 URL 变了，上面的 URL 匹配不到它 → 会误判出组。
                        //   这里把本组 SP id 里"仍存活、且没被别的组认领"的补进来。
                        //   ★ 必须排除已被其他组占有的 id，否则又会串组。
                        String idRaw2 = p.getString("folder_members_" + id, "");
                        if (idRaw2 != null && !idRaw2.isEmpty()) {
                            java.util.Set<Integer> claimedByOther = new java.util.HashSet<Integer>();
                            for (int og : folderIds()) {
                                if (og == id) continue;
                                String omRaw = p.getString("folder_members_" + og, "");
                                if (omRaw != null && !omRaw.isEmpty())
                                    for (String x : omRaw.split("\\|")) {
                                        try { claimedByOther.add(Integer.parseInt(x.trim())); } catch (Throwable ignored) {}
                                    }
                            }
                            for (String x : idRaw2.split("\\|")) {
                                try {
                                    int mid = Integer.parseInt(x.trim());
                                    if (mid < 0 || mid == id || claimedByOther.contains(mid)) continue;
                                    for (Object t : real) if (tabId(t) == mid) { out.add(mid); break; }
                                } catch (Throwable ignored) {}
                            }
                        }
                        // 不打日志：membersOf 在渲染路径上被调用成千上万次（实测 26792 次），
                        // 写日志会直接把主线程卡死。
                        if (!out.isEmpty()) {
                            MEMBERS_CACHE.put(id, new java.util.LinkedHashSet<Integer>(out));
                            MEMBERS_CACHE_AT = System.currentTimeMillis();
                            return out;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 兜底：SP 的 id 集合（可能因重启串组，但没有更好的信息）
        String s2 = p.getString("folder_members_" + id, "");
        if (s2 != null && !s2.isEmpty()) {
            for (String x : s2.split("\\|")) {
                try { out.add(Integer.parseInt(x.trim())); } catch (Throwable ignored) {}
            }
        }
        return out;
    }

    private static int memberCount(int id) { return membersOf(id).size(); }

    private static void saveMembers(int gid, Set<Integer> members) {
        invalidateMembersCache();
        try {
            SharedPreferences p = sp();
            if (p == null) return;
            // ★ 诊断：成员数变少时打印调用栈，定位"丢失组员"是谁写的。
            try {
                String prev = p.getString("folder_members_" + gid, "");
                int prevN = (prev == null || prev.isEmpty()) ? 0 : prev.split("\\|").length;
                int newN = members == null ? 0 : members.size();
                if (newN < prevN) {
                    log("⚠️ 成员减少 gid=" + gid + " " + prevN + "->" + newN
                        + " 旧=" + prev + " 新=" + members + trace(5));
                }
            } catch (Throwable ignored) {}
            StringBuilder sb = new StringBuilder();
            for (int x : members) { if (sb.length() > 0) sb.append('|'); sb.append(x); }
            p.edit().putString("folder_members_" + gid, sb.toString()).commit();
        queueUuid();
        } catch (Throwable t) { log("saveMembers 失败: " + t); }
    }

    /** 某个成员 id 属于哪个组（返回组 id，-1 表示不属于任何组） */
    private static int groupOfId(int memberId) {
        for (int gid : folderIds()) {
            if (membersOf(gid).contains(memberId)) return gid;
        }
        return -1;
    }

    private static boolean isCollapsed(int id) {
        SharedPreferences p = sp();
        if (p != null && p.contains("folder_collapsed_" + id)) {
            return p.getBoolean("folder_collapsed_" + id, false);
        }
        // ★ SP 里没有时，从组壳 URL 读（URL 是权威来源，不怕 SP 被清）
        try {
            String[] info = parseShellUrl(urlOfId(id));
            if (info != null && info.length > 2 && "1".equals(info[2])) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static void toggleCollapse(int id) {
        invalidateMembersCache();
        SharedPreferences p = sp();
        if (p == null) return;
        boolean willCollapse = !isCollapsed(id);
        log("标签组 " + id + (willCollapse ? " 折叠中" : " 展开中"));
        if (!willCollapse) {
            // ★ 展开：整理数据顺序 → 成员行直接恢复到正常高度 →
            //   让 RecyclerView 播自己的"变化动画"。
            //   不再自定义高度动画（多行同时从0变高会互相推挤，视觉上乱冒）。
            organizeMembersUnderGroup(id);
            expandRowsDirect(id);
            return;
        }
        // ★ 折叠：和展开一样用"落状态 + 全量重建"。
        //   逐行高度动画不可靠（动画被打断/行被复用 → 收不起来或没收全，
        //   要开关列表才正常）。重建后渲染逻辑看到 collapsed=true 会把
        //   成员行 height=0 + INVISIBLE，一定收得干净。
        collapseRowsDirect(id);
    }

    /** 只调整 adapter.d 里的顺序，把成员挪到组后面（不 notify）。
     *  用于折叠组加成员：成员不可见，不需要动画，但顺序必须对。 */
    private static int moveMemberDataOnly(int gid, int memberId) {
        try {
            if (LAST_L0 == null) return -1;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (ad == null) return -1;
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            if (d == null || d.size() < 2) return -1;

            int from = -1;
            for (int i = 0; i < d.size(); i++) {
                if (tabId(d.get(i)) == memberId) { from = i; break; }
            }
            if (from < 0) return -1;

            Object obj = d.remove(from);
            int gpos = -1;
            for (int i = 0; i < d.size(); i++) {
                if (tabId(d.get(i)) == gid) { gpos = i; break; }
            }
            if (gpos < 0) { d.add(from, obj); return -1; }

            java.util.Set<Integer> mem = membersOf(gid);
            int to = gpos + 1;
            while (to < d.size()) {
                int tid = tabId(d.get(to));
                if (tid >= 0 && mem != null && mem.contains(tid) && tid != memberId) to++;
                else break;
            }
            if (to > d.size()) to = d.size();
            d.add(to, obj);
            try { writeListInPlace(LAST_L0, "x0", d); } catch (Throwable ignored) {}
            return to;
        } catch (Throwable t) { log("moveMemberDataOnly 失败: " + t); return -1; }
    }

    /** 轮询等 RecyclerView 布局到位（成员行都在组下方）再播展开动画。
     *  标签多时布局慢，固定延时不可靠 → 会出现"最后一个向上展开"。 */
    private static void waitLayoutThenExpand(final int gid, final int tries) {
        try {
            android.view.View groupRow = findRowByTabId(gid);
            final java.util.List<android.view.View> rows = findMemberRows(gid);
            boolean ready = false;
            if (groupRow != null && !rows.isEmpty()) {
                int gy = groupRow.getTop();
                ready = true;
                for (android.view.View r : rows) {
                    if (r.getTop() < gy) { ready = false; break; }   // 还有成员在组上方
                }
            }
            if (ready) {
                if (tries > 0) log("布局到位 tries=" + tries + " 成员行=" + rows.size() + "，播展开动画");
                animateMemberHeights(gid, false);
                return;
            }
            if (tries >= 12) {                      // 最多等 ~480ms
                log("等布局超时 tries=" + tries + " 行=" + rows.size()
                    + " groupRow=" + (groupRow != null) + "，仍播动画");
                animateMemberHeights(gid, false);
                return;
            }
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { waitLayoutThenExpand(gid, tries + 1); }
            }, 40);
        } catch (Throwable t) { animateMemberHeights(gid, false); }
    }

    /** 把该组所有成员按"加入顺序"排到组后面（只改数据，不 notify）。 */
    private static void organizeMembersUnderGroup(int gid) {
        try {
            java.util.Set<Integer> mem = membersOf(gid);
            if (mem == null || mem.isEmpty()) return;
            int ok = 0;
            for (int m : mem) {
                int r = moveMemberDataOnly(gid, m);
                if (r >= 0) ok++;
            }
            log("展开前整理顺序 gid=" + gid + " 成员=" + mem + " 成功=" + ok);
        } catch (Throwable t) { log("organizeMembersUnderGroup 失败: " + t); }
    }

    /** 收纳：落折叠状态 + 全量重建（渲染逻辑会把成员行设成 0 高 + 不可见）。 */
    private static void collapseRowsDirect(final int gid) {
        try {
            // ★ 先播"成员行高度 → 0"的动画（逐帧改高度，RecyclerView 会自动重新布局，
            //   后面的行平滑上移 = 填位动画）。动画结束后再落状态 + 重建。
            final java.util.List<android.view.View> rows = findMemberRows(gid);
            if (rows.isEmpty()) {
                doCollapseCommit(gid);
                return;
            }
            // 按 top 从上到下排序，视觉上更自然
            java.util.Collections.sort(rows, new java.util.Comparator<android.view.View>() {
                @Override public int compare(android.view.View a, android.view.View b) {
                    return a.getTop() - b.getTop();
                }
            });
            final int total = rows.size();
            final int[] done = {0};
            for (final android.view.View row : rows) {
                try {
                    android.view.ViewGroup.LayoutParams lp = row.getLayoutParams();
                    int curH = (lp != null && lp.height > 0) ? lp.height : rowDefaultHeight(row);
                    if (!ORIG_H.containsKey(row)) ORIG_H.put(row, curH);
                    animateRowHeight(row, curH, 0, 180, new Runnable() {
                        @Override public void run() {
                            done[0]++;
                            if (done[0] >= total) doCollapseCommit(gid);
                        }
                    });
                } catch (Throwable t) {
                    done[0]++;
                    if (done[0] >= total) doCollapseCommit(gid);
                }
            }
            log("收纳动画 gid=" + gid + " 行数=" + total);
        } catch (Throwable t) { log("collapseRowsDirect 失败: " + t); doCollapseCommit(gid); }
    }

    /** 展开动画：成员行高度 0 → 正常，按 top 从上到下错开播放。
     *  必须在重建完成、行已绑定之后调用。 */
    private static void playExpandAnimation(final int gid) {
        try {
            final java.util.List<android.view.View> rows = findMemberRows(gid);
            if (rows.isEmpty()) { log("展开动画跳过：没有可见成员行"); return; }
            java.util.Collections.sort(rows, new java.util.Comparator<android.view.View>() {
                @Override public int compare(android.view.View a, android.view.View b) {
                    return a.getTop() - b.getTop();
                }
            });
            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            // ★ 用 translationY + alpha 做"从组的位置滑下来"的视觉动画，
            //   不改 height（改 height 会触发 RecyclerView 重新布局，
            //   屏幕外的行会跟不上，出现"两段展开"）。
            final android.view.View groupRow = findRowByTabId(gid);
            final int groupBottom = (groupRow != null) ? groupRow.getBottom() : 0;
            for (int i = 0; i < rows.size(); i++) {
                final android.view.View row = rows.get(i);
                final int delay = i * 25;
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            android.view.ViewGroup.LayoutParams lp = row.getLayoutParams();
                            if (lp != null) {
                                lp.height = rowDefaultHeight(row);   // 高度立刻到位
                                row.setLayoutParams(lp);
                            }
                            row.setVisibility(android.view.View.VISIBLE);
                            // 起始位置：贴到组的底部，往上偏移一点，然后滑到位
                            int startOffset = Math.max(0, groupBottom - row.getTop());
                            row.setTranslationY(-startOffset);
                            row.setAlpha(0.2f);
                            row.animate()
                               .translationY(0f)
                               .alpha(1f)
                               .setDuration(200)
                               .setInterpolator(new android.view.animation.DecelerateInterpolator())
                               .start();
                        } catch (Throwable ignored) {}
                    }
                }, delay);
            }
            log("展开动画 gid=" + gid + " 可见行=" + rows.size()
                + " 成员总数=" + membersOf(gid).size());
            // 收尾：清标记（不重绑，避免闪）
            try {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() {
                        if (EXPANDING_GID == gid) EXPANDING_GID = -1;
                        for (android.view.View row : rows) {
                            try {
                                row.setTranslationY(0f);
                                row.setAlpha(1f);
                            } catch (Throwable ignored) {}
                        }
                    }
                }, rows.size() * 25 + 260);
            } catch (Throwable ignored) {}
        } catch (Throwable t) { log("playExpandAnimation 失败: " + t); }
    }

    /** 收纳的收尾：落状态 + 全量重建（保证一定收干净）。 */
    private static void doCollapseCommit(final int gid) {
        try {
            COLLAPSE_ANIM_UNTIL = System.currentTimeMillis() + 600;   // 允许这次折叠播收缩动画
            SharedPreferences p = sp();
            if (p != null) p.edit().putBoolean("folder_collapsed_" + gid, true).commit(); queueUuid();
            invalidateMembersCache();
            VISIBLE_COUNT_AT = 0L;
            FOLDER_IDS_AT = 0L;
            syncShellUrl(gid);
            try {
                if (LAST_L0 != null) {
                    Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                    if (ad != null) notifyAdapter(ad);
                }
            } catch (Throwable t) { log("收纳 notify 失败: " + t); }
            // 先让 Via 的 r3 播一次收缩动画（COLLAPSE_ANIM_UNTIL 窗口内会放行）
            try {
                if (LAST_L0 != null) XposedHelpers.callMethod(LAST_L0, "n3");
            } catch (Throwable ignored) {}
            // ★ 动画各阶段都同步一次高度（用户要求）：动画中/动画后多次校准，
            //   确保两个组折叠时高度也准确（不足或偏高都能纠正）。
            final android.os.Handler hh = new android.os.Handler(android.os.Looper.getMainLooper());
            hh.postDelayed(new Runnable() { @Override public void run() { applyPanelHeight("收纳后300"); } }, 300);
            hh.postDelayed(new Runnable() { @Override public void run() { applyPanelHeight("收纳后600"); } }, 600);
            hh.postDelayed(new Runnable() { @Override public void run() { applyPanelHeight("收纳后900"); } }, 900);
            // ★ 收纳后强制 RecyclerView 重新绑定+布局，让折叠成员行真正隐藏
            hh.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (LAST_L0 == null) return;
                        Object rv = XposedHelpers.getObjectField(LAST_L0, "t0");
                        Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                        if (ad != null) notifyAdapter(ad);
                        if (rv instanceof android.view.View) {
                            ((android.view.View) rv).requestLayout();
                            log("收纳后强制 requestLayout");
                        }
                    } catch (Throwable ignored) {}
                }
            }, 350);
            log("收纳完成(重建) gid=" + gid);
        } catch (Throwable t) { log("doCollapseCommit 失败: " + t); }
    }

    /** 展开：成员行直接恢复到正常高度（不做自定义动画），
     *  并用 notifyItemRangeChanged 让 RecyclerView 播它自己的变化动画。 */
    private static void expandRowsDirect(final int gid) {
        try {
            // ★ 展开 = 数据顺序整理 + 落状态 + 全量重建。
            //   顺序一变，必须让 RecyclerView 完整重建（notifyDataSetChanged），
            //   用 notifyItemRangeChanged 会导致"组自己上移然后消失"（实测）。
            //   渲染逻辑看到 collapsed=false 会自动把高度恢复成正常，不需要手动设。
            organizeMembersUnderGroup(gid);

            SharedPreferences p = sp();
            if (p != null) p.edit().putBoolean("folder_collapsed_" + gid, false).commit(); queueUuid();
            // ★ 折叠状态变了 → 清所有缓存，否则 l3() 还按折叠状态算高度（展开后矮一行）
            invalidateMembersCache();
            VISIBLE_COUNT_AT = 0L;
            FOLDER_IDS_AT = 0L;

            // ★ 重建前先标记"正在展开"：渲染层会把成员行高度设成 0，
            //   这样不会先闪一下完整高度。
            EXPANDING_GID = gid;
            try {
                if (LAST_L0 != null) {
                    Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                    if (ad != null) notifyAdapter(ad);
                }
            } catch (Throwable t) { log("展开 notify 失败: " + t); }

            expandPanelHeight();   // ★ 立即长高（绕过 r3 只收缩的限制）
            log("展开完成(重建) gid=" + gid);

            // ★ 重建完成后播"成员行从 0 长到正常高度"的动画。
            try {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() {
                        playExpandAnimation(gid);
                        // ★ 立即滚到顶部（滚到顶不依赖行高，越早越自然）
                        scrollToGroup(gid);
                        // ★ 展开动画播完后，成员行已是正常高度，
                        //   此刻再算一次面板高度才会跟着变高（之前算太早，按折叠状态算的）。
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override public void run() {
                                expandPanelHeight();
                                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                                    @Override public void run() {
                                        applyPanelHeight("展开后600");
                                    }
                                }, 320);
                            }
                        }, 280);
                    }
                }, 60);
            } catch (Throwable ignored) {}

            // ★ syncShellUrl 延后执行：它要生成 hash + 写文件 + 校验回读，
            //   在展开的关键帧做会明显卡顿（实测）。折叠状态已写 SP，晚一点同步无害。
            try {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() { syncShellUrl(gid); }
                }, 400);
            } catch (Throwable ignored) {}
        } catch (Throwable t) { log("expandRowsDirect 失败: " + t); }
    }

    /** 折叠/展开：对成员行播高度动画（逐帧），动画结束后再落折叠状态。 */
    private static void animateMemberHeights(final int gid, final boolean collapse) {
        try {
            final java.util.List<android.view.View> rows = findMemberRows(gid);
            final long DUR = 200;
            if (!collapse) {
                // ★ 展开：折叠时所有成员 height=0，全都堆在同一位置（top 相同）。
                //   同时变高会从同一点往外挤 → 视觉上"向上展开"、最后一个乱跳。
                //   改成按 top 从上到下依次错开播动画，每行先在位再展开。
                java.util.Collections.sort(rows, new java.util.Comparator<android.view.View>() {
                    @Override public int compare(android.view.View a, android.view.View b) {
                        return a.getTop() - b.getTop();
                    }
                });
            }
            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            for (int i = 0; i < rows.size(); i++) {
                final android.view.View row = rows.get(i);
                final int delay = collapse ? 0 : i * 35;      // 展开时逐行错开
                h.postDelayed(new Runnable() {
                    @Override public void run() {
                        try {
                            android.view.ViewGroup.LayoutParams lp = row.getLayoutParams();
                            if (lp == null) return;
                            int targetH = rowDefaultHeight(row);
                            if (collapse) {
                                int curH = (lp.height > 0) ? lp.height : targetH;
                                if (!ORIG_H.containsKey(row)) ORIG_H.put(row, curH);
                                animateRowHeight(row, curH, 0, DUR, new Runnable() {
                                    @Override public void run() {
                                        try {
                                            android.view.ViewGroup.LayoutParams l2 = row.getLayoutParams();
                                            if (l2 != null) { l2.height = 0; row.setLayoutParams(l2); }
                                            row.setVisibility(android.view.View.INVISIBLE);
                                        } catch (Throwable ignored) {}
                                    }
                                });
                            } else {
                                row.setVisibility(android.view.View.VISIBLE);
                                row.setAlpha(1f);
                                // ★ 清掉拖动残留的位移，否则会"冒上去"
                                if (row.getTranslationY() != 0f) row.setTranslationY(0f);
                                if (row.getScaleX() != 1f) row.setScaleX(1f);
                                ORIG_H.remove(row);

                                // ★ 如果这一行还在组【上方】（从上面拖进来，数据已挪到组后
                                //   但 RecyclerView 布局还没跟上），绝不播动画：
                                //   直接设成目标高度，位置交给布局。
                                android.view.View gr = findRowByTabId(gid);
                                int gy = (gr != null) ? gr.getTop() : -1;
                                boolean aboveGroup = (gy > 0) && (row.getTop() < gy);
                                int curNow = (lp.height > 0) ? lp.height : 0;
                                if (aboveGroup || curNow >= targetH) {
                                    lp.height = targetH;
                                    row.setLayoutParams(lp);
                                    if (aboveGroup) log("展开跳过动画(在组上方) top=" + row.getTop() + " gy=" + gy);
                                } else {
                                    animateRowHeight(row, curNow, targetH, DUR);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }, delay);
            }
            log("成员高度动画 gid=" + gid + " 行数=" + rows.size() + " 折叠=" + collapse);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        SharedPreferences p2 = sp();
                        if (p2 != null) {
                            p2.edit().putBoolean("folder_collapsed_" + gid, collapse).commit();
                        }
                        syncShellUrl(gid);
                        recountPanelHeight();
                    } catch (Throwable ignored) {}
                }
            }, DUR + (collapse ? 0 : rows.size() * 35));
        } catch (Throwable t) { log("animateMemberHeights 失败: " + t); }
    }

    /** RecyclerView.ViewHolder 的标准字段 itemView（Via 的 holder 是 w5.g，继承 d0）。 */
    private static Object holderItemView(Object holder) {
        if (holder == null) return null;
        try { return XposedHelpers.getObjectField(holder, "itemView"); } catch (Throwable ignored) {}
        try { return XposedHelpers.getObjectField(holder, "a"); } catch (Throwable ignored) {}
        return null;
    }

    /** 按 tab id 找当前屏幕上真正显示的行 */
    private static android.view.View findRowByTabId(int wantedId) {
        try {
            android.view.View rv = null;
            try { if (LAST_L0 != null) rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0"); }
            catch (Throwable ignored) {}
            if (!(rv instanceof android.view.ViewGroup)) return null;
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.view.View child = vg.getChildAt(i);
                if (child == null) continue;
                Object holder = HOLDER_BY_VIEW.get(child);
                if (holder == null) continue;
                Integer tid = HOLDER_ID.get(holder);
                if (tid != null && tid == wantedId) return child;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 找某组所有成员的"当前屏幕上真正显示的行"。
     *  ★ 必须遍历 RecyclerView 的子 view，不能遍历 HOLDER_ID：
     *    HOLDER_ID 只增不减（累积上百个已回收的 holder），
     *    拿它做动画会对一堆不在屏幕上的 view 生效 → 别的标签跟着乱跳。 */
    private static java.util.List<android.view.View> findMemberRows(int gid) {
        java.util.List<android.view.View> out = new java.util.ArrayList<android.view.View>();
        try {
            java.util.Set<Integer> mem = membersOf(gid);
            if (mem == null || mem.isEmpty()) return out;
            android.view.View rv = null;
            try { if (LAST_L0 != null) rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0"); }
            catch (Throwable ignored) {}
            if (rv == null || !(rv instanceof android.view.ViewGroup)) return out;
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.view.View child = vg.getChildAt(i);
                if (child == null) continue;
                Integer tid = null;
                try {
                    Object holder = HOLDER_BY_VIEW.get(child);
                    if (holder != null) tid = HOLDER_ID.get(holder);
                } catch (Throwable ignored) {}
                if (tid == null) continue;
                if (mem.contains(tid)) out.add(child);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** 展开时把列表滚到该组位置（尽量靠上） */
    private static void scrollToGroup(final int gid) {
        try {
            if (LAST_L0 == null) return;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try {
                        android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
                        if (!(rv instanceof android.view.ViewGroup)) return;
                        android.view.ViewGroup vg = (android.view.ViewGroup) rv;
                        // ★ 不用混淆的 scrollToPosition：直接遍历可见行，
                        //   用 FOLDER_ROW 找到组 gid 对应的 View，量它的 top 一次 scrollBy 到位。
                        android.view.View groupView = null;
                        for (int i = 0; i < vg.getChildCount(); i++) {
                            android.view.View child = vg.getChildAt(i);
                            // 先查 FOLDER_ROW，再查 HOLDER_ID（两个映射都试）
                            Integer g = FOLDER_ROW.get(child);
                            if (g == null) {
                                Object holder = HOLDER_BY_VIEW.get(child);
                                if (holder != null) g = HOLDER_ID.get(holder);
                            }
                            if (g != null && g == gid) { groupView = child; break; }
                        }
                        if (groupView == null) {
                            // 组行View找不到（可能被 GONE/在屏幕外）：直接滚到列表顶部，
                            // 用户展开的通常就是当前可见的组，滚到顶即可看到它。
                            rv.scrollBy(0, -100000);
                            log("展开聚焦：组行View未找到，滚到顶部 gid=" + gid);
                            return;
                        }
                        // groupView.getTop() 是相对 RecyclerView 的像素偏移；
                        // scrollBy(0, top) 会把这一行滚到 RecyclerView 顶端。
                        int top = groupView.getTop();
                        log("展开聚焦 gid=" + gid + " rowTop=" + top + " scrollBy");
                        if (top != 0) rv.scrollBy(0, top);
                    } catch (Throwable t) { log("展开聚焦失败: " + t); }
                }
            });
        } catch (Throwable ignored) {}
    }

    // ================= 长按菜单：设为标签组 / 组菜单 =================

    private void hookMenu(ClassLoader cl) {
        final Class<?> itemCls = XposedHelpers.findClass("ds1", cl);
        final Class<?> menuItemCls2 = XposedHelpers.findClass("com.tuyafeng.support.dialog.a$a", cl);
        XposedHelpers.findAndHookMethod("com.tuyafeng.support.dialog.a", cl, "I",
                java.util.List.class, menuItemCls2, new XC_MethodHook() {
                    @Override
                    @SuppressWarnings("unchecked")
                    protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            final String url = CURRENT_URL.get();
                            final int fid = PENDING_FOLDER_ID;
                            log("菜单D() url=" + url + " fid=" + fid);
                            if (url == null) return;
                            java.util.List list = (java.util.List) p.args[0];
                            final Object origin = p.args[1];   // 7.6: com.tuyafeng.support.dialog.a$h

                            // 记录每个插入项的 position 与 id，用于点击判定与位置回移
                            final java.util.List<Integer> ourIds = new java.util.ArrayList<Integer>();
                            final java.util.List<Integer> ourPos = new java.util.ArrayList<Integer>();

                            if (fid >= 0 && isFolderId(fid)) {
                                // 标签组：重命名 / 锁定整组 / 解散组
                                boolean glocked = isGroupLocked(fid);
                                ourPos.add(list.size()); ourIds.add(MENU_RENAME_GROUP);
                                list.add(XposedHelpers.newInstance(itemCls, MENU_RENAME_GROUP, "✏️ 重命名标签组"));
                                ourPos.add(list.size()); ourIds.add(glocked ? MENU_UNLOCK_GROUP : MENU_LOCK_GROUP);
                                list.add(XposedHelpers.newInstance(itemCls, glocked ? MENU_UNLOCK_GROUP : MENU_LOCK_GROUP,
                                        glocked ? "🔓 解锁整组" : "🔒 锁定整组"));
                                ourPos.add(list.size()); ourIds.add(MENU_DISSOLVE_GROUP);
                                list.add(XposedHelpers.newInstance(itemCls, MENU_DISSOLVE_GROUP, "🗑 解散组"));
                            } else {
                                // 普通标签：锁定/解锁 + (成员可离开组) + 设为标签组
                                int tid = fid;   // PENDING_FOLDER_ID 是长按记录的标签 id
                                boolean tlocked = tid >= 0 && isLocked(tid);
                                int ownerG = tid >= 0 ? groupOfId(tid) : -1;
                                if (ownerG >= 0) {
                                    // 已在组内：只给"离开标签组"
                                    ourPos.add(list.size()); ourIds.add(MENU_LEAVE_GROUP);
                                    list.add(XposedHelpers.newInstance(itemCls, MENU_LEAVE_GROUP, "↩️ 离开标签组"));
                                } else {
                                    // 未在组内：先"添加到标签组"，再"锁定标签页"（位置已交换）
                                    ourPos.add(list.size()); ourIds.add(MENU_MAKE_FOLDER);
                                    list.add(XposedHelpers.newInstance(itemCls, MENU_MAKE_FOLDER, "📁 添加到标签组"));
                                }
                                ourPos.add(list.size()); ourIds.add(tlocked ? MENU_UNLOCK_TAB : MENU_LOCK_TAB);
                                list.add(XposedHelpers.newInstance(itemCls,
                                        tlocked ? MENU_UNLOCK_TAB : MENU_LOCK_TAB,
                                        tlocked ? "🔓 解锁标签页" : "🔒 锁定标签页"));
                            }

                            final int ourCount = ourIds.size();
                            // ★ 动态代理：7.6 的监听器是 a$h，方法 signature = void a(View,int,long)
                            //   j(long) 是菜单项 id，i(int) 是 position
                            p.args[1] = java.lang.reflect.Proxy.newProxyInstance(
                                    menuItemCls2.getClassLoader(),
                                    new Class<?>[]{menuItemCls2},
                                    new java.lang.reflect.InvocationHandler() {
                                @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                                    try {
                                        if ("a".equals(method.getName()) && args != null && args.length >= 3) {
                                            View v = (View) args[0];
                                            int position = (Integer) args[1];
                                            long id = (Long) args[2];
                                            log("菜单点击 position=" + position + " id=" + id);
                                            for (int i = 0; i < ourCount; i++) {
                                                if (id == ourIds.get(i) || position == ourPos.get(i)) {
                                                    if (id == MENU_MAKE_FOLDER) { makeFolderFromCurrent(); return null; }
                                                    if (id == MENU_LOCK_TAB || id == MENU_UNLOCK_TAB) {
                                                        toggleLockTab(fid, id == MENU_LOCK_TAB); return null;
                                                    }
                                                    if (id == MENU_LEAVE_GROUP) { leaveGroup(fid); return null; }
                                                    if (id == MENU_RENAME_GROUP) { renameGroup(fid, appCtx); return null; }
                                                    if (id == MENU_LOCK_GROUP) { lockGroup(fid, true); return null; }
                                                    if (id == MENU_UNLOCK_GROUP) { lockGroup(fid, false); return null; }
                                                    if (id == MENU_DISSOLVE_GROUP) { dissolveGroup(fid); return null; }
                                                }
                                            }
                                            // 位置回移
                                            for (int i = 0; i < ourCount; i++) if (position > ourPos.get(i)) position--;
                                            if (origin != null) {
                                                java.lang.reflect.Method om = origin.getClass().getMethod("a", View.class, int.class, long.class);
                                                om.invoke(origin, v, position, id);
                                            }
                                        }
                                    } catch (Throwable t) { log("菜单代理异常: " + t); }
                                    return null;
                                }
                            });
                        } catch (Throwable t) { log("菜单hook异常: " + t); }
                    }
                });
        // 长按菜单组装点 d8.l0.r3 记录当前标签 url 与 id
        XposedHelpers.findAndHookMethod("fb3", cl, "m3", View.class,
                XposedHelpers.findClass("d5", cl), int.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        String u = tabUrl(p.args[1]);
                        CURRENT_URL.set(u);
                        PENDING_FOLDER_URL = u;
                        PENDING_FOLDER_ID = tabId(p.args[1]);
                        // 顺便记录 p8：l0.y0(q4$i) -> q4$i.a -> q4.o0
                        try {
                            Object cb = XposedHelpers.getObjectField(p.thisObject, "y0");
                            Object q4 = XposedHelpers.getObjectField(cb, "a");
                            Object p8 = XposedHelpers.getObjectField(q4, "o0");
                            if (p8 != null) LAST_P8 = p8;
                        } catch (Throwable ignored) {}
                        log("q3 长按标签 url=" + u + " id=" + PENDING_FOLDER_ID);
                    }
                    @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                        CURRENT_URL.remove();
                    }
                });
    }

    /** 彻底清掉一个组的全部记录（组壳被删/整组撤掉时调用），成员标签本身保留 */
    private static void clearGroupState(int gid) {
        try {
            SharedPreferences p = sp();
            if (p == null) return;
            Set<Integer> f = folderIds();
            f.remove(gid);
            saveFolderIds(f);
            Set<Integer> lk = lockedIds();
            lk.remove(gid);
            saveLockedIds(lk);
            p.edit()
                .remove("folder_name_" + gid)
                .remove("folder_members_" + gid)
                .remove("folder_collapsed_" + gid)
                .remove("folder_url_" + gid)
                .remove("folder_index_" + gid)
                .remove("folder_member_urls_" + gid)
                .apply();
            // ★ 必须把 order_ids 里的这个 id 剔掉！
            //   否则显示层重排按它排序，而已删 id 会被 Via 复用 → 顺序错乱，
            //   表现为"删除组后成员位置跳了"、"紧接着建组打不开列表"。
            try {
                String oi = p.getString("order_ids", "");
                if (oi != null && !oi.isEmpty()) {
                    StringBuilder nb = new StringBuilder();
                    for (String x : oi.split("\\|")) {
                        if (x.isEmpty()) continue;
                        try { if (Integer.parseInt(x) == gid) continue; } catch (Throwable ignored) {}
                        if (nb.length() > 0) nb.append('|');
                        nb.append(x);
                    }
                    p.edit().putString("order_ids", nb.toString()).commit();
                }
            } catch (Throwable ignored) {}
            log("已清除组状态 gid=" + gid);
        } catch (Throwable t) { log("clearGroupState 失败: " + t); }
    }

    /** 成员离开组：只是解除归属，标签本身保留 */
    private static void leaveGroup(int memberId) {
        invalidateMembersCache();
        try {
            int gid = groupOfId(memberId);
            if (gid < 0) return;
            Set<Integer> m = membersOf(gid);
            m.remove(memberId);
            saveMembers(gid, m);
            saveMemberUrls(gid, m);
            NEED_STRUCT_REFRESH = true;
            syncShellUrl(gid);
            log("标签 " + memberId + " 离开组 " + gid);
            try { Toast.makeText(appCtx, "↩️ 已离开标签组", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
            refresh();
            forceRebind(120);   // 计数立刻更新
        } catch (Throwable t) { log("leaveGroup 失败: " + t); }
    }

    /** 普通标签锁定/解锁（按 id） */
    private static void toggleLockTab(int id, boolean lock) {
        if (id < 0) return;
        Set<Integer> s = lockedIds();
        if (lock) s.add(id); else s.remove(id);
        saveLockedIds(s);
        log("标签" + (lock ? "已锁定" : "已解锁") + " id=" + id);
        try { Toast.makeText(appCtx, lock ? "🔒 标签已锁定" : "🔓 标签已解锁", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        refresh();
        forceRebind(120);   // ★ 锁图标由渲染层按 isLocked 绘制，必须重绑才即时显示/消失
    }

    /** 结束一次建组流程：复位锁与抑制标记（任何路径都必须调用，否则后续建组会被当作重复请求） */
    private static void endCreation() {
        CREATING_GROUP = false;
        // ★ 不清 CREATING_SHELL：建组完成后面板收起可能还要几十毫秒才来，
        //   清早了抑制就失效 → 列表被收起（用户实测）。让窗口自然过期即可。
        SHELL_SUPPRESS_UNTIL = System.currentTimeMillis() + 1500;
        PENDING_FOLDER_URL = null;
        PENDING_FOLDER_ID = -1;
    }

    /** 组壳 URL 前缀：改用「文件 URL」。
     *  data: URL 太长，Via 建 WebView 后 getUrl() 会返回实际加载地址，
     *  data 加载失败就退回 homepage → 组身份丢失（表现为组名变 null、组变普通页）。
     *  改成写一个本地小文件，URL 短且加载可靠。 */
    private static final String SHELL_PREFIX = "file://";
    /** 组壳 URL 里的标记，用来识别"这行是标签组" */
    private static final String SHELL_MARK = "vtm-group";

    /** 构造组壳 URL：把组名和成员 URL 列表编码进 HTML 内容里。
     *  这样组信息跟着标签本身走，重启/换 id 都不会丢。 */
    private static String buildShellUrl(int gid, int firstMemberId) {
        return buildShellUrl(gid, firstMemberId, null);
    }

    /** 带显式组名（建组时用，避免 SP 时序问题把真名丢掉） */
    private static String buildShellUrl(int gid, int firstMemberId, String explicitName) {
        try {
            String name = explicitName;
            if (name == null || name.isEmpty()) name = (gid >= 0 ? folderName(gid) : null);
            // ★ 绝不降级名字：解析不到时，先试 URL 里已有的旧名，最后才用默认名。
            //   否则 syncShellUrl 会把"标签组1"覆盖成"标签组"。
            if ((name == null || name.isEmpty()) && gid >= 0) {
                try {
                    String[] old = parseShellUrl(urlOfId(gid));
                    if (old != null && old.length > 0 && old[0] != null && !old[0].isEmpty()) {
                        name = old[0];
                    }
                } catch (Throwable ignored) {}
            }
            // ★ 绝不用裸"标签组"！必须带编号，否则空壳会和新组撞名
            //   （实测：裸名空壳抢走了 X 组的 5 个成员）。
            if (name == null || name.isEmpty()) {
                name = nextFolderName();
                log("buildShellUrl gid=" + gid + " 名字缺失，分配 " + name);
            }
            StringBuilder members = new StringBuilder();
            if (gid >= 0) {
                // ★★ 直接用 SP 里存的 member_urls，不重新按 id 取 URL！
                //   urlOfId(m) 在某些时刻会返回 null（懒加载），导致 payload 缺成员
                //   → 重启后组成员丢失（实测反复出现）。
                //   member_urls_ 是"成员是谁"的唯一权威记录。
                SharedPreferences p0 = sp();
                String storedUrls = (p0 == null) ? null : p0.getString("folder_member_urls_" + gid, null);
                if (storedUrls != null && !storedUrls.isEmpty()) {
                    members.append(storedUrls);
                } else {
                    // 没有 URL 记录时才退回按 id 解析
                    boolean first = true;
                    for (int m : membersOfSp(gid)) {
                        String u = urlOfId(m);
                        if (u == null) continue;
                        if (!first) members.append('\u0001');
                        members.append(u);
                        first = false;
                    }
                }
            } else {
                String u = urlOfId(firstMemberId);
                if (u != null) members.append(u);
            }
            // 第 3 段：折叠状态（1=折叠 0=展开）。放进 URL 后不再怕 SP 被清。
            String collapsedFlag = (gid >= 0 && isCollapsed(gid)) ? "1" : "0";
            String payload = name + "\u0002" + members + "\u0002" + collapsedFlag;
            String b64 = android.util.Base64.encodeToString(
                    payload.getBytes("UTF-8"),
                    android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
            String html = "<html><head><meta charset=\"utf-8\"><title>" + escapeHtml(name) + "</title></head>"
                    + "<body style=\"margin:0;padding:16px;font-family:sans-serif;color:#888;"
                    + "background:transparent\"><h3 style=\"margin:0 0 8px\">📂 " + escapeHtml(name) + "</h3>"
                    + "<p style=\"font-size:13px;line-height:1.6\">这是 ViaTabMaster 的标签组容器页。<br>"
                    + "组内标签：" + (members.length() == 0 ? 0 : members.toString().split("\\u0001", -1).length) + " 个</p>"
                    + "<p style=\"font-size:12px;color:#aaa\">" + SHELL_MARK + ":" + b64 + "</p>"
                    + "</body></html>";
            // ★ 用 about:blank#payload：
            //   · about:blank 是 Via 原生空白页，加载必成功 → 不会被重置成 homepage
            //   · 不依赖文件（files 目录被清理就走失，导致"重启丢组"）
            //   · URL 短（只有 base64），不会因为 data: 太长而加载失败
            // ★ 回到 file:// 方案：about:blank?xxx 会被 Via 当作标题显示成乱码。
            //   组名的权威来源是 SP（folder_name_<id>），URL 只是"这行是组壳"的标记
            //   + 兜底恢复。文件名用 payload 保证重启后能靠 URL 找回成员。
            java.io.File dir = null;
            try { if (appCtx != null) dir = appCtx.getFilesDir(); } catch (Throwable ignored) {}
            if (dir == null) return "about:blank";

            // ★★ 文件名必须短！之前直接把 base64 当文件名，
            //   成员一多就超过 Linux 的 255 字节上限 →
            //   ENAMETOOLONG → 文件写不进去 → Via 重启加载失败 → 丢组。
            //   现在文件名用固定长度的哈希，payload 存进文件内容。
            String key = shortHash(payload);
            java.io.File f = new java.io.File(dir, "vtm_" + key + ".html");
            String body = "<html><head><meta charset=\"utf-8\"><title>" + escapeHtml(name) + "</title>"
                    + "<meta name=\"vtm\" content=\"" + b64 + "\"></head>"
                    + "<body style=\"margin:0;padding:16px;font-family:sans-serif;color:#888\">"
                    + "<p style=\"font-size:12px;color:#aaa\">" + SHELL_MARK + ":" + b64 + "</p>"
                    + "</body></html>";
            try {
                java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                try { fo.write(body.getBytes("UTF-8")); } finally { fo.close(); }
            } catch (Throwable t) { log("写组壳文件失败: " + t); }
            // 同时把 key->payload 记进 SP，重启后不依赖读文件也能恢复
            try {
                SharedPreferences pp = sp();
                if (pp != null) pp.edit().putString("shell_payload_" + key, b64).apply();
            } catch (Throwable ignored) {}
            return "file://" + f.getAbsolutePath();
        } catch (Throwable t) { log("buildShellUrl 失败: " + t); return "about:blank"; }
    }

    /** 从组壳文件里读出 payload（base64）。文件格式：<meta name="vtm" content="xxx"> 或 vtm-group:xxx */
    private static String readPayloadFromFile(String key) {
        try {
            if (appCtx == null) return null;
            java.io.File f = new java.io.File(appCtx.getFilesDir(), "vtm_" + key + ".html");
            if (!f.exists() || f.length() == 0) return null;
            java.io.FileInputStream fi = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 8192)];
            int n;
            try { n = fi.read(buf); } finally { fi.close(); }
            if (n <= 0) return null;
            String html = new String(buf, 0, n, "UTF-8");
            // 优先 <meta name="vtm" content="...">
            int mi = html.indexOf("name=\"vtm\" content=\"");
            if (mi >= 0) {
                int st = mi + "name=\"vtm\" content=\"".length();
                int en = html.indexOf('"', st);
                if (en > st) return html.substring(st, en);
            }
            // 退回 vtm-group:xxx
            int gi = html.indexOf(SHELL_MARK + ":");
            if (gi >= 0) {
                int st = gi + SHELL_MARK.length() + 1;
                int en = html.indexOf('<', st);
                if (en < 0) en = html.length();
                return html.substring(st, en).trim();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 数一个组壳 URL 里 payload 的成员 URL 个数（诊断用） */
    private static int countPayloadMembers(String url) {
        try {
            String[] info = parseShellUrl(url);
            if (info == null || info[1] == null || info[1].isEmpty()) return 0;
            return info[1].split("\u0001").length;
        } catch (Throwable t) { return -1; }
    }

    /** 短哈希（固定 16 字符，文件名安全）。用简单 FNV-1a，够用且无依赖。 */
    private static String shortHash(String s) {
        try {
            long h1 = 0xcbf29ce484222325L;
            long h2 = 0x84222325cbf29ce4L;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                h1 ^= c; h1 *= 0x100000001b3L;
                h2 ^= (c + i); h2 *= 0x100000001b3L;
            }
            return String.format("%016x%016x", h1, h2).substring(0, 16);
        } catch (Throwable t) { return "x" + Math.abs(s.hashCode()); }
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 把组的当前状态（名称+成员url）写回组壳标签的 URL。
     *  组信息跟着标签走 → 重启后扫 URL 就能完整恢复。 */
    private static void syncShellUrl(int gid) {
        queueUuid();
        try {
            if (LAST_P8 == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null) return;
            Object shell = null;
            for (Object o : real) if (tabId(o) == gid) { shell = o; break; }
            if (shell == null) return;
            String want = buildShellUrl(gid, -1);
            String cur = tabUrl(shell);
            if (want.equals(cur)) return;
            // ★ 绝不能调 r4.a.u(String)！那是 loadUrl，会让其它标签真的去加载。
            //   直接写字段 f11984i（getUrl 在没有 WebView 时就读这个字段）。
            boolean ok = false;
            try {
                XposedHelpers.setObjectField(shell, "i", want);   // r4.d.f11984i（jadx 别名 i）
                FOLDER_IDS_AT = 0L;   // ★ 组壳 URL 变了，缓存失效（防重建死循环）
                ok = true;
            } catch (Throwable ignored) {}
            if (!ok) {
                try { XposedHelpers.setObjectField(shell, "f11984i", want); ok = true; } catch (Throwable ignored) {}
            }
            // ★ 把 payload 单独存进 SP：它是组的唯一身份（组名+成员+折叠都在里面）。
            //   Via 重启会重分配 tab id、也可能丢 URL，但 SP 里的 payload 不会变。
            try {
                String b64 = want.substring(want.lastIndexOf("vtm_") + 4);
                int dot = b64.indexOf(".html");
                if (dot > 0) b64 = b64.substring(0, dot);
                SharedPreferences pp = sp();
                if (pp != null) pp.edit().putString("folder_payload_" + gid, b64).apply();
            } catch (Throwable ignored) {}
            // 写完立刻回读验证
            String after = tabUrl(shell);
            boolean same = want.equals(after);
            log((ok ? "组壳 URL 已同步 gid=" : "组壳 URL 同步失败 gid=") + gid
                + " want=" + (want.length() > 60 ? want.substring(want.length() - 50) : want)
                + " 回读一致=" + same
                + " want成员数=" + countPayloadMembers(want)
                + " after成员数=" + countPayloadMembers(after));
            if (!same) {
                // 回读不一致 → 直接再写一次字段（可能被 Via 覆盖了）
                try { XposedHelpers.setObjectField(shell, "i", want); } catch (Throwable ignored) {}
                try { XposedHelpers.setObjectField(shell, "f11984i", want); } catch (Throwable ignored) {}
            }
        } catch (Throwable t) { log("syncShellUrl 失败: " + t); }
    }

    /** 重启后从组壳 URL 恢复组信息（名称 + 成员） */
    private static void restoreFromShellUrls() {
        try {
            if (LAST_P8 == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null) return;
            Set<Integer> f = folderIds();
            java.util.Set<Integer> usedMembers = new HashSet<Integer>();
            for (int gid : f) usedMembers.addAll(membersOf(gid));

            for (Object o : real) {
                int id = tabId(o);
                if (id < 0) continue;
                String u = tabUrl(o);
                if (!isShellUrl(u)) continue;
                String[] info = parseShellUrl(u);
                if (info == null) continue;
                String name = info[0];
                String memberUrls = info[1];

                if (!f.contains(id)) { f.add(id); log("从 URL 发现组壳 id=" + id + " 名=" + name); }
                // ★ 只在完全没名字时才用组壳里的名字，绝不覆盖已有名字
                if (folderName(id) == null && name != null && !name.isEmpty()) {
                    SharedPreferences p0 = sp();
                    if (p0 != null) p0.edit().putString("folder_name_" + id, name).apply();
                }
                // 按 url 找回成员
                java.util.Set<Integer> mem = new java.util.LinkedHashSet<Integer>();
                if (memberUrls != null && !memberUrls.isEmpty()) {
                    for (String mu : memberUrls.split("\u0001")) {
                        if (mu == null || mu.isEmpty()) continue;
                        for (Object t : real) {
                            int tid = tabId(t);
                            if (tid < 0 || tid == id) continue;
                            if (mu.equals(tabUrl(t))) { mem.add(tid); break; }
                        }
                    }
                }
                // ★★ 不再从组壳 URL/历史文件 merge 成员！
                //   组壳 URL 是短哈希，payload 来自历史文件（可能是旧的、串组的成员表）。
                //   重开一次就把旧成员 merge 回来 → 串组/丢组（实测痛点）。
                //   成员归属以 SP（folder_members_/folder_member_urls_）为唯一权威，
                //   这里只负责"发现组壳 id + 补名字"，绝不改成员。
                if (!mem.isEmpty()) {
                    log("组 " + id + " URL 成员 " + mem + " 仅参考，不 merge（SP 为权威）");
                }
            }
            saveFolderIds(f);
            log("恢复完成，组数=" + f.size() + " 各组=" + f);
        } catch (Throwable t) { log("restoreFromShellUrls 失败: " + t); }
    }

    /** 从组壳 URL 里解出 {组名, 成员url列表} */
    private static String[] parseShellUrl(String url) {
        try {
            if (url == null) return null;

            // ★ 新格式：about:blank?vtm=<base64>（也兼容旧的 # 形式）
            int ai = url.indexOf("about:blank?vtm=");
            if (ai < 0) ai = url.indexOf("about:blank#vtm:");
            if (ai >= 0) {
                int sep = (url.indexOf("about:blank?vtm=") >= 0) ? "about:blank?vtm=".length()
                                                                : "about:blank#vtm:".length();
                String b64x = url.substring(ai + sep);
                int hash = b64x.indexOf('&');
                if (hash > 0) b64x = b64x.substring(0, hash);
                try {
                    byte[] raw = android.util.Base64.decode(b64x,
                            android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
                    String payload = new String(raw, "UTF-8");
                    String[] parts = payload.split("\u0002", -1);
                    return new String[]{
                        parts.length > 0 ? parts[0] : "标签组",
                        parts.length > 1 ? parts[1] : "",
                        parts.length > 2 ? parts[2] : ""};
                } catch (Throwable ignored) {}
            }
            // 新格式：file:///.../vtm_<短哈希>.html —— 用哈希去 SP 查 payload
            int fi = url.indexOf("/vtm_");
            if (url.startsWith("file://") && fi >= 0) {
                String key = url.substring(fi + 5);
                int dot = key.indexOf(".html");
                if (dot > 0) key = key.substring(0, dot);
                // ① 先按哈希查 SP
                try {
                    SharedPreferences pp = sp();
                    String b64sp = (pp == null) ? null : pp.getString("shell_payload_" + key, null);
                    if (b64sp != null && !b64sp.isEmpty()) {
                        byte[] raw = android.util.Base64.decode(b64sp,
                                android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
                        String payload = new String(raw, "UTF-8");
                        String[] parts = payload.split("\u0002", -1);
                        return new String[]{
                            parts.length > 0 ? parts[0] : "标签组",
                            parts.length > 1 ? parts[1] : "",
                            parts.length > 2 ? parts[2] : ""};
                    }
                } catch (Throwable ignored) {}
                // ② 读文件内容里的 payload（最可靠：文件就在本地）
                //   ★ 改名会生成新 hash，SP 里的 shell_payload_<新hash> 可能还没写入，
                //     但文件里一定有 <meta name="vtm" content="..."> 或 vtm-group:...
                try {
                    String b64f = readPayloadFromFile(key);
                    if (b64f != null && !b64f.isEmpty()) {
                        byte[] rawf = android.util.Base64.decode(b64f,
                                android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
                        String payloadf = new String(rawf, "UTF-8");
                        String[] partsf = payloadf.split("\u0002", -1);
                        // 顺便补写 SP，下次直接命中
                        try {
                            SharedPreferences pp2 = sp();
                            if (pp2 != null) pp2.edit().putString("shell_payload_" + key, b64f).apply();
                        } catch (Throwable ignored) {}
                        return new String[]{
                            partsf.length > 0 ? partsf[0] : "标签组",
                            partsf.length > 1 ? partsf[1] : "",
                            partsf.length > 2 ? partsf[2] : ""};
                    }
                } catch (Throwable ignored) {}

                // ③ 老格式兼容：key 本身就是 base64
                try {
                    byte[] raw = android.util.Base64.decode(key,
                            android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
                    String payload = new String(raw, "UTF-8");
                    String[] parts = payload.split("\u0002", -1);
                    return new String[]{
                        parts.length > 0 ? parts[0] : "标签组",
                        parts.length > 1 ? parts[1] : "",
                        parts.length > 2 ? parts[2] : ""};
                } catch (Throwable ignored) {}
            }
            // 旧格式兼容：data:text/html,... 里找 vtm-group:xxx
            if (!url.startsWith("data:text/html")) return null;
            String html = android.net.Uri.decode(url.substring(url.indexOf(',') + 1));
            int i = html.indexOf(SHELL_MARK + ":");
            if (i < 0) return null;
            int start = i + SHELL_MARK.length() + 1;
            int end = html.indexOf('<', start);
            if (end < 0) end = html.length();
            String b64 = html.substring(start, end).trim();
            byte[] raw = android.util.Base64.decode(b64,
                    android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE);
            String payload = new String(raw, "UTF-8");
            String[] parts = payload.split("\u0002", -1);
            String name = parts.length > 0 ? parts[0] : "标签组";
            String members = parts.length > 1 ? parts[1] : "";
            String collapsed = parts.length > 2 ? parts[2] : "";
            return new String[]{name, members, collapsed};
        } catch (Throwable t) { return null; }
    }

    /** 这个 url 是不是组壳页 */
    private static boolean isShellUrl(String url) {
        if (url == null) return false;
        // 最新格式：about:blank#vtm:<base64>（不依赖文件、不会被重置）
        if (url.contains("about:blank?vtm=") || url.contains("about:blank#vtm:")) return true;
        // 旧格式兼容：file://.../vtm_xxx.html
        if (url.startsWith("file://") && url.contains("/vtm_") && url.endsWith(".html")) return true;
        // 最旧格式兼容：data:text/html,...vtm-group:xxx
        return url.startsWith("data:text/html") && url.contains(SHELL_MARK);
    }

    /** 把当前长按的真实标签设为标签组：
     *  新建一个空白标签页当"文件夹壳"，原网页变成组内成员。
     *  这样组标题只负责折叠/展开，不会把原网页"吃掉"导致再也打不开。 */
    private static void makeFolderFromCurrent() {
        String url = PENDING_FOLDER_URL;
        int id = PENDING_FOLDER_ID;
        // ★ 立刻清空 pending：否则同一次长按可能触发两次建组，
        //   第二次会把 CREATING_SHELL 再设 true 而没走完 endCreation → 面板再也打不开。
        PENDING_FOLDER_URL = null;
        PENDING_FOLDER_ID = -1;
        SharedPreferences p = sp();
        log("makeFolder: url=" + url + " id=" + id + " p=" + (p != null) + " p8=" + (LAST_P8 != null)
            + " CREATING_GROUP=" + CREATING_GROUP + " t=" + System.currentTimeMillis() % 100000);
        if (p == null || LAST_P8 == null) return;
        if (id < 0 && url != null) {
            java.util.List tabs = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (tabs != null) {
                for (Object t : tabs) {
                    if (url.equals(tabUrl(t))) { id = tabId(t); break; }
                }
            }
        }
        if (id < 0) return;
        if (CREATING_GROUP) { log("已有建组流程在进行，忽略重复请求"); return; }
        CREATING_GROUP = true;
        PANEL_REOPEN_POSTED = false;   // ★ 每次建组重置去重标志
        log("建组开始 CREATING_GROUP=true");
        // ★ 看门狗：无论流程走没走完，最多 2.5s 后强制解除"抑制面板收起"。
        //   之前一旦 poll 没跑完（对象被复用认不出、面板收起等），
        //   CREATING_SHELL 会永久 true → q4.D7() 永远 false → 面板再也打不开。
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (CREATING_SHELL) {
                        CREATING_SHELL = false;
                        log("看门狗：强制解除面板收起抑制");
                    }
                    if (CREATING_GROUP) {
                        CREATING_GROUP = false;
                        log("看门狗：强制复位建组锁");
                    }
                } catch (Throwable ignored) {}
            }
        }, 2500);
        CREATING_SHELL = true;
        SHELL_SUPPRESS_UNTIL = System.currentTimeMillis() + 3000;   // 3s 窗口（覆盖轮询耗时）
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    if (CREATING_GROUP) { log("建组超时兜底：复位锁"); endCreation(); }
                }
            }, 8000);
        } catch (Throwable ignored) {}

        pruneStale();   // 建组前清一次失效组，避免残留组名占编号

        final Object p8 = LAST_P8;
        final int memberId = id;

        // 记录建组前的标签对象（按对象身份，不能用 id：id 会被回收复用，
        // 新标签可能刚好拿到一个旧 id，用 id 做差集就永远认不出新标签）
        final java.util.IdentityHashMap<Object, Boolean> before =
                new java.util.IdentityHashMap<Object, Boolean>();
        try {
            java.util.List tabs = (java.util.List) XposedHelpers.callMethod(p8, "N0");
            if (tabs != null) for (Object t : tabs) { if (t != null) before.put(t, Boolean.TRUE); }
        } catch (Throwable ignored) {}

        // 新建空白标签页当文件夹壳。
        // 用 p8.z0(holder, switch=false, index=成员位置)：
        //   switch=false → 不切到新标签，标签列表不会被自动收回
        //   index=成员位置 → 直接建在目标标签"上方"
        // 7.6: ov.e1(String, boolean, int) = 7.5 的 z0(holder, switch, index)
        //   str=null → 建空白页；之后 syncShellUrl 会把组壳 URL 写进去
        String newName = nextFolderName();
        PENDING_NEW_NAME = newName;
        try {
            int mi = realIndexById(memberId);
            if (mi < 0) mi = 0;
            XposedHelpers.callMethod(p8, "d1",
                    new Class<?>[]{String.class, boolean.class, int.class},
                    new Object[]{null, Boolean.FALSE, mi});
            log("组壳创建于位置 " + mi + "（不切换标签，7.6 e1）");
        } catch (Throwable t) {
            log("e1 建壳失败: " + t);
            endCreation();
            return;
        }

        // 建页是异步的：轮询几次，认出新建的那一个
        final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        final int[] tries = {0};
        final Runnable[] poll = new Runnable[1];
        poll[0] = new Runnable() {
            @Override public void run() {
                int fid = -1;
                try {
                    java.util.List tabs = (java.util.List) XposedHelpers.callMethod(p8, "N0");
                    if (tabs != null) {
                        // ★ 先按"组壳 URL"认领（最可靠）：我们要建的壳 URL 是 vtm_xxx.html，
                        //   按对象身份在"删除后紧接着建组"时会认不出来（对象被复用）→ 轮询 5s 超时
                        //   → 这 5s 内 CREATING_SHELL=true → 面板打不开。
                        // ★ 必须排除"已存在的组壳"！否则建第二个组时会认领第一个组的壳
                        //   （实测：连续建两个组，第二个直接并进第一个组）。
                        java.util.Set<Integer> existingShells = folderIds();
                        for (Object t : tabs) {
                            if (t == null) continue;
                            int tid = tabId(t);
                            if (tid >= 0 && existingShells.contains(tid)) continue;   // 老组壳，跳过
                            if (!isShellUrl(tabUrl(t))) continue;
                            fid = tid;
                            break;
                        }
                        // 退回：按对象身份认领新标签
                        if (fid < 0) {
                            for (Object t : tabs) {
                                if (t == null) continue;
                                if (!before.containsKey(t)) { fid = tabId(t); break; }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (fid < 0) {
                    tries[0]++;
                    if (tries[0] < 8) { h.postDelayed(poll[0], 250); return; }   // 共约 5s，建页可能较慢
                    log("未认出新建空白页，放弃（不改动原标签）");
                    endCreation();
                    try { Toast.makeText(appCtx, "标签组创建超时，请重试", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
                    return;
                }
                Set<Integer> ids = folderIds();
                ids.add(fid);
                saveFolderIds(ids);
        if(sp().contains(UUID_KEY)||ids.size()==1)freshGroups.add(fid);
                sp().edit().remove("folder_members_"+fid).remove("folder_name_"+fid).remove("folder_member_urls_"+fid).remove("folder_collapsed_"+fid).apply();
                addMember(fid, memberId);          // 原网页进组，仍可正常打开
                // 组壳默认放在被长按标签的"上方"（原来是落在下方）
                positionShellAbove(fid, memberId);
                SharedPreferences p2x = sp();
                if (p2x != null) {
                    android.content.SharedPreferences.Editor ed = p2x.edit();
                    if (!p2x.contains("folder_name_"+fid)) {
                        String nm = PENDING_NEW_NAME;
                        if (nm == null || nm.isEmpty()) nm = nextFolderName();
                        ed.putString("folder_name_" + fid, nm);
                        PENDING_NEW_NAME = null;
                    }
                    // ★★ 建组时必须立刻写好成员记录，否则 buildShellUrl 会兜底按 id 解析，
                    //   把别的组的成员 URL 写进来 → 新组"接管"旧组成员（实测）。
                    java.util.Set<Integer> mset = membersOfSp(fid);
                    mset.add(memberId);
                    ed.putString("folder_members_" + fid, join(mset));
                    java.util.LinkedHashSet<String> uset = new java.util.LinkedHashSet<String>();
                    String oldU = p2x.getString("folder_member_urls_" + fid, "");
                    if (!uuidMode() && oldU != null && !oldU.isEmpty()) {
                        for (String u : oldU.split("\u0001")) if (u != null && !u.isEmpty()) uset.add(u);
                    }
                    for (int mm : mset) {
                        String u = urlOfId(mm);
                        if (u != null && !u.isEmpty()) uset.add(u);
                    }
                    StringBuilder ub = new StringBuilder();
                    for (String u : uset) { if (ub.length() > 0) ub.append('\u0001'); ub.append(u); }
                    if (!uuidMode()) ed.putString("folder_member_urls_" + fid, ub.toString());
                    ed.commit();
                    if (uuidMode()) saveMemberUrls(fid, mset);
                    log("建组写入成员记录 fid=" + fid + " 成员=" + mset + " URL数=" + uset.size());
                }
                NEED_FOLD = true;
                NEED_STRUCT_REFRESH = true;
                syncShellUrl(fid);
                checkpointJoin(fid, memberId);
                // 诊断：建组后当前标签是哪个（判断 Via 有没有切走）
                try {
                    Object curTab = XposedHelpers.callMethod(p8, "H0");
                    int curId = curTab == null ? -1 : tabId(curTab);
                    log("建组后 当前标签id=" + curId + " 组壳id=" + fid
                        + " 是否切到壳=" + (curId == fid));
                } catch (Throwable ignored) {}
                log("建组(空白页壳) fid=" + fid + " 成员=" + memberId);
                // 面板重开由 D1 钩子统一处理（去掉兜底 T9 避免双列表）。

                try { Toast.makeText(appCtx, "📁 已创建标签组", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
                endCreation();
                refresh();
            }
        };
        h.postDelayed(poll[0], 250);
    }

    /** 退路：直接把该标签本身变成组（旧行为，保证功能不消失） */
    private static void promoteToFolder(int id, String url) {
        SharedPreferences p = sp();
        if (p == null || id < 0) return;
        Set<Integer> ids = folderIds();
        ids.add(id);
        saveFolderIds(ids);
        if (folderName(id) == null) {
            p.edit().putString("folder_name_" + id, nextFolderName()).apply();
        }
        log("已设为标签组(直接转换) id=" + id + " url=" + url);
        try { Toast.makeText(appCtx, "📁 已设为标签组", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        refresh();
    }

    /** 取当前前台 Activity：Dialog/Toast 必须用 Activity Context，否则 BadTokenException */
    private static android.app.Activity foregroundActivity() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object cur = at.getMethod("currentActivityThread").invoke(null);
            java.util.Map<?, ?> activities =
                    (java.util.Map<?, ?>) at.getMethod("getActivities").invoke(cur);
            for (Object a : activities.values()) {
                android.app.Activity act = (android.app.Activity) a;
                if (!act.isFinishing() && !act.isDestroyed()) return act;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** 长按标签组标题弹出的组菜单（用 View 的 Context，一定是 Activity） */
    private static void showGroupMenu(final int fid, final android.content.Context ctx) {
        log("showGroupMenu fid=" + fid + " ctx=" + (ctx == null ? "null" : ctx.getClass().getName()));
        if (ctx == null) return;
        try {
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.post(new Runnable() {
                @Override public void run() {
                    try {
                        final String[] items;
                        if (isGroupLocked(fid)) {
                            items = new String[]{"✏️ 重命名标签组", "🔓 解锁整组", "🗑 解散组"};
                        } else {
                            items = new String[]{"✏️ 重命名标签组", "🔒 锁定整组", "🗑 解散组"};
                        }
                        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(ctx);
                        b.setTitle("标签组 (" + memberCount(fid) + ")");
                        b.setItems(items, new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface dialog, int which) {
                                if (which == 0) renameGroup(fid, ctx);
                                else if (which == 1) { lockGroup(fid, !isGroupLocked(fid)); log("组菜单: " + (isGroupLocked(fid) ? "锁定" : "解锁") + "整组 " + fid); }
                                else if (which == 2) { dissolveGroup(fid); log("组菜单: 解散组 " + fid); }
                            }
                        });
                        android.app.AlertDialog dlg = b.show();
                        try { dlg.getWindow().setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION); } catch (Throwable ignored) {}
                        log("组菜单已弹出 fid=" + fid);
                    } catch (Throwable t) { log("组菜单异常: " + t); }
                }
            });
        } catch (Throwable t) { log("组菜单异常: " + t); }
    }

    /** 重命名标签组：弹输入框（主线程 + 传入的 Context） */
    private static void renameGroup(final int fid, final android.content.Context ctx) {
        final String old = folderName(fid);
        if (ctx == null) return;
        try {
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.post(new Runnable() {
                @Override public void run() {
                    try {
                        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(ctx);
                        b.setTitle("重命名标签组");
                        final android.widget.EditText input = new android.widget.EditText(ctx);
                        if (old != null) input.setText(old);
                        b.setView(input);
                        b.setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                            @Override public void onClick(android.content.DialogInterface dialog, int which) {
                                String name = input.getText().toString();
                                if (name != null && !name.trim().isEmpty()) setFolderName(fid, name.trim());
                            }
                        });
                        b.setNegativeButton("取消", null);
                        android.app.AlertDialog dlg = b.show();
                        try { dlg.getWindow().setType(android.view.WindowManager.LayoutParams.TYPE_APPLICATION); } catch (Throwable ignored) {}
                    } catch (Throwable t) { log("重命名弹框异常: " + t); }
                }
            });
        } catch (Throwable t) { log("重命名异常: " + t); }
    }

    /** 解散组：移除组关系，成员变回普通标签（不删真实标签） */
    private static void dissolveGroup(int gid) {
        SharedPreferences p = sp();
        if (p == null) return;
        Set<Integer> ids = folderIds();
        if (!ids.remove(gid)) return;
        saveFolderIds(ids);
        Set<Integer> members = membersOf(gid);
        // 解除锁定（组锁 + 成员锁一并清）
        Set<Integer> lk = lockedIds();
        lk.remove(gid);
        lk.removeAll(members);
        saveLockedIds(lk);
        p.edit()
            .remove("folder_members_" + gid)
            .remove("folder_collapsed_" + gid)
            .remove("folder_name_" + gid)
            .remove("folder_url_" + gid)
            .remove("folder_index_" + gid)
            .remove("folder_member_urls_" + gid)
            .apply();
        log("解散组 gid=" + gid + " 成员数=" + members.size());
        try { Toast.makeText(appCtx, "已解散标签组", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        // 顺手删掉组壳（只在它确实是空白/主页时删，避免误删用户内容）
        try {
            p8FromPanel();
            int pos = realIndexById(gid);
            if (pos >= 0 && LAST_P8 != null) {
                java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                String u = (real != null && pos < real.size()) ? tabUrl(real.get(pos)) : null;
                // ★ 必须认组壳 URL！组壳是 data:text/html 本地页，旧判断漏了它，
                //   导致"解散组"删不掉组壳标签（表现为"删不掉的旧组"）。
                boolean blank = u == null || u.isEmpty()
                        || u.contains("homepage") || u.startsWith("about:")
                        || u.startsWith("via:") || u.contains("newtab")
                        || isShellUrl(u);
                if (blank) {
                    // ★★ 7.6 真正删除标签 = zh3.w0.e(position)
                    //   反编译链路：关闭按钮 → ah3.b.a(pos) → zh3.b3(zh3,pos) → zh3.w0.e(pos)
                    //   ov.D0(int) 不是删除（实测无效），必须用面板的 w0.e(pos)
                    DELETING_GROUP.set(Boolean.TRUE);
                    int beforeSize = real != null ? real.size() : -1;
                    try {
                        Object panel = LAST_L0;
                        Object w0 = XposedHelpers.getObjectField(panel, "w0");
                        if (w0 != null) {
                            XposedHelpers.callMethod(w0, "e", pos);
                            log("组壳真删除 w0.e(" + pos + ") 列表 "
                                + beforeSize + "->" + listSizeOfP8());
                        } else {
                            log("w0 为 null，尝试 D0");
                            XposedHelpers.callMethod(LAST_P8, "C0", gid);
                        }
                    } catch (Throwable td) { log("真删除组壳异常: " + td); }
                    finally { DELETING_GROUP.set(Boolean.FALSE); }
                    log("已删除组壳 位置=" + pos + " url=" + u);
                } else {
                    log("组壳不是空白页，保留: " + u);
                }
            }
        } catch (Throwable t) { log("删除组壳失败: " + t); }
        refresh();
    }

    // ================= 记录 p8 实例 + q3 记录 l0 =================

    /** ★ 关键 hook：r4.d.getUrl() 在有 WebView 时返回 WebView 的 URL（homepage），
     *  导致组壳标签的 URL 被覆盖 → 重启后认不出组、主页乱蹦。
     *  这里让"组壳标签"永远返回我们写入的字段值。 */
    private void hookGetUrl(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass("de0", cl);
            XposedHelpers.findAndHookMethod(cls, "getUrl", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        Object self = p.thisObject;
                        String mine = shellUrlOfTab(self);
                        if (mine != null) p.setResult(mine);
                    } catch (Throwable ignored) {}
                }
            });
            // ★ 组壳标题：有 WebView 时 getTitle() 返回 WebView 的标题（"主页"），
            //   必须从 payload 里解出组名返回，否则列表里显示成"主页"。
            XposedHelpers.findAndHookMethod(cls, "getTitle", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        Object self = p.thisObject;
                        String mine = shellUrlOfTab(self);
                        if (mine == null) return;
                        String[] info = parseShellUrl(mine);
                        if (info != null && info.length > 0 && info[0] != null && !info[0].isEmpty()) {
                            p.setResult(info[0]);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            log("getUrl/getTitle hook OK: ki0（组壳 URL+标题保护）");
        } catch (Throwable t) { log("getUrl hook 失败: " + t); }
    }

    // UUID ownership is durable. Integer ids are a projection for the existing UI.
    private static final String UUID_KEY="vtm_uuid_v1";
    private static boolean uuidReady, uuidBusy;
    private static int uuidAttempts;
    private static long nextAttempt;
    private static boolean waitForKeys(){
        long now=android.os.SystemClock.uptimeMillis();
        if(now<nextAttempt)return true;
        if(uuidAttempts++>=8)return false;
        nextAttempt=now+400;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(uuidUpdate,450);
        return true;
    }
    private static final java.util.Map<Integer,String> shellKeys=new java.util.LinkedHashMap<>();
    private static final java.util.Map<Integer,String> liveKeys=new java.util.HashMap<>();
    private static final Set<Integer> freshGroups=new HashSet<>();
    private static java.util.Map<Integer,String> sessionKeys() {
        java.util.Map<Integer,String> result=new java.util.HashMap<>();
        java.util.Map raw=(java.util.Map)XposedHelpers.getObjectField(LAST_P8,"u");
        Set<String> seen=new HashSet<>(), duplicates=new HashSet<>();
        for(Object t:(java.util.List)XposedHelpers.callMethod(LAST_P8,"N0")){
            int id=tabId(t);
            Object key=raw.get(id);
            if(!(key instanceof String)||((String)key).isEmpty())continue;
            if(!seen.add((String)key))duplicates.add((String)key);
            result.put(id,(String)key);
        }
        result.values().removeAll(duplicates);
        return result;
    }
    private static boolean uuidMode(){
        return !freshGroups.isEmpty() || (sp()!=null && sp().contains(UUID_KEY));
    }
    private static Set<Integer> registered(SharedPreferences p){
        Set<Integer> ids=new java.util.LinkedHashSet<>();
        for(String s:p.getString(K_FOLDER_IDS,"").split("[|]"))
            try{ids.add(Integer.valueOf(s));}catch(NumberFormatException ignored){}
        return ids;
    }
    private static void restoreUuid(){
        if(uuidBusy||uuidReady||LAST_P8==null||sp()==null)return;
        uuidBusy=true;
        try{
            SharedPreferences p=sp();
            if(!p.contains(UUID_KEY)){uuidReady=true;return;}
            org.json.JSONObject db=new org.json.JSONObject(p.getString(UUID_KEY,"{}"));
            java.util.Map<Integer,String> keys=sessionKeys();
            java.util.Map<String,Integer> lookup=new java.util.HashMap<>();
            for(Integer i:keys.keySet())lookup.put(keys.get(i),i);
            // Wait for the whole session before publishing any integer ids.
            java.util.Iterator<String> check=db.keys();
            while(check.hasNext()){
                String shell=check.next();
                if(!lookup.containsKey(shell)&&waitForKeys())return;
                org.json.JSONArray expected=db.getJSONObject(shell).getJSONArray("members");
                for(int n=0;n<expected.length();n++)
                    if(!lookup.containsKey(expected.getString(n))&&waitForKeys())return;
            }
            SharedPreferences.Editor ed=p.edit();
            Set<Integer> ids=new java.util.LinkedHashSet<>(), used=new HashSet<>();
            java.util.Iterator<String> it=db.keys();
            while(it.hasNext()){
                String k=it.next();
                Integer gid=lookup.get(k);
                if(gid==null)continue;
                org.json.JSONObject g=db.getJSONObject(k);
                org.json.JSONArray a=g.getJSONArray("members");
                Set<Integer> members=new java.util.LinkedHashSet<>();
                for(int i=0;i<a.length();i++){
                    String u=a.getString(i);
                    Integer mid=lookup.get(u);
                    if(mid!=null&&!db.has(u)&&used.add(mid))members.add(mid);
                }
                ids.add(gid);
                shellKeys.put(gid,k);
                ed.putString("folder_members_"+gid,join(members))
                  .putString("folder_name_"+gid,g.getString("name"))
                  .putBoolean("folder_collapsed_"+gid,g.optBoolean("collapsed"))
                  .remove("folder_member_urls_"+gid).remove("folder_payload_"+gid)
                  .remove("folder_url_"+gid);
                android.util.Log.i("VTMRestore","restore shell="+gid+" members="+members+" expected="+a.length());
            }
            liveKeys.putAll(keys);
            for(int old:registered(p))if(!ids.contains(old)){
                for(String field:new String[]{"name","members","member_urls","payload","url","collapsed","index"})
                    ed.remove("folder_"+field+"_"+old);
            }
            ed.putString(K_FOLDER_IDS,join(ids)).commit();
            invalidateMembersCache();
            uuidReady=true;
            for(int gid:ids){
                saveMemberUrls(gid,membersOfSp(gid));
                syncShellUrl(gid);
            }
            NEED_STRUCT_REFRESH=true; if(uuidAttempts>0)refresh();
        }catch(Throwable ex){android.util.Log.e("VTMRestore","restore",ex);}
        finally{uuidBusy=false;}
    }
    private static void captureUuid(){
        if(uuidBusy||!uuidReady||LAST_P8==null||!uuidMode())return;
        uuidBusy=true;
        try{
            SharedPreferences p=sp();
            String before=p.getString(UUID_KEY,"{}");
            org.json.JSONObject db=new org.json.JSONObject(before);
            java.util.Map<Integer,String> keys=sessionKeys();
            Set<Integer> ids=registered(p);
            for(Integer old:new HashSet<Integer>(shellKeys.keySet())){
                if(!ids.contains(old))db.remove(shellKeys.remove(old));
            }
            freshGroups.retainAll(ids);
            for(int gid:ids){
                String k=keys.get(gid);
                if(k==null||(!freshGroups.contains(gid)&&!k.equals(shellKeys.get(gid))))continue;
                org.json.JSONObject prev=db.optJSONObject(k);
                org.json.JSONArray list=new org.json.JSONArray();
                Set<String> keep=new java.util.LinkedHashSet<>();
                for(int mid:membersOfSp(gid)){
                    String u=keys.get(mid);
                    if(u==null && shellKeys.containsKey(gid))u=liveKeys.get(mid);
                    if(u!=null&&!ids.contains(mid))keep.add(u);
                }
                if(prev!=null){
                    org.json.JSONArray old=prev.getJSONArray("members");
                    for(int i=0;i<old.length();i++){
                        String u=old.getString(i);
                        if(!keys.containsValue(u)&&!liveKeys.containsValue(u))keep.add(u);
                    }
                }
                for(String u:keep)list.put(u);
                db.put(k,new org.json.JSONObject().put("name",p.getString("folder_name_"+gid,"Group"))
                    .put("collapsed",p.getBoolean("folder_collapsed_"+gid,false)).put("members",list));
                shellKeys.put(gid,k);
                freshGroups.remove(gid);
            }
            liveKeys.clear(); liveKeys.putAll(keys);
            if(!before.equals(db.toString())&&(db.length()>0||p.contains(UUID_KEY))){
                p.edit().putString(UUID_KEY,db.toString()).commit();
                android.util.Log.i("VTMRestore","saved groups="+db.length());
            }
        }catch(Throwable ex){android.util.Log.e("VTMRestore","save",ex);}
        finally{uuidBusy=false;}
    }
    private static final Runnable uuidUpdate=new Runnable(){
        public void run(){restoreUuid();captureUuid();}
    };
    private static void queueUuid(){
        new android.os.Handler(android.os.Looper.getMainLooper()).post(uuidUpdate);
    }
    private void hookP8(ClassLoader cl) {
        try {
            Class<?> p8cls = XposedHelpers.findClass("qt", cl);
            for(String method:new String[]{"K1","J1"})XposedBridge.hookAllMethods(p8cls,method,new XC_MethodHook(){
                @Override protected void afterHookedMethod(MethodHookParam p){queueUuid();}
            });
            XposedHelpers.findAndHookMethod(p8cls, "N0", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    if (LAST_P8 == null) {LAST_P8 = p.thisObject; new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(uuidUpdate,650);}
                }
            });
        } catch (Throwable t) { log("p8 hook失败: " + t); }
        // q3 记录 l0
        try {
            XposedHelpers.findAndHookMethod("fb3", cl, "l3", java.util.List.class, int.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    LAST_L0 = p.thisObject;
                }
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    // ★ 必须强制重排：Via 每次重建列表都用 S0() 的原始顺序，
                    //   而真实列表里成员可能排在组【前面】，不重排就会显示在组上方（"脱离组"）。
                    NEED_STRUCT_REFRESH = true;
                    refresh();
                }
            });
        } catch (Throwable t) { log("q3 hook失败: " + t); }

    }

    /** 拖放：普通标签拖到文件夹上 = 加入组（按 id） */
    private void hookDrop(ClassLoader cl) {
        try {
            final Class<?> d0cls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl);
            XposedHelpers.findAndHookMethod("fb3$a", cl, "y",
                    XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView", cl), d0cls, d0cls,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            try {
                                Integer srcId = HOLDER_ID.get(p.args[1]);
                                Integer dstId = HOLDER_ID.get(p.args[2]);
                                if (srcId == null || dstId == null) return;
                                if (srcId >= 0 && dstId >= 0 && !isFolderId(srcId) && isFolderId(dstId)) {
                                    // 悬停在组上：记录候选，震动提示。
                                    // ★ 不再 setResult(false)：取消 onMove 会让 adapter.d 与视觉位置脱节，
                                    //   之后继续拖动索引就乱（表现为拖到别处、顺序错）。
                                    //   归组由"松手时"判定，这里让 Via 正常移动即可。
                                    DRAG_SRC = srcId;
                                    if (HOVER_GROUP != dstId) {
                                        HOVER_GROUP = dstId;
                                        ARMED_GROUP = -1;
                                        armHaptic(dstId, p.args[1]);
                                    }
                                }
                                // 目标不是组 → 取消悬停候选（不干预 Via 的排序）
                                if (srcId >= 0 && !isFolderId(srcId)) {
                                    DRAG_SRC = srcId;
                                    HOVER_GROUP = -1;
                                    ARMED_GROUP = -1;
                                }
                                // 拖动过程中的顺序不保存（会存到半成品），统一在松手时保存。
                                // 不打日志：onMove 在拖动时是高频回调，写日志会造成卡顿。
                            } catch (Throwable t) { log("drop异常: " + t); }
                        }
                    });
        } catch (Throwable t) { log("drop hook 失败: " + t); }

        // 拖动开始/结束：启动或停止"悬停采样"
        try {
            final Class<?> d0cls2 = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl);
            XC_MethodHook sel = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        int state = (Integer) p.args[1];
                        if (state == 2) {                 // ACTION_STATE_DRAG
                            DRAG_HOLDER = p.args[0];
                            try {
                                Integer did = HOLDER_ID.get(p.args[0]);
                                JUST_DRAGGED_FOLDER = (did != null && did >= 0 && isFolderId(did));
                            } catch (Throwable ignored) {}
                            HOVER_GROUP = -1;
                            IN_ZONE = false;
                            HIT_GROUP = -1; HIT_AT = 0L;
                            DRAG_SUPPRESS_UNTIL = System.currentTimeMillis() + 60000;   // 最长 60s，防永久卡死
                            startHoverPolling();
                        } else if (state == 0) {          // IDLE
                            DRAG_HOLDER = null;
                            DRAG_SUPPRESS_UNTIL = System.currentTimeMillis() + 500;  // 松手后再抑制 500ms
                            refreshRowBackgrounds();
                        }
                    } catch (Throwable ignored) {}
                }
            };
            try { XposedHelpers.findAndHookMethod("fb3$a", cl, "A", d0cls2, int.class, sel); } catch (Throwable ignored) {}
            try { XposedHelpers.findAndHookMethod("fb3$a", cl, "B", d0cls2, int.class, sel); } catch (Throwable ignored) {}
            log("拖动状态 hook OK");
        } catch (Throwable t) { log("拖动状态 hook 失败: " + t); }

        // 松手（clearView）才是真正重排完成的时刻，这时保存顺序才准
        try {
            final Class<?> rvCls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView", cl);
            final Class<?> d0cls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl);
            XposedHelpers.findAndHookMethod("fb3$a", cl, "c", rvCls, d0cls, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    // 必须在"位移复位之前"算：polling 有 80ms 延迟，松手瞬间 HOVER_GROUP 可能还是 -1
                    try {
                        RELEASE_SRC = HOLDER_ID.containsKey(p.args[1]) ? HOLDER_ID.get(p.args[1]) : DRAG_SRC;
                        int gv = folderUnderView(itemViewOf(p.args[1]));
                        if (gv < 0 && System.currentTimeMillis() - HIT_AT < 600) gv = HIT_GROUP;
                        RELEASE_GROUP = gv;
                        log("松手(before): 组=" + RELEASE_GROUP + " 源=" + RELEASE_SRC);
                    } catch (Throwable ignored) {}
                }

                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    DRAG_HOLDER = null;
                    DRAG_SUPPRESS_UNTIL = System.currentTimeMillis() + 500;
                    final int releaseGroup = RELEASE_GROUP;
                    final int releaseSrc = RELEASE_SRC;
                    log("松手: 组=" + releaseGroup + " 源=" + releaseSrc);
                    try {
                        new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(new Runnable() {
                                @Override public void run() {
                                    // 注意：必须在"松手那一刻"就取状态。
                                    // 这里已经过了 150ms，位移复位、HOVER_GROUP 可能被清，
                                    // 所以在 hook 内同步捕获（见 releaseGroup / releaseSrc）。
                                    int g = releaseGroup;
                                    int src = releaseSrc;
                                    DRAG_HOLDER = null; HOVER_POLLING = false; IN_ZONE = false;

                                    if (g >= 0 && src >= 0 && isFolderId(g) && !isFolderId(src)) {
                                        if (groupOfId(src) != g) {
                                            addMember(g, src);
                                            log("松手归组: 标签 " + src + " -> 组 " + g);
                                            return;   // addMember 内部已 refresh
                                        }
                                    }
                                    JUST_DRAGGED_FOLDER = false;
                                    // ★ 不在松手瞬间保存：Via 的拖动结果要过一会才写进 adapter.d。
                                    //   延迟到 300ms 再抓，才拿得到用户真正拖出来的顺序。
                                    final android.os.Handler h2 =
                                            new android.os.Handler(android.os.Looper.getMainLooper());
                                    h2.postDelayed(new Runnable() {
                                        @Override public void run() {
                                            try {
                                                StringBuilder dbg = new StringBuilder();
                                                try {
                                                    if (LAST_L0 != null) {
                                                        Object adx = XposedHelpers.getObjectField(LAST_L0, "s0");
                                                        java.util.List dx = (java.util.List) XposedHelpers.getObjectField(adx, "d");
                                                        if (dx != null) for (int i2 = 0; i2 < Math.min(dx.size(), 22); i2++)
                                                            dbg.append(tabId(dx.get(i2))).append(',');
                                                    }
                                                } catch (Throwable ignored) {}
                                                log("松手后 300ms 的 adapter.d: " + dbg);
                                                saveOrderFromAdapter();
                                                // ★ 不要用 S0() 覆盖 adapter.d！
                                                //   S0() 是真实列表，组的位置和显示层不同（成员可能排在组前），
                                                //   覆盖后显示顺序会突变 → 用户看到"普通标签乱动"。
                                                //   Via 拖动后 adapter.d 本来就是对的（日志已验证），什么都不用做。
                                                // ★ 拖动后不做任何 notify / 重排：
                                                //   RecyclerView 已经在拖动过程中自己更新好了，
                                                //   再来一次全量 notify 会重新绑定所有行 → 视觉上"乱动一下"。
                                                //   只需保存顺序（下次重开列表用）。
                                                refreshRowBackgrounds();
                                                log("松手完成（只保存+notify，不重排）");
                                            } catch (Throwable t) { log("松手保存失败: " + t); }
                                        }
                                    }, 300);
                                }
                            }, 150);
                    } catch (Throwable ignored) {}
                }
            });
            log("拖动松手 hook OK: d8.l0$a.c");
        } catch (Throwable t) { log("拖动松手 hook 失败: " + t); }
    }

    /** 等拖动抑制真正结束后再重排（抑制窗口会被 Via 持续刷新，一次性延时不可靠） */
    private static void refreshAfterDragSettled(final int tries) {
        if (DRAG_HOLDER != null || System.currentTimeMillis() < DRAG_SUPPRESS_UNTIL) {
            if (tries < 12) {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() { refreshAfterDragSettled(tries + 1); }
                }, 100);
                return;
            }
        }
        // ★ 清缓存：addMember 改了成员归属，folderIds/members 缓存可能还是旧的
        invalidateMembersCache();
        VISIBLE_COUNT_AT = 0L;
        FOLDER_IDS_AT = 0L;
        NEED_STRUCT_REFRESH = true;
        refresh();
        forceRebind(80);
        log("拖动结束后重排完成 tries=" + tries);
    }

    // New tabs have no session key until Via saves them. Ask Via to persist
    // only the missing tab, respecting its own URL filter and session flags.
    private static void checkpointJoin(int gid, int memberId) {
        if (!uuidReady || uuidBusy || !uuidMode() || LAST_P8 == null) return;
        try {
            Object manager = LAST_P8;
            if (XposedHelpers.getBooleanField(manager, "n")) {
                java.util.Map keys = (java.util.Map) XposedHelpers.getObjectField(manager, "u");
                if (keys.get(memberId) == null || keys.get(gid) == null) {
                    for (Object tab : (java.util.List) XposedHelpers.callMethod(manager, "N0")) {
                        int id = tabId(tab);
                        if ((id != gid && id != memberId) || keys.get(id) != null) continue;
                        String url = (String) XposedHelpers.callMethod(tab, "getUrl");
                        if (url == null || (Boolean) XposedHelpers.callMethod(manager, "c1", url)) continue;
                        XposedHelpers.callMethod(manager, "J1", tab);
                    }
                }
            }
        } catch (Throwable e) {
            android.util.Log.w("VTMRestore", "session checkpoint unavailable", e);
        }
        // Do not wait for the next main-loop callback before committing ownership.
        captureUuid();
    }

    private static void addMember(int gid, int memberId) {
        // ★ 组壳自己绝不能成为自己的成员（会造成计数/折叠/高度全乱）
        if (gid == memberId) { log("addMember 拒绝自加 gid=" + gid); return; }
        invalidateMembersCache();
        SharedPreferences p = sp();
        if (p == null) return;
        int old = groupOfId(memberId);
        if (old >= 0 && old != gid) {
            Set<Integer> om = membersOfSp(old);
            om.remove(memberId);
            p.edit().putString("folder_members_" + old, join(om)).apply();
            saveMemberUrls(old, om);   // 旧组的 URL 列表也要同步，否则重开面板会被认领回原组
            syncShellUrl(old);         // ★ 旧组的组壳 URL 也要更新
        }
        Set<Integer> m = membersOfSp(gid);     // ★ 用 SP 版本，避免被 URL 里的旧集合覆盖
        m.remove(gid);                          // ★ 清掉历史脏数据（成员里混进了组壳自己）
        m.add(memberId);
        p.edit().putString("folder_members_" + gid, join(m)).apply();

        // ★★ 直接把新成员的 URL 追加进 member_urls（不重算）：
        //   saveMemberUrls 会遍历所有成员重新取 URL，只要有一个标签的 URL 读不到，
        //   那条就会丢，导致 members 和 urls 数量对不上 → 组壳 payload 缺成员。
        String newUrl = urlOfId(memberId);
        if (uuidMode()) {
            saveMemberUrls(gid, m);
        } else if (newUrl != null && !newUrl.isEmpty()) {
            String oldUrls = p.getString("folder_member_urls_" + gid, "");
            java.util.LinkedHashSet<String> us = new java.util.LinkedHashSet<String>();
            if (oldUrls != null && !oldUrls.isEmpty()) {
                for (String u : oldUrls.split("\u0001")) if (u != null && !u.isEmpty()) us.add(u);
            }
            us.add(newUrl);
            StringBuilder sb = new StringBuilder();
            for (String u : us) { if (sb.length() > 0) sb.append('\u0001'); sb.append(u); }
            p.edit().putString("folder_member_urls_" + gid, sb.toString()).apply();
            log("addMember 追加 URL gid=" + gid + " url=" + newUrl + " 共=" + us.size());
        } else {
            log("addMember 警告：member=" + memberId + " 的 URL 读不到");
        }
        syncShellUrl(gid);                     // ★ 立刻把新成员写进组壳 URL（payload 是权威）
        if (!CREATING_GROUP) checkpointJoin(gid, memberId);
        NEED_FOLD = true;
        try { Toast.makeText(appCtx, "📁 已加入标签组", Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        boolean collapsedNow = isCollapsed(gid);
        log("addMember gid=" + gid + " member=" + memberId + " 折叠=" + collapsedNow);
        if (collapsedNow) {
            // ★ 折叠组：新成员要立刻从列表里隐藏（归到折叠组下）。
            //   之前只 forceRebind → 成员行还显示在外面，要手动伸缩/重开列表才消失。
            log("折叠组加成员，安排拖动结束后重排");
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { refreshAfterDragSettled(0); }
            }, 150);
        } else {
            // ★ 展开组：和折叠组一样用递归重排（等拖动抑制真正结束）
            log("展开组加成员，安排拖动结束后重排");
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { refreshAfterDragSettled(0); }
            }, 150);
        }
    }

    /** 把"当前适配器里的实际顺序"存下来（拖动排序后立刻调用） */
    /** 按"当前显示顺序"重排真实列表（Via 的 S0()），让两层永久一致。
     *  用 nativeMove 一个个挪，不重建列表，Via 状态不会坏。 */
    private static void syncRealListToDisplay(java.util.Set<Integer> displayOrder) {
        try {
            if (LAST_P8 == null || displayOrder == null || displayOrder.isEmpty()) return;
            final java.util.List<Integer> want = new java.util.ArrayList<Integer>(displayOrder);

            // 用"选择放置"法：从位置 0 开始，每次找到 want[i] 当前所在位置 j，
            // 把它移到 i（j 只会 >= i，因为前面的位置已经放好了正确元素）。
            for (int i = 0; i < want.size(); i++) {
                final int id = want.get(i);
                int cur = realIndexById(id);
                if (cur < 0) continue;
                if (cur == i) continue;
                nativeMove(cur, i);
            }

            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            StringBuilder sb = new StringBuilder();
            if (real != null) for (Object o : real) sb.append(tabId(o)).append(',');
            StringBuilder wb = new StringBuilder();
            for (int i = 0; i < Math.min(want.size(), 24); i++) wb.append(want.get(i)).append(',');
            boolean same = sb.toString().equals(wb.toString());
            log((same ? "✅同步成功 " : "❌同步不一致 ") + "真实=" + sb + " 期望=" + wb);
        } catch (Throwable t) { log("syncRealListToDisplay 失败: " + t); }
    }

    private static void saveOrderFromAdapter() {
        try {
            p8FromPanel();
            if (LAST_L0 == null) return;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (ad == null) return;
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            if (d == null) return;
            SharedPreferences p = sp();
            if (p == null) return;
            StringBuilder sb = new StringBuilder();
            // ★ 必须保序！HashSet 无序会让 syncRealListToDisplay 拿到乱序的 want，
            //   同步出来的真实列表顺序全错（这就是"拖动后回原位"的真正元凶）。
            java.util.Set<Integer> done = new java.util.LinkedHashSet<Integer>();
            for (Object o : d) {
                int id = tabId(o);
                if (id < 0 || done.contains(id)) continue;
                if (sb.length() > 0) sb.append('|');
                sb.append(id);
                done.add(id);
            }
            // 折叠中的成员不在 d 里，补到它所属组之后
            for (int gid : folderIds()) {
                for (int m : membersOf(gid)) {
                    if (done.contains(m)) continue;
                    sb.append('|').append(m);
                    done.add(m);
                }
            }
            String prev = p.getString("order_ids", "");
            p.edit().putString("order_ids", sb.toString()).apply();
            if (!sb.toString().equals(prev)) log("顺序已更新: " + sb);
            // 诊断：打印两层完整顺序（组用 * 标记）
            try {
                StringBuilder dbgD = new StringBuilder();
                for (Object o : d) {
                    int i2 = tabId(o);
                    dbgD.append(i2).append(isFolderId(i2) ? "*" : "").append(',');
                }
                StringBuilder dbgR = new StringBuilder();
                java.util.List rl = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                if (rl != null) for (Object o : rl) {
                    int i2 = tabId(o);
                    dbgR.append(i2).append(isFolderId(i2) ? "*" : "").append(',');
                }
                log("显示层=" + dbgD + " | 真实层=" + dbgR);
            } catch (Throwable ignored) {}
            // ★ 把"显示顺序"同步回真实列表，让两者永久一致。
            //   否则显示层和真实层顺序不同，下次重排按真实层来就又乱了（拖动回原位的根因）。
            syncRealListToDisplay(done);
            // 同时打印 Via 真实列表顺序，用来判断拖动到底提交到了哪里
            try {
                if (LAST_P8 != null) {
                    java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                    StringBuilder rb = new StringBuilder();
                    if (real != null) for (Object o : real) {
                        int i = tabId(o);
                        if (rb.length() > 0) rb.append(',');
                        rb.append(i);
                    }
                    log("保存拖动顺序: " + sb + " | S0: " + rb);
                } else {
                    log("保存拖动顺序: " + sb + " | S0: (LAST_P8 为空)");
                }
            } catch (Throwable t) { log("保存拖动顺序: " + sb + " | S0读取失败"); }
        } catch (Throwable t) { log("saveOrderFromAdapter 失败: " + t); }
    }

    private static String join(Set<Integer> ids) {
        StringBuilder sb = new StringBuilder();
        for (Integer i : ids) { if (sb.length() > 0) sb.append("|"); sb.append(i); }
        return sb.toString();
    }

    // ================= 删除拦截：锁定标签防删 =================

    private void hookDeleteGuard(ClassLoader cl) {
        try {
            Class<?> p8cls = XposedHelpers.findClass("qt", cl);
            XposedHelpers.findAndHookMethod(p8cls, "C0", int.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        int dbgArg = (Integer) p.args[0];
                        java.util.List dbgTabs = (java.util.List) XposedHelpers.callMethod(p.thisObject, "N0");
                        String atPos = "?";
                        if (dbgTabs != null && dbgArg >= 0 && dbgArg < dbgTabs.size())
                            atPos = "id=" + tabId(dbgTabs.get(dbgArg));
                        log("D0调用 arg=" + dbgArg + " 作为位置→" + atPos
                            + " 列表大小=" + (dbgTabs == null ? -1 : dbgTabs.size())
                            + " DELETING_GROUP=" + DELETING_GROUP.get());
                        if (Boolean.TRUE.equals(DELETING_GROUP.get()) || Boolean.TRUE.equals(DELETING_CLOSE.get())) return;
                        int pos = (Integer) p.args[0];
                        Object mgr = p.thisObject;
                        LAST_P8 = mgr;
                        java.util.List tabs = (java.util.List) XposedHelpers.callMethod(mgr, "N0");
                        if (tabs == null || pos < 0 || pos >= tabs.size()) return;
                        int id = tabId(tabs.get(pos));
                        if (id < 0) return;
                        if (isFolderId(id)) {
                            // 按真实位置删。★ 必须置 DELETING_CLOSE，否则内层 D0 又进这个 hook
                            // → 无限递归 → 主线程卡死 / ANR（之前"卡住然后崩"就是这个）。
                            final int gidDel = id;
                            final int realPos2 = realIndexById(id);
                            log("关闭组壳(位置路径) gid=" + gidDel + " 真实位置=" + realPos2);
                            p.setResult(null);            // 拦住外层
                            clearGroupState(gidDel);
                            if (realPos2 >= 0 && LAST_P8 != null) {
                                DELETING_CLOSE.set(Boolean.TRUE);   // ★ 关键：防重入
                                try { XposedHelpers.callMethod(LAST_P8, "C0", realPos2); }
                                catch (Throwable t) { log("删组壳失败: " + t); }
                                finally { DELETING_CLOSE.remove(); }
                            }
                            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                                @Override public void run() {
                                    try {
                                        // 组没了 = 结构变化：必须重排显示层，
                                        // 否则成员/组壳的残留会留在 adapter.d 里（得重开列表才干净）。
                                        NEED_STRUCT_REFRESH = true;
                                        COLLAPSE_ONLY = false;
                                        refresh();
                                        recountPanelHeight();
                                    } catch (Throwable ignored) {}
                                }
                            });
                            return;
                        }
                        int ownerDel = groupOfId(id);
                        if (ownerDel >= 0) {
                            Set<Integer> dm = membersOf(ownerDel);
                            dm.remove(id);
                            saveMembers(ownerDel, dm);
                            saveMemberUrls(ownerDel, dm);
                            log("删除的成员 " + id + " 已从组 " + ownerDel + " 摘除");
                        }
                        if (isLocked(id)) {
                            log("拦截D0删除锁定标签 pos=" + pos + " id=" + id);
                            p.setResult(null);
                            refresh();
                        }
                    } catch (Throwable t) { log("D0 hook异常: " + t); }
                }
            });
            log("删除拦截 hook OK: p8.D0");
        } catch (Throwable t) { log("删除拦截 hook 失败: " + t); }
    }

    // ================= 关闭按钮拦截：锁定标签防关 =================

    // ★ 7.7 起禁用关闭按钮 hook：
    //   这段是 7.5 遗留逻辑（拦住 Via 删除、自己调 C0(realPos)），
    //   但 C0/D0 只是"查位置"(return this.a.e(i))，并不删除标签。
    //   7.6.1 时因旧类名 d8.y$a 找不到而从未生效，Via 原生删除正常工作；
    //   7.7 若让 hook 生效，就会拦住 Via 却删不掉 → 叉叉失效。
    //   锁定标签保护由 e3(点击)/z0(终极入口) 承担，无需此 hook。
    private void hookCloseButton(ClassLoader cl) {
    }

    // ================= 点击校正：按 id 在"显示列表"里定位，防止越界新开标签 =================
    // 注意：q4.j(int) -> M0.j(i) 是按适配器(显示)列表索引的，
    // 所以这里只能用 adapter.d 的顺序，不能用 p8.S0() 的真实顺序。

    private void hookClick(ClassLoader cl) {
        // ★ 7.6: zh3.b3(zh3, int pos) 是 Via 关闭标签的统一入口
        //   （关闭按钮 → ah3.b.a → zh3.b3 → w0.e）
        //   在这里拦截：锁定标签 / 组内成员 不被删除。
        try {
            final Class<?> l0cls = XposedHelpers.findClass("fb3", cl);
            XposedHelpers.findAndHookMethod(l0cls, "e3", l0cls, int.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            try {
                                // 解散组自己的删除不能拦
                                if (Boolean.TRUE.equals(DELETING_GROUP.get())
                                        || Boolean.TRUE.equals(DELETING_CLOSE.get())) return;
                                int pos = (Integer) p.args[1];
                                // 从 adapter.d 取该位置的标签
                                java.util.List d = null;
                                if (LAST_L0 != null) {
                                    Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                                    if (ad != null) d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
                                }
                                if (d == null || pos < 0 || pos >= d.size()) return;
                                int id = tabId(d.get(pos));
                                if (id < 0) return;
                                if (isLocked(id)) {
                                    p.setResult(null);       // 只保护锁定标签；组内成员允许删除
                                    log("点击关闭：保护锁定标签 id=" + id);
                                    try { Toast.makeText(appCtx, "🔒 标签已锁定，无法关闭", Toast.LENGTH_SHORT).show(); }
                                    catch (Throwable ignored) {}
                                }
                            } catch (Throwable t) { log("删除保护异常: " + t); }
                        }
                    });
            log("删除保护 hook OK: yh3.b3(点击关闭)");
        } catch (Throwable t) { log("删除保护 hook(点击) 失败: " + t); }

        // ★ 滑动删除走的是另一条路：yh3$a.B(d0, pos) → w0.e(pos)
        //   必须在 before 里拦掉，否则锁定标签一滑就没了。
        try {
            final Class<?> aCls = XposedHelpers.findClass("fb3$a", cl);
            final Class<?> d0Cls = XposedHelpers.findClass(
                    "androidx.recyclerview.widget.RecyclerView$d0", cl);
            XposedHelpers.findAndHookMethod(aCls, "B", d0Cls, int.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        if (Boolean.TRUE.equals(DELETING_GROUP.get())
                                || Boolean.TRUE.equals(DELETING_CLOSE.get())) return;
                        int pos = (Integer) p.args[1];
                        java.util.List d = null;
                        if (LAST_L0 != null) {
                            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                            if (ad != null) d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
                        }
                        if (d == null || pos < 0 || pos >= d.size()) return;
                        int id = tabId(d.get(pos));
                        if (id < 0) return;
                        if (isLocked(id)) {
                            p.setResult(null);   // 只保护锁定标签；组内成员允许删除
                            log("滑动删除：保护锁定标签 id=" + id);
                            // 滑动可能多次回调，1.5s 内只提示一次，避免刷屏
                            long now = System.currentTimeMillis();
                            if (now - LOCK_TOAST_AT > 1500L) {
                                LOCK_TOAST_AT = now;
                                try { Toast.makeText(appCtx, "🔒 标签已锁定，无法关闭", Toast.LENGTH_SHORT).show(); }
                                catch (Throwable ignored) {}
                            }
                            // 恢复行状态（滑出去的行要弹回来）
                            try {
                                android.view.View v = itemViewOf(p.args[0]);
                                if (v != null) {
                                    v.setTranslationX(0f);
                                    v.setAlpha(1f);
                                }
                                Object ad2 = XposedHelpers.getObjectField(LAST_L0, "s0");
                                if (ad2 != null) notifyAdapter(ad2);
                            } catch (Throwable ignored) {}
                        }
                    } catch (Throwable t) { log("滑动删除保护异常: " + t); }
                }
            });
            log("删除保护 hook OK: yh3$a.B(滑动删除)");
        } catch (Throwable t) { log("删除保护 hook(滑动) 失败: " + t); }

        // ★★ 终极拦截：ov.A0(int) 是 Via 所有删除的最终入口
        //    （d$i.e → ov.A0 → this.a.b(i)）。点X、滑动、任何路径都必经这里。
        try {
            final Class<?> ovCls = XposedHelpers.findClass("qt", cl);
            XposedHelpers.findAndHookMethod(ovCls, "z0", int.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        if (Boolean.TRUE.equals(DELETING_GROUP.get())
                                || Boolean.TRUE.equals(DELETING_CLOSE.get())) return;
                        int pos = (Integer) p.args[0];
                        Object mgr = p.thisObject;
                        java.util.List tabs = (java.util.List) XposedHelpers.callMethod(mgr, "N0");
                        if (tabs == null || pos < 0 || pos >= tabs.size()) return;
                        int id = tabId(tabs.get(pos));
                        if (id < 0) return;
                        if (isLocked(id)) {
                            p.setResult(null);
                            log("A0 拦截删除锁定标签 id=" + id + " pos=" + pos);
                            // 点X/滑动最终都走这里：1.5s 节流提示，避免与 e3/滑动分支重复刷屏
                            long now = System.currentTimeMillis();
                            if (now - LOCK_TOAST_AT > 1500L) {
                                LOCK_TOAST_AT = now;
                                try { Toast.makeText(appCtx, "🔒 标签已锁定，无法关闭", Toast.LENGTH_SHORT).show(); }
                                catch (Throwable ignored) {}
                            }
                            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                                @Override public void run() {
                                    try {
                                        if (LAST_L0 == null) return;
                                        Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
                                        if (ad != null) notifyAdapter(ad);
                                    } catch (Throwable ignored) {}
                                }
                            });
                            return;
                        }
                        // ★ 组内成员被删除：同步从组的成员表里摘除，否则组里残留幽灵成员
                        final int ownerDel = groupOfId(id);
                        if (ownerDel >= 0) {
                            Set<Integer> dm = membersOf(ownerDel);
                            dm.remove(id);
                            saveMembers(ownerDel, dm);
                            saveMemberUrls(ownerDel, dm);
                            syncShellUrl(ownerDel);
                            log("A0 删除组内成员 " + id + " 已从组 " + ownerDel + " 摘除");
                        }
                    } catch (Throwable t) { log("A0 保护异常: " + t); }
                }
            });
            log("删除保护 hook OK: ov.A0(终极入口)");
        } catch (Throwable t) { log("删除保护 hook(A0) 失败: " + t); }
    }

    /** 存活标签 id 集合；S0 不可用或为空时返回 null（表示"不确定"，绝不能据此清理） */
    private static Set<Integer> aliveIds() {
        try {
            if (LAST_P8 == null) return null;
            java.util.List tabs = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (tabs == null || tabs.isEmpty()) return null;
            Set<Integer> alive = new HashSet<Integer>();
            for (Object t : tabs) { int i = tabId(t); if (i >= 0) alive.add(i); }
            return alive.isEmpty() ? null : alive;
        } catch (Throwable t) { return null; }
    }

    /** 清理失效的组（只在拿得到确定存活列表时才动手，且不碰成员，避免误删） */
    private static void pruneStale() {
        if(uuidMode())return;
        try {
            Set<Integer> alive = aliveIds();
            if (alive == null) { log("跳过清理：存活列表不可用"); return; }
            // ★ 启动早期 S0() 可能只返回一部分标签（或还没加载完），
            //   这时按"存活列表"清理会把真组全删掉 → 重启丢组。
            //   判定：列表里还能看到任意一个组壳 URL，就认为列表不完整，跳过清理。
            boolean listReady = false;
            try {
                if (LAST_P8 != null) {
                    java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                    if (real != null) {
                        for (Object o : real) {
                            if (isShellUrl(tabUrl(o))) { listReady = true; break; }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (!listReady) {
                log("跳过清理：列表里还没看到组壳，视为未就绪");
                return;
            }
            Set<Integer> f = folderIds();
            Set<Integer> drop = new HashSet<Integer>();
            for (int gid : f) {
                if (alive.contains(gid)) continue;
                // ★★ 杀后台后 Via 重新分配 id：组的旧 id 不在存活列表，但成员数据完好。
                //   只要这个组还有任何数据（壳URL/成员/成员URL/名字），就绝不能 drop——
                //   否则 folder_ids 被删掉，组"消失"但数据还在（实测 P 组丢失根因）。
                SharedPreferences pp = sp();
                if (pp != null) {
                    boolean hasData =
                            pp.getString("folder_url_" + gid, null) != null
                            || pp.getString("folder_members_" + gid, null) != null
                            || pp.getString("folder_member_urls_" + gid, null) != null
                            || pp.getString("folder_name_" + gid, null) != null;
                    if (hasData) {
                        log("组 " + gid + " 数据完好，暂留待认领（不 drop）");
                        continue;
                    }
                }
                drop.add(gid);
            }
            if (drop.isEmpty()) return;
            f.removeAll(drop);
            saveFolderIds(f);
            // 锁定也要清：id 会被复用，不清的话新建到同一 id 的标签会莫名带🔒
            Set<Integer> lk = lockedIds();
            lk.removeAll(drop);
            saveLockedIds(lk);
            SharedPreferences p = sp();
            if (p != null) {
                android.content.SharedPreferences.Editor e = p.edit();
                for (int gid : drop) {
                    // ★ 只要还有成员 URL 记录，就【不清名字】！
                    //   URL 记录说明这个组曾经有成员，可能只是标签暂时没加载出来。
                    //   清掉名字 → 下次重建只能拿到默认名"标签组N"（实测丢名字）。
                    String urls = p.getString("folder_member_urls_" + gid, null);
                    if (urls != null && !urls.isEmpty()) {
                        log("组 " + gid + " 还有成员URL记录，保留名字");
                        e.remove("folder_miss_" + gid);
                        continue;
                    }
                    e.remove("folder_name_" + gid);
                    e.remove("folder_members_" + gid);
                    e.remove("folder_collapsed_" + gid);
                    e.remove("folder_miss_" + gid);
                }
                e.apply();
            }
            log("清理失效组 " + drop);
        } catch (Throwable t) { log("pruneStale 异常: " + t); }
    }

    /** 重算面板高度。
     *  关键：notify 之后 RecyclerView 还没完成布局，立刻调 n3 会按旧高度算，
     *  于是删掉标签后底部残留一行（看起来像"蹦出一个新标签"）。所以要延迟 + 二次。 */
    /** ★ 展开时手动长高面板：Via 7.6 的 r3() 只会收缩（l3 >= 当前高度就直接 return），
     *  永远不会变高。所以展开必须直接设 u0 的 LayoutParams.height。 */
    /** 把面板 u0 高度设成 l3() 的正确值（l3 已被 hook 修正为可见行数）。
     *  用于面板刚打开时纠正 Via 用的"全屏高度"。 */
    private static void applyPanelHeight(String why) {
        try {
            if (LAST_L0 == null) return;
            android.view.View u0 = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "u0");
            if (u0 == null) return;
            int want = (Integer) XposedHelpers.callMethod(LAST_L0, "h3");
            if (want <= 0) return;
            android.view.ViewGroup.LayoutParams lp = u0.getLayoutParams();
            if (lp == null) return;
            int old = lp.height;
            // 诊断：面板高度 / RecyclerView 高度 / 内容高度 / 滚动范围
            try {
                Object rv = XposedHelpers.getObjectField(LAST_L0, "t0");
                if (rv instanceof android.view.View) {
                    android.view.View rvv = (android.view.View) rv;
                    int rvH = rvv.getHeight();
                    int contentH = 0, scrollOff = 0;
                    try {
                        java.lang.reflect.Method mRange = rvv.getClass().getMethod("computeVerticalScrollRange");
                        mRange.setAccessible(true);
                        contentH = (Integer) mRange.invoke(rvv);
                        java.lang.reflect.Method mOff = rvv.getClass().getMethod("computeVerticalScrollOffset");
                        mOff.setAccessible(true);
                        scrollOff = (Integer) mOff.invoke(rvv);
                    } catch (Throwable ignored) {}
                    log("面板诊断 " + why + " u0=" + old + " want=" + want
                        + " rvH=" + rvH + " contentH=" + contentH + " scrollOff=" + scrollOff);
                }
            } catch (Throwable ignored) {}
            if (old == want) { log("面板高度 " + why + " 已正确 " + want + "（未变）"); return; }
            lp.height = want;
            u0.setLayoutParams(lp);
            log("面板高度 " + why + " " + old + "->" + want);
        } catch (Throwable ignored) {}
    }

    private static void expandPanelHeight() {
        expandPanelHeightRetry(0);
    }

    /** 展开时设面板高度。若 l3 算出的值比当前小（说明折叠状态还没刷新完），
     *  延迟重试几次，直到算出正确（更大）的高度。 */
    private static void expandPanelHeightRetry(final int tryNo) {
        try {
            if (LAST_L0 == null) return;
            final android.view.View u0 = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "u0");
            if (u0 == null) return;
            final int want = (Integer) XposedHelpers.callMethod(LAST_L0, "h3");
            final android.view.ViewGroup.LayoutParams lp = u0.getLayoutParams();
            if (lp == null || want <= 0) return;
            final int cur = lp.height;
            if (cur == want) { log("展开高度已正确 " + want); return; }
            // l3 比当前还小 → 折叠状态可能还没刷到 SP，重试（最多 6 次，共 ~900ms）
            if (want < cur && tryNo < 6) {
                log("展开高度重试 try=" + tryNo + " cur=" + cur + " want=" + want);
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() { expandPanelHeightRetry(tryNo + 1); }
                }, 150);
                return;
            }
            lp.height = want;
            u0.setLayoutParams(lp);
            log("展开面板高度 " + cur + "->" + want + " try=" + tryNo);
        } catch (Throwable t) { log("expandPanelHeight 失败: " + t); }
    }

    private static void recountPanelHeight() {
        // ★ 统一用 applyPanelHeight（和"打开列表"同一套算法），
        //   不再用 Via 的 r3()——它内部按 x0.size() 算，折叠后偏小。
        applyPanelHeight("重算");
    }

    /** 刷新列表（adapter notify + 面板高度重算） */
    // 卡点三选一：组位置 vs 成员向下从属。用 SP 键 folder_reorder 切换，真机上一条命令即可改，不用重编译。
    //   0 = 保位置：不重排，成员留在 Via 原生位置（最稳，方案1）
    //   1 = 保向下从属：成员紧跟组后（当前默认，方案2，会破坏 A0 位置记忆）
    //   2 = 组固定顶部：组+成员置顶，不做拖动组排序（方案3）
    private static int reorderMode() {
        SharedPreferences p = sp();
        if (p == null) return 3;
        // 3（默认）= 原生归位：不重排显示列表，只在 Via 真实列表里把成员挪到组下方。
        //             拖动/点击/滚动全走原生逻辑，位置天然记得住。
        // 0 = 完全不处理；1 = 重排显示列表（旧方案，会和拖动打架）；2 = 组固定顶部。
        return p.getInt("folder_reorder", 3);
    }

    /** 捕获最新的标签面板实例。面板每次打开都是新对象，
     *  只靠 r3/q3 设置会拿到已销毁的旧实例（其 u0 为空 → 刷新永远失败）。 */
    /** 刷新所有行的背景：文件夹行必须是淡黄，其它行透明。
     *  拖动时 Via 会 setBackground(null) 清掉拖动状态，导致组行黄色丢失。 */
    /** 给组行套一层淡黄"前景"，Background 完全交给 Via（Ripple/高亮随便改，不影响显示） */
    private static void applyFolderForeground(View item) {
        try {
            if (item == null) return;
            android.graphics.drawable.ColorDrawable cd =
                    new android.graphics.drawable.ColorDrawable(0x22F5D76E);
            item.setForeground(cd);
        } catch (Throwable t) {
            // foreground 不可用时退回 background
            try { item.setBackgroundColor(0x22F5D76E); } catch (Throwable ignored) {}
        }
    }

    private static void refreshRowBackgrounds() {
        try {
            if (LAST_L0 == null) return;
            android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            if (!(rv instanceof android.view.ViewGroup)) return;
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                Integer gid = FOLDER_ROW.get(child);
                if (gid != null && isFolderId(gid)) {
                    applyFolderForeground(child);
                    child.setAlpha(1.0f);
                } else {
                    child.setAlpha(1.0f);
                    child.setForeground(null);   // 非组行不留黄色前景
                }
            }
        } catch (Throwable ignored) {}
    }

    /** 图标：只去掉视觉反馈（背景/水波纹/音效/震动），
     *  绝不能碰 clickable / longClickable / OnTouchListener
     *  —— 那些是 ItemTouchHelper 判定"拖哪个子 View"所依赖的。 */
    private static void clearIconTouch(final ImageView icon) {
        try {
            if (icon == null) return;
            // ★ 绝不覆盖图标的 OnTouchListener：Via 的拖动就是靠图标 onTouch 启动的，
            //   覆盖它会让整个拖动失效。震动/变色改由 hookDragHaptic(j.F) 屏蔽+恢复。
            icon.setBackground(null);
            icon.setForeground(null);
            icon.setStateListAnimator(null);
            icon.setSoundEffectsEnabled(false);
            icon.setHapticFeedbackEnabled(false);
        } catch (Throwable ignored) {}
    }
    private static final int PANEL_TOP_PAD_DP = 8;

    private static int panelTopPadPx() {
        // ★ 恒定值：不依赖 LAST_L0.t0（面板刚打开时可能还没赋值 → 返回0 → 高度跳28px）
        try {
            float dens = 0;
            if (appCtx != null) dens = appCtx.getResources().getDisplayMetrics().density;
            if (dens <= 0 && LAST_L0 != null) {
                android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
                if (rv != null) dens = rv.getResources().getDisplayMetrics().density;
            }
            if (dens > 0) return (int) (dens * PANEL_TOP_PAD_DP);
        } catch (Throwable t) {}
        return 28;   // 兜底
    }

    /** 给列表加顶部内边距，并让面板高度把这部分算进去 */
    /** 组行刚开始拖动时 Via 的 ItemTouchHelper.F(d0,2) 会震动。
     *  这里临时关掉 haptic（不碰拖动本身），执行完恢复，拖动功能保持完好。 */
    /** 调试：谁在改组行的背景/alpha？打印堆栈定位 */
    private void hookBgProbe(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(android.view.View.class, "setBackgroundColor", int.class,
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        try {
                            Object v = p.thisObject;
                            if (!(v instanceof View)) return;
                            Integer gid = FOLDER_ROW.get((View) v);
                            if (gid == null) return;
                            int color = (Integer) p.args[0];
                            StringBuilder sb = new StringBuilder();
                            StackTraceElement[] st = new Throwable().getStackTrace();
                            int n = 0;
                            for (StackTraceElement e : st) {
                                String cn = e.getClassName();
                                if (cn.startsWith("android.") || cn.startsWith("java.") || cn.startsWith("de.robv")) continue;
                                sb.append(" <- ").append(cn).append(".").append(e.getMethodName());
                                if (++n >= 6) break;
                            }
                            log("组行背景 -> #" + Integer.toHexString(color) + sb);
                        } catch (Throwable ignored) {}
                    }
                });
            log("背景探针 hook OK: View.setBackgroundColor");
        } catch (Throwable t) { log("背景探针 hook 失败: " + t); }
    }

    /** Via 在拖动开始时会把行背景改成灰色（l0$a.A → itemView.setBackgroundColor(灰)）。
     *  这里在源头拦截：组行的背景只允许是淡黄，其它一律阻断。 */
    /** 调试：折叠成员的可见性/高度被谁改了？抓堆栈定位缝隙 */
    /** 已废弃：曾在全局 View.setVisibility 上取堆栈做诊断，
     *  删除标签/动画时会高频触发 trace() → 主线程 ANR（Via 崩溃）。
     *  保留空实现，但绝不注册任何 hook。 */
    private void hookGapProbe(ClassLoader cl) {
        log("缝隙探针已停用（全局 setVisibility hook 会导致 ANR）");
    }

    private void hookSuppressDragBg(ClassLoader cl) {
        try {
            // setBackgroundColor
            XposedHelpers.findAndHookMethod(android.view.View.class, "setBackgroundColor", int.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            try {
                                Object v = p.thisObject;
                                if (!(v instanceof View)) return;
                                if (FOLDER_ROW.get((View) v) == null) return;
                                int color = (Integer) p.args[0];
                                if (color != 0x22F5D76E) {
                                    log("拦截组行背景色 #" + Integer.toHexString(color) + trace(5));
                                    p.setResult(null);
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            // setBackground(Drawable) / setBackgroundDrawable
            Class<?> drw = android.graphics.drawable.Drawable.class;
            XC_MethodHook bgHook = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        Object v = p.thisObject;
                        if (!(v instanceof View)) return;
                        if (FOLDER_ROW.get((View) v) == null) return;
                        log("拦截组行 setBackground(" + p.args[0] + ")" + trace(5));
                        p.setResult(null);
                    } catch (Throwable ignored) {}
                }
            };
            try { XposedHelpers.findAndHookMethod(android.view.View.class, "setBackground", drw, bgHook); } catch (Throwable ignored) {}
            try { XposedHelpers.findAndHookMethod(android.view.View.class, "setBackgroundDrawable", drw, bgHook); } catch (Throwable ignored) {}
            // setAlpha
            XposedHelpers.findAndHookMethod(android.view.View.class, "setAlpha", float.class,
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                            try {
                                Object v = p.thisObject;
                                if (!(v instanceof View)) return;
                                if (FOLDER_ROW.get((View) v) == null) return;
                                float a = (Float) p.args[0];
                                if (a < 0.99f) {
                                    log("拦截组行 alpha=" + a + trace(5));
                                    p.setResult(null);
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
            log("组行背景/alpha 锁定 hook OK");
        } catch (Throwable t) { log("组行背景锁定 hook 失败: " + t); }
    }

    /** 取调用栈前 n 层非框架帧 */
    private static String trace(int n) {
        StringBuilder sb = new StringBuilder();
        int c = 0;
        for (StackTraceElement e : new Throwable().getStackTrace()) {
            String cn = e.getClassName();
            if (cn.startsWith("android.") || cn.startsWith("java.") || cn.startsWith("de.robv")
                || cn.startsWith("io.github.ojuscal")) continue;
            sb.append(" <- ").append(cn).append(".").append(e.getMethodName());
            if (++c >= n) break;
        }
        return sb.toString();
    }

    private void hookDragHaptic(ClassLoader cl) {
        try {
            Class<?> jcls = XposedHelpers.findClass("androidx.recyclerview.widget.i", cl);
            Class<?> d0cls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView$d0", cl);
            XposedHelpers.findAndHookMethod(jcls, "F", d0cls, int.class, new XC_MethodHook() {
                private View savedView = null;
                private boolean savedHaptic = false;
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    savedView = null;
                    try {
                        int state = (Integer) p.args[1];
                        if (state != 2 || p.args[0] == null) return;
                        Object d0 = p.args[0];
                        Integer id = HOLDER_ID.get(d0);
                        if (id == null || id < 0 || !isFolderId(id)) return;
                        View item = itemViewOf(d0);
                        if (item == null) return;
                        savedView = item;
                        savedHaptic = item.isHapticFeedbackEnabled();
                        item.setHapticFeedbackEnabled(false);
                        log("组行拖动：临时关闭 haptic");
                    } catch (Throwable ignored) {}
                }
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        if (savedView != null) {
                            final View v = savedView;
                            v.setHapticFeedbackEnabled(savedHaptic);
                            // t0 的 300ms 定时器和松手会异步改背景/alpha，
                            // 所以延迟多次恢复，覆盖这些异步修改。
                            Runnable restore = new Runnable() {
                                @Override public void run() {
                                    try {
                                        v.setAlpha(1.0f);
                                        v.setBackgroundColor(0x22F5D76E);
                                    } catch (Throwable ignored) {}
                                }
                            };
                            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                            restore.run();
                            h.postDelayed(restore, 120);
                            h.postDelayed(restore, 400);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            log("拖动震动+高亮抑制 hook OK: j.F");
        } catch (Throwable t) { log("拖动震动抑制 hook 失败: " + t); }
    }

    private void hookPanelTopPadding(ClassLoader cl) {
        // ★ hook r3()：打开列表时静默设高度，不播收缩动画；
        //   只有折叠操作后短时间内（COLLAPSE_ANIM_UNTIL）才放行动画。
        try {
            Class<?> r3cls = XposedHelpers.findClass("fb3", cl);
            XposedHelpers.findAndHookMethod(r3cls, "n3", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        long nowR3 = System.currentTimeMillis();
                        // 折叠操作后：放行动画
                        if (nowR3 < COLLAPSE_ANIM_UNTIL) return;
                        // ★ 只在"面板刚打开的 400ms 内"吞掉 r3：
                        //   那时 Via 按全部行布局了，而 l3 已修正成可见行数，
                        //   放行 r3 会收缩一下 → 用户看到"变矮核对"。
                        //   窗口外必须放行（关标签/删标签靠 r3 收缩高度）。
                        if (nowR3 - PANEL_OPENED_AT < 400) {
                            // ★ 窗口内：把 u0 高度设成 l3() 修正值（现在 l3 已算对），
                            //   并吞掉 r3 的动画。
                            Object u0 = XposedHelpers.getObjectField(p.thisObject, "u0");
                            int want = (Integer) XposedHelpers.callMethod(p.thisObject, "h3");
                            if (u0 != null && want > 0) {
                                android.view.ViewGroup.LayoutParams lp =
                                        ((android.view.View) u0).getLayoutParams();
                                if (lp != null && lp.height != want) {
                                    lp.height = want;
                                    ((android.view.View) u0).setLayoutParams(lp);
                                }
                            }
                            p.setResult(null);
                        }
                    } catch (Throwable ignored) {}
                }
            });
            log("r3 hook OK（打开列表不播收缩动画）");
        } catch (Throwable t) { log("r3 hook 失败: " + t); }

        try {
            Class<?> cls = XposedHelpers.findClass("fb3", cl);
            XposedHelpers.findAndHookMethod(cls, "h3", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    // ★ 提前算出修正值，直接返回 → Via 第一次拿到的就是正确高度，
                    //   不会出现"先按全部行布局再收缩"的跳动。
                    try {
                        // ★ 拖动期间也照常算高度：之前直接 return 会导致
                        //   收纳/展开时高度卡住不变（用户实测 2071 卡死）。
                        //   拖动中算出的高度可能略有偏差，但比完全不动好。
                        Object z0b = XposedHelpers.getObjectField(p.thisObject, "x0");
                        if (!(z0b instanceof java.util.List)) return;
                        java.util.List xlb = (java.util.List) z0b;
                        int totalB = xlb.size();
                        if (totalB <= 0) { log("l3 before: x0 空，跳过"); return; }
                        java.util.Set<Integer> hidB = new HashSet<Integer>();
                        // ★ 不依赖 folderIds 缓存（删标签后会失效返回空 → 误按展开算）
                        //   直接从 SP 读全部折叠组的成员
                        final SharedPreferences spB = sp();
                        if (spB != null) {
                            String idsRaw = spB.getString(K_FOLDER_IDS, "");
                            if (idsRaw != null && !idsRaw.isEmpty()) {
                                for (String xB : idsRaw.split("\\|")) {
                                    try {
                                        int gidB = Integer.parseInt(xB.trim());
                                        boolean colB = spB.getBoolean("folder_collapsed_" + gidB, false);
                                        String memRaw = spB.getString("folder_members_" + gidB, "");
                                        log("l3 hid调试 gid=" + gidB + " collapsed=" + colB
                                            + " members=[" + memRaw + "]");
                                        if (!colB) continue;
                                        if (memRaw == null || memRaw.isEmpty()) continue;
                                        for (String mB : memRaw.split("\\|")) {
                                            try {
                                                int mid = Integer.parseInt(mB.trim());
                                                if (mid == gidB) continue;   // ★ 组壳自己不算隐藏成员
                                                hidB.add(mid);
                                            } catch (Throwable ignored) {}
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            }
                        }

                        // ★ 清掉 hidB 里的组壳 id（历史脏数据把组壳/普通标签混进了成员列表）
                        java.util.Set<Integer> allGids = folderIds();
                        hidB.removeAll(allGids);
                        // ★ 再校验：hidB 里的 id 必须真的属于某个折叠组的成员表
                        java.util.Set<Integer> validHid = new HashSet<Integer>();
                        if (spB != null) {
                            String idsV2 = spB.getString(K_FOLDER_IDS, "");
                            if (idsV2 != null && !idsV2.isEmpty()) {
                                for (String xV : idsV2.split("\\|")) {
                                    try {
                                        int gV = Integer.parseInt(xV.trim());
                                        if (!spB.getBoolean("folder_collapsed_" + gV, false)) continue;
                                        String mV = spB.getString("folder_members_" + gV, "");
                                        if (mV == null || mV.isEmpty()) continue;
                                        for (String mmV : mV.split("\\|")) {
                                            try {
                                                int mId = Integer.parseInt(mmV.trim());
                                                if (mId != gV && hidB.contains(mId)) validHid.add(mId);
                                            } catch (Throwable ignored) {}
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            }
                        }
                        hidB = validHid;
                        // ★ visB 必须在 hidB 校验【之后】算（之前先算用到了脏 hidB → 结果错）
                        int visB = 0;
                        for (Object oB : xlb) {
                            int idB = tabId(oB);
                            if (idB >= 0 && hidB.contains(idB)) continue;
                            visB++;
                        }
                        log("l3 vis计算 total=" + totalB + " vis=" + visB + " hidB=" + hidB);
                        if (visB <= 0 || totalB <= visB) {
                            StringBuilder idb = new StringBuilder();
                            for (Object oB : xlb) idb.append(tabId(oB)).append(',');
                            log("l3 before: 无折叠 total=" + totalB + " vis=" + visB
                                + " SP_ids=" + (spB == null ? "null" : spB.getString(K_FOLDER_IDS, ""))
                                + " hid=" + hidB + " x0ids=" + idb);
                            return;
                        }
                        // 行高：量 RecyclerView 真实行；量不到就按原值/总行数推
                        // ★ 行高固定 56dp（=普通行 168px），不用测量的值——
                        //   组行196/普通行168交替波动，量哪个都会让高度在两值间跳。
                        int rowHB = 0;
                        try {
                            android.view.View pv = (android.view.View) p.thisObject;
                            float dens = pv.getResources().getDisplayMetrics().density;
                            if (dens <= 0 && appCtx != null)
                                dens = appCtx.getResources().getDisplayMetrics().density;
                            rowHB = (int) (dens * 56);
                        } catch (Throwable ignored) {}
                        if (rowHB <= 0) rowHB = 168;
                        int padB = panelTopPadPx();
                        // ★ 按"行类型"分别算：组行比普通行高（+~28px）。
                        //   统一用普通行高会让有组的地方偏小 → 能滑出虚位。
                        //   按 id 判断（不测量View），稳定不跳。
                        int groupExtra = (int) (rowHB * 0.17f);   // 组行比普通行高约 17%
                        int contentH = 0;
                        for (Object oc : xlb) {
                            int idc = tabId(oc);
                            if (idc >= 0 && hidB.contains(idc)) continue;   // 折叠成员不算
                            contentH += rowHB + (idc >= 0 && isFolderId(idc) ? groupExtra : 0);
                        }
                        int wantB = contentH + padB;
                        // ★ clamp 到 Via 自己的可用高度 v0 (= max_height, 屏幕可用高)
                        try {
                            int maxH = XposedHelpers.getIntField(p.thisObject, "v0");
                            // 给底部"+新建标签"按钮留一行余量
                            if (maxH > 100) maxH -= (int) (56 * (appCtx != null
                                    ? appCtx.getResources().getDisplayMetrics().density : 3f));
                            if (maxH > 100 && wantB > maxH) {
                                log("高度clamp到v0(留+号) " + wantB + "->" + maxH);
                                wantB = maxH;
                            }
                        } catch (Throwable ignored) {}
                        if (wantB > 0) {
                            L3_SET_BY_BEFORE = true;
                            p.setResult(wantB);
                            log("l3 before 修正 total=" + totalB + " vis=" + visB
                                + " rowH=" + rowHB + " -> " + wantB);
                        }
                    } catch (Throwable ignored) {}
                }

                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        if (L3_SET_BY_BEFORE) { L3_SET_BY_BEFORE = false; return; }  // before 已修正
                        Object r = p.getResult();
                        if (!(r instanceof Integer)) return;
                        int h = (Integer) r;
                        int pad = panelTopPadPx();

                        // ★ l3() = Math.min(可用高, 行高 × z0.size())，而 z0 里【含折叠成员】。
                        //   → 面板多算高度 → 底部留空隙（最底部组加成员时"跳一格"）。
                        //   这里按"可见行数"收窄。只在拖动之外做（拖动中改高度会让坐标错乱）。
                        boolean dragging = (DRAG_HOLDER != null)
                                || System.currentTimeMillis() < DRAG_SUPPRESS_UNTIL;
                        if (!dragging) {
                            try {
                                Object z0o = XposedHelpers.getObjectField(p.thisObject, "x0");
                                // ★ 不用 visibleRowCount()（它读 adapter.d，面板创建时还没就绪 → -1）
                                //   改用面板自己的 x0 列表 + SP 折叠状态算，创建时也能算对，
                                //   这样 Via 第一次拿到的就是正确高度，不会"变矮核对"。
                                int vis = -1;
                                int totalPre = -1;
                                if (z0o instanceof java.util.List) {
                                    java.util.List xl = (java.util.List) z0o;
                                    totalPre = xl.size();
                                    java.util.Set<Integer> hidPre = new HashSet<Integer>();
                                    for (int gidPre : folderIds())
                                        if (isCollapsed(gidPre)) hidPre.addAll(membersOf(gidPre));
                                    int cnt = 0;
                                    for (Object oPre : xl) {
                                        int idPre = tabId(oPre);
                                        if (idPre >= 0 && hidPre.contains(idPre)) continue;
                                        cnt++;
                                    }
                                    vis = cnt;
                                }
                                if (vis > 0 && z0o instanceof java.util.List) {
                                    int total = totalPre;
                                    if (total > vis) {
                                        // 行高：优先量 RecyclerView 里真实非 0 的行
                                        int rowH = 0;
                                        try {
                                            Object rv = XposedHelpers.getObjectField(p.thisObject, "t0");
                                            if (rv instanceof android.view.ViewGroup) {
                                                android.view.ViewGroup vg = (android.view.ViewGroup) rv;
                                                for (int i = 0; i < vg.getChildCount(); i++) {
                                                    android.view.View c = vg.getChildAt(i);
                                                    if (c != null && c.getHeight() > 0) { rowH = c.getHeight(); break; }
                                                }
                                            }
                                        } catch (Throwable ignored) {}
                                        if (rowH <= 0) {
                                            // ★ 不要用 h/total（h 可能被 min 截断，算小一行）
                                            //   用 56dp 作为兜底行高
                                            try {
                                                android.view.View pvv = (android.view.View) p.thisObject;
                                                rowH = (int) (pvv.getResources().getDisplayMetrics().density * 56);
                                            } catch (Throwable ignored) {}
                                        }
                                        int contentH = rowH * vis;
                                        if (contentH > 0 && contentH < h) {
                                            log("高度修正 total=" + total + " vis=" + vis + " " + h + "->" + contentH + " gids=" + folderIds() + " hid=" + (totalPre - vis));
                                            h = contentH;
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }

                        if (pad > 0) h += pad;
                        p.setResult(h);
                    } catch (Throwable ignored) {}
                }
            });
            log("面板顶部内边距 hook OK: d8.l0.l3");
        } catch (Throwable t) { log("面板顶部内边距 hook 失败: " + t); }
    }

    /** 当前"实际会渲染的行数" = 全部行 - 折叠组的成员数 */
    private static int visibleRowCount() {
        // ★ 缓存命中（100ms）
        if (System.currentTimeMillis() - VISIBLE_COUNT_AT < 100 && VISIBLE_COUNT_VAL >= 0) {
            return VISIBLE_COUNT_VAL;
        }
        try {
            if (LAST_L0 == null) return -1;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (ad == null) return -1;
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            if (d == null || d.isEmpty()) return -1;
            java.util.Set<Integer> hid = new HashSet<Integer>();
            for (int gid : folderIds()) if (isCollapsed(gid)) hid.addAll(membersOf(gid));
            int n = 0;
            StringBuilder dbg = new StringBuilder();
            for (Object o : d) {
                int id = tabId(o);
                if (id >= 0 && hid.contains(id)) continue;
                n++;
                if (dbg.length() < 600) {
                    String u = tabUrl(o);
                    if (u != null && u.length() > 30) u = u.substring(0, 30);
                    dbg.append(id).append(isFolderId(id) ? "(组)" : "").append("[").append(u).append("],");
                }
            }
            VISIBLE_COUNT_VAL = n;
            VISIBLE_COUNT_AT = System.currentTimeMillis();
            return n;
        } catch (Throwable t) { return -1; }
    }

    /** 总行数（含折叠成员） */
    private static int totalRowCount() {
        try {
            if (LAST_L0 == null) return -1;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (ad == null) return -1;
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            return d == null ? -1 : d.size();
        } catch (Throwable t) { return -1; }
    }

    /** 单项行高（px）：从任意已测量过的行取，取不到用 56dp */
    private static int itemRowHeightPx() {
        try {
            if (LAST_L0 == null) return 0;
            android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            if (!(rv instanceof android.view.ViewGroup)) return 0;
            android.view.ViewGroup vg = (android.view.ViewGroup) rv;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c != null && c.getHeight() > 0 && c.getVisibility() == View.VISIBLE) return c.getHeight();
            }
            return 0;
        } catch (Throwable t) { return 0; }
    }

    /** 真正把 padding 应用到 RecyclerView 上（高度重算后调用） */
    private static void applyPanelTopPadding() {
        try {
            if (LAST_L0 == null) return;
            android.view.View rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            if (rv == null) return;
            int pad = panelTopPadPx();
            if (pad <= 0) return;
            if (rv.getPaddingTop() != pad) {
                rv.setPadding(rv.getPaddingLeft(), pad, rv.getPaddingRight(), rv.getPaddingBottom());
            }
        } catch (Throwable ignored) {}
    }

    // 最近一次按下的屏幕坐标（用于判断"点是否落在图标上"）
    private static volatile float LAST_TOUCH_X = -1f, LAST_TOUCH_Y = -1f;

    private static volatile Object LAST_G0 = null;

    /** 真实显示用的标签数 = 真实标签数 - 存活的组壳数 */
    private static int displayTabCount() {
        try {
            p8FromPanel();
            if (LAST_P8 == null) return -1;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null || real.isEmpty()) return -1;
            // ★ 数"顶层标签"：组壳算 1，组内成员不算（它们在组里），
            //   普通标签算 1。这样计数 = 用户看到的最外层项数。
            Set<Integer> groupMembers = new HashSet<Integer>();
            Set<Integer> gids = folderIds();
            for (int gid : gids) groupMembers.addAll(membersOf(gid));
            // ★ 计数口径（用户明确）：组内的成员照常计数，只排除"组壳"这个容器本身。
            //   等价于 真实标签总数 - 组数。N 个组就排除 N 个 1。
            int count = 0;
            for (Object t : real) {
                int id = tabId(t);
                if (id < 0) continue;
                if (gids.contains(id)) continue;   // 只排除组壳容器自己
                count++;                            // 成员 + 普通标签都算
            }
            return count;
        } catch (Throwable t) { return -1; }
    }

    /** 主动把角标刷成正确值（组壳增删、成员进出后调用） */
    private static void refreshTabBadge() {
        try {
            if (LAST_G0 == null) return;
            int want = displayTabCount();
            if (want < 0) return;
            XposedHelpers.callMethod(LAST_G0, "setTabSize", want);
        } catch (Throwable ignored) {}
    }

    /** 底部标签按钮的角标数字：不用传入值，按真实列表重算（减掉存活组壳） */
    private void hookTabSize(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass("fu", cl);
            XposedHelpers.findAndHookMethod(cls, "setTabSize", int.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        LAST_G0 = p.thisObject;
                        int want = displayTabCount();
                        if (want >= 0) p.args[0] = want;
                    } catch (Throwable ignored) {}
                }
            });
            log("角标 hook OK: g0.setTabSize");
        } catch (Throwable t) { log("角标 hook 失败: " + t); }
    }

    /** 创建组壳期间抑制 Via 自动收起标签面板：hook q4.D7()（返回 boolean，true=已收起） */
    private void hookSuppressPanelHide(ClassLoader cl) {
        try {
            Class<?> q4cls = XposedHelpers.findClass("mark.via.browser.d", cl);
            XposedHelpers.findAndHookMethod(q4cls, "p7", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                    if (CREATING_SHELL && System.currentTimeMillis() <= SHELL_SUPPRESS_UNTIL) {
                        // 只拦这一次，然后立刻清标志（窗口内也只拦一次）。
                        // ★ 不能长期返回 false：Via 会认为"一次都没关上"，
                        //   内部状态错乱 → 之后再打开面板就失效（"打不开列表"）。
                        CREATING_SHELL = false;
                        SHELL_SUPPRESS_UNTIL = 0L;
                        p.setResult(Boolean.FALSE);
                        log("已抑制面板收起（时间窗内，清标志）");
                    }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        LAST_Q4 = p.thisObject;
                    } catch (Throwable ignored) {}
                }
            });
            log("面板收起抑制 hook OK: q4.D7");

            // ★★ 7.6.1：真正的收面板是 zr.i()（n.setVisibility(8) + 动画），
            //   D7() 只是查询状态（return u.c()），根本没人调它。
            try {
                Class<?> zrCls = XposedHelpers.findClass("nq", cl);
                XposedHelpers.findAndHookMethod(zrCls, "d", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) throws Throwable {
                        if (CREATING_SHELL && System.currentTimeMillis() <= SHELL_SUPPRESS_UNTIL) {
                            p.setResult(Boolean.FALSE);   // 返回 false = 没关成
                            log("已抑制面板收起 zr.i()（建组中）");
                            // ★ 兜底：Via 可能不检查返回值，直接自己隐藏。
                            //   这里延迟一帧把面板强行显示回来。
                            final Object zrSelf = p.thisObject;
                            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                                @Override public void run() {
                                    try {
                                        android.view.View n = (android.view.View)
                                                XposedHelpers.getObjectField(zrSelf, "n");
                                        if (n != null && n.getVisibility() != android.view.View.VISIBLE) {
                                            n.setVisibility(android.view.View.VISIBLE);
                                            n.setAlpha(1f);
                                            log("已强制显示面板回来");
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            }, 60);
                        }
                    }
                });
                log("面板收起抑制 hook OK: zr.i()（真正入口）");
            } catch (Throwable t2) { log("面板收起抑制 hook(zr.i) 失败: " + t2); }
        } catch (Throwable t) { log("面板收起抑制 hook 失败: " + t); }
    }

    /** 折叠 = 从"可见项"里剔除折叠成员。
     *  做法：g()(getItemCount) 返回可见项数；x(holder,pos) 把 pos 映射回真实索引。
     *  两者用同一张映射表 → RecyclerView 只渲染可见项，且不会误杀别的标签。 */
    /** 已彻底废弃：曾在 getItemCount(g)/绑定(x) 上做"可见映射"来隐藏折叠成员。
     *  但 g() 会被 RecyclerView 高频调用（一帧几十次），而 buildVisibleMap 里
     *  要扫真实列表 + 解 base64 → CPU 打满 → 面板渲染卡死、列表打不开。
     *  折叠现在由渲染层（INVISIBLE + height=0）实现，不需要这层。 */
    private void hookVisibleMapping(final ClassLoader cl) {
        log("可见映射 hook 已彻底停用（性能原因）");
    }

    private void hookPanelCtor(ClassLoader cl) {
        // ★ 诊断：面板 Fragment 的 onDestroyView（D1）什么时候被调用
        try {
            Class<?> clsD = XposedHelpers.findClass("fb3", cl);
            XposedHelpers.findAndHookMethod(clsD, "A1", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    // ★ 不拦销毁（拦了会错位），在面板被销毁的这一刻立即安排 T9 重开，
                    //   比"建组流程结束后等400ms"快得多。
                    if ((CREATING_GROUP || CREATING_SHELL) && !PANEL_REOPEN_POSTED) {
                        PANEL_REOPEN_POSTED = true;   // ★ 去重：只 post 一次
                        log("面板被销毁，立即安排 T9 重开（去重）");
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                            @Override public void run() {
                                try {
                                    if (LAST_Q4 != null) {
                                        XposedHelpers.callMethod(LAST_Q4, "T9");
                                        log("T9 已快速重开面板");
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    } else if (PANEL_REOPEN_POSTED) {
                        log("面板再次销毁，已去重跳过 T9");
                    }
                }
            });
            log("面板销毁诊断 hook OK: yh3.D1");
        } catch (Throwable t) { log("面板销毁诊断 hook 失败: " + t); }

        try {
            Class<?> cls = XposedHelpers.findClass("fb3", cl);
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    LAST_L0 = p.thisObject;
                    try {
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override public void run() { /* noop */ }
                        }, 80);
                    } catch (Throwable ignored) {}
                    // 面板打开时清一次失效组：Via 重启后空白页壳没了，
                    // 残留的组名/锁定/成员会被复用同一 id 的新标签"继承"，必须先清干净。
                    try {
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                            @Override public void run() {
                                startupMaintenance(0);
                            }
                        }, 300);
                    } catch (Throwable ignored) {}
                }
            });
            log("面板实例捕获 hook OK: d8.l0<init>");
        } catch (Throwable t) { log("面板实例捕获 hook 失败: " + t); }
    }

    private static int listSizeOfP8() {
        try {
            if (LAST_P8 == null) return -1;
            java.util.List l = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            return l == null ? -1 : l.size();
        } catch (Throwable t) { return -2; }
    }

    /** 取标签对象里我们写入的组壳 URL（非组壳返回 null） */
    private static String shellUrlOfTab(Object tab) {
        if (tab == null) return null;
        for (String f : new String[]{"i", "f11984i"}) {
            try {
                Object v = XposedHelpers.getObjectField(tab, f);
                if (v instanceof String && !((String) v).isEmpty() && isShellUrl((String) v)) {
                    return (String) v;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /** 通知适配器全量刷新。
     *  Via 用 R8 混淆，RecyclerView.Adapter.notifyDataSetChanged() 被改名为 l()：
     *  `public final void l() { this.f1105a.b(); }`（在 RecyclerView.java 的 Adapter 内部类里）
     *  它继承自父类，所以在 t5.f 自己的反编译代码里搜不到，别被误导。 */
    /** 按 id 找它在显示列表 adapter.d 里的位置（-1 表示没有） */
    private static int adapterIndexOfById(int id) {
        try {
            if (LAST_L0 == null) return -1;
            Object ad = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (ad == null) return -1;
            java.util.List d = (java.util.List) XposedHelpers.getObjectField(ad, "d");
            if (d == null) return -1;
            for (int i = 0; i < d.size(); i++) {
                if (tabId(d.get(i)) == id) return i;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    /** 原地改写对象上的 List 字段：clear + addAll，保持 List 对象身份不变。
     *  Via 依赖 adapter.d 与 l0.z0 是同一个 List，替换对象会让两者断开 → 拖动失效。 */
    @SuppressWarnings("unchecked")
    private static boolean writeListInPlace(Object target, String field, java.util.List<Object> src) {
        try {
            if (target == null || src == null) return false;
            Object cur = XposedHelpers.getObjectField(target, field);
            if (cur instanceof java.util.List) {
                java.util.List dst = (java.util.List) cur;
                if (dst == src) return true;              // 已经是同一个对象
                java.util.List<Object> tmp = new java.util.ArrayList<Object>(src);
                dst.clear();
                dst.addAll(tmp);
                return true;
            }
            XposedHelpers.setObjectField(target, field, new java.util.ArrayList<Object>(src));
            return true;
        } catch (Throwable t) { log("writeListInPlace 失败 " + field + ": " + t); return false; }
    }

    /** 双指分工：一指拖着标签排序，另一根手指滑动列表滚动。
     *  ItemTouchHelper 的 onTouchEvent(j$b.a) 只跟踪拖动手指(字段 l)，第二指事件被吞。
     *  这里在拖动中取第二指 MOVE 的位移，直接 recyclerView.scrollBy。 */
    private void hookDualFingerScroll(ClassLoader cl) {
        try {
            final Class<?> jbCls = XposedHelpers.findClass("androidx.recyclerview.widget.i$b", cl);
            final Class<?> rvCls = XposedHelpers.findClass("androidx.recyclerview.widget.RecyclerView", cl);

            // ★ 两个方法都 hook：c=onInterceptTouchEvent, a=onTouchEvent。
            //   拖动中 RecyclerView 拦截后只走 a，只 hook c 收不到第二指事件（实测 0 次）。
            XC_MethodHook handler = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) throws Throwable {
                    try {
                        Object ith = null;
                        for (java.lang.reflect.Field f : p.thisObject.getClass().getDeclaredFields()) {
                            if (f.getType().getName().equals("androidx.recyclerview.widget.i")) {
                                f.setAccessible(true);
                                ith = f.get(p.thisObject);
                                break;
                            }
                        }
                        if (ith == null) {
                            try { ith = XposedHelpers.getObjectField(p.thisObject, "a"); } catch (Throwable ignored) {}
                        }
                        if (ith == null) return;
                        int dragPointer = XposedHelpers.getIntField(ith, "l");
                        android.view.MotionEvent ev = null;
                        for (Object a : p.args) if (a instanceof android.view.MotionEvent) { ev = (android.view.MotionEvent) a; break; }
                        if (ev == null) return;
                        int action = ev.getActionMasked();

                        if (dragPointer == -1) {
                            SECOND_FINGER_LAST_Y = -1f;
                            SECOND_FINGER_ID = -1;
                            return;
                        }
                        int secondIdx = -1;
                        for (int i = 0; i < ev.getPointerCount(); i++) {
                            if (ev.getPointerId(i) != dragPointer) { secondIdx = i; break; }
                        }
                        if (secondIdx < 0) { SECOND_FINGER_LAST_Y = -1f; return; }

                        int pid = ev.getPointerId(secondIdx);
                        float y = ev.getY(secondIdx);
                        if (action == android.view.MotionEvent.ACTION_POINTER_DOWN || SECOND_FINGER_ID != pid) {
                            SECOND_FINGER_ID = pid;
                            SECOND_FINGER_LAST_Y = y;
                            return;
                        }
                        if (SECOND_FINGER_ID == pid && SECOND_FINGER_LAST_Y >= 0f
                                && action == android.view.MotionEvent.ACTION_MOVE) {
                            float delta = SECOND_FINGER_LAST_Y - y;
                            SECOND_FINGER_LAST_Y = y;
                            if (Math.abs(delta) > 0.5f) {
                                Object rv = null;
                                for (Object a : p.args) {
                                    if (a instanceof android.view.View
                                            && a.getClass().getName().contains("RecyclerView")) { rv = a; break; }
                                }
                                if (rv != null) XposedHelpers.callMethod(rv, "scrollBy", 0, (int) delta);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            };
            XposedHelpers.findAndHookMethod(jbCls, "c", rvCls, android.view.MotionEvent.class, handler);
            XposedHelpers.findAndHookMethod(jbCls, "a", rvCls, android.view.MotionEvent.class, handler);
            log("双指分工 hook OK（a+c 双挂）");
        } catch (Throwable t) { log("双指分工 hook 失败: " + t); }
    }

    private static void notifyAdapter(final Object adapter) {
        if (adapter == null) return;
        try {
            // RecyclerView 正在布局/滚动时调 notify 会抛
            // IllegalStateException: Cannot call this method while RecyclerView is computing a layout
            // → 必须推迟到下一帧，否则列表不刷新（表现为"拖动回原位"、"打不开列表"）。
            android.view.View rv = null;
            try {
                if (LAST_L0 != null) rv = (android.view.View) XposedHelpers.getObjectField(LAST_L0, "t0");
            } catch (Throwable ignored) {}
            boolean busy = false;
            if (rv != null) {
                try {
                    java.lang.reflect.Method m = rv.getClass().getMethod("isComputingLayout");
                    Object r = m.invoke(rv);
                    busy = Boolean.TRUE.equals(r);
                } catch (Throwable ignored) {}
                // View 没有 isComputingLayout（是 RecyclerView 的），上面反射已覆盖
            }
            if (busy) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        try { XposedHelpers.callMethod(adapter, "l"); }
                        catch (Throwable t) { log("延迟 notify 失败: " + t); }
                    }
                });
                log("RecyclerView 忙，notify 推迟到下一帧");
                return;
            }
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.callMethod(adapter, "l");
            return;
        } catch (Throwable t) {
            String msg = String.valueOf(t);
            if (msg.contains("computing a layout") || msg.contains("IllegalStateException")) {
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override public void run() {
                        try { XposedHelpers.callMethod(adapter, "l"); }
                        catch (Throwable ignored) {}
                    }
                });
                log("notify 遇布局中，已推迟");
                return;
            }
            log("notifyAdapter l() 失败: " + t);
        }
        try {
            adapter.getClass().getMethod("notifyDataSetChanged").invoke(adapter);
        } catch (Throwable t2) { log("notifyAdapter 兜底也失败: " + t2); }
    }

    /** 面板刚打开时 u0 可能还没赋值：短暂延迟重试几次 */
    private static void retryRefresh() {
        final int[] n = {0};
        final android.os.Handler[] hh = new android.os.Handler[1];
        hh[0] = new android.os.Handler(android.os.Looper.getMainLooper());
        hh[0].postDelayed(new Runnable() {
            @Override public void run() {
                n[0]++;
                Object ad = null;
                try { ad = XposedHelpers.getObjectField(LAST_L0, "s0"); } catch (Throwable ignored) {}
                if (ad != null) { refresh(); return; }
                if (n[0] < 8) hh[0].postDelayed(this, 60);
                else log("刷新放弃：adapter 一直为空");
            }
        }, 60);
    }

    /** 保存显示顺序（按 id，含折叠中的成员，保证展开后位置不丢） */
    private static void saveDisplayOrder(java.util.List<Object> ordered,
                                        java.util.Map<Integer, java.util.Set<Integer>> gm) {
        SharedPreferences p = sp();
        if (p == null) return;
        StringBuilder sb = new StringBuilder();
        java.util.Set<Integer> done = new HashSet<Integer>();
        for (Object o : ordered) {
            int id = tabId(o);
            if (id < 0) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(id);
            done.add(id);
            // 组后面紧跟它的成员（折叠时成员不在这里，也要一起记下来）
            java.util.Set<Integer> ms = gm.get(id);
            if (ms != null) {
                for (int m : ms) {
                    if (done.contains(m)) continue;
                    sb.append('|').append(m);
                    done.add(m);
                }
            }
        }
        p.edit().putString("order_ids", sb.toString()).apply();
    }

    /** 读取保存的显示顺序 → id 名次表 */
    private static java.util.Map<Integer, Integer> loadDisplayRank() {
        java.util.Map<Integer, Integer> rank = new java.util.HashMap<Integer, Integer>();
        SharedPreferences p = sp();
        if (p == null) return rank;
        String s = p.getString("order_ids", "");
        if (s == null || s.isEmpty()) return rank;
        String[] parts = s.split("\\|");
        int r = 0;
        for (String x : parts) {
            try {
                int id = Integer.parseInt(x.trim());
                if (!rank.containsKey(id)) rank.put(id, r++);
            } catch (Throwable ignored) {}
        }
        return rank;
    }

    private static volatile Object LAST_REFRESHED_L0 = null;

    /** 面板打开后自动套用一次顺序。之前只在点击/拖动时刷新，
     *  重开面板就直接显示 Via 原生顺序（组在末尾）→ 表现为"组回底部"。 */
    private static volatile long LAST_PANEL_OPEN_AT = 0L;

    private static void refreshOnPanelOpen() {
        try {
            if (LAST_L0 == null) return;
            // ★ 不再用"实例相等"去重：Via 重开列表常复用同一个 l0 实例，
            //   去重会导致第二次打开时完全不刷新 → 成员显示在组上方（"脱离组"）。
            //   改用时间节流，并强制重排。
            long now = System.currentTimeMillis();
            if (now - LAST_PANEL_OPEN_AT < 250) return;
            LAST_PANEL_OPEN_AT = now;
            PANEL_OPENED_AT = now;   // ★ 标记面板刚打开（r3 会在此窗口内被吞）
            // ★ 只在 refresh 完成（列表布局好）后设一次高度：
            //   打开瞬间列表还没布局，量到的行高不准（组行196 vs 普通168）→ 高度会从812跳到700。
            //   等布局稳定后一次性设对，避免可见的跳动。
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        NEED_STRUCT_REFRESH = true;   // 面板重建后必须重排一次
                        refresh();
                    } catch (Throwable ignored) {}
                    // 再等一帧，确保 RecyclerView 布局完成、行高稳定
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override public void run() {
                            applyPanelHeight("打开稳定后");
                        }
                    }, 60);
                }
            }, 120);
        } catch (Throwable ignored) {}
    }

    private static volatile Object LAST_Q4 = null;

    /** 从面板实例反查 p8（标签管理器）：
     *  l0.y0 (q4$i) --a--> q4 --o0--> p8，同时缓存 q4 用于调用原生移动接口 */
    private static Object p8FromPanel() {
        if (LAST_P8 != null) return LAST_P8;
        try {
            if (LAST_L0 == null) return null;
            Object y0 = XposedHelpers.getObjectField(LAST_L0, "y0");
            if (y0 == null) return null;
            Object q4;
            try { q4 = XposedHelpers.getObjectField(y0, "a"); }
            catch (Throwable t) { q4 = y0; }   // 有的版本直接持有 q4
            if (q4 == null) return null;
            LAST_Q4 = q4;
            Object p8 = null;
            try { p8 = XposedHelpers.getObjectField(q4, "o0"); } catch (Throwable ignored) {}
            if (p8 == null) {
                // 兜底：在字段里找类型名含 p8 的
                for (java.lang.reflect.Field f : q4.getClass().getDeclaredFields()) {
                    f.setAccessible(true);
                    Object v = f.get(q4);
                    if (v != null && v.getClass().getName().equals("qt")) { p8 = v; break; }
                }
            }
            if (p8 != null) { LAST_P8 = p8; log("p8 已从面板反查获得"); }
            return p8;
        } catch (Throwable t) { return null; }
    }

    /** 调 Via 自己的移动接口 p4.a.p(from,to)（拖动排序用的就是它） */
    private static boolean nativeMove(int from, int to) {
        try {
            if (LAST_Q4 == null) p8FromPanel();
            if (LAST_Q4 == null) return false;
            Object m0 = XposedHelpers.getObjectField(LAST_Q4, "M0");
            if (m0 == null) { log("nativeMove: M0 为空"); return false; }
            Object r = XposedHelpers.callMethod(m0, "p", from, to);
            // 验证：M0.c() 和 p8.S0() 是不是同一个列表、顺序是否真的变了
            try {
                java.util.List l1 = (java.util.List) XposedHelpers.callMethod(m0, "c");
                StringBuilder s1 = new StringBuilder();
                if (l1 != null) for (int i = 0; i < Math.min(l1.size(), 8); i++)
                    s1.append(tabId(l1.get(i))).append(',');
                java.util.List l2 = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                StringBuilder s2 = new StringBuilder();
                if (l2 != null) for (int i = 0; i < Math.min(l2.size(), 8); i++)
                    s2.append(tabId(l2.get(i))).append(',');
                log("nativeMove(" + from + "," + to + ")=" + r + " | M0.c=" + s1 + " | S0=" + s2
                    + " | same=" + (l1 == l2));
            } catch (Throwable ignored) {}
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) { log("nativeMove 失败: " + t); return false; }
    }

    /** 真实列表里取 id 的下标（-1 表示没有） */
    private static int realIndexById(int id) {
        try {
            if (LAST_P8 == null) return -1;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null) return -1;
            for (int i = 0; i < real.size(); i++) if (tabId(real.get(i)) == id) return i;
            return -1;
        } catch (Throwable t) { return -1; }
    }

    /** 在真实列表里把组的成员排到组正下方（不动显示列表，所以拖动/点击都不会错位） */
    private static int nativeFold(int gid) {
        int moved = 0;
        try {
            int base = realIndexById(gid);
            if (base < 0) return 0;
            java.util.Set<Integer> mem = membersOf(gid);
            // 组在最底下时下方没空间放成员：先把组整体上移，腾出位置
            try {
                java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                int total = real == null ? 0 : real.size();
                int alive = 0;
                for (int m : mem) if (realIndexById(m) >= 0) alive++;
                if (alive > 0 && base + alive > total - 1) {
                    int newBase = total - 1 - alive;
                    if (newBase < 0) newBase = 0;
                    if (newBase < base) {
                        nativeMove(base, newBase);
                        base = realIndexById(gid);
                        if (base < 0) return 0;
                        log("组在底部，已上移到 " + base + " 以便展开成员");
                    }
                }
            } catch (Throwable ignored) {}
            int insert = base + 1;
            // 关键：按成员"当前在列表里的先后"排序，而不是按集合顺序。
            // 否则每次归位都会把用户手动拖好的顺序打回去。
            java.util.List<Integer> ordered = new java.util.ArrayList<Integer>();
            for (int m : mem) { if (realIndexById(m) >= 0) ordered.add(m); }
            java.util.Collections.sort(ordered, new java.util.Comparator<Integer>() {
                @Override public int compare(Integer a, Integer b) {
                    return realIndexById(a) - realIndexById(b);
                }
            });
            for (int m : ordered) {
                int cur = realIndexById(m);
                if (cur < 0) continue;
                if (cur != insert) {
                    // move(from,to) 是先移除再插入：从前面往后移时，移除后目标索引会前移 1
                    int target = (cur > insert) ? insert : (insert - 1);
                    if (target < 0) target = 0;
                    if (nativeMove(cur, target)) moved++;
                    log("原生移动 组" + gid + " 成员" + m + " " + cur + "->" + target);
                }
                insert++;
            }
        } catch (Throwable t) { log("nativeFold 失败: " + t); }
        return moved;
    }

    /** 对当前所有组做原生归位 */
    private static int applyNativeFold() {
        int total = 0;
        try {
            for (int gid : folderIds()) total += nativeFold(gid);
        } catch (Throwable ignored) {}
        return total;
    }

    /** 组映射自检：同一个标签不能被两个组同时认领，成员也不能是组本身 */
    /** 组壳必须是空白页（file:///... 或 about:）。若某个"组"的标签其实是真实网页，
     *  说明它被误判/被替换了 → 撤销该组，把成员释放回普通标签。 */
    private static void validateFolderShells() {
        // ★★ 启动维护时绝不清组！
        //   杀后台后 Via 异常恢复，组壳 URL 会被恢复成 homepage/真实网页，
        //   或 id 被 Via 复用成别的标签 → 这里一判 !blank 就 clearGroupState
        //   → folder_ids 被清空、所有组数据丢失（实测杀后台丢组根因）。
        //   组的撤销只在用户主动解散组时做，启动阶段宁可留着也不删数据。
        log("validateFolderShells 启动阶段跳过（保护组数据）");
    }

    /** 清理幽灵组：成员为空的组壳标签直接删掉（不留"标签组"空壳）。
     *  只删"确实是组壳 URL 且没有任何成员"的，避免误删刚建的组。 */
    private static void dropEmptyShells() {
        try {
            if (LAST_P8 == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null) return;
            java.util.List<Integer> victims = new java.util.ArrayList<Integer>();
            for (Object o : real) {
                int id = tabId(o);
                if (id < 0) continue;
                String u = tabUrl(o);
                if (!isShellUrl(u)) continue;
                // 用 URL 里的成员判断（URL 是权威来源，不受 SP 时序影响）
                boolean hasMember = false;
                try {
                    String[] info = parseShellUrl(u);
                    if (info != null && info.length > 1 && info[1] != null && !info[1].isEmpty()) {
                        hasMember = true;
                    }
                } catch (Throwable ignored) {}
                if (!hasMember && !membersOf(id).isEmpty()) hasMember = true;
                // ★ 再加一层：SP 里还有成员 URL 记录也保留（payload 可能还没同步）
                if (!hasMember) {
                    SharedPreferences pp = sp();
                    String urls = (pp == null) ? null : pp.getString("folder_member_urls_" + id, null);
                    if (urls != null && !urls.isEmpty()) hasMember = true;
                }
                if (hasMember) continue;                      // 有成员 → 保留
                victims.add(id);
            }
            if (victims.isEmpty()) return;
            for (int vid : victims) {
                // 至少保留一个组壳，避免把最后一个组也删了
                int shells = 0;
                for (Object o : real) if (isShellUrl(tabUrl(o))) shells++;
                if (shells <= 1) break;
                int pos = realIndexById(vid);
                if (pos < 0) continue;
                try { XposedHelpers.callMethod(LAST_P8, "C0", pos); log("删除空壳组 id=" + vid); }
                catch (Throwable t) { log("删除空壳组失败: " + t); }
                Set<Integer> f = folderIds(); f.remove(vid); saveFolderIds(f);
            }
        } catch (Throwable t) { log("dropEmptyShells 失败: " + t); }
    }

    private static void validateGroups() {
        try {
            Set<Integer> seen = new HashSet<Integer>();
            StringBuilder sb = new StringBuilder();
            // ★ 启动时清理脏数据：成员必须是当前列表里存活的标签
            Set<Integer> aliveSet = aliveIds();
            for (int gid : folderIds()) {
                // ★ 用 membersOfSp（直读 SP，无缓存）
                Set<Integer> m = membersOfSp(gid);
                Set<Integer> keep = new HashSet<Integer>();
                for (int x : m) {
                    // ★ 杀后台后 Via 重新分配 id：成员 id 可能恰好等于新组壳 id 或其它组 id。
                    //   用 id 判断"=组本身"/"本身是组"会误删合法成员（实测成员少一个）。
                    //   启动时只清理"确实不在存活列表"的幽灵成员，其余一律保留。
                    if (aliveSet != null && !aliveSet.contains(x)) {
                        log("清理幽灵成员" + x + "（不在存活列表）"); continue;
                    }
                    keep.add(x);
                }
                if (keep.size() != m.size()) {
                    log("清理组" + gid + " 脏成员: " + m + " -> " + keep);
                    saveMembers(gid, keep);
                    saveMemberUrls(gid, keep);     // ★ URL 列表也要同步
                    syncShellUrl(gid);             // ★ 组壳 URL 也要更新
                    invalidateMembersCache();      // ★ 清缓存
                }
                sb.append(" [").append(gid).append(" 名=").append(folderName(gid))
                  .append(" 成员=").append(keep)
                  .append(" 折叠=").append(isCollapsed(gid)).append("]");
            }
            log("组映射:" + sb);
        } catch (Throwable t) { log("validateGroups 失败: " + t); }
    }

    /** 面板打开后的维护：等标签列表真正可用再认领/清理（刚打开时 S0 常为空） */
    private static void startupMaintenance(int tryNo) {
        restoreUuid(); if(uuidMode()){captureUuid();return;}
        try {
            p8FromPanel();
            Set<Integer> alive = aliveIds();
            if (alive == null) {
                if (tryNo < 12) {
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                        @Override public void run() { startupMaintenance(tryNo + 1); }
                    }, 250);
                } else {
                    log("启动维护放弃：标签列表一直不可用");
                }
                return;
            }
            try {
                java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                StringBuilder sb = new StringBuilder();
                if (real != null) for (int i = 0; i < real.size(); i++) {
                    Object t = real.get(i);
                    sb.append("\n  [").append(i).append("] id=").append(tabId(t))
                      .append(" url=").append(tabUrl(t));
                }
                log("标签清单(" + (real == null ? 0 : real.size()) + "):" + sb);
                // 紧凑摘要：每个 tab 的 id + url 前 40 字符（定位多出的主页）
                if (real != null) {
                    StringBuilder cb = new StringBuilder();
                    for (Object tt : real) {
                        String cu = tabUrl(tt);
                        if (cu != null && cu.length() > 40) cu = cu.substring(0, 40);
                        cb.append(tabId(tt)).append("=").append(cu).append("; ");
                    }
                    log("紧凑摘要 " + cb);
                }
                // ★ 诊断：打印每个 tab 的 id 和 URL 前 70 字符，确认组壳 URL 到底是什么
                if (real != null) {
                    StringBuilder ub = new StringBuilder();
                    for (Object t : real) {
                        int ti = tabId(t);
                        String tu = tabUrl(t);
                        if (tu != null && tu.length() > 70) tu = tu.substring(0, 70) + "...";
                        ub.append("\n  id=").append(ti).append(" shell=").append(isShellUrl(tabUrl(t)))
                          .append(" url=").append(tu);
                    }
                    log("URL 诊断:" + ub);
                }
            } catch (Throwable ignored) {}
            // ★ 顺序很关键：先"从组壳 URL 恢复"（组信息就在 URL 里，最可靠），
            //   再清理失效组。反过来会把成员尚未恢复的组当空壳删掉。
            remapByPayload();           // 按签名把组绑到新 id
            rebindByMemberUrls();       // ★ 保底：按"成员 URL 是否还在列表里"找回组壳
            rebuildFoldersFromList();   // SP 为空时靠 URL 重建
            restoreFromShellUrls();
            readoptFolders();
            remapMembersByUrl();
            pruneStale();
            validateFolderShells();
            validateGroups();
            rememberFolderPos();
            dropEmptyShells();   // ★ 放到最后：成员恢复完成后再清理幽灵组
            rescueGroupsFromSp();   // ★ 终极兜底：把有完整数据但漏登记的组补回 folder_ids

        } catch (Throwable t) { log("startupMaintenance 异常: " + t); }
    }

    /** 终极兜底：扫描 SP 里所有"有成员数据"的组 id，补回 folder_ids。
     *  杀后台/异常恢复时，某个清理函数可能把组从 folder_ids 删掉，但成员数据还在——
     *  这里无条件补回，保证组不会凭空消失。 */
    private static void rescueGroupsFromSp() {
        try {
            SharedPreferences p = sp();
            if (p == null) return;
            java.util.Map<String, ?> all = p.getAll();
            java.util.Set<Integer> withData = new java.util.HashSet<Integer>();
            for (String key : all.keySet()) {
                if (key.startsWith("folder_members_")) {
                    String tail = key.substring("folder_members_".length());
                    try {
                        int gid = Integer.parseInt(tail);
                        String v = (String) all.get(key);
                        if (v != null && !v.isEmpty()) withData.add(gid);
                    } catch (Throwable ignored) {}
                }
            }
            Set<Integer> f = folderIds();
            int added = 0;
            for (int gid : withData) {
                // 只补"既有成员 id 又有成员 URL"的组（数据完整才算真组，避免误补残留 key）
                String urls = p.getString("folder_member_urls_" + gid, null);
                if (urls == null || urls.isEmpty()) continue;
                if (!f.contains(gid)) { f.add(gid); added++; log("救命兜底：补回组 " + gid); }
            }
            if (added > 0) saveFolderIds(f);
        } catch (Throwable t) { log("rescueGroupsFromSp 失败: " + t); }
    }

    /** 跨重启重新认领组壳。
     *  组壳是新建的空白页，Via 重启后 id 会变（甚至可能重新编号），
     *  所以按"URL + 位置"把原来的标签认回来，并把组状态迁到新 id 上。 */
    private static void readoptFolders() {
        try {
            Set<Integer> alive = aliveIds();
            if (alive == null) { log("重新认领跳过：列表不可用"); return; }
            SharedPreferences p = sp();
            if (p == null) return;
            java.util.Set<Integer> used = new HashSet<Integer>();
            for (int gid : folderIds()) {
                used.add(gid);
                used.addAll(membersOf(gid));   // 成员不能当组壳
            }

            Set<Integer> f = folderIds();
            boolean changed = false;
            java.util.List<Integer> toRebuild = new java.util.ArrayList<Integer>();
            for (int gid : new java.util.ArrayList<Integer>(f)) {
                if (alive.contains(gid)) {
                    // id 存在不代表还是原来那个标签：Via 重启后 id 会重新分配。
                    // 只有 URL 也对得上，才认定组壳还在（否则会把普通标签误当组）。
                    String savedU = p.getString("folder_url_" + gid, null);
                    String curU = urlOfId(gid);
                    if (savedU == null || curU == null || savedU.equals(curU)) continue;

                    // ★★ URL 对不上时，不能直接判定"丢失"！
                    //   tabUrl() 在标签有 WebView 时返回 WebView 的 URL（homepage），
                    //   我们写的组壳 URL 读不到 → 每次重启都误判丢失 → 无限重建
                    //   （实测：24→25→26→27→28 死循环，每次都复制 11 个成员）。
                    //   改用"这个 id 是不是组壳"来判断，不看 URL 是否相等。
                    if (isShellUrl(curU)) {
                        // 当前就是组壳 → 组壳还在，只是 URL 变了（改名/重建过），更新记录即可
                        p.edit().putString("folder_url_" + gid, curU).apply();
                        log("组 " + gid + " 组壳仍在（URL 已更新），跳过重建");
                        continue;
                    }
                    log("组 " + gid + " 的 id 已被别的标签占用(" + curU + ")，按丢失处理");
                }
                String url = p.getString("folder_url_" + gid, null);
                int idx = p.getInt("folder_index_" + gid, -1);
                int newId = -1;
                java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                if (real != null && url != null) {
                    // 先按位置找，再按 URL 扫
                    if (idx >= 0 && idx < real.size()) {
                        Object t = real.get(idx);
                        int tid = tabId(t);
                        if (tid >= 0 && url.equals(tabUrl(t)) && !used.contains(tid)) newId = tid;
                    }
                    if (newId < 0) {
                        int bestDelta = Integer.MAX_VALUE;
                        for (int i = 0; i < real.size(); i++) {
                            Object t = real.get(i);
                            int tid = tabId(t);
                            if (tid < 0 || used.contains(tid)) continue;
                            if (!url.equals(tabUrl(t))) continue;
                            int d = Math.abs(i - (idx < 0 ? i : idx));
                            if (d < bestDelta) { bestDelta = d; newId = tid; }
                        }
                    }
                }
                if (newId < 0) {
                    // Via 重启后空白页组壳不会被恢复 —— 只要成员还在，就重建一个壳把组救回来
                    Set<Integer> mm = membersOf(gid);
                    boolean hasAliveMember = false;
                    for (int m : mm) if (alive.contains(m)) { hasAliveMember = true; break; }
                    if (hasAliveMember && isFolderId(gid)) {
                        toRebuild.add(gid);   // 串行重建，避免两个壳互相抢
                    } else {
                        log("组 " + gid + " 成员全没了，放弃");
                    }
                    continue;
                }
                // 迁移状态
                android.content.SharedPreferences.Editor e = p.edit();
                String nm = p.getString("folder_name_" + gid, null);
                String mm = p.getString("folder_members_" + gid, null);
                String mu = p.getString("folder_member_urls_" + gid, null);   // ★ 补上成员URL
                boolean col = p.getBoolean("folder_collapsed_" + gid, false);
                if (nm != null) e.putString("folder_name_" + newId, nm);
                if (mm != null) e.putString("folder_members_" + newId, mm);
                if (mu != null) e.putString("folder_member_urls_" + newId, mu);
                e.putBoolean("folder_collapsed_" + newId, col);
                if (p.getString("folder_url_" + gid, null) != null)
                    e.putString("folder_url_" + newId, p.getString("folder_url_" + gid, null));
                e.remove("folder_name_" + gid).remove("folder_members_" + gid)
                 .remove("folder_member_urls_" + gid)
                 .remove("folder_collapsed_" + gid).remove("folder_url_" + gid)
                 .remove("folder_index_" + gid).apply();
                f.remove(gid); f.add(newId);
                Set<Integer> lk0 = lockedIds();
                if (lk0.remove(gid)) { lk0.add(newId); saveLockedIds(lk0); }
                used.add(newId);
                changed = true;
                log("组 " + gid + " 重新认领 -> " + newId + " url=" + url);
            }
            if (changed) saveFolderIds(f);
            if (!toRebuild.isEmpty()) recreateSequential(toRebuild, 0);
        } catch (Throwable t) { log("readoptFolders 异常: " + t); }
    }

    /** 记录组壳的 URL 与当前位置（供重启后认领） */
    private static void rememberFolderPos() {
        try {
            if (LAST_P8 == null) return;
            SharedPreferences p = sp();
            if (p == null) return;
            java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
            if (real == null) return;
            android.content.SharedPreferences.Editor e = p.edit();
            boolean any = false;
            for (int i = 0; i < real.size(); i++) {
                Object t = real.get(i);
                int id = tabId(t);
                if (id < 0 || !isFolderId(id)) continue;
                String u = tabUrl(t);
                if (u != null) { e.putString("folder_url_" + id, u); any = true; }
                e.putInt("folder_index_" + id, i); any = true;
            }
            if (any) e.apply();
        } catch (Throwable t) { log("rememberFolderPos 失败: " + t); }
    }

    /** 串行重建多个组壳，避免并发时互相抢到对方新建的标签 */
    private static void recreateSequential(final java.util.List<Integer> list, final int i) {
        if (i >= list.size()) return;
        recreateShell(list.get(i), new Runnable() {
            @Override public void run() {
                new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(new Runnable() {
                        @Override public void run() { recreateSequential(list, i + 1); }
                    }, 150);
            }
        });
    }

    /** 组壳丢失时重建：新建一个空白页当壳，把原组状态迁移过去（成员本来就是真实网页，还在） */
    private static void recreateShell(final int oldId, final Runnable onDone) {
        try {
            final Object p8 = LAST_P8;
            if (p8 == null) return;
            // ★ 全局锁：有别的重建在跑就排队等
            if (RECREATING_SHELL) {
                log("重建组壳排队 oldId=" + oldId);
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() { recreateShell(oldId, onDone); }
                }, 120);
                return;
            }
            RECREATING_SHELL = true;
            final java.util.IdentityHashMap<Object, Boolean> before =
                    new java.util.IdentityHashMap<Object, Boolean>();
            java.util.List tabs0 = (java.util.List) XposedHelpers.callMethod(p8, "N0");
            if (tabs0 != null) for (Object t : tabs0) if (t != null) before.put(t, Boolean.TRUE);
            log("重建组壳开始 oldId=" + oldId + " 现有标签=" + before.size());

            try {
                XposedHelpers.callMethod(p8, "d1",
                        new Class<?>[]{String.class, boolean.class, int.class},
                        new Object[]{null, Boolean.FALSE, -1});
            } catch (Throwable te) {
                RECREATING_SHELL = false;   // ★ 失败也要释放锁，防死循环
                log("重建调 e1 失败: " + te);
                if (onDone != null) onDone.run();
                return;
            }

            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            final int[] tries = {0};
            final Runnable[] poll = new Runnable[1];
            poll[0] = new Runnable() {
                @Override public void run() {
                    int nid = -1;
                    try {
                        java.util.List tabs = (java.util.List) XposedHelpers.callMethod(p8, "N0");
                        if (tabs != null) for (Object t : tabs) {
                            if (t == null) continue;
                            if (before.containsKey(t)) continue;      // 老标签
                            // ★ 只认"空白页"的新标签（重建出来的壳一定是空白）
                            String u = tabUrl(t);
                            boolean blank = (u == null) || u.isEmpty()
                                    || u.startsWith("about:blank") || u.contains("homepage");
                            if (!blank) continue;
                            nid = tabId(t);
                            log("重建识别到新壳 id=" + nid + " url=" + u);
                            break;
                        }
                    } catch (Throwable ignored) {}
                    if (nid < 0) {
                        tries[0]++;
                        if (tries[0] < 30) { h.postDelayed(poll[0], 80); return; }
                        RECREATING_SHELL = false;
                        log("重建组壳失败 原组=" + oldId);
                        if (onDone != null) onDone.run();
                        return;
                    }
                    if (!isFolderId(oldId)) {          // 期间被解散：不要再复活
                        RECREATING_SHELL = false;
                        log("组 " + oldId + " 已不存在，放弃重建");
                        if (onDone != null) onDone.run();
                        return;
                    }
                    migrateGroup(oldId, nid);
                    // ★ 迁移完必须把名字和成员写进新组壳的 URL！
                    //   否则新壳的 payload 是空的 → 重启后名字丢失、被当成"标签组1"。
                    try {
                        String nm = folderName(nid);
                        if (nm == null || nm.isEmpty()) {
                            SharedPreferences pp = sp();
                            if (pp != null) nm = pp.getString("folder_name_" + nid, null);
                        }
                        String wantUrl = buildShellUrl(nid, -1, nm);
                        // 直接写进新标签的 URL 字段
                        java.util.List tabs2 = (java.util.List) XposedHelpers.callMethod(p8, "N0");
                        if (tabs2 != null) {
                            for (Object t : tabs2) {
                                if (tabId(t) != nid) continue;
                                try { XposedHelpers.setObjectField(t, "i", wantUrl); } catch (Throwable ignored) {}
                                try { XposedHelpers.setObjectField(t, "f11984i", wantUrl); } catch (Throwable ignored) {}
                                break;
                            }
                        }
                        SharedPreferences pp2 = sp();
                        if (pp2 != null) {
                            pp2.edit().putString("folder_url_" + nid, wantUrl).commit();
                            pp2.edit().putString("folder_name_" + nid, nm == null ? "标签组" : nm).commit();
                        }
                        log("重建组壳已写入 payload nid=" + nid + " 名=" + nm
                            + " 成员数=" + countPayloadMembers(wantUrl));
                    } catch (Throwable tt) { log("重建写 payload 失败: " + tt); }
                    RECREATING_SHELL = false;
                    if (onDone != null) onDone.run();
                }
            };
            h.postDelayed(poll[0], 80);
        } catch (Throwable t) { RECREATING_SHELL = false; log("recreateShell 失败: " + t); }
    }

    /** 迁移/重建前把全部组状态打成快照备份，出问题可回滚 */
    private static void backupState(String why) {
        try {
            SharedPreferences p = sp();
            if (p == null) return;
            StringBuilder sb = new StringBuilder();
            for (int gid : folderIds()) {
                sb.append(gid).append(':')
                  .append(folderName(gid)).append(':')
                  .append(membersOf(gid)).append(':')
                  .append(isCollapsed(gid)).append(':')
                  .append(lockedIds().contains(gid)).append(';');
            }
            p.edit().putString("backup_" + System.currentTimeMillis() % 100000, sb.toString()).apply();
            log("已备份组状态(" + why + "): " + sb);
        } catch (Throwable t) { log("备份失败: " + t); }
    }

    /** 把组状态从 oldId 迁到 newId */
    /** 迁移组记录（两参数版：内部取 sp()，统一走完整迁移 + 立刻同步组壳 URL）。 */
    private static void migrateGroup(int oldId, int newId) {
        try {
            SharedPreferences p = sp();
            if (p == null || oldId == newId) return;
            backupState("迁移" + oldId + "->" + newId);
            // ★ 统一走完整版（含 member_urls / payload / index），
            //   否则新 id 的 member_urls 是空的 → 重启后组壳 payload 也空 → 丢组。
            migrateGroup(oldId, newId, p);
            // 迁移完立刻把数据写进新组壳的 URL（payload 是重启恢复的权威来源）
            try { syncShellUrl(newId); } catch (Throwable ignored) {}
            Set<Integer> f = folderIds();
            f.remove(oldId); f.add(newId);
            saveFolderIds(f);
            Set<Integer> lk = lockedIds();
            if (lk.remove(oldId)) { lk.add(newId); saveLockedIds(lk); }
            log("组壳重建 " + oldId + " -> " + newId);
            refresh();
        } catch (Throwable t) { log("migrateGroup(2) 失败: " + t); }
    }

    /** 把组壳挪到指定成员的上方 */
    private static void positionShellAbove(int gid, int memberId) {
        try {
            p8FromPanel();
            int si = realIndexById(gid);
            int mi = realIndexById(memberId);
            if (si < 0 || mi < 0) return;
            if (si == mi - 1) return;              // 已经紧挨在上方
            // move(from,to) 语义：先移除再插到 to。
            // 壳在成员后面时插到 mi 就在成员上方；壳在成员前面时要插到 mi-1。
            int target = (si > mi) ? mi : (mi - 1);
            if (target < 0) target = 0;
            nativeMove(si, target);
            log("组壳上移 " + gid + " " + si + "->" + target);
        } catch (Throwable t) { log("positionShellAbove 失败: " + t); }
    }

    private static void refresh() {
        try {
            p8FromPanel();
            refreshTabBadge();
            // ★ 拖动过程中（以及松手后的短暂窗口）绝不重排：
            //   Via 的 onMove 改真实列表时会触发 q3 重建 → 我们又重排 → 覆盖拖动结果
            //   → 用户看到"普通标签乱动"。拖动期间显示层交给 Via 自己管。
            if (DRAG_HOLDER != null || System.currentTimeMillis() < DRAG_SUPPRESS_UNTIL) {
                NEED_STRUCT_REFRESH = false;
                log("拖动中跳过重排 holder=" + (DRAG_HOLDER != null)
                    + " 剩余抑制ms=" + (DRAG_SUPPRESS_UNTIL - System.currentTimeMillis()));
                return;
            }
            // ★ 消费 NEED_FOLD：建组/加成员后把成员在真实列表里归位到组下方。
            //   之前 NEED_FOLD 被设置但从没消费 → applyNativeFold 从未调用 → 组内排序不工作。
            if (NEED_FOLD) {
                NEED_FOLD = false;
                int moved = applyNativeFold();
                if (moved > 0) log("组内排序归位 " + moved + " 个成员");
            }
            // ★ 只有"结构变化"时才重排显示层（建组/加成员/折叠切换）。
            //   普通刷新（拖动后、删标签后）绝不能重排 —— 那会把 Via 刚算好的顺序覆盖掉，
            //   表现为"拖动回原位"、"顺序反复横跳"。
            if (!NEED_STRUCT_REFRESH) {
                try {
                    if (LAST_L0 != null) {
                        Object ad0 = XposedHelpers.getObjectField(LAST_L0, "s0");
                        if (ad0 != null) notifyAdapter(ad0);
                        // ★ 轻量刷新不调 r3()：r3 自带 TransitionManager 动画，
                        //   打开列表/普通刷新时调用会白播一次收缩动画（卡顿+抖动）。
                        //   高度只在真正折叠/展开时由 recountPanelHeight/expandPanelHeight 调整。
                    }
                } catch (Throwable ignored) {}
                return;
            }
            NEED_STRUCT_REFRESH = false;
            if (LAST_L0 == null) return;
            Object adapter = XposedHelpers.getObjectField(LAST_L0, "s0");
            if (adapter == null) { retryRefresh(); return; }
            java.util.List cur = (java.util.List) XposedHelpers.getObjectField(adapter, "d");
            if (cur == null) { retryRefresh(); return; }
            // ★ 顺序以"当前显示顺序(adapter.d)"为准 —— 这就是主人拖动后的顺序。
            //   之前按 p8.S0() 排序，而空白页壳在真实列表里本来就在末尾，
            //   于是拖动后组会"瞬移到最下面"。显示顺序才是用户能控制的。
            java.util.List<Object> src = new java.util.ArrayList<Object>();
            java.util.Set<Integer> seen = new java.util.HashSet<Integer>();
            for (int i = 0; i < cur.size(); i++) {
                Object o = cur.get(i);
                if (o == null) continue;
                int oid = tabId(o);
                if (oid < 0) { src.add(o); continue; }
                if (seen.contains(oid)) continue;
                seen.add(oid);
                src.add(o);
            }
            // 补上显示列表里暂时没有的（例如折叠中的成员），避免展开时找不到
            if (LAST_P8 != null) {
                try {
                    java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                    if (real != null) {
                        for (Object o : real) {
                            if (o == null) continue;
                            int oid = tabId(o);
                            if (oid < 0 || seen.contains(oid)) continue;
                            seen.add(oid);
                            src.add(o);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            int mode = reorderMode();

            // 方案3（默认）：完全不重排显示列表，只在 Via 真实列表里把成员排到组下方。
            // 显示列表 == 真实列表，所以拖动排序、点击、滚动全部走 Via 原生逻辑，不会错位。
            if (mode == 3) {
                // 显示层重排（唯一正确的做法）：
                //   真实列表 p8.S0() 一个字都不动（Via 自己维护，不会乱），
                //   只重排 adapter.d —— 组后面紧跟它的成员，其余标签按原相对顺序。
                //   这样展开时成员就在组下面，不会有"散落在远处"的空位。
                // ★ 源数据必须用真实列表 S0()，不能用 adapter.d：
                //   折叠时成员已被我们从 adapter.d 移除，再读 d 就永远拿不回来（展开不更新的原因）。
                java.util.List<Object> base = new java.util.ArrayList<Object>();
                java.util.Set<Integer> seenId = new HashSet<Integer>();
                try {
                    java.util.List real = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                    if (real != null) {
                        for (Object o : real) {
                            if (o == null) continue;
                            int oid = tabId(o);
                            if (oid < 0 || seenId.contains(oid)) continue;
                            seenId.add(oid);
                            base.add(o);
                        }
                    }
                } catch (Throwable ignored) {}
                if (base.isEmpty()) base = new java.util.ArrayList<Object>(cur);
                // ★ 用"保存的显示顺序"排 base：
                //   Via 拖动只改显示层 adapter.d，不会改真实列表 S0()，
                //   所以按 S0() 顺序重建就会把用户拖动结果抹掉（回原位）。
                //   这里先按 order_ids 重排，拖动结果就保住了。
                try {
                    final java.util.Map<Integer, Integer> savedRank = loadDisplayRank();
                    if (!savedRank.isEmpty()) {
                        java.util.Collections.sort(base, new java.util.Comparator<Object>() {
                            @Override public int compare(Object a, Object b) {
                                // ★ 稳定排序：只比较"两边都在 order_ids 里"的标签。
                                //   新标签（order_ids 里没有）保持原始相对位置，
                                //   否则会被一律排到末尾 → "后台打开"的标签跑到列表底部，
                                //   而不是跟在当前焦点标签后面（Via 原生行为）。
                                Integer ra = savedRank.get(tabId(a));
                                Integer rb = savedRank.get(tabId(b));
                                if (ra == null || rb == null) return 0;
                                return ra - rb;
                            }
                        });
                    }
                } catch (Throwable t) { log("按保存顺序排序失败: " + t); }
                final java.util.List<Object> srcList = base;
                {
                    StringBuilder bb = new StringBuilder();
                    for (int i0 = 0; i0 < Math.min(base.size(), 24); i0++) {
                        int bid = tabId(base.get(i0));
                        bb.append(bid).append(isFolderId(bid) ? "*" : "").append(',');
                    }
                    StringBuilder rr = new StringBuilder();
                    try {
                        java.util.List rl = (java.util.List) XposedHelpers.callMethod(LAST_P8, "N0");
                        if (rl != null) for (Object o : rl) {
                            int rid = tabId(o);
                            rr.append(rid).append(isFolderId(rid) ? "*" : "").append(',');
                        }
                    } catch (Throwable ignored) {}
                }

                java.util.Map<Integer, java.util.Set<Integer>> gm =
                        new java.util.HashMap<Integer, java.util.Set<Integer>>();
                for (int gid : folderIds()) gm.put(gid, membersOf(gid));

                // ★ 折叠成员不再从显示列表移除！
                //   移除会让 adapter.d 比真实列表短 → Via 拖动按显示索引操作真实列表 → 错位。
                //   改为保留在列表里、由渲染层隐藏（height=0 + GONE）。
                java.util.Set<Integer> hidden = new HashSet<Integer>();

                java.util.List<Object> ordered = new java.util.ArrayList<Object>();
                java.util.Set<Integer> placed = new HashSet<Integer>();

                for (Object o : srcList) {
                    int id = tabId(o);
                    if (id < 0 || placed.contains(id)) continue;
                    if (isFolderId(id)) {
                        ordered.add(o); placed.add(id);
                        java.util.Set<Integer> mm = gm.get(id);
                        if (mm != null) {
                            // 成员按"当前显示顺序"跟随，保持用户拖出来的相对次序
                            for (Object m : srcList) {
                                int mid = tabId(m);
                                if (mid < 0 || placed.contains(mid)) continue;
                                if (!mm.contains(mid)) continue;
                                ordered.add(m); placed.add(mid);
                            }
                        }
                    } else if (groupOfId(id) >= 0) {
                        continue;   // 成员由它所属的组带出，这里跳过
                    } else {
                        ordered.add(o); placed.add(id);
                    }
                }
                // 兜底：漏掉的补到末尾（绝不丢标签）
                for (Object o : srcList) {
                    int id = tabId(o);
                    if (id >= 0 && placed.contains(id)) continue;
                    ordered.add(o);
                    if (id >= 0) placed.add(id);
                }

                // ===== 诊断：一次打印全部关键状态（不截断），便于定位"成员脱离组" =====
                try {
                    StringBuilder gmDbg = new StringBuilder();
                    for (java.util.Map.Entry<Integer, java.util.Set<Integer>> en : gm.entrySet()) {
                        gmDbg.append(en.getKey()).append('=').append(en.getValue()).append(' ');
                    }
                    StringBuilder srcDbg = new StringBuilder();
                    for (Object o : srcList) {
                        int sid = tabId(o);
                        srcDbg.append(sid).append(isFolderId(sid) ? "*" : "").append(',');
                    }
                    StringBuilder ordDbg = new StringBuilder();
                    for (Object o : ordered) {
                        int oid = tabId(o);
                        boolean isG = isFolderId(oid);
                        int own = groupOfId(oid);
                        ordDbg.append(oid).append(isG ? "*" : (own >= 0 ? "'" : "")).append(',');
                    }
                } catch (Throwable t) { log("诊断失败: " + t); }

                try {
                    StringBuilder dbg = new StringBuilder();
                    int c0 = 0;
                    for (Object o : ordered) {
                        if (c0++ > 12) break;
                        int oid = tabId(o);
                        dbg.append(oid).append(isFolderId(oid) ? "(组)" : "").append(',');
                    }
                    // ★★ 绝不替换 List 对象！Via 让 adapter.d 与 l0.z0 共享同一个 List，
                    //     一旦换成新对象，两者断开 → Via 拖动只改自己的列表，
                    //     adapter.d 永远不变 → 视觉上"松手跳回原位"。
                    //     正确做法：原地 clear + addAll，保持对象身份不变。
                    writeListInPlace(adapter, "d", ordered);
                } catch (Throwable t) { log("显示列表写入失败: " + t); }

                notifyAdapter(adapter);
                // 高度重算要等布局完成：立刻算会按旧高度，导致删标签后残留一行空白。
                recountPanelHeight();
                // log("显示层重排 项数=" + ordered.size() + " 源=" + srcList.size() + " 隐藏=" + hidden.size());
                return;
            }

            // ★ 还原上次的显示顺序：重开面板时 Via 用真实列表重建（组在末尾），
            //   这里按保存的 id 名次排序，组就能回到主人拖到的位置。
            final java.util.Map<Integer, Integer> savedRank = loadDisplayRank();
            if (!savedRank.isEmpty()) {
                final java.util.Map<Integer, Integer> rk = savedRank;
                java.util.Collections.sort(src, new java.util.Comparator<Object>() {
                    @Override public int compare(Object a, Object b) {
                        return rankVal(rk, tabId(a)) - rankVal(rk, tabId(b));
                    }
                });
            }

            // 方案0：保位置 —— 不重排，只刷新，成员在 Via 原生位置
            if (mode == 0) {
                notifyAdapter(adapter);
                recountPanelHeight();
                log("刷新(保位置 mode=0): " + src.size() + " 项");
                return;
            }

            java.util.Map<Integer, java.util.Set<Integer>> groupMembers = new java.util.HashMap<Integer, java.util.Set<Integer>>();
            for (int gid : folderIds()) groupMembers.put(gid, membersOf(gid));

            // 折叠组的成员：从显示列表里彻底移除（不是高度0隐藏），避免黑边和残影。
            // 同时记入 placed，防止末尾兜底把它们又补回来（那正是"最后一个标签变两个"的原因）。
            final java.util.Set<Integer> hidden = new java.util.HashSet<Integer>();
            for (int gid : folderIds()) {
                if (!isCollapsed(gid)) continue;
                java.util.Set<Integer> mm = groupMembers.get(gid);
                if (mm != null) hidden.addAll(mm);
            }

            java.util.List<Object> ordered = new java.util.ArrayList<Object>();
            java.util.Set<Integer> placed = new java.util.HashSet<Integer>();

            // 方案2：组固定顶部 —— 先放所有组+其成员，再放普通标签
            if (mode == 2) {
                for (int i = 0; i < src.size(); i++) {
                    Object o = src.get(i);
                    int id = tabId(o);
                    if (id < 0 || !isFolderId(id)) continue;
                    ordered.add(o); placed.add(id);
                    for (int j = 0; j < src.size(); j++) {
                        Object m = src.get(j);
                        int mid = tabId(m);
                        if (mid >= 0 && !placed.contains(mid) && groupMembers.get(id).contains(mid)) {
                            if (hidden.contains(mid)) { placed.add(mid); continue; }   // 折叠：不显示但算已处理
                            ordered.add(m); placed.add(mid);
                        }
                    }
                }
                for (int i = 0; i < src.size(); i++) {
                    Object o = src.get(i);
                    int id = tabId(o);
                    if (id < 0 || placed.contains(id)) continue;
                    if (hidden.contains(id)) { placed.add(id); continue; }
                    ordered.add(o); placed.add(id);
                }
            } else {
                // 方案1：保向下从属 —— 成员紧跟组后（默认）
                // 先记录"列表里真实存在的组"，避免孤儿成员(所属组已不在列表)被 skip 后永久丢失
                final java.util.Set<Integer> presentGroups = new java.util.HashSet<Integer>();
                for (int i = 0; i < src.size(); i++) {
                    int pid = tabId(src.get(i));
                    if (pid >= 0 && isFolderId(pid)) presentGroups.add(pid);
                }
                for (int i = 0; i < src.size(); i++) {
                    Object o = src.get(i);
                    int id = tabId(o);
                    if (id < 0) continue;
                    if (isFolderId(id)) {
                        ordered.add(o); placed.add(id);
                        for (int j = 0; j < src.size(); j++) {
                            Object m = src.get(j);
                            int mid = tabId(m);
                            if (mid >= 0 && !placed.contains(mid) && groupMembers.get(id).contains(mid)) {
                                if (hidden.contains(mid)) { placed.add(mid); continue; }
                                ordered.add(m); placed.add(mid);
                            }
                        }
                    } else if (presentGroups.contains(groupOfId(id)) || hidden.contains(id)) {
                        placed.add(id);
                        continue;   // 只跳过"组确实存在"的成员，孤儿成员照常显示
                    } else {
                        ordered.add(o); placed.add(id);
                    }
                }
            }
            // ★ 兜底：任何还没放进去的项一律补到末尾，绝不丢标签（折叠成员除外）
            for (int i = 0; i < src.size(); i++) {
                Object o = src.get(i);
                int id = tabId(o);
                if (id >= 0 && placed.contains(id)) continue;
                if (id >= 0 && hidden.contains(id)) continue;
                ordered.add(o);
                if (id >= 0) placed.add(id);
            }
            // ★ 直接给字段赋新 ArrayList。
            //   原地 clear()/addAll() 在 Via 把 d 换成不可变 List 时会抛
            //   UnsupportedOperationException，而异常被吞掉 → 表现为"第二次点就不动了"。
            boolean okD = false, okZ = false;
            try {
                writeListInPlace(adapter, "d", ordered);
                okD = true;
            } catch (Throwable t) { log("写入 adapter.d 失败: " + t); }
            try {
                writeListInPlace(LAST_L0, "x0", ordered);
                okZ = true;
            } catch (Throwable t) { log("写入 l0.z0 失败: " + t); }
            // 记下这次的实际显示顺序，重新打开面板时按它还原
            try { saveDisplayOrder(ordered, groupMembers); } catch (Throwable t) { log("保存顺序失败: " + t); }
            notifyAdapter(adapter);
            // 面板高度 = min(可用高, 单项高 × z0.size())，必须在列表与 notify 都就位后算；
            // 连算三次（立刻 / 下一帧 / 再一帧），否则高度会停在旧值 → 能滑到黑边外。
            // ★ 只算一次，且用 recountPanelHeight（内含幂等检查：高度没变就不播动画）
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() { recountPanelHeight(); }
            });
            log("显示列表已重排 mode=" + mode + " 项数=" + ordered.size() + " d=" + okD + " z0=" + okZ);
        } catch (Throwable t) { log("刷新异常: " + t); }
    }
}

