package featherfix;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;

/** Rewrites dead Feather hosts in the game client (in-game web UI and player skin URLs). */
public final class WebappAgent {
    static final String RELEASE = "https://mc-webapp.feathermc.com/";
    static final String[] FALLBACKS = {
        "https://beta.mc-webapp.feathermc.com/",
        "https://dev.mc-webapp.feathermc.com/",
    };
    static final String JS_ORIG = "!function(){let e=window.name;Object.defineProperty(window,'resourceName',{get:function(){return e},set:function(){}})}();";
    static final String JS_PATCHED = JS_ORIG +
        "!function(){if(window.__ffSkin)return;window.__ffSkin=1;" +
        "function r(u){if(typeof u!='string')return u;" +
        "var m=u.match(/^https:\\/\\/skins\\.feathermc\\.com\\/face\\/([^\\/?#]+)/);" +
        "if(m)return 'https://minotar.net/helm/'+m[1]+'/64.png';" +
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
        "}();";
    private static final byte[] NEEDLE = RELEASE.getBytes(StandardCharsets.UTF_8);
    private static final byte[] JS_NEEDLE = JS_ORIG.getBytes(StandardCharsets.UTF_8);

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
            if (bytes == null) return null;
            boolean hasUrl = target != null && indexOf(bytes, NEEDLE) >= 0;
            boolean hasJs = indexOf(bytes, JS_NEEDLE) >= 0;
            if (!hasUrl && !hasJs) return null;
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
