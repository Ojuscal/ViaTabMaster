package io.github.ojuscal.viatabmaster;

/**
 * Via 7.5.0 混淆符号对照表 —— 集中管理所有"硬编码的混淆名"。
 *
 * <p>为什么要有这个文件：
 * Via 用 R8 混淆，类名/方法名/字段名都是单字母（{@code d8.l0}、{@code u0}、{@code S0}）。
 * 适配新版 Via 时，如果这些名字散落在 5000 行代码里，改一遍要一整天。
 * 集中在这里后，适配只需要改这一个文件。
 *
 * <h3>适配新版本 Via 的流程</h3>
 * <ol>
 *   <li>反编译新版：{@code jadx -d out app.apk}</li>
 *   <li>按 {@code 混淆名定位手册.md} 里的方法逐个找出新名字</li>
 *   <li>只改本文件，重新编译</li>
 *   <li>跑一遍验证清单</li>
 * </ol>
 *
 * <h3>稳定性分级</h3>
 * <table>
 *   <tr><th>级别</th><th>说明</th><th>示例</th></tr>
 *   <tr><td>稳定</td><td>Android 标准 API，永不变化</td><td>{@code RecyclerView}、{@code itemView}</td></tr>
 *   <tr><td>较稳定</td><td>Via 保留了原始包名，大版本可能变</td><td>{@code mark.via.browser.p8}</td></tr>
 *   <tr><td>易变</td><td>纯混淆名，每次构建都可能不同</td><td>{@code d8.l0}、{@code u0}、{@code S0}</td></tr>
 * </table>
 *
 * @author YG / Little Code Sauce
 * @version Via 7.5.0（2026-12 验证）
 */
public final class ViaNames {

    private ViaNames() {}

    // ==================================================================
    // 一、类名
    // ==================================================================

    /**
     * 标签面板 Fragment（标签列表的本体）。
     *
     * <p>关键字段：{@link #F_PANEL_ADAPTER}（adapter）、{@link #F_PANEL_RV}（RecyclerView）、
     * {@link #F_PANEL_Z0}（高度列表，与 adapter.d 共享同一对象）。
     * <p>关键方法：{@link #M_SET_LIST}（设原始列表）、{@link #M_PANEL_HEIGHT}（算面板高度）、
     * {@link #M_PANEL_RESIZE}（动画改高度）。
     * <p>稳定性：<b>易变</b>
     */
    public static final String CLS_PANEL = "d8.l0";

    /**
     * 标签行的 ViewHolder 渲染器。
     *
     * <p>方法 {@code b(holder, item)} 是"绑定一行"的回调，我们的渲染逻辑全在这里。
     * <p>内部类 {@code d8.y$a} 是关闭按钮的点击处理。
     * <p>稳定性：<b>易变</b>
     */
    public static final String CLS_TAB_ROW = "d8.y";
    public static final String CLS_TAB_ROW_CLOSE = "d8.y$a";

    /**
     * 标签对象基类 / 实现类。
     *
     * <p>{@code r4.d} 是真正的标签实现，持有 WebView 和 URL。
     * <p>{@code r4.g} 是"标签创建参数"基类，{@code r4.h} 是"用 URL 创建标签"的参数。
     * <p>稳定性：<b>易变</b>
     */
    public static final String CLS_TAB_BASE = "r4.a";
    public static final String CLS_TAB = "r4.d";
    public static final String CLS_TAB_ARG = "r4.g";
    public static final String CLS_TAB_ARG_URL = "r4.h";

    /**
     * 标签管理器（标签列表的真正数据源）。
     *
     * <p>关键方法：{@link #M_TAB_LIST}（取真实列表）、{@link #M_DELETE}（删标签）、
     * {@link #M_CURRENT_INDEX}（当前标签下标）、{@link #M_NEW_TAB}（新建标签）、
     * {@link #M_ADD_TAB}（在指定位置加标签）。
     * <p>稳定性：<b>较稳定</b>（保留了原始包名）
     */
    public static final String CLS_TAB_MANAGER = "mark.via.browser.p8";

