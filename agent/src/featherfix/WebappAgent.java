package featherfix;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.Map;
import java.util.WeakHashMap;

/** Rewrites dead Feather hosts in the game client (in-game web UI and player skin URLs). */
public final class WebappAgent {
    static final String RELEASE = "https://mc-webapp.feathermc.com/";
    static final String[] FALLBACKS = {
        "https://beta.mc-webapp.feathermc.com/",
        "https://dev.mc-webapp.feathermc.com/",
    };
    static final String JS_ORIG = "!function(){let e=window.name;Object.defineProperty(window,'resourceName',{get:function(){return e},set:function(){}})}();";
    static final String JS_PATCHED = JS_ORIG +
        "!function(){try{if(window.__ffSkin)return;window.__ffSkin=1;" +
        "function r(u){if(typeof u!='string')return u;" +
        "var m=u.match(/^https:\\/\\/skins\\.feathermc\\.com\\/face\\/([^\\/?#]+)/);" +
        "if(m)return 'https://minotar.net/helm/'+m[1].replace(/-/g,'')+'/64.png';" +
        "return u.indexOf('https://skins.feathermc.com/fullbody/')===0" +
        "?'https://nmsr.nickac.dev/fullbody/'+u.slice(37):u}" +
        "var d=Object.getOwnPropertyDescriptor(HTMLImageElement.prototype,'src');" +
        "if(d&&d.set)Object.defineProperty(HTMLImageElement.prototype,'src',{get:d.get,set:function(v){d.set.call(this,r(v))},configurable:true});" +
        "var sa=Element.prototype.setAttribute;" +
        "Element.prototype.setAttribute=function(k,v){return sa.call(this,k,k==='src'&&this.tagName==='IMG'?r(v):v)};" +
        "function f(n){if(!n||n.nodeType!==1)return;" +
        "if(n.tagName==='IMG'){var s=n.getAttribute('src');if(s&&s.indexOf('https://skins.feathermc.com/')===0)n.src=r(s)}" +
        "if(n.querySelectorAll)n.querySelectorAll('img[src^=\"https://skins.feathermc.com/\"]').forEach(function(i){i.src=r(i.src)})}" +
        "f(document.documentElement);" +
        "new MutationObserver(function(ms){ms.forEach(function(m){m.addedNodes.forEach(f);if(m.type==='attributes')f(m.target)})})" +
        ".observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['src']});" +
        "var XO=XMLHttpRequest.prototype.open;" +
        "XMLHttpRequest.prototype.open=function(m,u){" +
        "this._ffU=typeof u=='string'?u:'';" +
        "if(this._ffU==='https://electron-launcher.feathermc.com/partner-server-meta.json')" +
        "arguments[1]='https://raw.githubusercontent.com/dtesters/FeatherClient-Patch/main/mirror/electron-launcher/partner-server-meta.json';" +
        "return XO.apply(this,arguments)};" +
        "function pS(d){if(!Array.isArray(d))return d;" +
        "var g={name:'GamersWorld',closest_server:'198.244.225.31:20101',servers:[{hostname:'198.244.225.31:20101',country:'US',feather_players:0,online_players:0,max_players:30," +
        "icon_url:'https://raw.githubusercontent.com/dtesters/FeatherClient-Patch/main/mirror/partner/gamersworld.png'," +
        "motd:'<p><span style=\"color:rgb(72,209,255)\"><b>GamersWorld</b></span> <span style=\"color:rgb(170,170,170)\">[1.21.11]</span> <span style=\"color:rgb(168,85,247)\">discord.gg/RBUwmddb7s</span></p>',region:'NA'}]};" +
        "return[g].concat(d.filter(function(x){return x&&x.name!=='GamersWorld'}))};" +
        "['response','responseText'].forEach(function(p){" +
        "var pd=Object.getOwnPropertyDescriptor(XMLHttpRequest.prototype,p);if(!pd||!pd.get)return;" +
        "Object.defineProperty(XMLHttpRequest.prototype,p,{get:function(){var v=pd.get.call(this);" +
        "if(this._ffU&&this._ffU.indexOf('https://misc-api.feathermc.com/v1/partner/servers')===0&&this.readyState===4){" +
        "try{if(typeof v=='string')return JSON.stringify(pS(JSON.parse(v)));if(Array.isArray(v))return pS(v)}catch(e){}}" +
        "return v},configurable:true})})" +
        "}catch(e){}}();";
    private static final byte[] NEEDLE = RELEASE.getBytes(StandardCharsets.UTF_8);
    private static final byte[] JS_NEEDLE = JS_ORIG.getBytes(StandardCharsets.UTF_8);
    private static final byte[] REQ_NEEDLE = "setRequestHandler".getBytes(StandardCharsets.UTF_8);

