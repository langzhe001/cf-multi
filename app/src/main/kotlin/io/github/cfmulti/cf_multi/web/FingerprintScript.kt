package io.github.cfmulti.cf_multi.web

import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.cfmulti.cf_multi.core.FingerprintConfig
import io.github.cfmulti.cf_multi.core.FingerprintPresets
import io.github.cfmulti.cf_multi.core.MiniJson
import io.github.cfmulti.cf_multi.core.formatFingerprintNumber

/**
 * Fingerprint injection for one account's WebView (plan item 7).
 *
 * [buildScript] is a pure, deterministic function of the config
 * (seed included): same config + same seed -> byte-identical script,
 * across restarts and reinstalls. No timestamps, no randomness, no
 * network, no logging. Every JS section is individually try/catch
 * guarded so one unsupported API cannot kill the rest, and a marker
 * makes re-injection into the same document a no-op (noise wrappers
 * must never stack).
 *
 * What the script covers: navigator language/languages/platform/
 * hardwareConcurrency/deviceMemory/maxTouchPoints (+ vendor and
 * ontouchstart presence), userAgentData guard (only when the WebView
 * already exposes it — never fabricated), Intl default locale +
 * timezone, Date.getTimezoneOffset, screen size + devicePixelRatio
 * report values, seeded canvas/WebGL/audio micro-noise, WebGL
 * vendor/renderer reporting, document.fonts.check wrapping.
 *
 * What it deliberately does NOT do: override navigator.userAgent in
 * JS (the native header is the truth — see [applyUserAgent]), touch
 * innerWidth/layout viewport, rewrite the Accept-Language header
 * (phase 2), or pretend TLS/JA3, exit IP and the real WebView kernel
 * version can be changed. They cannot; the UI says so.
 *
 * Coordinator wiring (per resident entry, before loadUrl):
 * ```
 * val config = fingerprintStore.configFor(accountId)
 * FingerprintScript.applyUserAgent(webView, config, settings.userAgentOverride)
 * val mode = FingerprintScript.install(webView, config)
 * // if mode == PAGE_STARTED, call onPageStarted(webView, config)
 * // from the WebViewClient.onPageStarted of that account.
 * ```
 * Config changes require rebuilding the entry (pool dirty): a
 * document-start script lives as long as its WebView.
 */
object FingerprintScript {

    enum class InstallMode {
        /** Config disabled: nothing installed, zero injection. */
        DISABLED,

        /** AndroidX document-start script; runs before page JS. */
        DOCUMENT_START,

        /** Feature unsupported: coordinator must call [onPageStarted]
         *  from WebViewClient.onPageStarted for every navigation. */
        PAGE_STARTED,
    }

    /**
     * Effective native UA for an account: per-account fingerprint UA
     * (when enabled) wins over the global settings override; blank
     * result means "WebView default".
     */
    fun effectiveUserAgent(config: FingerprintConfig, globalOverride: String): String {
        if (config.enabled && config.userAgent.isNotBlank()) {
            return config.userAgent.trim()
        }
        return globalOverride.trim()
    }

    /**
     * Apply [effectiveUserAgent] to the WebView's native settings.
     * Call before loadUrl. Returns the applied UA, or "" when the
     * WebView default was restored. Main thread only (WebView rule).
     */
    fun applyUserAgent(
        webView: WebView,
        config: FingerprintConfig,
        globalOverride: String = "",
    ): String {
        val ua = effectiveUserAgent(config, globalOverride)
        webView.settings.userAgentString = if (ua.isNotEmpty()) {
            ua
        } else {
            // Restore the real default instead of leaving a previous
            // account/config UA behind on a rebuilt entry.
            runCatching { WebSettings.getDefaultUserAgent(webView.context) }
                .getOrDefault("")
        }
        return ua
    }

    /**
     * Install the injection script on [webView] before its first
     * loadUrl. Prefers AndroidX `addDocumentStartJavaScript` behind
     * the DOCUMENT_START_SCRIPT feature gate; without support the
     * caller falls back to [onPageStarted] evaluateJavascript.
     * Disabled config installs nothing. Main thread only.
     *
     * [allowedOriginRules] defaults to all origins: the script holds
     * only this account's fingerprint config (no secrets) and the
     * dashboard WebView only ever loads Cloudflare pages anyway.
     */
    fun install(
        webView: WebView,
        config: FingerprintConfig,
        allowedOriginRules: Set<String> = setOf("*"),
    ): InstallMode {
        val script = buildScript(config)
        if (script.isEmpty()) return InstallMode.DISABLED
        return if (WebViewFeature.isFeatureSupported(
                WebViewFeature.DOCUMENT_START_SCRIPT,
            )
        ) {
            WebViewCompat.addDocumentStartJavaScript(
                webView, script, allowedOriginRules,
            )
            InstallMode.DOCUMENT_START
        } else {
            InstallMode.PAGE_STARTED
        }
    }

