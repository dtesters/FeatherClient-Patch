package featherfix;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Hooks CEF resource requests to rewrite dead skin/meta URLs and prepend GamersWorld. */
public final class CefHook implements InvocationHandler, Runnable {
    private static final String SKIN_FACE = "https://skins.feathermc.com/face/";
    private static final String SKIN_BODY = "https://skins.feathermc.com/fullbody/";
    private static final String META_ORIG = "https://electron-launcher.feathermc.com/partner-server-meta.json";
    private static final String META_MIRROR = "https://raw.githubusercontent.com/dtesters/FeatherClient-Patch/main/mirror/electron-launcher/partner-server-meta.json";
    private static final String PARTNER_SERVERS = "https://misc-api.feathermc.com/v1/partner/servers";
    private static final String GAMERSWORLD_JSON =
        "{\"name\":\"GamersWorld\",\"closest_server\":\"198.244.225.31:20101\",\"servers\":[{" +
        "\"hostname\":\"198.244.225.31:20101\",\"country\":\"US\",\"feather_players\":0," +
        "\"online_players\":0,\"max_players\":30," +
        "\"icon_url\":\"https://raw.githubusercontent.com/dtesters/FeatherClient-Patch/main/mirror/partner/gamersworld.png\"," +
        "\"motd\":\"<p><span style=\\\"color:rgb(72,209,255)\\\"><b>GamersWorld</b></span> <span style=\\\"color:rgb(170,170,170)\\\">[1.21.11]</span> <span style=\\\"color:rgb(168,85,247)\\\">discord.gg/RBUwmddb7s</span></p>\"," +
        "\"region\":\"NA\"}]}";

    private static final int MODE_REQ_HANDLER = 0;
    private static final int MODE_REDIRECT_RES_REQ = 1;
    private static final int MODE_PARTNER_RES_REQ = 2;
    private static final int MODE_PARTNER_RES = 3;

    private final int mode;
    private final ClassLoader cl;
    private final Object origHandler;
    private final String textArg;
    private final Class<?> resReqIface;
    private final Class<?> resIface;
    private final Method mGetUrl;
    private final Method mSetUrl;
    private final Method mGetMethod;
    private final Method mCbAdvance;
    private final Method mBoolSet;
    private final Method mLongSet;
    private final Method mIntSet;
    private final Method mRespSet;

    private volatile String reqUrl;
    private volatile byte[] data;
    private volatile int pos;
    private volatile Object activeCb;

    private CefHook(
            int mode,
            ClassLoader cl,
            Object origHandler,
            String textArg,
            Class<?> resReqIface,
            Class<?> resIface,
            Method mGetUrl,
            Method mSetUrl,
            Method mGetMethod,
            Method mCbAdvance,
            Method mBoolSet,
            Method mLongSet,
            Method mIntSet,
            Method mRespSet) {
        this.mode = mode;
        this.cl = cl;
        this.origHandler = origHandler;
        this.textArg = textArg;
        this.resReqIface = resReqIface;
        this.resIface = resIface;
        this.mGetUrl = mGetUrl;
        this.mSetUrl = mSetUrl;
        this.mGetMethod = mGetMethod;
        this.mCbAdvance = mCbAdvance;
        this.mBoolSet = mBoolSet;
        this.mLongSet = mLongSet;
        this.mIntSet = mIntSet;
        this.mRespSet = mRespSet;
    }