    private static final byte[] HOOK_BYTES = loadHookBytes();
    private static final Map<ClassLoader, Boolean> DEFINED_LOADERS = new WeakHashMap<ClassLoader, Boolean>();

    public static void premain(String args, Instrumentation inst) {
        String forced = System.getProperty("featherfix.webapp");
        String target = forced != null ? forced : pickTarget();
        if (target == null) {
            log("web UI host is up");
        } else {
            log("web UI host is down, using " + target);
        }
        inst.addTransformer(new Rewriter(target));
    }

    private static byte[] loadHookBytes() {
        try (InputStream in = WebappAgent.class.getResourceAsStream("/featherfix/CefHook.class")) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    static synchronized boolean ensureHookDefined(ClassLoader loader) {
        if (loader == null || HOOK_BYTES == null) return false;
        Boolean cached = DEFINED_LOADERS.get(loader);
        if (cached != null) return cached.booleanValue();
        try {
            Class.forName("featherfix.CefHook", false, loader);
            DEFINED_LOADERS.put(loader, Boolean.TRUE);
            return true;
        } catch (ClassNotFoundException ignored) {}
        try {
            try {
                Method m = loader.getClass().getMethod("defineClassFwd",
                    String.class, byte[].class, int.class, int.class, CodeSource.class);
                m.setAccessible(true);
                m.invoke(loader, "featherfix.CefHook", HOOK_BYTES, 0, HOOK_BYTES.length, null);
                DEFINED_LOADERS.put(loader, Boolean.TRUE);
                return true;
            } catch (NoSuchMethodException ignored) {}
            Method m = ClassLoader.class.getDeclaredMethod("defineClass",
                String.class, byte[].class, int.class, int.class, ProtectionDomain.class);
            m.setAccessible(true);
            m.invoke(loader, "featherfix.CefHook", HOOK_BYTES, 0, HOOK_BYTES.length, null);
            DEFINED_LOADERS.put(loader, Boolean.TRUE);
            return true;
        } catch (Throwable t) {
            log("could not define CefHook in " + loader + ": " + t);
            DEFINED_LOADERS.put(loader, Boolean.FALSE);
            return false;
        }
    }

    static String pickTarget() {
        if (answers(RELEASE)) return null;
        for (String url : FALLBACKS) {
            if (answers(url)) return url;
        }
        return null; // nothing better available; leave it alone
    }

    static boolean answers(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(4000);
            c.setRequestMethod("GET");
            c.setRequestProperty("User-Agent", "FeatherClient-Patch");
            int code = c.getResponseCode();
            c.disconnect();
            return code >= 200 && code < 400;
        } catch (IOException e) {
            return false;
        }
    }

    static void log(String msg) {
        System.out.println("[FeatherClient-Patch] " + msg);
    }

    static final class Rewriter implements ClassFileTransformer {
        private final String target;

        Rewriter(String target) {
            this.target = target;
        }

        @Override
        public byte[] transform(ClassLoader loader, String name, Class<?> cls, ProtectionDomain pd, byte[] bytes) {
            if (bytes == null || (name != null && name.startsWith("featherfix/"))) return null;
            boolean hasUrl = target != null && indexOf(bytes, NEEDLE) >= 0;
            boolean hasJs = indexOf(bytes, JS_NEEDLE) >= 0;
            boolean hasReq = name != null && name.startsWith("net/digitalingot/feather/") && indexOf(bytes, REQ_NEEDLE) >= 0;
            if (!hasUrl && !hasJs && !hasReq) return null;
            try {
                byte[] out = bytes;
                if (hasUrl) {
                    byte[] next = rewriteConstant(out, RELEASE, target);
                    if (next != null) {
                        out = next;
                        log("rewrote web UI address in " + name);
                    }
                }
                if (hasJs) {
                    byte[] next = rewriteConstant(out, JS_ORIG, JS_PATCHED);
                    if (next != null) {
                        out = next;
                        log("rewrote skin URLs in " + name);
                    }
                }
                if (hasReq && ensureHookDefined(loader)) {
                    byte[] next = hookSetRequestHandler(out);
                    if (next != null) {
                        out = next;
                        log("hooked request handler in " + name);
                    }
                }
                return out == bytes ? null : out;
            } catch (Throwable t) {
                log("could not rewrite " + name + ": " + t);
                return null; // never break class loading
            }
        }
    }