    /**
     * Fallback injection for [InstallMode.PAGE_STARTED]; call from
     * WebViewClient.onPageStarted. No-op when disabled. The script's
     * own marker makes repeat calls in one document harmless.
     */
    fun onPageStarted(webView: WebView, config: FingerprintConfig) {
        val script = buildScript(config)
        if (script.isEmpty()) return
        webView.evaluateJavascript(script, null)
    }

    /** Human-readable, auditable summary of what will be injected. */
    fun summary(config: FingerprintConfig): String {
        if (!config.enabled) {
            return "未启用：不注入任何脚本，User-Agent 使用全局设置或 WebView 默认值，" +
                "行为与未配置时完全一致。"
        }
        val preset = FingerprintPresets.byId(config.presetId)
        val lines = mutableListOf<String>()
        lines += "预设：" + (preset?.let { "${it.label}（${it.id}）" } ?: "自定义")
        lines += "User-Agent（原生请求头）：" + config.userAgent.ifBlank { "（空）" }
        lines += "语言：" + config.language +
            " / [" + config.languages.joinToString(", ") + "]" +
            "（仅 JS 侧，Accept-Language 请求头未改写）"
        lines += "时区：" + config.timezone.ifBlank { "不覆盖（系统真实时区）" } +
            if (config.timezone.isNotBlank()) "（Intl + getTimezoneOffset）" else ""
        lines += if (config.screenWidth > 0) {
            "屏幕：" + config.screenWidth + "×" + config.screenHeight +
                "，DPR " + formatFingerprintNumber(config.devicePixelRatio) +
                "（仅报告值，布局视口与 CSS 媒体查询不变）"
        } else {
            "屏幕：不覆盖（真实尺寸与 DPR）"
        }
        lines += "平台/硬件：" + config.platform +
            "，" + (if (config.hardwareConcurrency > 0) {
                config.hardwareConcurrency.toString() + " 核"
            } else "核数不覆盖") +
            "，内存 " + (if (config.deviceMemory > 0.0) {
                formatFingerprintNumber(config.deviceMemory) + "GB"
            } else "不覆盖") +
            "，触摸点 " + (if (config.maxTouchPoints >= 0) {
                config.maxTouchPoints.toString()
            } else "不覆盖")
        lines += "WebGL：" + if (config.noiseWebgl &&
            (config.webglVendor.isNotBlank() || config.webglRenderer.isNotBlank())
        ) {
            config.webglVendor.ifBlank { "（真实 vendor）" } + " / " +
                config.webglRenderer.ifBlank { "（真实 renderer）" }
        } else {
            "真实 GPU 字符串"
        }
        lines += "噪声：Canvas " + onOff(config.noiseCanvas) +
            " · WebGL " + onOff(config.noiseWebgl) +
            " · Audio " + onOff(config.noiseAudio) + "（种子固定，同账号结果稳定）"
        lines += "种子：" + config.seed.take(8).ifBlank { "（保存时按账号派生）" } +
            "…（固定，重启不变）"
        lines += "注入方式：优先 document-start，不支持时在页面开始加载时注入。"
        lines += "改不了：TLS/JA3、出口 IP、WebView 内核真值；同出口 IP 的账号仍可被关联。"
        return lines.joinToString("\n")
    }

    private fun onOff(value: Boolean): String = if (value) "开" else "关"