    /**
     * 浏览器主控制器（Activity 级）。
     *
     * <p>关键方法：{@link #M_PANEL_OPEN}（打开标签列表）、{@link #M_PANEL_HIDDEN}（面板是否收起）、
     * {@link #M_USERSCRIPT_INJECT}（注入用户脚本）。
     * <p>关键字段：{@link #F_Q4_P8}（指向 p8）、{@link #F_Q4_M0}（指向 p4.a 标签列表实现）。
     * <p>稳定性：<b>较稳定</b>
     */
    public static final String CLS_BROWSER = "mark.via.browser.q4";

    /**
     * 底部标签按钮（显示标签数量的角标）。
     *
     * <p>方法 {@code setTabSize(int)} 是设置角标数字的入口。
     * <p>稳定性：<b>较稳定</b>
     */
    public static final String CLS_TAB_BADGE = "mark.via.common.widget.g0";

    /**
     * ItemTouchHelper（拖动排序的核心）。
     *
     * <p>Via 把它 R8 成了 {@code androidx.recyclerview.widget.j}，
     * 内部类 {@code j$b} 实现 {@code RecyclerView.s}（onTouchEvent）。
     * <p>字段 {@code l} 记录"当前正在拖动的手指 id"。
     * <p>稳定性：<b>易变</b>（虽然是 androidx 包名，但类名被改了）
     */
    public static final String CLS_ITEM_TOUCH = "androidx.recyclerview.widget.j";
    public static final String CLS_ITEM_TOUCH_INNER = "androidx.recyclerview.widget.j$b";

    /**
     * 底部弹出菜单。
     * <p>稳定性：<b>易变</b>
     */
    public static final String CLS_BOTTOM_SHEET = "q5.k$l";

    /**
     * Android 标准类（永远稳定，不需要适配）。
     */
    public static final String CLS_RV = "androidx.recyclerview.widget.RecyclerView";
    public static final String CLS_RV_HOLDER = "androidx.recyclerview.widget.RecyclerView$d0";

    // ==================================================================
    // 二、字段名
    // ==================================================================

    /** 标签面板 → 适配器（{@code t5.f}）。稳定性：易变 */
    public static final String F_PANEL_ADAPTER = "u0";

    /** 标签面板 → RecyclerView。稳定性：易变 */
    public static final String F_PANEL_RV = "v0";

    /**
     * 标签面板 → 高度列表（{@code List<Object>}）。
     *
     * <p><b>极其重要</b>：它与 {@code adapter.d} 是<b>同一个 List 对象</b>
     * （Via 在 {@code d8.l0.V1()} 里做的 {@code this.f3969u0 = new t5.f(this.f3974z0)}）。
     * <p>所以：
     * <ul>
     *   <li>改顺序必须用 {@code clear() + addAll()}（原地改），绝不能 {@code setObjectField} 换新 List</li>
     *   <li>绝不能用 {@code add()} / {@code remove()} 增删元素 —— 那会直接改真实标签列表</li>
     * </ul>
     * <p>稳定性：易变
     */
    public static final String F_PANEL_Z0 = "z0";

    /** 标签面板 → 父控制器（{@code q4$i}），可反查到 q4 和 p8。稳定性：易变 */
    public static final String F_PANEL_Y0 = "y0";

    /** 适配器 → 显示列表（与 {@link #F_PANEL_Z0} 是同一对象）。稳定性：易变 */
    public static final String F_ADAPTER_LIST = "d";

    /**
     * 标签对象 → URL 字符串字段。
     *
     * <p><b>重要</b>：{@code getUrl()} 在标签有 WebView 时返回 WebView 的 URL，
     * 忽略这个字段。所以我们写组壳 URL 到这个字段后，读回来可能是 homepage。
     * <p>判断"这是不是组壳"必须用 {@code isShellUrl(url)}，不能用 {@code savedUrl.equals(currentUrl)}。
     * <p>稳定性：易变
     */
    public static final String F_TAB_URL = "i";
    public static final String F_TAB_URL_ALT = "f11984i";   // 备用名（jadx 有时用完整名）

    /** 浏览器主控制器 → p8。稳定性：易变 */
    public static final String F_Q4_P8 = "o0";

    /** 浏览器主控制器 → p4.a（标签列表实现）。稳定性：易变 */
    public static final String F_Q4_M0 = "M0";

    /** ItemTouchHelper → 当前拖动的手指 id（-1 表示没在拖）。稳定性：易变 */
    public static final String F_ITH_POINTER = "l";