    /** Replace a CONSTANT_Utf8 entry equal to {@code from}; returns null if there is none. */
    static byte[] rewriteConstant(byte[] cls, String from, String to) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(cls));
        ByteArrayOutputStream buf = new ByteArrayOutputStream(cls.length + 64);
        DataOutputStream out = new DataOutputStream(buf);
        out.writeInt(in.readInt());          // magic
        out.writeShort(in.readUnsignedShort()); // minor
        out.writeShort(in.readUnsignedShort()); // major
        int count = in.readUnsignedShort();
        out.writeShort(count);
        boolean changed = false;
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            out.writeByte(tag);
            switch (tag) {
                case 1: { // Utf8
                    String s = in.readUTF();
                    if (s.equals(from)) {
                        s = to;
                        changed = true;
                    }
                    out.writeUTF(s);
                    break;
                }
                case 3: case 4: // Integer, Float
                    out.writeInt(in.readInt());
                    break;
                case 5: case 6: // Long, Double take two slots
                    out.writeLong(in.readLong());
                    i++;
                    break;
                case 7: case 8: case 16: case 19: case 20: // Class, String, MethodType, Module, Package
                    out.writeShort(in.readUnsignedShort());
                    break;
                case 9: case 10: case 11: case 12: case 17: case 18: // refs, NameAndType, (Invoke)Dynamic
                    out.writeInt(in.readInt());
                    break;
                case 15: // MethodHandle
                    out.writeByte(in.readUnsignedByte());
                    out.writeShort(in.readUnsignedShort());
                    break;
                default:
                    throw new IOException("unknown constant pool tag " + tag);
            }
        }
        if (!changed) return null;
        byte[] rest = new byte[in.available()];
        in.readFully(rest);
        out.write(rest);
        out.flush();
        return buf.toByteArray();
    }

    /** Rewrite invokevirtual CefClient.setRequestHandler to invokestatic CefHook.hookRequestHandler. */
    static byte[] hookSetRequestHandler(byte[] cls) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(cls));
        in.readInt(); // magic
        in.readUnsignedShort(); // minor
        in.readUnsignedShort(); // major
        int count = in.readUnsignedShort();
        int[] tags = new int[count];
        String[] utf8 = new String[count];
        int[] u2a = new int[count];
        int[] u2b = new int[count];
        for (int i = 1; i < count; i++) {
            int tag = in.readUnsignedByte();
            tags[i] = tag;
            switch (tag) {
                case 1: utf8[i] = in.readUTF(); break;
                case 3: case 4: in.readInt(); break;
                case 5: case 6: in.readLong(); i++; break;
                case 7: case 8: case 16: case 19: case 20: u2a[i] = in.readUnsignedShort(); break;
                case 9: case 10: case 11: case 12: case 17: case 18:
                    u2a[i] = in.readUnsignedShort();
                    u2b[i] = in.readUnsignedShort();
                    break;
                case 15:
                    in.readUnsignedByte();
                    in.readUnsignedShort();
                    break;
                default:
                    throw new IOException("unknown constant pool tag " + tag);
            }
        }
        int cpEnd = cls.length - in.available();
        int targetRef = -1;
        for (int i = 1; i < count; i++) {
            if (tags[i] == 10 && tags[u2a[i]] == 7 && tags[u2b[i]] == 12) {
                String owner = utf8[u2a[u2a[i]]];
                String mName = utf8[u2a[u2b[i]]];
                String mDesc = utf8[u2b[u2b[i]]];
                if ("net/digitalingot/fcef/CefClient".equals(owner)
                        && "setRequestHandler".equals(mName)
                        && "(Lnet/digitalingot/fcef/handler/CefRequestHandler;)V".equals(mDesc)) {
                    targetRef = i;
                    break;
                }
            }
        }
        if (targetRef < 0 || count + 6 > 65535) return null;

        ByteArrayOutputStream buf = new ByteArrayOutputStream(cls.length + 128);
        DataOutputStream out = new DataOutputStream(buf);
        out.write(cls, 0, 8);
        out.writeShort(count + 6);
        out.write(cls, 10, cpEnd - 10);
        int base = count;
        out.writeByte(1); out.writeUTF("featherfix/CefHook");
        out.writeByte(7); out.writeShort(base);
        out.writeByte(1); out.writeUTF("hookRequestHandler");
        out.writeByte(1); out.writeUTF("(Ljava/lang/Object;Ljava/lang/Object;)V");
        out.writeByte(12); out.writeShort(base + 2); out.writeShort(base + 3);
        out.writeByte(10); out.writeShort(base + 1); out.writeShort(base + 4);
        int hookRef = base + 5;
        int tailStart = buf.size();
        out.write(cls, cpEnd, cls.length - cpEnd);
        out.flush();

        byte[] res = buf.toByteArray();
        int pos = tailStart + 6;
        pos += 2 + u2(res, pos) * 2; // interfaces
        int fields = u2(res, pos); pos += 2;
        for (int i = 0; i < fields; i++) {
            pos = skipAttrs(res, pos + 6);
        }
        int methods = u2(res, pos); pos += 2;
        boolean patched = false;
        for (int i = 0; i < methods; i++) {
            pos += 6;
            int ac = u2(res, pos); pos += 2;
            for (int j = 0; j < ac; j++) {
                int ni = u2(res, pos);
                int len = s4(res, pos + 2);
                int body = pos + 6;
                if (ni < count && "Code".equals(utf8[ni])) {
                    patched |= patchCodeAttr(res, body, targetRef, hookRef);
                }
                pos = body + len;
            }
        }
        return patched ? res : null;
    }

    private static boolean patchCodeAttr(byte[] res, int body, int targetRef, int hookRef) {
        int codeLen = s4(res, body + 4);
        int codeBase = body + 8;
        boolean patched = false;
        for (int pc = 0; pc < codeLen; ) {
            int op = res[codeBase + pc] & 0xFF;
            if (op == 0xB6 && u2(res, codeBase + pc + 1) == targetRef) {
                res[codeBase + pc] = (byte) 0xB8;
                res[codeBase + pc + 1] = (byte) (hookRef >> 8);
                res[codeBase + pc + 2] = (byte) hookRef;
                patched = true;
            }
            pc += opLen(res, codeBase, pc, op);
        }
        return patched;
    }

    private static int opLen(byte[] res, int base, int pc, int op) {
        if (op == 0xAA) {
            int p = pc + 1 + ((4 - ((pc + 1) & 3)) & 3);
            int low = s4(res, base + p + 4);
            int high = s4(res, base + p + 8);
            return p + 12 + (high - low + 1) * 4 - pc;
        }
        if (op == 0xAB) {
            int p = pc + 1 + ((4 - ((pc + 1) & 3)) & 3);
            int npairs = s4(res, base + p + 4);
            return p + 8 + npairs * 8 - pc;
        }
        if (op == 0xC4) return (res[base + pc + 1] & 0xFF) == 0x84 ? 6 : 4;
        if (op == 0xB9 || op == 0xBA || op == 0xC8 || op == 0xC9) return 5;
        if (op == 0xC5) return 4;
        if (op == 0x10 || op == 0x12 || (op >= 0x15 && op <= 0x19) || (op >= 0x36 && op <= 0x3A) || op == 0xA9 || op == 0xBC) return 2;
        if (op == 0x11 || op == 0x13 || op == 0x14 || op == 0x84 || (op >= 0x99 && op <= 0xA8) || (op >= 0xB2 && op <= 0xB8) || op == 0xBB || op == 0xBD || op == 0xC0 || op == 0xC1 || op == 0xC6 || op == 0xC7) return 3;
        return 1;
    }

    private static int skipAttrs(byte[] b, int pos) {
        int c = u2(b, pos); pos += 2;
        for (int i = 0; i < c; i++) pos += 6 + s4(b, pos + 2);
        return pos;
    }

    private static int u2(byte[] b, int p) {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }

    private static int s4(byte[] b, int p) {
        return ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
    }

    static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
