package tw.nekomimi.nekogram.utils

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.SharedConfig
import org.telegram.utils.proxy.ProxySettings
import tw.nekomimi.nekogram.NekoConfig
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Built-in WS bridge (tg-ws-proxy principle, implemented as a Nagram module).
 *
 * Principle: Telegram traffic to DCs over raw TCP is RST/blocked by DPI on some
 * mobile networks. The fix is a 1:1 transparent bridge: this module runs a local
 * MTProto proxy on 127.0.0.1:1443, Nagram connects to it as its own MTProto
 * proxy, and the proxy relays the MTProto bytes over WSS (looks like normal
 * HTTPS) to the DC gateway (zws1-1.web.telegram.org / kws<dc>-1.web.telegram.org)
 * or via Cloudflare. MTProto itself is unchanged.
 *
 * The bridging itself is done by the proven Rust cdylib (libtgwsproxy.so,
 * same core as the standalone tg-ws-proxy app). This file only wires it into
 * Nagram: JNA binding, secret persistence, start/stop, and auto-configuring
 * Nagram's own proxy to point at the local bridge.
 *
 * Proxy options (NekoConfig, edited in NekoX Settings > General > Connection):
 * wsBridgeCfEnabled (default ON), wsBridgeCustomDomain (empty = built-in
 * pool), wsBridgeFixedIpRange (empty = resolve via DoH). Changing them
 * while the bridge runs restarts it so the native core picks them up.
 */
object TgWsBridge {

    private const val TAG = "TgWsBridge"

    /** Local MTProto listener. */
    const val BRIDGE_HOST = "127.0.0.1"
    const val BRIDGE_PORT = 1443

    /** WebSocket connection pool size default (Rust clamps 2..16). */
    const val POOL_SIZE = 4

    /** 多线程/连接池大小，用户可选 2/4/8/16（俄罗斯版同款选项）。 */
    fun poolSize(): Int {
        return try {
            NekoConfig.wsBridgePoolSize.Int().coerceIn(2, 16)
        } catch (e: Throwable) {
            POOL_SIZE
        }
    }

    private const val PREFS_NAME = "tgwsbridge"
    private const val KEY_SECRET = "secret"

    /** True once StartProxy has succeeded and the bridge is listening. */
    val isRunning = AtomicBoolean(false)

    // ------------------------------------------------------------------
    // JNA binding to libtgwsproxy.so. The .so must be built from the
    // current Rust source (SetFixedIpRange was added after the Nov 2026
    // prebuilt .so); all functions below are exported by it.
    // ------------------------------------------------------------------

    private interface TgWsBridgeLibrary : Library {
        companion object {
            val INSTANCE: TgWsBridgeLibrary by lazy {
                Native.load("tgwsproxy", TgWsBridgeLibrary::class.java) as TgWsBridgeLibrary
            }
        }

        fun StartProxy(host: String, port: Int, dcIps: String, secret: String, verbose: Int): Int
        fun StopProxy(): Int
        fun SetPoolSize(size: Int)
        fun SetCfProxyCacheDir(cacheDir: String)
        fun SetCfProxyConfig(enabled: Int, priority: Int, userDomain: String)
        fun SetFixedIpRange(range: String)
        fun SetSecret(secret: String)
        fun GetSecretWithPrefix(): Pointer?
        fun GetStats(): Pointer?
        fun FreeString(p: Pointer)
    }

    private fun lib(): TgWsBridgeLibrary = TgWsBridgeLibrary.INSTANCE

    // ------------------------------------------------------------------
    // Toggle state + secret
    // ------------------------------------------------------------------

    /** The settings toggle (NekoConfig.wsBridgeEnabled, default OFF). */
    fun isEnabled(): Boolean {
        return try {
            NekoConfig.wsBridgeEnabled.Bool()
        } catch (e: Throwable) {
            Log.w(TAG, "isEnabled failed", e)
            false
        }
    }

    private fun prefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * The 32-hex-char MTProto proxy secret, generated once and persisted.
     * It is the same secret the local listener and Nagram's proxy entry use.
     */
    fun getOrCreateSecret(context: Context): String {
        val p = prefs(context)
        var secret = p.getString(KEY_SECRET, null)
        if (secret.isNullOrEmpty() || secret.length != 32 || !secret.matches(Regex("[0-9a-f]{32}"))) {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            secret = bytes.joinToString("") { "%02x".format(it) }
            p.edit().putString(KEY_SECRET, secret).apply()
        }
        return secret
    }

    /** Full MTProto proxy secret as Telegram expects it ("dd" + 32 hex). */
    fun getSecretWithPrefix(): String? {
        return try {
            val ptr = lib().GetSecretWithPrefix() ?: return null
            val res = ptr.getString(0)
            lib().FreeString(ptr)
            res
        } catch (e: Throwable) {
            Log.w(TAG, "GetSecretWithPrefix failed", e)
            null
        }
    }