    /** ViewHolder → itemView（Android 标准字段，永远稳定）。 */
    public static final String F_HOLDER_ITEM_VIEW = "itemView";

    // ==================================================================
    // 三、方法名
    // ==================================================================

    /**
     * p8 → 取真实标签列表（{@code List<r4.a>}）。
     *
     * <p>这是<b>唯一权威</b>的标签顺序来源，但注意：Via 拖动只改显示层，
     * 不改这个列表，所以恢复顺序要用 {@code order_ids}。
     * <p>稳定性：易变
     */
    public static final String M_TAB_LIST = "S0";

    /**
     * p8 → 删除指定位置的标签。
     *
     * <p>内部会调 {@code p4.c.v(i)} 逐个 notify，动画天然生效。
     * <p>注意：hook 它时必须有递归保护，否则会无限递归 → ANR。
     * <p>稳定性：易变
     */
    public static final String M_DELETE = "D0";

    /** p8 → 当前标签下标。稳定性：易变 */
    public static final String M_CURRENT_INDEX = "M0";

    /**
     * p8 → 新建标签（{@code j1(String url, boolean switchTo)}）。
     *
     * <p>{@code url == null} 时建空白页；{@code switchTo == false} 时后台建、不切换。
     * <p>稳定性：易变
     */
    public static final String M_NEW_TAB = "j1";

    /**
     * p8 → 在指定位置加标签（{@code z0(r4.g arg, boolean switchTo, int index)}）。
     *
     * <p>这是建组壳用的：传 {@code r4.h(url)} 参数 + {@code index} 指定位置。
     * <p>稳定性：易变
     */
    public static final String M_ADD_TAB = "z0";

    /**
     * 标签面板 → 设置原始列表（{@code q3(List, int)}）。
     *
     * <p>Via 每次重建列表都会调它。hook 它的 after 里必须强制重排，
     * 否则成员会显示在组上方（"脱离组"）。
     * <p>稳定性：易变
     */
    public static final String M_SET_LIST = "q3";

    /**
     * 标签面板 → 计算面板高度（{@code l3()}）。
     *
     * <p>实现是 {@code Math.min(可用高度, 行高 × z0.size())}。
     * 注意 {@code z0} 含折叠成员，所以要按"可见行数"修正，否则底部留空隙。
     * <p>稳定性：易变
     */
    public static final String M_PANEL_HEIGHT = "l3";

    /**
     * 标签面板 → 动画改面板高度（{@code n3(boolean)}）。
     * <p>稳定性：易变
     */
    public static final String M_PANEL_RESIZE = "n3";

    /**
     * 标签面板 → 点击校正（{@code b3(...)}）。
     * <p>稳定性：易变
     */
    public static final String M_PANEL_CLICK = "b3";

    /**
     * 浏览器主控制器 → 打开标签列表（{@code Q9()}）。
     *
     * <p>实现：{@code FragmentUtils 显示 d8.l0}。
     * <p><b>警告</b>：拦截它会导致"能打开但关不掉"，不要用来做门禁。
     * <p>稳定性：易变
     */
    public static final String M_PANEL_OPEN = "Q9";

    /**
     * 浏览器主控制器 → 面板是否已收起（{@code D7()}，true = 已收起）。
     *
     * <p>建组壳期间可以拦它返回 false 来抑制面板自动收起，
     * 但只能拦一次，长期返回 false 会让 Via 内部状态错乱（面板打不开）。
     * <p>稳定性：易变
     */
    public static final String M_PANEL_HIDDEN = "D7";

    /**
     * 浏览器主控制器 → 注入用户脚本引导代码（{@code K(WebView)}）。
     *
     * <p>它检查 {@code webView.getUrl()}，为空就 return → 后台标签不加载脚本。
     * <p>实测补调无效（内部有其他状态检查），不建议在这里修。
     * <p>稳定性：易变
     */
    public static final String M_USERSCRIPT_INJECT = "K";

    /**
     * 标签 → 取 URL（{@code getUrl()}）。
     *
     * <p><b>注意</b>：有 WebView 时返回 WebView 的 URL，忽略字段 {@link #F_TAB_URL}。
     * <p>稳定性：<b>稳定</b>（接口方法名，Via 没混淆）
     */
    public static final String M_GET_URL = "getUrl";

    /** 标签 → 取 id。稳定性：稳定（接口方法） */
    public static final String M_GET_ID = "getId";