    public static void hookRequestHandler(Object clientObj, Object origHandlerObj) {
        if (clientObj == null) return;
        ClassLoader cl = clientObj.getClass().getClassLoader();
        try {
            Class<?> reqHandlerIface = Class.forName("net.digitalingot.fcef.handler.CefRequestHandler", false, cl);
            Method setReqHandler = clientObj.getClass().getMethod("setRequestHandler", reqHandlerIface);
            if (origHandlerObj == null) {
                setReqHandler.invoke(clientObj, new Object[]{null});
                return;
            }
            Class<?> resReqIface = Class.forName("net.digitalingot.fcef.handler.CefResourceRequestHandler", false, cl);
            Class<?> resIface = Class.forName("net.digitalingot.fcef.handler.CefResourceHandler", false, cl);
            Class<?> reqClass = Class.forName("net.digitalingot.fcef.network.CefRequest", false, cl);
            Class<?> respClass = Class.forName("net.digitalingot.fcef.network.CefResponse", false, cl);
            Class<?> cbClass = Class.forName("net.digitalingot.fcef.CefCallback", false, cl);
            Class<?> boolRefClass = Class.forName("net.digitalingot.fcef.misc.BoolRef", false, cl);
            Class<?> longRefClass = Class.forName("net.digitalingot.fcef.misc.LongRef", false, cl);
            Class<?> intRefClass = Class.forName("net.digitalingot.fcef.misc.IntRef", false, cl);

            CefHook root = new CefHook(
                MODE_REQ_HANDLER, cl, origHandlerObj, null, resReqIface, resIface,
                reqClass.getMethod("getURL"),
                reqClass.getMethod("setURL", String.class),
                reqClass.getMethod("getMethod"),
                cbClass.getMethod("advance"),
                boolRefClass.getMethod("set", boolean.class),
                longRefClass.getMethod("set", long.class),
                intRefClass.getMethod("set", int.class),
                respClass.getMethod("set", int.class, String.class, String.class, Map.class)
            );
            Object wrapped = Proxy.newProxyInstance(cl, new Class<?>[]{reqHandlerIface}, root);
            setReqHandler.invoke(clientObj, wrapped);
            System.out.println("[FeatherClient-Patch] hooked CEF request handler");
        } catch (Throwable t) {
            System.out.println("[FeatherClient-Patch] request hook fallback: " + t);
            try {
                Class<?> reqHandlerIface = Class.forName("net.digitalingot.fcef.handler.CefRequestHandler", false, cl);
                clientObj.getClass().getMethod("setRequestHandler", reqHandlerIface).invoke(clientObj, origHandlerObj);
            } catch (Throwable ignored) {}
        }
    }