    // ------------------------------------------------------------------
    // Native start / stop (called by TgWsBridgeService on a background thread)
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Proxy options (NekoConfig)
    // ------------------------------------------------------------------

    /** CloudFlare CDN on/off (default ON). */
    fun isCfEnabled(): Boolean {
        return try {
            NekoConfig.wsBridgeCfEnabled.Bool()
        } catch (e: Throwable) {
            true
        }
    }

    /** Custom Cloudflare domain, "" = built-in pool. */
    fun customDomain(): String {
        return try {
            NekoConfig.wsBridgeCustomDomain.String().trim()
        } catch (e: Throwable) {
            ""
        }
    }

    /** Fixed IP range, "" = resolve via DoH. */
    fun fixedIpRange(): String {
        return try {
            NekoConfig.wsBridgeFixedIpRange.String().trim()
        } catch (e: Throwable) {
            ""
        }
    }

    /**
     * Configure the native proxy and start the local listener.
     * @return 0 on success, StartProxy error code otherwise (-1 already
     * running, -3 bind failed).
     */
    fun startNative(context: Context): Int {
        val secret = getOrCreateSecret(context)
        return try {
            lib().SetPoolSize(poolSize())
            lib().SetCfProxyCacheDir(context.cacheDir.absolutePath)
            // CF on/off + custom domain (empty = built-in pool), then the
            // fixed IP range (empty = DoH). Both take effect for new
            // connections; a restart applies them cleanly.
            lib().SetCfProxyConfig(if (isCfEnabled()) 1 else 0, 1, customDomain())
            lib().SetFixedIpRange(fixedIpRange())
            lib().SetSecret(secret)
            val result = lib().StartProxy(BRIDGE_HOST, BRIDGE_PORT, "", secret, 0)
            if (result == 0 || result == -1) {
                isRunning.set(true)
                ensureProxyConfigured(context)
                0
            } else {
                Log.w(TAG, "StartProxy returned $result")
                result
            }
        } catch (e: Throwable) {
            Log.e(TAG, "startNative failed", e)
            -99
        }
    }

    /** Stop the native listener and, if the bridge proxy is current, turn the proxy off. */
    fun stopNative(context: Context) {
        try {
            lib().StopProxy()
        } catch (e: Throwable) {
            Log.w(TAG, "StopProxy failed", e)
        } finally {
            isRunning.set(false)
            disableProxyIfBridge()
        }
    }

    // ------------------------------------------------------------------
    // Nagram proxy auto-configuration
    // ------------------------------------------------------------------

    /** True if this ProxyInfo is the local WS bridge entry. */
    fun isBridgeProxy(info: SharedConfig.ProxyInfo?): Boolean {
        if (info == null) return false
        val s = info.settings
        return s.type == ProxySettings.Type.MTPROTO &&
            s.address == BRIDGE_HOST &&
            s.port == BRIDGE_PORT
    }

    /**
     * Add the bridge as an MTProto proxy entry (deduped by SharedConfig) and
     * make it the current proxy, which also enables the proxy. No-ops if the
     * secret cannot be read.
     */
    fun ensureProxyConfigured(context: Context) {
        try {
            val secretWithPrefix = getSecretWithPrefix() ?: return
            val settings = ProxySettings.builder()
                .setAddress(BRIDGE_HOST)
                .setPort(BRIDGE_PORT)
                .setUser("")
                .setPassword("")
                .setSecret(secretWithPrefix)
                .setType(ProxySettings.Type.MTPROTO)
                .build()
            val info = SharedConfig.addProxy(SharedConfig.ProxyInfo(settings))
            SharedConfig.setCurrentProxy(info)
        } catch (e: Throwable) {
            Log.w(TAG, "ensureProxyConfigured failed", e)
        }
    }

    /**
     * Turn the proxy off, but ONLY if the current proxy is the bridge one.
     * A user-configured proxy is never clobbered.
     */
    fun disableProxyIfBridge() {
        try {
            if (isBridgeProxy(SharedConfig.currentProxy)) {
                SharedConfig.setProxyEnable(false)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "disableProxyIfBridge failed", e)
        }
    }

    // ------------------------------------------------------------------
    // Toggle / lifecycle entry points
    // ------------------------------------------------------------------

    /** Called by the settings toggle. Starts/stops the foreground service. */
    @JvmStatic
    fun setEnabled(context: Context, enabled: Boolean) {
        try {
            if (enabled) {
                TgWsBridgeService.start(context)
            } else {
                TgWsBridgeService.stop(context)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "setEnabled failed", e)
        }
    }

