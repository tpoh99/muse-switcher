package com.fallahibagaskara.museswitcher

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * Android's evaluateJavascript returns a JSON-encoded value: a JS string
 * comes back as a string inside a string ("\"hello\""), undefined/null as
 * the literal "null", booleans/numbers bare. iOS handed the native value
 * over directly, so every script result goes through this one decoder —
 * never ad-hoc unquoting at call sites.
 */
object JsResult {
    /** Decoded value: String / Boolean / Number / JSONObject / JSONArray / null. */
    fun decode(raw: String?): Any? {
        if (raw == null) return null
        val t = raw.trim()
        if (t.isEmpty() || t == "null" || t == "undefined") return null
        return try {
            val v = JSONTokener(t).nextValue()
            if (v == JSONObject.NULL) null else v
        } catch (e: Exception) {
            null
        }
    }

    fun asString(raw: String?): String? = decode(raw) as? String
    fun asBoolean(raw: String?): Boolean = decode(raw) as? Boolean ?: false

    /** Scripts return JSON.stringify(...), i.e. a JSON string holding JSON. */
    fun asJsonObject(raw: String?): JSONObject? {
        val s = asString(raw) ?: return decode(raw) as? JSONObject
        return try { JSONObject(s) } catch (e: Exception) { null }
    }
}

/** evaluateJavascript as a cancellable suspend call; null on any failure. */
suspend fun WebView.evalJs(script: String): String? = suspendCancellableCoroutine { cont ->
    try {
        evaluateJavascript(script) { value ->
            if (cont.isActive) cont.resume(value)
        }
    } catch (e: Exception) {
        if (cont.isActive) cont.resume(null)
    }
}

suspend fun WebView.evalJson(script: String): JSONObject? = JsResult.asJsonObject(evalJs(script))

/**
 * The desktop/iOS scripts, extracted programmatically from the iOS sources
 * into assets (never retyped): quota.js is Quota.swift's document-start
 * runtime, group-send/group-poll are GroupChatScripts' builders with their
 * three interpolations left as __MUSE_*_JSON__ placeholders, adapter.json
 * is the muse.ai site adapter with its Mandarin matchers verbatim.
 */
class Scripts(private val context: Context) {
    private fun asset(name: String): String =
        context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    val quota: String = asset("quota.js")
    val raf: String = asset("raf.js")
    val netHook: String = asset("nethook.js")
    val wake: String = asset("wake.js")
    private val sendTemplate: String = asset("group-send.js")
    private val pollTemplate: String = asset("group-poll.js")
    val adapterJson: String = asset("adapter.json").trim()

    fun groupSend(jobId: String, promptText: String): String = sendTemplate
        .replace("__MUSE_ADAPTER_JSON__", adapterJson)
        .replace("__MUSE_JOB_JSON__", JSONObject.quote(jobId))
        .replace("__MUSE_PROMPT_JSON__", JSONObject.quote(promptText))

    fun groupPoll(jobId: String, memberAlias: String): String = pollTemplate
        .replace("__MUSE_ADAPTER_JSON__", adapterJson)
        .replace("__MUSE_JOB_JSON__", JSONObject.quote(jobId))
        .replace("__MUSE_ALIAS_JSON__", JSONObject.quote(memberAlias))

    /**
     * Attach one file to the muse.ai composer: build a File from
     * base64, then hand it to the page the way a user would — the
     * hidden file input first, a paste event on the composer second,
     * a drop event last. Returns {ok, via} or {ok:false,error}.
     * The caller verifies the file name shows up in the page before
     * sending the prompt, so a silent no-op fails loudly instead of
     * sending text without its attachment.
     */
    fun groupAttach(name: String, mimeType: String, base64: String): String = """
        (() => { try {
          const name = ${JSONObject.quote(name)};
          const mime = ${JSONObject.quote(mimeType)};
          const b64 = ${JSONObject.quote(base64)};
          const bin = atob(b64);
          const bytes = new Uint8Array(bin.length);
          for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
          const file = new File([bytes], name, { type: mime || 'application/octet-stream' });
          const dt = new DataTransfer();
          dt.items.add(file);
          const inputs = Array.from(document.querySelectorAll('input[type="file"]'));
          for (const input of inputs) {
            try {
              input.files = dt.files;
              input.dispatchEvent(new Event('input', { bubbles: true }));
              input.dispatchEvent(new Event('change', { bubbles: true }));
              if (input.files && input.files.length > 0)
                return JSON.stringify({ ok: true, via: 'file-input' });
            } catch (_) {}
          }
          const adapter = $adapterJson;
          let composer = null;
          for (const sel of (adapter.composerSelectors || [])) {
            try {
              const matched = Array.from(document.querySelectorAll(sel));
              if (matched.length > 0) { composer = matched[matched.length - 1]; break; }
            } catch (_) {}
          }
          if (composer) {
            try {
              composer.focus();
              const paste = new ClipboardEvent('paste', { bubbles: true, cancelable: true });
              Object.defineProperty(paste, 'clipboardData', { value: dt });
              composer.dispatchEvent(paste);
              return JSON.stringify({ ok: true, via: 'paste' });
            } catch (_) {}
            try {
              const drop = new DragEvent('drop', { bubbles: true, cancelable: true });
              Object.defineProperty(drop, 'dataTransfer', { value: dt });
              composer.dispatchEvent(drop);
              return JSON.stringify({ ok: true, via: 'drop' });
            } catch (_) {}
          }
          return JSON.stringify({ ok: false, error: 'No file input or composer found on this page.' });
        } catch (e) {
          return JSON.stringify({ ok: false, error: String(e && e.message || e) });
        } })();
    """.trimIndent()