    private CefHook derive(int newMode, String newTextArg) {
        return new CefHook(
            newMode, cl, origHandler, newTextArg, resReqIface, resIface,
            mGetUrl, mSetUrl, mGetMethod, mCbAdvance, mBoolSet, mLongSet, mIntSet, mRespSet
        );
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class) return handleObjectMethod(proxy, method, args);
        String name = method.getName();
        if (mode == MODE_REQ_HANDLER) {
            if ("getResourceRequestHandler".equals(name) && args != null && args.length >= 3 && args[2] != null) {
                String url = (String) mGetUrl.invoke(args[2]);
                String rewritten = rewriteUrl(url);
                if (rewritten != null) {
                    return Proxy.newProxyInstance(cl, new Class<?>[]{resReqIface}, derive(MODE_REDIRECT_RES_REQ, rewritten));
                }
                if (url != null && url.startsWith(PARTNER_SERVERS)) {
                    return Proxy.newProxyInstance(cl, new Class<?>[]{resReqIface}, derive(MODE_PARTNER_RES_REQ, null));
                }
            }
            return method.invoke(origHandler, args);
        }
        if (mode == MODE_REDIRECT_RES_REQ) {
            if ("onBeforeResourceLoad".equals(name) && args != null && args.length >= 3 && args[2] != null) {
                mSetUrl.invoke(args[2], textArg);
                return Integer.valueOf(1);
            }
            return null;
        }
        if (mode == MODE_PARTNER_RES_REQ) {
            if ("onBeforeResourceLoad".equals(name)) return Integer.valueOf(1);
            if ("getResourceHandler".equals(name)) {
                return Proxy.newProxyInstance(cl, new Class<?>[]{resIface}, derive(MODE_PARTNER_RES, null));
            }
            return null;
        }
        if (mode == MODE_PARTNER_RES) {
            return invokePartnerResource(name, args);
        }
        return null;
    }

    private Object invokePartnerResource(String name, Object[] args) throws Throwable {
        if ("open".equals(name)) {
            this.reqUrl = (String) mGetUrl.invoke(args[0]);
            String httpMethod = (String) mGetMethod.invoke(args[0]);
            Object handleReq = args[1];
            this.activeCb = args[2];
            if ("OPTIONS".equalsIgnoreCase(httpMethod)) {
                this.data = new byte[0];
                this.pos = 0;
                mBoolSet.invoke(handleReq, Boolean.TRUE);
                return Boolean.TRUE;
            }
            mBoolSet.invoke(handleReq, Boolean.FALSE);
            Thread t = new Thread(this, "featherfix-partner");
            t.setDaemon(true);
            t.start();
            return Boolean.TRUE;
        }
        if ("getResponseHeaders".equals(name)) {
            byte[] d = this.data != null ? this.data : new byte[0];
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Access-Control-Allow-Methods", "GET, OPTIONS");
            headers.put("Cache-Control", "no-cache, must-revalidate");
            mRespSet.invoke(args[0], Integer.valueOf(200), "OK", "application/json", headers);
            mLongSet.invoke(args[1], Long.valueOf(d.length));
            return null;
        }
        if ("skip".equals(name)) {
            byte[] d = this.data;
            long toSkip = ((Long) args[0]).longValue();
            long skipped = d != null ? Math.min((long) (d.length - this.pos), Math.max(0L, toSkip)) : 0L;
            this.pos += (int) skipped;
            mLongSet.invoke(args[1], Long.valueOf(skipped));
            return Boolean.valueOf(skipped > 0L);
        }
        if ("read".equals(name)) {
            byte[] d = this.data;
            ByteBuffer out = (ByteBuffer) args[0];
            int n = d != null ? Math.min(d.length - this.pos, out.capacity()) : 0;
            if (n > 0) {
                out.put(d, this.pos, n);
                this.pos += n;
            }
            mIntSet.invoke(args[1], Integer.valueOf(n));
            return Boolean.valueOf(n > 0);
        }
        if ("cancel".equals(name)) {
            this.activeCb = null;
            return null;
        }
        return null;
    }

    @Override
    public void run() {
        this.data = fetchPartnerServers(this.reqUrl);
        this.pos = 0;
        Object c = this.activeCb;
        if (c != null) {
            try {
                mCbAdvance.invoke(c);
            } catch (Throwable ignored) {}
        }
    }

    public static String rewriteUrl(String url) {
        if (url == null) return null;
        if (url.startsWith(SKIN_FACE)) {
            String rest = url.substring(SKIN_FACE.length());
            int q = rest.indexOf('?');
            if (q >= 0) rest = rest.substring(0, q);
            int h = rest.indexOf('#');
            if (h >= 0) rest = rest.substring(0, h);
            int s = rest.indexOf('/');
            if (s >= 0) rest = rest.substring(0, s);
            if (!rest.isEmpty()) return "https://minotar.net/helm/" + rest.replace("-", "") + "/64.png";
        } else if (url.startsWith(SKIN_BODY)) {
            return "https://nmsr.nickac.dev/fullbody/" + url.substring(SKIN_BODY.length());
        } else if (url.equals(META_ORIG) || url.startsWith(META_ORIG + "?")) {
            return META_MIRROR;
        }
        return null;
    }

    public static byte[] fetchPartnerServers(String url) {
        String body = null;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", "FeatherClient-Patch");
            if (c.getResponseCode() == 200) {
                InputStream in = c.getInputStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                in.close();
                body = new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
            }
            c.disconnect();
        } catch (Throwable ignored) {}
        String merged;
        if (body != null && body.startsWith("[") && body.endsWith("]")) {
            if (body.contains("\"GamersWorld\"")) {
                merged = body;
            } else {
                String rest = body.substring(1).trim();
                merged = rest.equals("]") ? "[" + GAMERSWORLD_JSON + "]" : "[" + GAMERSWORLD_JSON + "," + rest;
            }
        } else {
            merged = "[" + GAMERSWORLD_JSON + "]";
        }
        return merged.getBytes(StandardCharsets.UTF_8);
    }

    private static Object handleObjectMethod(Object proxy, Method m, Object[] args) {
        String n = m.getName();
        if ("toString".equals(n)) return proxy.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(proxy));
        if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(proxy));
        if ("equals".equals(n)) return Boolean.valueOf(args != null && args.length == 1 && proxy == args[0]);
        return null;
    }
}
