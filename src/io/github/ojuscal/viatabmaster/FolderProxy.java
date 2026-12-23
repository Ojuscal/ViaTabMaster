package io.github.ojuscal.viatabmaster;

import android.os.Bundle;
import android.graphics.Bitmap;
import android.net.http.SslCertificate;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

import de.robv.android.xposed.XposedBridge;

/**
 * 用动态代理实现一个"假标签"(r4.a)，当作分组文件夹。
 * r4.a 全部方法（dex 实测）：
 *   a()V b()Bundle c()V d()Z e()V f()V g()J getId()I getTitle()String getUrl()String
 *   h()V i()Z j()V k()V l(I)V m()Z n()V o()Lt4/b; p()Z q(I)Z r()V s()V
 *   t()Bitmap u(String)V v()SslCertificate w()V x()V y()V z()List
 */
public class FolderProxy implements InvocationHandler {
    private final String folderName;
    private final String url;
    private final int id;

    private FolderProxy(String name, String url, int id) {
        this.folderName = name;
        this.url = url;
        this.id = id;
    }

    public static final String URL_PREFIX = "viatab-folder://";

    /** 创建一个假标签对象 */
    public static Object create(ClassLoader cl, String name, int id) {
        Class<?> iface;
        try { iface = Class.forName("r4.a", false, cl); }
        catch (Throwable t) { XposedBridge.log("[ViaTabMaster] FolderProxy create fail: " + t); return null; }
        String url = URL_PREFIX + name + "#" + id;
        FolderProxy h = new FolderProxy(name, url, id);
        return Proxy.newProxyInstance(cl, new Class<?>[]{iface}, h);
    }

    /** 判断一个对象是不是我们的文件夹标签 */
    public static boolean isFolder(Object tab) {
        try {
            if (tab == null) return false;
            Object u = invoke(tab, "getUrl");
            return u instanceof String && ((String) u).startsWith(URL_PREFIX);
        } catch (Throwable t) { return false; }
    }

    /** 从 url 解析组名 */
    public static String folderNameFromUrl(String url) {
        if (url == null || !url.startsWith(URL_PREFIX)) return "文件夹";
        String rest = url.substring(URL_PREFIX.length());
        return rest.split("#")[0];
    }

    /** 从文件夹标签取名字 */
    public static String folderName(Object tab) {
        try {
            Object t = invoke(tab, "getTitle");
            return t == null ? "文件夹" : String.valueOf(t);
        } catch (Throwable e) { return "文件夹"; }
    }

    /** 通用无参调用（用于读取接口方法） */
    private static Object invoke(Object obj, String method) throws Throwable {
        try { return obj.getClass().getMethod(method).invoke(obj); }
        catch (NoSuchMethodException e) {
            for (java.lang.reflect.Method m : obj.getClass().getMethods())
                if (m.getName().equals(method) && m.getParameterTypes().length == 0)
                    return m.invoke(obj);
        }
        return null;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String n = method.getName();
        if ("getUrl".equals(n)) return url;
        if ("getTitle".equals(n)) return folderName;
        if ("getId".equals(n)) return id;
        if ("d".equals(n)) return false;                 // 不是当前页，避免标题被 Via 染成蓝色焦点色
        if ("i".equals(n)) return false;
        if ("m".equals(n)) return false;
        if ("p".equals(n)) return false;
        if ("g".equals(n)) return 0L;
        if ("q".equals(n)) return false;
        if ("b".equals(n)) return new Bundle();
        if ("t".equals(n)) return null;                  // favicon: 渲染层会识别并画数字
        if ("o".equals(n)) return null;
        if ("v".equals(n)) return null;
        if ("z".equals(n)) return new java.util.ArrayList();
        Class<?> rt = method.getReturnType();
        if (rt == boolean.class) return false;
        if (rt == int.class) return 0;
        if (rt == long.class) return 0L;
        if (rt == void.class) return null;
        return null;
    }
}