    /** True when [needle] (an attachment file name) is visible in the page. */
    fun pageContains(needle: String): String = """
        (() => { try {
          const needle = ${JSONObject.quote(needle)};
          const text = (document.body && document.body.innerText) || '';
          return JSON.stringify({ found: text.indexOf(needle) >= 0 });
        } catch (_) { return JSON.stringify({ found: false }); } })();
    """.trimIndent()

    /**
     * Setuju Otomatis: when enabled for an account, watch its page and
     * click approval buttons (setuju / izinkan / konfirmasi / approve /
     * allow …) so Muse is not blocked waiting. Off by default, per
     * account, user-enabled. Never clicks cancel/reject/send/stop.
     * group-send/group-poll already honour __museAutoApprove and
     * __museScanAutoApprove; this defines them.
     */
    fun autoApprove(enabled: Boolean): String = """
        (() => { try {
          window.__museAutoApprove = $enabled;
          if (window.__museAutoApproveTimer) {
            clearInterval(window.__museAutoApproveTimer);
            window.__museAutoApproveTimer = null;
          }
          if (!window.__museAutoApprove) return JSON.stringify({ ok: true, on: false });
          const OK = /^(setuju|setujui|izinkan|konfirmasi|lanjutkan|terima|ya|approve|allow|confirm|continue|yes|ok)$/i;
          const NO = /(batal|cancel|tolak|reject|deny|kirim|send|stop|berhenti|hapus|delete)/i;
          window.__museScanAutoApprove = function () {
            try {
              const buttons = Array.from(document.querySelectorAll('button, [role="button"]'));
              for (const b of buttons) {
                if (b.disabled || b.getAttribute('aria-disabled') === 'true') continue;
                const r = b.getBoundingClientRect();
                if (r.width < 24 || r.height < 16) continue;
                const label = ((b.innerText || b.getAttribute('aria-label') || '') + '').trim();
                if (!label || label.length > 40 || NO.test(label)) continue;
                if (OK.test(label)) {
                  window.__museAutoApproveLast = label + ' @ ' + new Date().toLocaleTimeString();
                  b.click();
                  return true;
                }
              }
            } catch (_) {}
            return false;
          };
          window.__museAutoApproveTimer = setInterval(window.__museScanAutoApprove, 1500);
          window.__museScanAutoApprove();
          return JSON.stringify({ ok: true, on: true });
        } catch (e) { return JSON.stringify({ ok: false }); } })();
    """.trimIndent()

    /** Click a muse.ai toolbar trigger by data-testid (Chats/Search/Settings). */
    fun webShortcut(testId: String): String = """
        (() => { try {
          const el = document.querySelector('[data-testid="$testId"]');
          if (el) { el.click(); return 'ok'; }
          return 'missing';
        } catch (e) { return 'error'; } })();
    """.trimIndent()

    /**
     * Unread badge observer: watch for new assistant messages in this
     * account's page and report through the MultixBridge interface.
     * Baseline is taken after load so old history never badges.
     */
    val unreadObserver: String = """
        (() => { try {
          if (window.__multixUnreadObserver) return 'already';
          const count = () => document.querySelectorAll(
            '[data-message-author-role="assistant"], [data-role="assistant"], article'
          ).length;
          let baseline = null;
          setTimeout(() => { baseline = count(); }, 4000);
          let timer = null;
          const check = () => {
            if (baseline === null) return;
            const now = count();
            if (now > baseline) {
              baseline = now;
              try { window.MultixBridge.incoming(); } catch (_) {}
            }
          };
          window.__multixUnreadObserver = new MutationObserver(() => {
            clearTimeout(timer); timer = setTimeout(check, 1500);
          });
          window.__multixUnreadObserver.observe(document.body,
            { childList: true, subtree: true });
          return 'ok';
        } catch (e) { return 'error'; } })();
    """.trimIndent()

    /** iOS composerHasDraft, adapter injected the same way. */
    fun composerDraft(): String = """
        (() => { try {
          const adapter = $adapterJson;
          const usable = (el) => {
            if (!el || el.disabled || el.readOnly) return false;
            const r = el.getBoundingClientRect();
            if (r.width < 80 || r.height < 16) return false;
            const ph = ((el.getAttribute('placeholder') || el.getAttribute('aria-label') || '') + '').toLowerCase();
            if (/\b(search|filter)\b|搜索|筛选/.test(ph)) return false;
            return true;
          };
          for (const sel of (adapter.composerSelectors || [])) {
            try {
              const matched = Array.from(document.querySelectorAll(sel)).filter(usable);
              if (matched.length > 0) {
                matched.sort((a, b) => b.getBoundingClientRect().bottom - a.getBoundingClientRect().bottom);
                const el = matched[0];
                return JSON.stringify({ draft: ((el.value || el.innerText || '') + '').trim().length > 0 });
              }
            } catch (_) {}
          }
          return JSON.stringify({ draft: false });
        } catch (_) { return JSON.stringify({ draft: false }); } })();
    """.trimIndent()
}