    /**
     * Deterministic injection script, or "" when disabled (zero
     * injection). Pure: no clock, no random, no I/O.
     */
    fun buildScript(config: FingerprintConfig): String {
        if (!config.enabled) return ""
        val out = StringBuilder(8192)
        fun line(text: String) {
            out.append(text).append('\n')
        }
        fun js(value: String): String = MiniJson.stringify(value)

        line("/* cf-multi fingerprint preset=" +
            config.presetId.ifBlank { "custom" } + " */")
        line("(function(){")
        line("\"use strict\";")
        // Re-injection into the same document must not stack wrappers.
        line("try{if(window.__cfMultiFp===" + js(config.seed) + ")return;" +
            "Object.defineProperty(window,\"__cfMultiFp\",{value:" +
            js(config.seed) + ",configurable:true});}catch(e){}")
        line("var SEED=" + js(config.seed) + ";")
        line("function h32(s){var h=2166136261>>>0;" +
            "for(var i=0;i<s.length;i++){h^=s.charCodeAt(i);" +
            "h=Math.imul(h,16777619);}" +
            "h^=h>>>13;h=Math.imul(h,0x5bd1e995);h^=h>>>15;return h>>>0;}")
        line("function unit(key){return h32(SEED+\"|\"+key)/4294967296;}")
        line("function def(obj,prop,value){try{" +
            "Object.defineProperty(obj,prop,{get:function(){return value;}," +
            "configurable:true,enumerable:true});return true;" +
            "}catch(e){return false;}}")

        // ---- navigator identity ----
        line("try{")
        line("def(navigator,\"language\"," + js(config.language) + ");")
        line("def(navigator,\"languages\",Object.freeze(" +
            MiniJson.stringify(config.languages) + "));")
        line("def(navigator,\"platform\"," + js(config.platform) + ");")
        if (config.hardwareConcurrency > 0) {
            line("def(navigator,\"hardwareConcurrency\"," +
                config.hardwareConcurrency + ");")
        }
        if (config.deviceMemory > 0.0) {
            line("def(navigator,\"deviceMemory\"," +
                formatFingerprintNumber(config.deviceMemory) + ");")
        }
        if (config.maxTouchPoints >= 0) {
            line("def(navigator,\"maxTouchPoints\"," +
                config.maxTouchPoints + ");")
            if (config.maxTouchPoints > 0) {
                line("if(!(\"ontouchstart\" in window)){" +
                    "try{window.ontouchstart=null;}catch(e){}}")
            } else {
                line("try{delete window.ontouchstart;}catch(e){}")
            }
        }
        if (config.userAgent.contains("Chrome/")) {
            line("def(navigator,\"vendor\",\"Google Inc.\");")
        }
        line("}catch(e){}")

        // ---- userAgentData guard (only if already exposed) ----
        val model = parseUaModel(config.userAgent)
        val androidVersion = parseAndroidVersion(config.userAgent)
        val mobile = config.userAgent.contains("Mobile")
        line("try{")
        line("var uad=navigator.userAgentData;")
        line("if(uad){")
        line("var origGet=uad.getHighEntropyValues?" +
            "uad.getHighEntropyValues.bind(uad):null;")
        line("var brands=[];try{brands=uad.brands||[];}catch(e){}")
        line("var wrapped={brands:brands,mobile:" + mobile +
            ",platform:\"Android\",")
        line("getHighEntropyValues:function(hints){")
        line("var base=origGet?origGet(hints):Promise.resolve({});")
        line("return base.then(function(v){v=v||{};" +
            "v.platform=\"Android\";v.mobile=" + mobile + ";" +
            (if (model != null) "v.model=" + js(model) + ";" else "") +
            (if (androidVersion != null) {
                "v.platformVersion=" + js(androidVersion) + ";"
            } else "") +
            "v.architecture=\"arm\";v.bitness=\"64\";return v;})" +
            ".catch(function(){return{platform:\"Android\",mobile:" +
            mobile + "};});},")
        line("toJSON:function(){return{brands:brands,mobile:" + mobile +
            ",platform:\"Android\"};}};")
        line("def(navigator,\"userAgentData\",wrapped);")
        line("}")
        line("}catch(e){}")

        // ---- Intl locale/timezone + Date offset ----
        line("var TZ=" + js(config.timezone) + ";")
        line("var LANG=" + js(config.language) + ";")
        line("var OrigDTF=null;")
        line("try{")
        line("OrigDTF=Intl.DateTimeFormat;")
        line("function CfDTF(locales,options){")
        line("var opts={};if(options){for(var k in options)opts[k]=options[k];}")
        line("if(TZ&&!opts.timeZone)opts.timeZone=TZ;")
        line("return new OrigDTF(locales===undefined?LANG:locales,opts);}")
        line("CfDTF.prototype=OrigDTF.prototype;")
        line("CfDTF.supportedLocalesOf=" +
            "OrigDTF.supportedLocalesOf.bind(OrigDTF);")
        line("Intl.DateTimeFormat=CfDTF;")
        line("var OrigNF=Intl.NumberFormat;")
        line("function CfNF(locales,options){" +
            "return new OrigNF(locales===undefined?LANG:locales,options);}")
        line("CfNF.prototype=OrigNF.prototype;")
        line("CfNF.supportedLocalesOf=OrigNF.supportedLocalesOf.bind(OrigNF);")
        line("Intl.NumberFormat=CfNF;")
        line("}catch(e){}")
        if (config.timezone.isNotBlank()) {
            line("try{")
            line("var origOffset=Date.prototype.getTimezoneOffset;")
            line("Date.prototype.getTimezoneOffset=function(){")
            line("try{")
            line("var dtf=new OrigDTF(\"en-US\",{timeZone:TZ," +
                "year:\"numeric\",month:\"2-digit\",day:\"2-digit\"," +
                "hour:\"2-digit\",minute:\"2-digit\",second:\"2-digit\"," +
                "hourCycle:\"h23\"});")
            line("var parts={};var arr=dtf.formatToParts(this);")
            line("for(var i=0;i<arr.length;i++)parts[arr[i].type]=arr[i].value;")
            line("var asUTC=Date.UTC(+parts.year,+parts.month-1,+parts.day," +
                "(+parts.hour)%24,+parts.minute,+parts.second);")
            line("return Math.round((this.getTime()-asUTC)/60000);")
            line("}catch(e){return origOffset.call(this);}};")
            line("}catch(e){}")
        }

        // ---- screen / DPR report values (layout viewport untouched) ----
        if (config.screenWidth > 0 && config.screenHeight > 0) {
            line("try{")
            line("def(screen,\"width\"," + config.screenWidth + ");")
            line("def(screen,\"height\"," + config.screenHeight + ");")
            line("def(screen,\"availWidth\"," + config.screenWidth + ");")
            line("def(screen,\"availHeight\"," + config.screenHeight + ");")
            line("def(screen,\"colorDepth\",24);")
            line("def(screen,\"pixelDepth\",24);")
            line("}catch(e){}")
        }
        if (config.devicePixelRatio > 0.0) {
            line("try{def(window,\"devicePixelRatio\"," +
                formatFingerprintNumber(config.devicePixelRatio) +
                ");}catch(e){}")
        }

        // ---- canvas seeded micro-noise ----
        if (config.noiseCanvas) {
            line("try{")
            line("var origToDataURL=HTMLCanvasElement.prototype.toDataURL;")
            line("var origGetImageData=" +
                "CanvasRenderingContext2D.prototype.getImageData;")
            // Same per-pixel hash for getImageData and toDataURL so the
            // two readbacks agree; LSB flips on a sparse pixel subset.
            line("function perturb(data){")
            line("var step=64+(h32(SEED+\"|canvas-step\")%64);")
            line("for(var i=0;i<data.length;i+=4*step){")
            line("var u=unit(\"canvas|\"+(i/4));")
            line("if(u<0.5)data[i]=data[i]^1;")
            line("else if(u<0.75)data[i+1]=data[i+1]^1;")
            line("}}")
            line("CanvasRenderingContext2D.prototype.getImageData=" +
                "function(){var img=origGetImageData.apply(this,arguments);" +
                "try{perturb(img.data);}catch(e){}return img;};")
            line("function noisedClone(src){")
            line("if(!(src.width>0&&src.height>0&&" +
                "src.width<=4096&&src.height<=4096))return null;")
            line("var c=document.createElement(\"canvas\");" +
                "c.width=src.width;c.height=src.height;")
            line("var ctx=c.getContext(\"2d\");if(!ctx)return null;")
            line("ctx.drawImage(src,0,0);")
            line("var img=origGetImageData.call(ctx,0,0,c.width,c.height);")
            line("perturb(img.data);ctx.putImageData(img,0,0);return c;}")
            line("HTMLCanvasElement.prototype.toDataURL=function(){")
            line("try{var c=noisedClone(this);" +
                "if(c)return origToDataURL.apply(c,arguments);}catch(e){}")
            line("return origToDataURL.apply(this,arguments);};")
            line("if(HTMLCanvasElement.prototype.toBlob){")
            line("var origToBlob=HTMLCanvasElement.prototype.toBlob;")
            line("HTMLCanvasElement.prototype.toBlob=function(){")
            line("try{var c=noisedClone(this);" +
                "if(c)return origToBlob.apply(c,arguments);}catch(e){}")
            line("return origToBlob.apply(this,arguments);};}")
            line("}catch(e){}")
        }

        // ---- WebGL vendor/renderer + readback noise ----
        if (config.noiseWebgl) {
            line("try{")
            line("var GL_VENDOR=" + js(config.webglVendor) + ";")
            line("var GL_RENDERER=" + js(config.webglRenderer) + ";")
            line("function wrapGL(proto){")
            line("if(!proto||!proto.getParameter)return;")
            line("var origGP=proto.getParameter;")
            line("proto.getParameter=function(p){")
            line("if(p===37445&&GL_VENDOR)return GL_VENDOR;")
            line("if(p===37446&&GL_RENDERER)return GL_RENDERER;")
            line("if(p===7936&&GL_VENDOR)return \"WebKit\";")
            line("if(p===7937&&GL_RENDERER)return \"WebKit WebGL\";")
            line("return origGP.call(this,p);};")
            line("if(proto.readPixels){var origRP=proto.readPixels;")
            line("proto.readPixels=function(){")
            line("var r=origRP.apply(this,arguments);")
            line("try{var px=arguments[6];" +
                "if(px&&px.length){for(var i=0;i<px.length;i+=997){" +
                "if(unit(\"gl|\"+i)<0.5)px[i]=px[i]^1;}}}catch(e){}")
            line("return r;};}")
            line("}")
            line("if(window.WebGLRenderingContext)" +
                "wrapGL(WebGLRenderingContext.prototype);")
            line("if(window.WebGL2RenderingContext)" +
                "wrapGL(WebGL2RenderingContext.prototype);")
            line("}catch(e){}")
        }

        // ---- audio seeded micro-noise ----
        if (config.noiseAudio) {
            line("try{")
            line("if(window.AudioBuffer&&" +
                "AudioBuffer.prototype.getChannelData){")
            line("var origGCD=AudioBuffer.prototype.getChannelData;")
            line("var audioDone=(typeof WeakMap!==\"undefined\")" +
                "?new WeakMap():null;")
            line("AudioBuffer.prototype.getChannelData=function(ch){")
            line("var data=origGCD.call(this,ch);")
            line("try{")
            // getChannelData returns the live buffer: perturb each
            // buffer/channel exactly once, never accumulate.
            line("var entry=audioDone?audioDone.get(this):null;")
            line("if(!entry){entry={};if(audioDone)audioDone.set(this,entry);}")
            line("if(!entry[ch]){entry[ch]=true;")
            line("for(var i=0;i<data.length;i+=512){" +
                "data[i]+=(unit(\"audio|\"+ch+\"|\"+i)-0.5)*2e-7;}}")
            line("}catch(e){}")
            line("return data;};}")
            line("if(window.AnalyserNode&&" +
                "AnalyserNode.prototype.getFloatFrequencyData){")
            line("var origFFD=" +
                "AnalyserNode.prototype.getFloatFrequencyData;")
            line("AnalyserNode.prototype.getFloatFrequencyData=" +
                "function(arr){origFFD.call(this,arr);")
            line("try{for(var i=0;i<arr.length;i+=16){" +
                "arr[i]+=(unit(\"analyser|\"+i)-0.5)*0.002;}}catch(e){}};}")
            line("}catch(e){}")
        }

        // ---- font probing ----
        line("try{")
        line("if(document.fonts&&document.fonts.check){")
        line("var origCheck=document.fonts.check.bind(document.fonts);")
        line("var deny=[\"segoe ui\",\"microsoft yahei\",\"pingfang\"," +
            "\"helvetica neue\",\"sf pro\",\"apple color emoji\"];")
        line("document.fonts.check=function(font,text){")
        line("try{var f=String(font).toLowerCase();")
        line("for(var i=0;i<deny.length;i++)" +
            "if(f.indexOf(deny[i])>=0)return false;")
        line("if(f.indexOf(\"roboto\")>=0||" +
            "f.indexOf(\"noto sans\")>=0)return true;")
        line("}catch(e){}")
        line("return origCheck(font,text);};}")
        line("}catch(e){}")

        line("})();")
        return out.toString()
    }

    /** Model token from an Android UA, e.g. "Pixel 8" / "SM-S911B". */
    internal fun parseUaModel(userAgent: String): String? {
        val match = Regex("""Android [^;]+;\s*([^;)]+)\)""").find(userAgent)
            ?: return null
        val model = match.groupValues[1].trim()
            .substringBefore(" Build/").trim()
        return model.ifEmpty { null }
    }

    /** "14" -> "14.0.0" for userAgentData platformVersion. */
    internal fun parseAndroidVersion(userAgent: String): String? {
        val match = Regex("""Android ([0-9]+(?:\.[0-9]+)*)""").find(userAgent)
            ?: return null
        val parts = match.groupValues[1].split('.').toMutableList()
        while (parts.size < 3) parts += "0"
        return parts.take(3).joinToString(".")
    }
}