    /**
     * Called when a bridge option (CF toggle, custom domain, fixed IP range)
     * changes. If the bridge is running, restart it so the native core
     * picks the new values up; if it is off, nothing to do.
     *
     * The restart is stop-then-start-after-a-delay: stopping tears the
     * native core down on a background thread, so an immediate start is
     * dropped by startBridge ("already running") and the bridge never
     * comes back (settings-save disconnect bug, 2026-12-04). The delay
     * lets the old instance die and isRunning clear first (same pattern
     * as the service's onTimeout path).
     */
    @JvmStatic
    fun restartIfRunning(context: Context) {
        try {
            if (isEnabled() && isRunning.get()) {
                TgWsBridgeService.restart(context)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "restartIfRunning failed", e)
        }
    }

    /**
     * Options dialog (CF toggle, custom domain, fixed IP range), shared by
     * the login page and the proxy settings screen. Saves to NekoConfig
     * and restarts the bridge if it runs.
     */
    @JvmStatic
    fun showOptionsDialog(context: Context) {
        try {
            val layout = android.widget.LinearLayout(context)
            layout.orientation = android.widget.LinearLayout.VERTICAL
            layout.setPadding(
                org.telegram.messenger.AndroidUtilities.dp(24f),
                org.telegram.messenger.AndroidUtilities.dp(8f),
                org.telegram.messenger.AndroidUtilities.dp(24f),
                0
            )

            val cfCell = org.telegram.ui.Cells.CheckBoxCell(context, 2)
            cfCell.setText(
                org.telegram.messenger.LocaleController.getString("wsBridgeCfEnabled", org.telegram.messenger.R.string.wsBridgeCfEnabled),
                "", isCfEnabled(), false
            )
            // CheckBoxCell does not toggle itself: without a click listener
            // tapping it does nothing (the toggle lives in the parent).
            val toggleCf = android.view.View.OnClickListener { cfCell.setChecked(!cfCell.isChecked, true) }
            cfCell.setOnSectionsClickListener(toggleCf, toggleCf)
            layout.addView(
                cfCell,
                org.telegram.ui.Components.LayoutHelper.createLinear(
                    org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                    org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT
                )
            )

            val domainLabel = android.widget.TextView(context)
            domainLabel.text = org.telegram.messenger.LocaleController.getString("wsBridgeCustomDomain", org.telegram.messenger.R.string.wsBridgeCustomDomain)
            domainLabel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
            domainLabel.setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteGrayText6))
            domainLabel.setPadding(0, org.telegram.messenger.AndroidUtilities.dp(12f), 0, org.telegram.messenger.AndroidUtilities.dp(4f))
            layout.addView(
                domainLabel,
                org.telegram.ui.Components.LayoutHelper.createLinear(
                    org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                    org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT
                )
            )
            val domainField = org.telegram.ui.Components.EditTextBoldCursor(context)
            domainField.setHintTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteHintText))
            domainField.setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteBlackText))
            domainField.hint = "留空用内置域名"
            domainField.setText(customDomain())
            domainField.setSingleLine(true)
            domainField.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // 输入框没底色就是一片白，空着时根本看不出是个框（用户报“分不清位置”）。
            // 给圆角灰底 + 内边距，空着也能一眼看出是输入框。
            domainField.background = org.telegram.ui.ActionBar.Theme.createRoundRectDrawable(
                org.telegram.messenger.AndroidUtilities.dp(8f),
                org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundGray)
            )
            domainField.setPadding(
                org.telegram.messenger.AndroidUtilities.dp(12f),
                org.telegram.messenger.AndroidUtilities.dp(10f),
                org.telegram.messenger.AndroidUtilities.dp(12f),
                org.telegram.messenger.AndroidUtilities.dp(10f)
            )
            layout.addView(
                domainField,
                org.telegram.ui.Components.LayoutHelper.createLinear(
                    org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                    org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT
                )
            )

            // 自定义域名说明：点一下打开博客上的中文教程（11-30 已发）。
            val domainHelp = android.widget.TextView(context)
            domainHelp.text = "什么是自定义域名？查看教程"
            domainHelp.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
            domainHelp.setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteBlueText))
            domainHelp.setPadding(0, org.telegram.messenger.AndroidUtilities.dp(6f), 0, 0)
            domainHelp.setOnClickListener {
                org.telegram.messenger.browser.Browser.openUrl(context, "https://blog.anglesya.win/post/telegram-cloudflare-proxy-zidingyi-yuming-73ue20qr")
            }
            layout.addView(
                domainHelp,
                org.telegram.ui.Components.LayoutHelper.createLinear(
                    org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                    org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT
                )
            )

            val ipLabel = android.widget.TextView(context)
            ipLabel.text = org.telegram.messenger.LocaleController.getString("wsBridgeFixedIpRange", org.telegram.messenger.R.string.wsBridgeFixedIpRange)
            ipLabel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
            ipLabel.setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteGrayText6))
            ipLabel.setPadding(0, org.telegram.messenger.AndroidUtilities.dp(12f), 0, org.telegram.messenger.AndroidUtilities.dp(4f))
            layout.addView(
                ipLabel,
                org.telegram.ui.Components.LayoutHelper.createLinear(
                    org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                    org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT
                )
            )
            val ipField = org.telegram.ui.Components.EditTextBoldCursor(context)
            ipField.setHintTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteHintText))
            ipField.setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteBlackText))
            ipField.hint = "172.67.201.55"
            ipField.setText(fixedIpRange())
            ipField.setSingleLine(true)
            ipField.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            // 同上：没底色时 172.67.201.55 看着像普通文字，分不清是输入框。
            ipField.background = org.telegram.ui.ActionBar.Theme.createRoundRectDrawable(
                org.telegram.messenger.AndroidUtilities.dp(8f),
                org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundGray)
            )
            ipField.setPadding(
                org.telegram.messenger.AndroidUtilities.dp(12f),
                org.telegram.messenger.AndroidUtilities.dp(10f),
                org.telegram.messenger.AndroidUtilities.dp(12f),
                org.telegram.messenger.AndroidUtilities.dp(10f)
            )
            layout.addView(
                ipField,
                org.telegram.ui.Components.LayoutHelper.createLinear(
                    org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                    org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT
                )
            )

            val poolLabel = android.widget.TextView(context)
            poolLabel.text = "网桥多线程（连接池，越大越快越耗电）"
            poolLabel.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f)
            poolLabel.setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_windowBackgroundWhiteGrayText6))
            poolLabel.setPadding(0, org.telegram.messenger.AndroidUtilities.dp(12f), 0, org.telegram.messenger.AndroidUtilities.dp(4f))
            layout.addView(poolLabel, org.telegram.ui.Components.LayoutHelper.createLinear(
                org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT))
            val poolOptions = intArrayOf(2, 4, 8, 16)
            val poolSpinner = android.widget.Spinner(context)
            poolSpinner.adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, poolOptions.map { it.toString() })
            poolSpinner.setSelection(poolOptions.indexOf(poolSize()).coerceAtLeast(0))
            layout.addView(poolSpinner, org.telegram.ui.Components.LayoutHelper.createLinear(
                org.telegram.ui.Components.LayoutHelper.MATCH_PARENT,
                org.telegram.ui.Components.LayoutHelper.WRAP_CONTENT))

            val builder = org.telegram.ui.ActionBar.AlertDialog.Builder(context)
            builder.setTitle(org.telegram.messenger.LocaleController.getString("wsBridgeOptions", org.telegram.messenger.R.string.wsBridgeOptions))
            builder.setView(layout)
            builder.setPositiveButton(
                org.telegram.messenger.LocaleController.getString("Save", org.telegram.messenger.R.string.Save)
            ) { _, _ ->
                try {
                    NekoConfig.wsBridgeCfEnabled.setConfigBool(cfCell.isChecked)
                    NekoConfig.wsBridgeCustomDomain.setConfigString(domainField.text.toString().trim())
                    NekoConfig.wsBridgeFixedIpRange.setConfigString(ipField.text.toString().trim())
                    NekoConfig.wsBridgePoolSize.setConfigInt(poolOptions[poolSpinner.selectedItemPosition])
                    restartIfRunning(context)
                } catch (e: Throwable) {
                    Log.w(TAG, "showOptionsDialog save failed", e)
                }
            }
            builder.setNegativeButton(
                org.telegram.messenger.LocaleController.getString("Cancel", org.telegram.messenger.R.string.Cancel),
                null
            )
            builder.create().show()
        } catch (e: Throwable) {
            Log.w(TAG, "showOptionsDialog failed", e)
        }
    }

    /**
     * Called on app start (ApplicationLoader.postInitApplication) and on boot.
     * If the toggle is on but the bridge is not running, start the service.
     * Never throws.
     */
    @JvmStatic
    fun syncState(context: Context) {
        try {
            if (isEnabled() && !isRunning.get()) {
                TgWsBridgeService.start(context)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "syncState failed", e)
        }
    }

    /** Optional stats string from the native core ("up=.. down=.. active=.."), or null. */
    fun getStats(): String? {
        return try {
            val ptr = lib().GetStats() ?: return null
            val res = ptr.getString(0)
            lib().FreeString(ptr)
            res
        } catch (e: Throwable) {
            null
        }
    }
}