    /** 标签 → 取标题。稳定性：稳定（接口方法） */
    public static final String M_GET_TITLE = "getTitle";

    /**
     * RecyclerView.Adapter → notifyDataSetChanged()。
     *
     * <p>Via 的 R8 把它改名成 {@code l()}（继承自父类，在 t5.f 里搜不到）。
     * <p>稳定性：易变
     */
    public static final String M_NOTIFY_ALL = "l";

    /** RecyclerView.Adapter → notifyItemChanged(int) → {@code m(int)}。稳定性：易变 */
    public static final String M_NOTIFY_ITEM = "m";

    /** RecyclerView.Adapter → notifyItemRemoved(int) → {@code o(int)}。稳定性：易变 */
    public static final String M_NOTIFY_REMOVED = "o";

    /** RecyclerView.Adapter → notifyItemInserted(int) → {@code u(int)}。稳定性：易变 */
    public static final String M_NOTIFY_INSERTED = "u";

    /** RecyclerView.Adapter → notifyItemMoved(int,int) → {@code p(int,int)}。稳定性：易变 */
    public static final String M_NOTIFY_MOVED = "p";

    /** RecyclerView.Adapter → notifyItemRangeChanged(int,int) → {@code q(int,int)}。稳定性：易变 */
    public static final String M_NOTIFY_RANGE = "q";

    /** 底部角标 → 设置数字。稳定性：较稳定（保留了原名） */
    public static final String M_SET_TAB_SIZE = "setTabSize";

    /**
     * 长按菜单 → 弹菜单（{@code r3(...)}）。
     * <p>稳定性：易变
     */
    public static final String M_SHOW_MENU = "r3";

    // ==================================================================
    // 四、内部类 / 特殊标识
    // ==================================================================

    /** 组壳 URL 的标记（判断"这一行是标签组"）。 */
    public static final String SHELL_URL_MARK = "/vtm_";

    /** 组壳文件扩展名。 */
    public static final String SHELL_FILE_EXT = ".html";

    /** payload 字段分隔符：组名 \u0002 成员URL列表 \u0002 折叠标志。 */
    public static final char PAYLOAD_SEP = '\u0002';

    /** 成员 URL 列表内部分隔符。 */
    public static final char MEMBER_URL_SEP = '\u0001';

    // ==================================================================
    // 五、适配检查清单（改完名字后逐项验证）
    // ==================================================================

    /*
     * □ 1. 标签列表能正常打开、滚动
     * □ 2. 建组：长按标签 → 创建标签组 → 出现"标签组1"
     * □ 3. 组壳是 file://.../vtm_xxx.html（不是 homepage）
     * □ 4. 拖标签进组：计数 +1、标签显示在组下方
     * □ 5. 收纳：成员平滑消失、后面的行上移
     * □ 6. 展开：成员一次性铺开（不卡、不两段）
     * □ 7. 改名：改名后立刻显示新名
     * □ 8. 重启 Via：组名、成员、折叠状态全部保住
     * □ 9. 拖动排序：普通标签能拖、组能拖、松手不回原位
     * □ 10. 双指分工：一指拖标签、另一指滑列表
     * □ 11. 删除标签：动画正常、不留空白
     * □ 12. 后台打开标签：跟在当前标签后面（不是末尾）
     * □ 13. 解散组：成员变回普通标签、组壳被删
     * □ 14. 锁定标签：图标叠加 🔒
     */
    public static final String[] ADAPT_CHECKLIST = {
        "标签列表能正常打开、滚动",
        "建组：长按标签 → 创建标签组 → 出现\"标签组1\"",
        "组壳是 file://.../vtm_xxx.html（不是 homepage）",
        "拖标签进组：计数 +1、标签显示在组下方",
        "收纳：成员平滑消失、后面的行上移",
        "展开：成员一次性铺开（不卡、不两段）",
        "改名：改名后立刻显示新名",
        "重启 Via：组名、成员、折叠状态全部保住",
        "拖动排序：普通标签能拖、组能拖、松手不回原位",
        "双指分工：一指拖标签、另一指滑列表",
        "删除标签：动画正常、不留空白",
        "后台打开标签：跟在当前标签后面（不是末尾）",
        "解散组：成员变回普通标签、组壳被删",
        "锁定标签：图标叠加 🔒",
    };
}
