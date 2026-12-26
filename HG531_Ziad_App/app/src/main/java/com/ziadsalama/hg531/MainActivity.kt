package com.ziadsalama.hg531

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private enum class Phase {
        IDLE,
        LOADING_HOME,
        SUBMITTING_LOGIN,
        WAITING_AFTER_LOGIN,
        NAVIGATING_TO_REBOOT,
        PRESSING_REBOOT,
        WAITING_REBOOT_CONFIRM,
        DONE
    }

    private val vodafoneRed = Color.rgb(230, 0, 0)
    private val vodafoneDarkRed = Color.rgb(179, 0, 27)
    private val bgColor = Color.rgb(245, 246, 248)
    private val cardColor = Color.WHITE
    private val textPrimary = Color.rgb(32, 33, 36)
    private val textSecondary = Color.rgb(95, 99, 104)
    private val successGreen = Color.rgb(11, 128, 67)
    private val warningAmber = Color.rgb(227, 116, 0)
    private val dividerColor = Color.rgb(228, 230, 235)

    private val prefsName = "hg531_reboot_prefs"
    private val keyIp = "router_ip"
    private val keyUser = "router_user"
    private val keyPass = "router_pass"
    private val keyAutoReboot = "auto_reboot_on_launch"

    private val handler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private lateinit var cm: ConnectivityManager
    private lateinit var web: WebView

    private lateinit var rebootButton: Button
    private lateinit var cancelButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var subStatusText: TextView
    private lateinit var summaryText: TextView
    private lateinit var settingsPanel: LinearLayout
    private lateinit var settingsToggle: TextView
    private lateinit var routerIpInput: EditText
    private lateinit var userInput: EditText
    private lateinit var passInput: EditText
    private lateinit var autoRebootSwitch: Switch
    private lateinit var logToggle: TextView
    private lateinit var logText: TextView
    private lateinit var devicesCountText: TextView
    private lateinit var devicesListText: TextView
    private lateinit var devicesBox: LinearLayout
    private var lastDevices = org.json.JSONArray()
    private lateinit var devicesRefreshButton: Button
    private var blockToken = 0
    private var blockRunning = false
    private var blockMac = ""
    private var blockTitle = ""
    private var unblocking = false
    private var absentReads = 0
    private var triedDirect = false
    private var lastBlockState = ""
    private var blockTick = 0
    private var blockSubmitted = false
    private var blockLoginAt = 0L
    private var scanToken = 0
    private var scanRunning = false
    private var scanTick = 0
    private var scanLogins = 0
    private var scanLoginAt = 0L
    private var scanSources: List<String> = emptyList()
    private var scanLastResult = ""

    private var phase: Phase = Phase.IDLE
    private var currentHost: String = "192.168.1.1"
    private var currentUser: String = "vodafone"
    private var currentPass: String = "vodafone"
    private var boundNetwork: Network? = null
    private var runToken: Int = 0
    private var flowStartMs: Long = 0L
    private var loginSubmittedAtMs: Long = 0L
    private var loginRetries: Int = 0
    private var navTicks: Int = 0
    private var fallbackUrlIndex: Int = 0
    private var lastJsAlert: String = ""
    private var rebootConfirmAccepted: Boolean = false
    private var pollScheduled: Boolean = false
    private var countdownTimer: CountDownTimer? = null
    private var lastActionAtMs: Long = 0L
    private val clickedMenuKeys = HashSet<String>()
    private val logLines = ArrayList<String>()

    private val fallbackUrls = listOf(
        "/html/management/reset.asp",
        "/html/management/device.asp",
        "/html/ssmp/reset/reset.asp",
        "/html/ssmp/devmanage/devmanage.asp",
        "/html/content1.asp"
    )

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollScheduled = false
            if (phase == Phase.IDLE || phase == Phase.DONE) return
            val elapsed = System.currentTimeMillis() - flowStartMs
            if (elapsed > 38_000L) {
                if (phase == Phase.WAITING_REBOOT_CONFIRM) {
                    markRebootSuccess("تم إرسال أمر Reboot للراوتر بنجاح.")
                } else {
                    fail(
                        "انتهت المهلة قبل الوصول لزر Reboot داخل الراوتر.\n" +
                            "تأكد من صحة كلمة المرور أو افتح «عرض سجل الخطوات» لمعرفة الخطوة التي توقف عندها."
                    )
                }
                return
            }
            stepStateMachine()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = vodafoneDarkRed
        window.navigationBarColor = Color.rgb(24, 24, 24)

        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        buildUiAndHiddenWebView()
        showSplash()
        loadSavedSettings()
        scanSources = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getStringSet("device_pages", emptySet()).orEmpty().toList()
        renderDevices()

        if (savedInstanceState == null && autoRebootSwitch.isChecked) {
            handler.postDelayed({
                if (phase == Phase.IDLE && isWifiConnected()) {
                    log("تشغيل تلقائي للريستارت عند فتح التطبيق...")
                    startRebootFlow()
                }
            }, 450L)
        }
    }

    private fun buildUiAndHiddenWebView() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(bgColor)
        }

        // Hidden WebView placed BELOW the opaque foreground UI so:
        // 1) The router webpage is NEVER shown to the user for even a frame.
        // 2) Chromium still performs normal layout/rendering (unlike View.GONE),
        //    so innerText, frames, cookies, and JS timers all run reliably.
        web = WebView(this).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            setOnTouchListener { _, _ -> true }
            configureWebView(this)
        }
        root.addView(web, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // Opaque foreground container covering the entire screen.
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            isFillViewport = true
            isClickable = true
            isFocusable = true
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(28), dp(20), dp(24))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        // Header brand block
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundRect(vodafoneRed, dp(22).toFloat())
            setPadding(dp(20), dp(24), dp(20), dp(22))
            elevation = dp(4).toFloat()
        }
        header.addView(TextView(this).apply {
            text = "vodafone"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            letterSpacing = 0.04f
        }, wrapParams(bottom = 4))
        header.addView(TextView(this).apply {
            text = "HG531 V1 • ريستارت فوري بضغطة واحدة"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.argb(235, 255, 255, 255))
            gravity = Gravity.CENTER
        }, wrapParams())
        page.addView(header, matchWrap(bottom = 20))

        // Main instant-reboot action card
        val actionCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundRect(cardColor, dp(22).toFloat(), dividerColor, dp(1))
            setPadding(dp(22), dp(26), dp(22), dp(22))
            elevation = dp(2).toFloat()
        }

        // Big prominent round power/restart button
        val buttonSize = dp(176)
        rebootButton = Button(this).apply {
            text = "RESTART\nROUTER"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = ovalButton(vodafoneRed, vodafoneDarkRed)
            elevation = dp(6).toFloat()
            gravity = Gravity.CENTER
            setLineSpacing(dp(2).toFloat(), 1f)
            setOnClickListener { startRebootFlow() }
        }
        actionCard.addView(rebootButton, LinearLayout.LayoutParams(buttonSize, buttonSize).apply {
            bottomMargin = dp(16)
        })

        progressBar = ProgressBar(this).apply {
            visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(vodafoneRed)
        }
        actionCard.addView(progressBar, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            bottomMargin = dp(10)
        })

        statusText = TextView(this).apply {
            text = "اضغط الزر لإعادة تشغيل الراوتر فوراً"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(textPrimary)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        actionCard.addView(statusText, matchWrap(bottom = 6))

        subStatusText = TextView(this).apply {
            text = "ينفذ الضغط على زر Reboot في الخلفية بدون فتح صفحة الراوتر."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
        }
        actionCard.addView(subStatusText, matchWrap(bottom = 12))

        cancelButton = Button(this).apply {
            text = "إلغاء"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(vodafoneRed)
            isAllCaps = false
            background = roundRect(Color.rgb(255, 238, 240), dp(10).toFloat())
            visibility = View.GONE
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setOnClickListener { cancelFlow() }
        }
        actionCard.addView(cancelButton, wrapParams(bottom = 10))

        summaryText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
            background = roundRect(Color.rgb(245, 246, 248), dp(10).toFloat())
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        actionCard.addView(summaryText, wrapParams())

        page.addView(actionCard, matchWrap(bottom = 14))

        // Collapsible Router Settings card
        val settingsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(cardColor, dp(16).toFloat(), dividerColor, dp(1))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        settingsToggle = TextView(this).apply {
            text = "⚙ إعدادات الراوتر (اضغط للتعديل)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(textPrimary)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.START
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        settingsCard.addView(settingsToggle, matchWrap())

        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, dp(4))
        }

        routerIpInput = styledEdit("عنوان الراوتر (IP)", "192.168.1.1", InputType.TYPE_CLASS_TEXT)
        userInput = styledEdit("اسم المستخدم (Username)", "vodafone", InputType.TYPE_CLASS_TEXT)
        passInput = styledEdit(
            "كلمة المرور (Password)",
            "vodafone",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )

        settingsPanel.addView(fieldLabel("عنوان الراوتر"), matchWrap(bottom = 4))
        settingsPanel.addView(routerIpInput, matchHeight(46, bottom = 10))
        settingsPanel.addView(fieldLabel("اسم المستخدم"), matchWrap(bottom = 4))
        settingsPanel.addView(userInput, matchHeight(46, bottom = 10))
        settingsPanel.addView(fieldLabel("كلمة المرور"), matchWrap(bottom = 4))
        settingsPanel.addView(passInput, matchHeight(46, bottom = 12))

        autoRebootSwitch = Switch(this).apply {
            text = "رسترة تلقائية فور فتح التطبيق"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textPrimary)
            setPadding(dp(2), dp(6), dp(2), dp(6))
        }
        settingsPanel.addView(autoRebootSwitch, matchWrap(bottom = 12))

        val saveBtn = Button(this).apply {
            text = "حفظ الإعدادات"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = roundRect(vodafoneDarkRed, dp(12).toFloat())
            setOnClickListener {
                saveSettings()
                refreshSummary()
                settingsPanel.visibility = View.GONE
                settingsToggle.text = "⚙ إعدادات الراوتر (اضغط للتعديل)"
                setStatus("تم حفظ بيانات الراوتر على الجهاز بنجاح.", successGreen, "جاهز للريستارت الفوري.")
            }
        }
        settingsPanel.addView(saveBtn, matchHeight(44))

        settingsCard.addView(settingsPanel, matchWrap())
        settingsToggle.setOnClickListener {
            val show = settingsPanel.visibility != View.VISIBLE
            settingsPanel.visibility = if (show) View.VISIBLE else View.GONE
            settingsToggle.text = if (show) "⚙ إخفاء إعدادات الراوتر" else "⚙ إعدادات الراوتر (اضغط للتعديل)"
        }
        page.addView(settingsCard, matchWrap(bottom = 12))

        // Connected devices card. Reads the router's Connected Equipments page.
        val devicesCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(cardColor, dp(16).toFloat(), dividerColor, dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        devicesCard.addView(TextView(this).apply {
            text = "الأجهزة المتصلة بالراوتر"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(textPrimary)
            typeface = Typeface.DEFAULT_BOLD
        }, matchWrap(bottom = 8))
        devicesCountText = TextView(this).apply {
            text = "عدد الأجهزة: --"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(successGreen)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            background = roundRect(Color.rgb(238, 249, 242), dp(12).toFloat())
        }
        devicesCard.addView(devicesCountText, matchWrap(bottom = 8))
        devicesListText = TextView(this).apply {
            text = "اضغط «تحديث الأجهزة» لقراءة الأجهزة من الراوتر."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            textDirection = View.TEXT_DIRECTION_LTR
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        devicesCard.addView(devicesListText, matchWrap(bottom = 8))
        devicesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        devicesCard.addView(devicesBox, matchWrap())
        devicesRefreshButton = Button(this).apply {
            text = "تحديث الأجهزة"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundRect(vodafoneDarkRed, dp(10).toFloat())
            setOnClickListener { refreshConnectedDevices() }
        }
        devicesCard.addView(devicesRefreshButton, matchHeight(44))
        page.addView(devicesCard, matchWrap(bottom = 12))

        // Optional collapsible diagnostic log card (keeps UI clean by default)
        val logCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(cardColor, dp(14).toFloat(), dividerColor, dp(1))
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        logToggle = TextView(this).apply {
            text = "▾ عرض سجل الخطوات (للتشخيص)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(textSecondary)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        logText = TextView(this).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.rgb(60, 64, 67))
            typeface = Typeface.MONOSPACE
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            textDirection = View.TEXT_DIRECTION_LTR
            background = roundRect(Color.rgb(245, 246, 248), dp(8).toFloat())
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setTextIsSelectable(true)
            text = "لا توجد عمليات بعد."
        }
        logToggle.setOnClickListener {
            val show = logText.visibility != View.VISIBLE
            logText.visibility = if (show) View.VISIBLE else View.GONE
            logToggle.text = if (show) "▴ إخفاء سجل الخطوات" else "▾ عرض سجل الخطوات (للتشخيص)"
        }
        logCard.addView(logToggle, matchWrap())
        logCard.addView(logText, matchWrap(top = 6))
        page.addView(logCard, matchWrap(bottom = 16))

        // Safety note & credit
        page.addView(TextView(this).apply {
            text = "🔒 أمان كامل: التطبيق مبرمج للضغط على زر Reboot فقط ولن يضغط أبداً على Restore Default Settings."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
        }, matchWrap(bottom = 12))

        page.addView(TextView(this).apply {
            text = "Made by Ziad Salama Ibrahim • v3.1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.rgb(130, 134, 139))
            gravity = Gravity.CENTER
        }, matchWrap())

        scroll.addView(page)
        root.addView(scroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(root)
    }

    private fun showSplash() {
        val splash = FrameLayout(this).apply {
            setBackgroundColor(vodafoneRed)
            isClickable = true
        }
        splash.addView(PowerDrawView(this), FrameLayout.LayoutParams(dp(240), dp(240), Gravity.CENTER))
        splash.addView(TextView(this).apply {
            alpha = 0f
            animate().alpha(1f).setStartDelay(900L).setDuration(700L).start()
            text = "Made by ZIAD SALAMA IBRAHIM"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply { bottomMargin = dp(56) })
        addContentView(splash, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        splash.postDelayed({
            splash.animate().alpha(0f).setDuration(400L).withEndAction {
                (splash.parent as? android.view.ViewGroup)?.removeView(splash)
            }.start()
        }, 2300L)
    }

    private val autoRefresh = object : Runnable {
        override fun run() {
            silentRefresh()
            handler.postDelayed(this, AUTO_REFRESH_MS)
        }
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(autoRefresh)
        handler.postDelayed(autoRefresh, AUTO_REFRESH_MS)
    }

    override fun onPause() {
        handler.removeCallbacks(autoRefresh)
        super.onPause()
    }

    // Re-reads the list in the open router session without touching the screen if nothing changed.
    private fun silentRefresh() {
        if (scanRunning || blockRunning || phase != Phase.IDLE || scanSources.isEmpty() || !sessionOpen()) return
        val token = scanToken
        web.evaluateJavascript(scanScript(true)) { raw ->
            if (token != scanToken || scanRunning || blockRunning) return@evaluateJavascript
            val arr = parseJsonResult(raw)?.optJSONArray("devices") ?: return@evaluateJavascript
            if (arr.length() > 0 && arr.toString() != lastDevices.toString()) {
                lastDevices = arr
                devicesCountText.text = "عدد الأجهزة: ${arr.length()}"
                renderDevices()
            }
        }
    }

    private fun sessionOpen() = web.url?.startsWith("http://$currentHost/") == true

    private fun configureWebView(wv: WebView) {
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(wv, true)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = false
            blockNetworkImage = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                val msg = message.orEmpty().trim()
                lastJsAlert = msg
                log("JS Alert: $msg")
                result?.confirm()
                if (phase == Phase.WAITING_AFTER_LOGIN && looksLikeLoginError(msg)) {
                    fail("رسالة من الراوتر: $msg")
                }
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                val msg = message.orEmpty().trim()
                log("JS Confirm [$phase]: $msg")
                if (blockRunning && blockSubmitted && !isFactoryResetText(msg)) {
                    result?.confirm()
                    return true
                }
                val safeRebootConfirm = phase == Phase.WAITING_REBOOT_CONFIRM && !isFactoryResetText(msg)
                if (safeRebootConfirm) {
                    rebootConfirmAccepted = true
                    result?.confirm()
                    log("تم قبول تأكيد Reboot تلقائياً.")
                    markRebootSuccess("تم إرسال وتأكيد أمر Reboot للراوتر!")
                } else {
                    log("تم رفض Confirm لأسباب أمان.")
                    result?.cancel()
                }
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (phase == Phase.IDLE || phase == Phase.DONE) return
                log("Page loaded: ${url.orEmpty()}")
                schedulePoll(220L)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame != true) return
                val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.errorCode ?: -1 else -1
                val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.description?.toString().orEmpty() else ""
                log("MainFrame error ($code): $desc")

                if (phase == Phase.WAITING_REBOOT_CONFIRM) {
                    // Expected when the router drops HTTP immediately upon rebooting.
                    markRebootSuccess("تم فصل الاتصال بالراوتر — جارٍ إعادة التشغيل الآن!")
                } else if (phase == Phase.LOADING_HOME) {
                    fail("تعذر الوصول للراوتر ($currentHost). تأكد أنك متصل بشبكة Wi-Fi الخاصة بالراوتر وأن عنوان IP صحيح.")
                }
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                // Keep every redirect strictly inside the hidden WebView; never open external browser.
                return false
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }
        }
    }

    private fun loadSavedSettings() {
        val sp = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        routerIpInput.setText(sp.getString(keyIp, "192.168.1.1"))
        userInput.setText(sp.getString(keyUser, "vodafone"))
        passInput.setText(sp.getString(keyPass, "vodafone"))
        autoRebootSwitch.isChecked = sp.getBoolean(keyAutoReboot, false)
        refreshSummary()
    }

    private fun saveSettings() {
        val host = sanitizeHost(routerIpInput.text.toString())
        val u = userInput.text.toString().trim()
        val p = passInput.text.toString()
        routerIpInput.setText(host.ifBlank { "192.168.1.1" })
        getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putString(keyIp, host.ifBlank { "192.168.1.1" })
            .putString(keyUser, u.ifBlank { "vodafone" })
            .putString(keyPass, p)
            .putBoolean(keyAutoReboot, autoRebootSwitch.isChecked)
            .apply()
    }

    private fun refreshSummary() {
        val sp = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val ip = sp.getString(keyIp, "192.168.1.1").orEmpty()
        val u = sp.getString(keyUser, "vodafone").orEmpty()
        val auto = if (sp.getBoolean(keyAutoReboot, false)) "مفعّل" else "معطّل"
        summaryText.text = "IP: $ip  •  User: $u  •  رسترة تلقائية: $auto"
    }

    private fun sanitizeHost(raw: String): String {
        return raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
            .trim()
    }

    private fun isWifiConnected(): Boolean {
        return findWifiNetwork() != null
    }

    @Suppress("DEPRECATION")
    private fun findWifiNetwork(): Network? {
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return active
        }
        return cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun bindWifiNetwork() {
        val wifi = findWifiNetwork() ?: return
        try {
            cm.bindProcessToNetwork(wifi)
            boundNetwork = wifi
            log("تم ربط الاتصال بشبكة Wi-Fi مباشرة.")
        } catch (e: Exception) {
            log("تنبيه ربط Wi-Fi: ${e.message}")
        }
    }

    private fun unbindWifiNetwork() {
        if (boundNetwork != null) {
            try {
                cm.bindProcessToNetwork(null)
            } catch (_: Exception) {
            }
            boundNetwork = null
        }
    }

    private fun startRebootFlow() {
        if (phase != Phase.IDLE && phase != Phase.DONE) return

        val wifi = findWifiNetwork()
        if (wifi == null) {
            setStatus(
                "اتصل بواي فاي الراوتر أولاً!",
                vodafoneRed,
                "يجب أن يكون الهاتف متصلاً بشبكة الواي فاي الخاصة براوتر HG531."
            )
            return
        }

        val host = sanitizeHost(routerIpInput.text.toString())
        if (host.isBlank() || host.contains(" ")) {
            setStatus(
                "عنوان الراوتر غير صحيح",
                vodafoneRed,
                "اكتبه بهذا الشكل: 192.168.1.1"
            )
            settingsPanel.visibility = View.VISIBLE
            return
        }

        saveSettings()
        refreshSummary()

        currentHost = host
        currentUser = userInput.text.toString().trim()
        currentPass = passInput.text.toString()

        countdownTimer?.cancel()
        handler.removeCallbacksAndMessages(null)
        stopDeviceScan()
        stopBlock()
        handler.postDelayed(autoRefresh, AUTO_REFRESH_MS)
        pollScheduled = false
        runToken++
        val myToken = runToken

        logLines.clear()
        clickedMenuKeys.clear()
        flowStartMs = System.currentTimeMillis()
        loginSubmittedAtMs = 0L
        loginRetries = 0
        navTicks = 0
        fallbackUrlIndex = 0
        lastJsAlert = ""
        rebootConfirmAccepted = false
        lastActionAtMs = 0L
        phase = Phase.LOADING_HOME

        rebootButton.isEnabled = false
        rebootButton.text = "جارٍ\nالريستارت..."
        rebootButton.alpha = 0.72f
        progressBar.visibility = View.VISIBLE
        cancelButton.visibility = View.VISIBLE
        setStatus("جارٍ الاتصال بالراوتر...", textPrimary, "يتم تجهيز الجلسة في الخلفية بدون فتح المتصفح.")

        bindWifiNetwork()

        web.stopLoading()
        web.loadUrl("about:blank")
        CookieManager.getInstance().removeAllCookies {
            if (runToken != myToken) return@removeAllCookies
            CookieManager.getInstance().flush()
            handler.post {
                if (runToken != myToken || phase != Phase.LOADING_HOME) return@post
                log("فتح http://$currentHost/ في الخلفية...")
                web.loadUrl("http://$currentHost/")
                schedulePoll(900L)
            }
        }
    }

    private fun cancelFlow() {
        runToken++
        handler.removeCallbacksAndMessages(null)
        pollScheduled = false
        countdownTimer?.cancel()
        web.stopLoading()
        unbindWifiNetwork()
        phase = Phase.IDLE
        resetButtonUi()
        setStatus("تم إلغاء العملية", textPrimary, "اضغط الزر عندما تريد إعادة تشغيل الراوتر.")
        log("تم إلغاء العملية من المستخدم.")
    }

    private fun schedulePoll(delayMs: Long) {
        if (phase == Phase.IDLE || phase == Phase.DONE) return
        if (pollScheduled) {
            handler.removeCallbacks(pollRunnable)
        }
        pollScheduled = true
        handler.postDelayed(pollRunnable, delayMs)
    }

    private fun stepStateMachine() {
        val myToken = runToken
        when (phase) {
            Phase.LOADING_HOME -> inspectAndAdvanceFromHome(myToken)
            Phase.SUBMITTING_LOGIN -> submitLogin(myToken)
            Phase.WAITING_AFTER_LOGIN -> checkAfterLogin(myToken)
            Phase.NAVIGATING_TO_REBOOT -> navigateOrPressReboot(myToken)
            Phase.PRESSING_REBOOT -> pressRebootButton(myToken)
            Phase.WAITING_REBOOT_CONFIRM -> checkHtmlConfirmModal(myToken)
            else -> Unit
        }
    }

    private fun inspectAndAdvanceFromHome(token: Int) {
        evalJs(token, JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              var hasLogin = false;
              var hasReboot = false;
              var hasMenu = false;
              for (var i = 0; i < docs.length; i++) {
                var d = docs[i];
                if (hgFindPasswordInput(d)) hasLogin = true;
                if (hgFindRebootButton(d)) hasReboot = true;
                if (hgFindMenuTarget(d)) hasMenu = true;
              }
              return JSON.stringify({
                url: location.href,
                frames: docs.length,
                login: hasLogin,
                reboot: hasReboot,
                menu: hasMenu
              });
            })();
        """.trimIndent()) { raw ->
            val obj = parseJsonResult(raw)
            if (obj == null) {
                schedulePoll(500L)
                return@evalJs
            }
            val hasLogin = obj.optBoolean("login")
            val hasReboot = obj.optBoolean("reboot")
            val hasMenu = obj.optBoolean("menu")
            val frames = obj.optInt("frames")
            log("فحص الصفحة: frames=$frames login=$hasLogin reboot=$hasReboot menu=$hasMenu")

            when {
                hasReboot -> {
                    phase = Phase.PRESSING_REBOOT
                    setStatus("تم العثور على زر Reboot!", textPrimary, "جارٍ إرسال أمر إعادة التشغيل...")
                    schedulePoll(120L)
                }
                hasLogin -> {
                    phase = Phase.SUBMITTING_LOGIN
                    setStatus("جارٍ تسجيل الدخول تلقائياً...", textPrimary, "يتم إدخال البيانات داخل الخلفية.")
                    schedulePoll(120L)
                }
                hasMenu -> {
                    phase = Phase.NAVIGATING_TO_REBOOT
                    setStatus("جارٍ الوصول لقسم Maintenance...", textPrimary, "يبحث عن صفحة إعادة التشغيل.")
                    schedulePoll(150L)
                }
                else -> schedulePoll(500L)
            }
        }
    }

    private fun loginScript(): String {
        val u = JSONObject.quote(currentUser)
        val p = JSONObject.quote(currentPass)
        return JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              for (var i = 0; i < docs.length; i++) {
                var d = docs[i];
                var win = d.defaultView || window;
                var pw = hgFindPasswordInput(d);
                if (!pw) continue;
                var un = hgFindUsernameInput(d, pw);
                if (un) {
                  hgSetValue(un, $u);
                }
                hgSetValue(pw, $p);

                // Priority 1: Huawei HG531 V1 exact login button/challenge call
                var btnLogin = d.getElementById('btnLogin');
                if (btnLogin) {
                  try { btnLogin.click(); return 'CLICKED_' + btnLogin.id; } catch (e) {}
                }
                if (typeof win.SubmitFormWithChallange === 'function') {
                  try { win.SubmitFormWithChallange(0); return 'CALLED_CHALLENGE'; } catch (e) {}
                }
                if (typeof win.SubmitForm === 'function') {
                  try { win.SubmitForm(); return 'CALLED_SUBMITFORM'; } catch (e) {}
                }

                // Priority 2: Visible login button / link / submit input
                var els = [].slice.call(d.querySelectorAll('button,input[type=submit],input[type=button],a'));
                for (var j = 0; j < els.length; j++) {
                  var el = els[j];
                  var txt = hgElText(el);
                  if (/^(login|log in|sign in|submit|دخول)/.test(txt) || /\b(login|log in|btnlogin)\b/.test(txt)) {
                    if (/cancel|reset|clear|help|logout/.test(txt)) continue;
                    try { el.click(); return 'CLICKED_TEXT_' + txt; } catch (e) {}
                  }
                }

                // Priority 3: Standard form submit fallback
                var f = pw.form || (un && un.form);
                if (f) {
                  try { f.submit(); return 'FORM_SUBMIT'; } catch (e) {}
                }
                return 'LOGIN_BTN_NOT_FOUND';
              }
              return 'NO_LOGIN_FORM';
            })();
        """.trimIndent()
    }

    private fun submitLogin(token: Int) {
        evalJs(token, loginScript()) { raw ->
            val res = raw?.trim('"').orEmpty()
            log("Login result: $res")
            when {
                res == "NO_LOGIN_FORM" -> {
                    phase = Phase.NAVIGATING_TO_REBOOT
                    schedulePoll(200L)
                }
                res == "LOGIN_BTN_NOT_FOUND" -> {
                    fail("لم أتمكن من العثور على زر تسجيل الدخول في هذا الإصدار من الراوتر.")
                }
                else -> {
                    loginSubmittedAtMs = System.currentTimeMillis()
                    phase = Phase.WAITING_AFTER_LOGIN
                    setStatus("تم إرسال بيانات الدخول...", textPrimary, "انتظار استجابة الراوتر.")
                    schedulePoll(700L)
                }
            }
        }
    }

    private fun checkAfterLogin(token: Int) {
        evalJs(token, JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              var hasLogin = false;
              var hasReboot = false;
              var hasMenu = false;
              var errText = '';
              for (var i = 0; i < docs.length; i++) {
                var d = docs[i];
                if (hgFindPasswordInput(d)) hasLogin = true;
                if (hgFindRebootButton(d)) hasReboot = true;
                if (hgFindMenuTarget(d)) hasMenu = true;
                if (!errText) {
                  var body = (d.body && (d.body.innerText || d.body.textContent) || '').toLowerCase();
                  if (/incorrect|invalid password|wrong password|login failed|user name or password|username or password|password error|locked|too many|already logged|another user|خطأ/.test(body)) {
                    errText = body.slice(0, 160).replace(/\s+/g, ' ');
                  }
                }
              }
              return JSON.stringify({
                login: hasLogin,
                reboot: hasReboot,
                menu: hasMenu,
                err: errText
              });
            })();
        """.trimIndent()) { raw ->
            val obj = parseJsonResult(raw)
            if (obj == null) {
                schedulePoll(500L)
                return@evalJs
            }
            val hasLogin = obj.optBoolean("login")
            val hasReboot = obj.optBoolean("reboot")
            val hasMenu = obj.optBoolean("menu")
            val err = obj.optString("err")

            if (hasReboot) {
                log("تم تسجيل الدخول وظهور زر Reboot مباشرة!")
                phase = Phase.PRESSING_REBOOT
                schedulePoll(100L)
                return@evalJs
            }
            if (!hasLogin || hasMenu) {
                log("تم تسجيل الدخول بنجاح — الانتقال للبحث عن زر Reboot.")
                phase = Phase.NAVIGATING_TO_REBOOT
                navTicks = 0
                setStatus("تم الدخول للراوتر!", textPrimary, "جارٍ الوصول إلى زر Reboot...")
                schedulePoll(250L)
                return@evalJs
            }

            val sinceSubmit = System.currentTimeMillis() - loginSubmittedAtMs
            if (err.isNotBlank() && sinceSubmit > 900L) {
                fail("فشل تسجيل الدخول للراوتر. تأكد من اسم المستخدم وكلمة المرور.")
                return@evalJs
            }
            if (sinceSubmit > 3800L) {
                if (loginRetries < 1) {
                    loginRetries++
                    log("لا يزال في صفحة الدخول — إعادة المحاولة مرة ثانية...")
                    phase = Phase.SUBMITTING_LOGIN
                    schedulePoll(200L)
                } else {
                    fail("لم يقبل الراوتر بيانات الدخول. تأكد من اسم المستخدم وكلمة المرور (الافتراضي: vodafone).")
                }
                return@evalJs
            }
            schedulePoll(500L)
        }
    }

    private fun navigateOrPressReboot(token: Int) {
        navTicks++
        val clickedJson = org.json.JSONArray(clickedMenuKeys.toList()).toString()
        evalJs(token, JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              // Step 1: Always check if the real Reboot action button is already present in ANY frame
              for (var i = 0; i < docs.length; i++) {
                var btn = hgFindRebootButton(docs[i]);
                if (btn) {
                  return JSON.stringify({ action: 'FOUND_REBOOT', label: hgElText(btn) });
                }
              }

              // Step 2: Check for any unvisited navigation menu link/tab toward Maintenance -> Device -> Reboot
              var visited = {};
              var arr = $clickedJson;
              for (var k = 0; k < arr.length; k++) visited[arr[k]] = true;
              window.__hgClicked = visited;

              var best = null;
              var bestScore = -1;
              var bestKey = '';
              var bestText = '';
              for (var j = 0; j < docs.length; j++) {
                var cand = hgFindMenuTarget(docs[j]);
                if (cand && cand.score > bestScore) {
                  best = cand.el;
                  bestScore = cand.score;
                  bestKey = cand.key;
                  bestText = cand.text;
                }
              }
              if (best) {
                try {
                  best.click();
                  return JSON.stringify({ action: 'CLICKED_MENU', label: bestText, key: bestKey, score: bestScore });
                } catch (e) {
                  return JSON.stringify({ action: 'CLICK_ERROR', label: bestText, key: bestKey });
                }
              }
              return JSON.stringify({ action: 'WAITING', frames: docs.length });
            })();
        """.trimIndent()) { raw ->
            val obj = parseJsonResult(raw)
            if (obj == null) {
                schedulePoll(500L)
                return@evalJs
            }
            val action = obj.optString("action")
            val label = obj.optString("label")
            val key = obj.optString("key")
            when (action) {
                "FOUND_REBOOT" -> {
                    log("تم العثور على زر Reboot: '$label'")
                    phase = Phase.PRESSING_REBOOT
                    setStatus("تم العثور على زر Reboot!", textPrimary, "جارٍ الضغط على الزر لإعادة التشغيل...")
                    schedulePoll(100L)
                }
                "CLICKED_MENU" -> {
                    if (key.isNotBlank()) clickedMenuKeys.add(key)
                    lastActionAtMs = System.currentTimeMillis()
                    log("تنقل في القائمة: '$label'")
                    setStatus("جارٍ الوصول لصفحة Reboot...", textPrimary, "الخطوة: $label")
                    schedulePoll(750L)
                }
                "CLICK_ERROR" -> {
                    if (key.isNotBlank()) clickedMenuKeys.add(key)
                    schedulePoll(400L)
                }
                else -> {
                    if (navTicks >= 6 && System.currentTimeMillis() - lastActionAtMs > 1800L && fallbackUrlIndex < fallbackUrls.size) {
                        val nextPath = fallbackUrls[fallbackUrlIndex++]
                        val nextUrl = "http://$currentHost$nextPath"
                        log("محاولة مسار الصيانة: $nextPath")
                        web.loadUrl(nextUrl)
                        lastActionAtMs = System.currentTimeMillis()
                        schedulePoll(900L)
                    } else {
                        schedulePoll(550L)
                    }
                }
            }
        }
    }

    private fun pressRebootButton(token: Int) {
        // Switch phase BEFORE clicking so any synchronous JS confirm() dialog is automatically accepted.
        phase = Phase.WAITING_REBOOT_CONFIRM
        lastActionAtMs = System.currentTimeMillis()

        evalJs(token, JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              for (var i = 0; i < docs.length; i++) {
                var btn = hgFindRebootButton(docs[i]);
                if (!btn) continue;
                var info = hgElText(btn);
                // Double safety guard: NEVER trigger restore/default/factory reset
                if (hgIsForbidden(info) || hgIsForbidden(btn.id || '') || hgIsForbidden(btn.name || '') || hgIsForbidden(btn.getAttribute('onclick') || '')) {
                  continue;
                }
                try {
                  btn.click();
                  return JSON.stringify({ ok: true, label: info });
                } catch (e) {
                  return JSON.stringify({ ok: false, err: '' + e });
                }
              }
              return JSON.stringify({ ok: false, err: 'NOT_FOUND' });
            })();
        """.trimIndent()) { raw ->
            if (phase == Phase.DONE) return@evalJs // Already confirmed via onJsConfirm!
            val obj = parseJsonResult(raw)
            if (obj?.optBoolean("ok") == true) {
                log("تم الضغط على زر Reboot: '${obj.optString("label")}'")
                setStatus("تم الضغط على Reboot!", successGreen, "جارٍ تأكيد إعادة التشغيل للراوتر...")
                schedulePoll(500L)
            } else {
                log("تعذر الضغط على زر Reboot: ${obj?.optString("err")}")
                phase = Phase.NAVIGATING_TO_REBOOT
                schedulePoll(500L)
            }
        }
    }

    private fun checkHtmlConfirmModal(token: Int) {
        if (rebootConfirmAccepted) {
            markRebootSuccess("تم إرسال وتأكيد أمر Reboot للراوتر!")
            return
        }
        val sinceClick = System.currentTimeMillis() - lastActionAtMs
        evalJs(token, JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              for (var i = 0; i < docs.length; i++) {
                var d = docs[i];
                var body = (d.body && (d.body.innerText || d.body.textContent) || '').toLowerCase();
                // Notice if router already switched to rebooting progress page
                if (/rebooting|restarting|please wait|device is restarting|system is restarting/.test(body)) {
                  return JSON.stringify({ state: 'REBOOTING' });
                }
                // Handle custom HTML confirmation modal ONLY if it mentions reboot/restart and NOT factory/default
                if (/reboot|restart/.test(body) && !/restore default|factory reset|restore factory/.test(body)) {
                  var btns = [].slice.call(d.querySelectorAll('button,input[type=button],input[type=submit],a'));
                  for (var j = 0; j < btns.length; j++) {
                    var b = btns[j];
                    var t = hgElText(b).trim();
                    if (/^(ok|yes|confirm|apply|تأكيد|موافق|نعم)$/.test(t)) {
                      try {
                        if (hgIsVisible(b)) {
                          b.click();
                          return JSON.stringify({ state: 'CLICKED_CONFIRM', label: t });
                        }
                      } catch (e) {}
                    }
                  }
                }
              }
              return JSON.stringify({ state: 'WAIT' });
            })();
        """.trimIndent()) { raw ->
            if (phase == Phase.DONE) return@evalJs
            val obj = parseJsonResult(raw)
            val state = obj?.optString("state").orEmpty()
            when (state) {
                "REBOOTING" -> markRebootSuccess("الراوتر بدأ إعادة التشغيل الآن! انتظر حوالي دقيقة ونصف.")
                "CLICKED_CONFIRM" -> {
                    rebootConfirmAccepted = true
                    log("تم الضغط على زر التأكيد: '${obj?.optString("label")}'")
                    markRebootSuccess("تم إرسال وتأكيد أمر Reboot للراوتر!")
                }
                else -> {
                    if (sinceClick >= 3200L) {
                        markRebootSuccess("تم إرسال أمر Reboot بنجاح! انتظر حوالي دقيقتين حتى يعود الواي فاي.")
                    } else {
                        schedulePoll(550L)
                    }
                }
            }
        }
    }

    private fun markRebootSuccess(message: String) {
        if (phase == Phase.DONE) return
        phase = Phase.DONE
        handler.removeCallbacksAndMessages(null)
        pollScheduled = false
        unbindWifiNetwork()

        progressBar.visibility = View.GONE
        cancelButton.visibility = View.GONE
        rebootButton.background = ovalButton(successGreen, Color.rgb(9, 98, 52))
        rebootButton.text = "✓ تم\nالريستارت"
        rebootButton.alpha = 1f
        rebootButton.isEnabled = false
        setStatus(message, successGreen, "سيعود الواي فاي للعمل تلقائياً خلال ثوانٍ.")
        log("SUCCESS: $message")

        countdownTimer?.cancel()
        countdownTimer = object : CountDownTimer(90_000L, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = (millisUntilFinished / 1000L).toInt()
                subStatusText.text = "الوقت المتوقع لعودة الراوتر: $sec ثانية"
            }

            override fun onFinish() {
                phase = Phase.IDLE
                resetButtonUi()
                setStatus("جاهز من جديد", textPrimary, "يمكنك الضغط على الزر لإعادة تشغيل الراوتر.")
            }
        }.start()

        // Allow manual re-press after a short safety cooldown of 10s
        handler.postDelayed({
            if (phase == Phase.DONE) {
                rebootButton.isEnabled = true
            }
        }, 10_000L)
    }

    private fun refreshConnectedDevices() {
        if (blockRunning || (phase != Phase.IDLE && phase != Phase.DONE)) return
        stopDeviceScan()
        if (!isWifiConnected()) {
            devicesCountText.text = "عدد الأجهزة: --"
            devicesListText.text = "اتصل بشبكة الراوتر أولاً."
            return
        }
        saveSettings()
        currentHost = sanitizeHost(routerIpInput.text.toString()).ifBlank { "192.168.1.1" }
        currentUser = userInput.text.toString().trim()
        currentPass = passInput.text.toString()
        scanRunning = true
        scanTick = 0
        scanLogins = 0
        scanLoginAt = 0L
        val token = ++scanToken
        devicesRefreshButton.text = "جارٍ قراءة الراوتر..."
        devicesListText.text = "جارٍ تسجيل الدخول وقراءة الأجهزة..."
        scanLastResult = ""
        bindWifiNetwork()
        if (sessionOpen() && scanSources.isNotEmpty()) {
            web.evaluateJavascript(scanScript(true)) { raw ->
                if (!scanRunning || token != scanToken) return@evaluateJavascript
                val arr = parseJsonResult(raw)?.optJSONArray("devices")
                if (arr != null && arr.length() > 0) showDevices(arr) else openRouter(token)
            }
        } else openRouter(token)
    }

    // Always start a clean router session: a stale one is what stopped later refreshes.
    private fun openRouter(token: Int) {
        CookieManager.getInstance().removeAllCookies {
            if (!scanRunning || token != scanToken) return@removeAllCookies
            web.loadUrl("http://$currentHost/")
            handler.postDelayed({ scanStep(token) }, 300L)
        }
    }

    private fun scanScript(fast: Boolean): String {
        val host = JSONObject.quote(currentHost)
        val known = org.json.JSONArray(scanSources).toString()
        return JS_HELPERS + "var hgHost = $host;\nvar hgKnown = $known;\nvar hgFast = $fast;\n" + DEVICE_SCAN_JS
    }

    private fun showDevices(arr: org.json.JSONArray) {
        lastDevices = arr
        devicesCountText.text = "عدد الأجهزة: ${arr.length()}"
        finishScan("اضغط على أي جهاز لتسميته.")
        renderDevices()
    }

    private fun renderDevices() {
        devicesBox.removeAllViews()
        val names = getSharedPreferences("device_names", Context.MODE_PRIVATE)
        val mine = myAddresses()
        for (i in 0 until lastDevices.length()) {
            val d = lastDevices.getJSONObject(i)
            val mac = d.optString("mac")
            val ip = d.optString("ip")
            val routerName = d.optString("name")
            val saved = names.getString(mac, "").orEmpty()
            val isMe = mine.contains(ip)
            val (icon, kind) = deviceKind(saved.ifBlank { routerName }, mac, isMe)
            val title = saved.ifBlank { routerName.ifBlank { kind } }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = roundRect(
                    if (isMe) Color.rgb(238, 249, 242) else Color.rgb(248, 249, 251),
                    dp(14).toFloat(), if (isMe) successGreen else dividerColor, dp(1)
                )
                setOnClickListener { renameDevice(mac, saved.ifBlank { routerName }) }
            }
            row.addView(TextView(this).apply {
                text = icon
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
                background = roundRect(Color.WHITE, dp(24).toFloat(), dividerColor, dp(1))
            }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })

            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(this).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(textPrimary)
                typeface = Typeface.DEFAULT_BOLD
            })
            val note = if (isMe) "هذا الموبايل" else if (title != kind) kind else ""
            if (note.isNotEmpty()) info.addView(TextView(this).apply {
                text = note
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(if (isMe) successGreen else textSecondary)
            })
            info.addView(TextView(this).apply {
                text = "$ip   •   $mac"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(textSecondary)
                textDirection = View.TEXT_DIRECTION_LTR
            })
            row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = "✎"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(textSecondary)
            })
            if (!isMe) row.addView(TextView(this).apply {
                text = "حذف"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                background = roundRect(vodafoneRed, dp(10).toFloat())
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { confirmBlock(mac, title, ip) }
            }, wrapParams().apply { marginStart = dp(10) })
            devicesBox.addView(row, matchWrap(bottom = 8))
        }
        renderBlocked()
    }

    private fun blockedPrefs() = getSharedPreferences("blocked_devices", Context.MODE_PRIVATE)

    private fun renderBlocked() {
        val blocked = blockedPrefs().all
        if (blocked.isEmpty()) return
        devicesBox.addView(fieldLabel("الأجهزة المحظورة"), matchWrap(top = 8, bottom = 6))
        for ((mac, value) in blocked) {
            val title = value.toString()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = roundRect(Color.rgb(253, 240, 240), dp(14).toFloat(), dividerColor, dp(1))
            }
            row.addView(TextView(this).apply {
                text = "🚫 $title\n$mac"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(textPrimary)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = "إرجاع"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                background = roundRect(successGreen, dp(10).toFloat())
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener {
                    if (!scanRunning && !blockRunning && (phase == Phase.IDLE || phase == Phase.DONE)) {
                        startBlock(mac, title, true)
                    }
                }
            }, wrapParams().apply { marginStart = dp(10) })
            devicesBox.addView(row, matchWrap(bottom = 8))
        }
    }

    private fun renameDevice(mac: String, current: String) {
        val input = EditText(this).apply {
            setText(current)
            hint = "مثلاً: تليفون أحمد"
            isSingleLine = true
        }
        val names = getSharedPreferences("device_names", Context.MODE_PRIVATE)
        android.app.AlertDialog.Builder(this)
            .setTitle("اسم الجهاز")
            .setView(input)
            .setPositiveButton("حفظ") { _, _ ->
                names.edit().putString(mac, input.text.toString().trim()).apply()
                renderDevices()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun confirmBlock(mac: String, title: String, ip: String) {
        if (scanRunning || blockRunning || (phase != Phase.IDLE && phase != Phase.DONE)) return
        val mine = myAddresses()
        val knowMe = (0 until lastDevices.length()).any { mine.contains(lastDevices.getJSONObject(it).optString("ip")) }
        if (!knowMe) {
            devicesListText.text = "لم أستطع تحديد موبايلك في القائمة، لذلك لن أحظر أي جهاز. حدّث الأجهزة ثم حاول مرة أخرى."
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("حذف الجهاز من الواي فاي؟")
            .setMessage("$title\n$ip\n$mac\n\nسيُضاف إلى قائمة الحظر في الراوتر. يمكنك إرجاعه من قائمة «الأجهزة المحظورة».")
            .setPositiveButton("حذف") { _, _ -> startBlock(mac, title, false) }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun startBlock(mac: String, title: String, unblock: Boolean) {
        if (!isWifiConnected()) {
            devicesListText.text = "اتصل بشبكة الراوتر أولاً."
            return
        }
        currentHost = sanitizeHost(routerIpInput.text.toString()).ifBlank { "192.168.1.1" }
        currentUser = userInput.text.toString().trim()
        currentPass = passInput.text.toString()
        blockMac = mac
        blockTitle = title
        unblocking = unblock
        absentReads = 0
        triedDirect = false
        lastBlockState = ""
        blockTick = 0
        blockSubmitted = false
        blockLoginAt = 0L
        blockRunning = true
        lastJsAlert = ""
        val token = ++blockToken
        devicesListText.text = if (unblock) "جارٍ إرجاع $mac ..." else "جارٍ حظر $mac ..."
        devicesRefreshButton.isEnabled = false
        bindWifiNetwork()
        web.loadUrl("http://$currentHost/")
        handler.postDelayed({ blockStep(token) }, 300L)
    }

    private fun blockStep(token: Int) {
        if (!blockRunning || token != blockToken) return
        blockTick++
        if (blockTick > 150) {
            finishBlock(
                if (blockSubmitted) "أرسلت الطلب للراوتر لكن لم أتأكد أنه حُفظ. راجع صفحة WLAN Filtering. $lastJsAlert"
                else "لم أستطع الوصول لصفحة WLAN Filtering، ولم يتغير شيء في قائمة الحظر."
            )
            return
        }
        val script = JS_HELPERS + "var hgMac = ${JSONObject.quote(blockMac)};\nvar hgSent = $blockSubmitted;\nvar hgUnblock = $unblocking;\nvar hgTried = $triedDirect;\n" + BLOCK_JS
        web.evaluateJavascript(script) { raw ->
            if (!blockRunning || token != blockToken) return@evaluateJavascript
            val state = raw?.trim('"').orEmpty()
            if (state != lastBlockState) log("الحظر: $state")
            lastBlockState = state
            if (state.startsWith("GOTO")) triedDirect = true
            var wait = 300L
            when (state) {
                "LOGIN" -> if (System.currentTimeMillis() - blockLoginAt > 4000L) {
                    blockLoginAt = System.currentTimeMillis()
                    web.evaluateJavascript(loginScript(), null)
                }
                "WHITELIST" -> {
                    finishBlock("الراوتر مضبوط على Whitelist، ولن أغيّره حتى لا تنقطع أجهزتك. لم يتغير شيء.")
                    return@evaluateJavascript
                }
                "UNBLOCKED" -> {
                    blockedPrefs().edit().remove(blockMac).apply()
                    renderDevices()
                    finishBlock("تم إرجاع الجهاز ✅ ($blockMac)")
                    return@evaluateJavascript
                }
                "NOT_LISTED" -> if (++absentReads >= 3) {
                    blockedPrefs().edit().remove(blockMac).apply()
                    renderDevices()
                    finishBlock("الجهاز غير موجود في قائمة الحظر بالراوتر.")
                    return@evaluateJavascript
                }
                "REMOVED" -> {
                    blockSubmitted = true
                    wait = 1200L
                }
                "BLOCKED" -> {
                    blockedPrefs().edit().putString(blockMac, blockTitle).apply()
                    lastDevices = org.json.JSONArray((0 until lastDevices.length())
                        .map { lastDevices.getJSONObject(it) }
                        .filter { it.optString("mac") != blockMac })
                    devicesCountText.text = "عدد الأجهزة: ${lastDevices.length()}"
                    renderDevices()
                    finishBlock("تم حظر الجهاز ✅ ($blockMac)")
                    return@evaluateJavascript
                }
                "SUBMITTED" -> {
                    blockSubmitted = true
                    wait = 800L
                }
            }
            handler.postDelayed({ blockStep(token) }, wait)
        }
    }

    private fun finishBlock(message: String) {
        devicesListText.text = message
        log(message)
        stopBlock()
        if (phase == Phase.IDLE) unbindWifiNetwork()
    }

    private fun stopBlock() {
        blockRunning = false
        blockToken++
        devicesRefreshButton.isEnabled = true
    }

    private fun myAddresses(): Set<String> = try {
        java.net.NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }
            .toSet()
    } catch (e: Exception) {
        emptySet()
    }

    private fun deviceKind(name: String, mac: String, isMe: Boolean): Pair<String, String> {
        val n = name.lowercase(Locale.ROOT)
        fun has(vararg keys: String) = keys.any { n.contains(it) }
        // Phones usually use a private (locally administered) Wi-Fi MAC: second hex digit 2, 6, A or E.
        val privateMac = mac.length > 1 && mac[1].uppercaseChar() in "26AE"
        return when {
            has("iphone", "ايفون", "آيفون") -> "📱" to "آيفون"
            has("ipad", "tablet", "galaxy tab", "تابلت") -> "📱" to "تابلت"
            has("tv", "bravia", "chromecast", "تلفزيون", "شاشة") -> "📺" to "تلفزيون"
            has("desktop", "laptop", "-pc", "macbook", "windows", "كمبيوتر", "لابتوب") -> "💻" to "كمبيوتر"
            has("android", "galaxy", "samsung", "redmi", "xiaomi", "poco", "oppo", "realme", "vivo", "huawei", "honor", "infinix", "tecno", "nokia", "phone", "تليفون", "موبايل") -> "📱" to "تليفون"
            isMe -> "📱" to "تليفون"
            privateMac -> "📱" to "غالباً تليفون"
            else -> "🔌" to "جهاز"
        }
    }

    private fun scanStep(token: Int) {
        if (!scanRunning || token != scanToken) return
        scanTick++
        if (scanTick > 45) {
            finishScan("لم أستطع قراءة قائمة الأجهزة. افتح «عرض سجل الخطوات» وانسخ ما فيه وأرسله للمطوّر.")
            return
        }
        val check = JS_HELPERS + """
            (function(){
              var docs = hgDocs();
              for (var i = 0; i < docs.length; i++) {
                if (hgFindPasswordInput(docs[i])) return 'LOGIN';
              }
              return 'IN';
            })();
        """.trimIndent()
        web.evaluateJavascript(check) { state ->
            if (!scanRunning || token != scanToken) return@evaluateJavascript
            if (state?.trim('"') == "LOGIN") {
                val now = System.currentTimeMillis()
                if (now - scanLoginAt > 4000L) {
                    if (scanLogins >= 2) {
                        finishScan("لم يقبل الراوتر بيانات الدخول. تأكد من اسم المستخدم وكلمة المرور.")
                        return@evaluateJavascript
                    }
                    scanLogins++
                    scanLoginAt = now
                    web.evaluateJavascript(loginScript()) { r -> log("دخول (قائمة الأجهزة): ${r?.trim('"')}") }
                }
                handler.postDelayed({ scanStep(token) }, 250L)
            } else if (scanSources.isNotEmpty() && scanTick <= 8) {
                web.evaluateJavascript(scanScript(true)) { raw ->
                    if (!scanRunning || token != scanToken) return@evaluateJavascript
                    val arr = parseJsonResult(raw)?.optJSONArray("devices")
                    if (arr != null && arr.length() > 0) showDevices(arr)
                    else handler.postDelayed({ scanStep(token) }, 300L)
                }
            } else {
                readDevices(token)
            }
        }
    }

    private fun readDevices(token: Int) {
        web.evaluateJavascript(scanScript(false)) { raw ->
            if (!scanRunning || token != scanToken) return@evaluateJavascript
            val obj = parseJsonResult(raw)
            val arr = obj?.optJSONArray("devices")
            if (obj != null && arr != null && arr.length() > 0) {
                // Accept once two reads in a row agree, so half-loaded pages are not shown.
                val result = arr.toString()
                if (result == scanLastResult && (obj.optInt("pending") == 0 || scanTick > 15)) {
                    val src = obj.optJSONArray("sources")
                    scanSources = if (src == null) emptyList() else (0 until src.length()).map { src.getString(it) }
                    log("مصدر القائمة: ${scanSources.joinToString()}")
                    getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
                        .putStringSet("device_pages", scanSources.toSet()).apply()
                    showDevices(arr)
                    if ((0 until arr.length()).all { arr.getJSONObject(it).optString("name").isBlank() }) {
                        val info = obj.optJSONArray("info")
                        if (info != null) for (i in 0 until info.length()) log(info.getString(i))
                    }
                } else {
                    scanLastResult = result
                    handler.postDelayed({ scanStep(token) }, 250L)
                }
            } else {
                if ((scanTick == 15 || scanTick == 40) && obj != null) {
                    log("صفحات فُحصت: ${obj.optString("tried")}")
                    val info = obj.optJSONArray("info")
                    if (info == null || info.length() == 0) log("لا يوجد أي MAC في الصفحات.")
                    else for (i in 0 until info.length()) log(info.getString(i))
                }
                handler.postDelayed({ scanStep(token) }, 600L)
            }
        }
    }

    private fun finishScan(message: String) {
        devicesListText.text = message
        stopDeviceScan()
        log("انتهت قراءة الأجهزة.")
    }

    private fun stopDeviceScan() {
        scanRunning = false
        scanToken++
        devicesRefreshButton.isEnabled = true
        devicesRefreshButton.text = "تحديث الأجهزة"
    }

    private fun fail(message: String) {
        runToken++
        handler.removeCallbacksAndMessages(null)
        pollScheduled = false
        countdownTimer?.cancel()
        unbindWifiNetwork()
        phase = Phase.IDLE
        resetButtonUi()
        val extra = if (lastJsAlert.isNotBlank()) "\n($lastJsAlert)" else ""
        setStatus(message + extra, vodafoneRed, "لم يتم الضغط على Restore Default Settings مطلقاً.")
        log("FAILED: $message")
    }

    private fun resetButtonUi() {
        progressBar.visibility = View.GONE
        cancelButton.visibility = View.GONE
        rebootButton.isEnabled = true
        rebootButton.alpha = 1f
        rebootButton.text = "RESTART\nROUTER"
        rebootButton.background = ovalButton(vodafoneRed, vodafoneDarkRed)
    }

    private fun setStatus(main: String, color: Int, sub: String) {
        statusText.text = main
        statusText.setTextColor(color)
        subStatusText.text = sub
    }

    private fun log(line: String) {
        val stamp = timeFormat.format(Date())
        logLines.add("[$stamp] $line")
        if (logLines.size > 40) logLines.removeAt(0)
        logText.text = logLines.joinToString("\n")
    }

    private fun evalJs(token: Int, script: String, callback: (String?) -> Unit) {
        web.evaluateJavascript(script) { value ->
            if (runToken != token || phase == Phase.IDLE) return@evaluateJavascript
            callback(value)
        }
    }

    private fun parseJsonResult(raw: String?): JSONObject? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val unwrapped = if (raw.startsWith("\"") && raw.endsWith("\"")) {
                JSONObject("{\"v\":$raw}").getString("v")
            } else {
                raw
            }
            JSONObject(unwrapped)
        } catch (_: Exception) {
            null
        }
    }

    private fun looksLikeLoginError(msg: String): Boolean {
        val s = msg.lowercase(Locale.US)
        return listOf("incorrect", "invalid", "wrong", "fail", "locked", "too many", "error", "خطأ")
            .any { s.contains(it) }
    }

    private fun isFactoryResetText(msg: String): Boolean {
        val s = msg.lowercase(Locale.US)
        return listOf(
            "restore default",
            "factory default",
            "factory reset",
            "restore factory",
            "default settings",
            "erase",
            "wipe",
            "ضبط المصنع",
            "الافتراضي"
        ).any { s.contains(it) }
    }

    // Styling helpers using density-independent pixels (dp)
    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundRect(fill: Int, radius: Float, strokeColor: Int = 0, strokeWidth: Int = 0) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokeWidth > 0) setStroke(strokeWidth, strokeColor)
        }

    private fun ovalButton(topColor: Int, bottomColor: Int) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(topColor, bottomColor)).apply {
            shape = GradientDrawable.OVAL
        }

    private fun fieldLabel(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(textSecondary)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun styledEdit(hintText: String, defaultValue: String, type: Int) = EditText(this).apply {
        hint = hintText
        setText(defaultValue)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(textPrimary)
        setHintTextColor(Color.rgb(160, 164, 170))
        inputType = type
        isSingleLine = true
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        textDirection = View.TEXT_DIRECTION_LTR
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = roundRect(Color.rgb(245, 246, 248), dp(10).toFloat(), dividerColor, dp(1))
    }

    private fun matchWrap(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun matchHeight(heightDp: Int, bottom: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp)).apply {
            bottomMargin = dp(bottom)
        }

    private fun wrapParams(bottom: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(bottom)
        }

    override fun onDestroy() {
        runToken++
        countdownTimer?.cancel()
        handler.removeCallbacksAndMessages(null)
        scanRunning = false
        unbindWifiNetwork()
        if (::web.isInitialized) {
            web.stopLoading()
            web.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val AUTO_REFRESH_MS = 8_000L

        private val BLOCK_JS = """
            (function(){
              var docs = hgDocs();
              var norm = function(x) { return (x || '').replace(/\s+/g, ' ').trim().toLowerCase(); };
              var shown = function(e) { return e.getClientRects().length > 0; };
              var label = function(e) { return norm(e.tagName === 'INPUT' ? e.value : e.textContent); };
              var find = function(d, text) {
                var els = [].slice.call(d.querySelectorAll('button,input[type=button],input[type=submit],a,span,td,li,div'));
                var hits = els.filter(function(e) { return shown(e) && e.children.length <= 1 && label(e) === text; });
                var strong = hits.filter(function(e) { return e.tagName === 'A' || e.tagName === 'BUTTON' || e.tagName === 'INPUT'; });
                return strong[0] || hits[hits.length - 1] || null;
              };
              var press = function(e) { (e.querySelector('a,button,input') || e).click(); };
              var recent = function(key) {
                var h = window.__hgBlock || (window.__hgBlock = {});
                if (h[key] && Date.now() - h[key] < 2500) return true;
                h[key] = Date.now();
                return false;
              };
              for (var i = 0; i < docs.length; i++) if (hgFindPasswordInput(docs[i])) return 'LOGIN';
              var st = window.__hgBlock || (window.__hgBlock = {});
              for (var p = 0; p < docs.length; p++) {
                var d = docs[p];
                var text = norm(d.body ? d.body.innerText : '');
                if (text.indexOf('filtering mode') < 0) continue;
                var radios = d.querySelectorAll('input[type=radio]');
                var box = d.querySelector('input[type=checkbox]');
                if (radios.length < 2 || !box) return 'WAIT_CONTROLS radios=' + radios.length + ' checkbox=' + (box ? 1 : 0);
                if (radios[1].checked) return 'WHITELIST';
                if (!box.checked) { if (st.enable) return 'WAIT'; st.enable = 1; box.click(); return 'ENABLE'; }
                if (!radios[0].checked) { radios[0].click(); return 'BLACKLIST'; }
                var listed = text.replace(/-/g, ':').indexOf(hgMac.toLowerCase()) >= 0;
                if (hgUnblock) {
                  if (!listed) return hgSent ? 'UNBLOCKED' : 'NOT_LISTED';
                  if (hgSent) {
                    var again = find(d, 'submit');
                    if (again && !st.again) { st.again = 1; press(again); return 'SUBMIT_REMOVE'; }
                    return 'WAIT';
                  }
                  var rows = [].slice.call(d.querySelectorAll('tr')).filter(function(e) {
                    return norm(e.innerText).replace(/-/g, ':').indexOf(hgMac.toLowerCase()) >= 0 && e.querySelector('input[type=checkbox],input[type=radio]');
                  });
                  var row = rows[rows.length - 1];
                  if (!row) return 'WAIT_ROW';
                  var mark = row.querySelector('input[type=checkbox],input[type=radio]');
                  if (!mark.checked) mark.click();
                  var newBtn = find(d, 'new');
                  var removes = [].slice.call(d.querySelectorAll('button,input[type=button],input[type=submit],a,span,td,li,div')).filter(function(e) {
                    return shown(e) && e.children.length <= 1 && label(e) === 'remove';
                  });
                  var btn = removes.filter(function(e) { return /^(A|BUTTON|INPUT)/.test(e.tagName) || e.onclick || (newBtn && e.tagName === newBtn.tagName && e.className === newBtn.className); })[0] || removes[0];
                  if (!btn) return 'WAIT_REMOVE';
                  press(btn);
                  return 'REMOVED';
                }
                if (listed) return 'BLOCKED';
                if (hgSent) return 'WAIT';
                var inputs = [].slice.call(d.querySelectorAll('input')).filter(function(e) {
                  return shown(e) && (e.type === 'text' || !e.getAttribute('type'));
                });
                if (inputs.length !== 1) {
                  var add = find(d, 'new');
                  if (add) { if (recent('new')) return 'WAIT_FORM'; press(add); return 'NEW'; }
                  return 'WAIT_NEW inputs=' + inputs.length;
                }
                var meta = function(e) {
                  return norm([e.value, e.textContent, e.id, e.name, e.className, e.title, e.getAttribute('onclick'), e.getAttribute('src')].join(' '));
                };
                var submit = null, box1 = null;
                for (var up = inputs[0].parentElement, n = 0; up && !submit && n < 8; up = up.parentElement, n++) {
                  var ctl = [].slice.call(up.querySelectorAll('input[type=submit],input[type=button],input[type=image],button,a,[onclick]')).filter(function(e) {
                    return e !== inputs[0] && !/cancel|remove|delete|help|reset|back|\bnew\b/.test(meta(e)) && !e.contains(inputs[0]);
                  });
                  var named = ctl.filter(function(e) { return /submit|apply|save|btnok/.test(meta(e)); });
                  var real = ctl.filter(function(e) { return /^(INPUT|BUTTON)/.test(e.tagName); });
                  submit = named.filter(shown)[0] || real.filter(shown)[0] || named[0] || null;
                  if (up.tagName === 'TABLE' && !box1) box1 = up;
                }
                if (!submit) {
                  return 'WAIT_SUBMIT ' + (box1 || inputs[0].parentElement).outerHTML.replace(/\s+/g, ' ').slice(0, 700);
                }
                hgSetValue(inputs[0], hgMac);
                press(submit);
                return 'SUBMITTED';
              }
              for (var q = 0; q < docs.length; q++) {
                var tab = find(docs[q], 'wlan filtering');
                if (tab) { if (recent('tab')) return 'NAV'; press(tab); return 'NAV'; }
              }
              for (var r = 0; r < docs.length; r++) {
                var basic = find(docs[r], 'basic');
                if (!basic) continue;
                var all = [].slice.call(docs[r].querySelectorAll('a,span,td,li,div'));
                var after = all.filter(function(e) {
                  return shown(e) && e.children.length <= 1 && label(e) === 'wlan' && (basic.compareDocumentPosition(e) & 4);
                });
                if (after.length) { if (!recent('wlan')) press(after.filter(function(e) { return e.tagName === 'A'; })[0] || after[after.length - 1]); }
                else if (!recent('basic')) press(basic);
                return 'NAV';
              }
              return 'WAIT_NOMENU ' + docs.map(function(x) {
                return x.location.pathname + ' [' + norm(x.body ? x.body.innerText : '').slice(0, 80) + ']';
              }).join(' ; ');
            })();
        """.trimIndent()

        private val DEVICE_SCAN_JS = """
            (function(){
              var docs = hgFast ? [] : hgDocs(), found = {}, names = {}, sources = {}, tried = [], menu = [];
              var bad = /reboot|reset|restore|default|factory|logout|upgrade|backup|save|delete|remove|add|apply|\.cgi/i;
              var good = /lan|host|dhcp|device|user|station|wlan|status|connect|equip|client/i;
              var prefix = hgHost.split('.').slice(0, 3).join('.') + '.';
              function pickName(rec) {
                rec = rec.replace(/\b(class|id|name|align|valign|width|height|style|colspan|type|value|bgcolor)\s*=\s*\\?("[^"]*"|'[^']*'|[\w%#\-]+)/gi, ' ');
                var parts = [], m;
                var re = /<td\b/i.test(rec) ? /<td[^>]*>([\s\S]*?)<\/td>/gi : /"([^"<>]*)"|'([^'<>]*)'/g;
                while ((m = re.exec(rec))) parts.push(m[1] || m[2] || '');
                for (var i = 0; i < parts.length; i++) {
                  var v = parts[i].replace(/<[^>]*>/g, '').replace(/&nbsp;/g, ' ').trim();
                  if (v.length < 2 || v.length > 40 || !/[a-z\u0600-\u06ff]/i.test(v)) continue;
                  if (/([0-9a-f]{2}[:-]){5}|(\d{1,3}\.){3}|InternetGatewayDevice|[\/={}]/i.test(v)) continue;
                  if (/^(dhcp|static|ethernet|wi-?fi|wlan|lan\d*|ssid[\s-]?\d*|802\.11.*|active|inactive|online|offline|true|false|on|off|yes|no|up|down|enabled?|disabled?|unknown|none|null|connected|delete|edit|center|left|right)$/i.test(v)) continue;
                  return v;
                }
                return '';
              }
              function scan(text, src) {
                if (!text) return;
                text = text.replace(/\\x([0-9a-f]{2})/gi, function(m, h) { return String.fromCharCode(parseInt(h, 16)); });
                var rowRe = /<tr\b[\s\S]*?<\/tr>/gi;
                var records = (text.match(rowRe) || []).concat(text.replace(rowRe, ';').split(/\)\s*,|\}|\n\s*\n|;/));
                for (var i = 0; i < records.length; i++) {
                  var macs = records[i].match(/\b(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}\b/gi);
                  var ips = records[i].match(/\b(?:\d{1,3}\.){3}\d{1,3}\b/g);
                  if (!macs || macs.length !== 1) continue;
                  var key = macs[0].toUpperCase().replace(/-/g, ':');
                  var nm = pickName(records[i]);
                  if (nm && !names[key]) { names[key] = nm; sources[src] = 1; }
                  if (!ips) continue;
                  for (var j = 0; j < ips.length; j++) {
                    var ip = ips[j];
                    if (ip.indexOf(prefix) !== 0 || ip === hgHost || /\.(0|255)\b/.test(ip.slice(prefix.length - 1))) continue;
                    if (!found[key]) { found[key] = ip; sources[src] = 1; }
                    break;
                  }
                }
              }
              var origin = 'http://' + hgHost;
              var info = [];
              function probe(text, src) {
                scan(text, src);
                var n = (text.match(/(?:[0-9a-f]{2}(?::|-|\\x3a)){5}[0-9a-f]{2}/gi) || []);
                if (n.length) {
                  var at = text.indexOf(n[0]);
                  var sample = text.slice(Math.max(0, at - 90), at + 60).replace(/\s+/g, ' ')
                    .replace(/((?::|-|\\x3a)[0-9a-f]{2}){3}(?![0-9a-f])/gi, ':**:**:**');
                  info.push(src + ' macs=' + n.length + ' [' + sample + ']');
                }
              }
              if (hgFast) {
                for (var f = 0; f < hgKnown.length; f++) {
                  try {
                    var x = new XMLHttpRequest();
                    x.open('GET', hgKnown[f], false);
                    x.send();
                    if (x.status === 200) scan(x.responseText, hgKnown[f]);
                  } catch (e) {}
                }
              } else {
                var st = window.__hgScan || (window.__hgScan = { seen: {}, queue: [], text: {}, busy: 0, clicked: {} });
                var enqueue = function(link, base) {
                  try {
                    var u = new URL(link, base);
                    if (u.host !== new URL(origin).host) return;
                    var path = u.pathname;
                    if (st.seen[path] || bad.test(path) || /jquery|\.min\.js|language|\/res\//i.test(path)) return;
                    st.seen[path] = 1;
                    if (good.test(path)) st.queue.unshift(path); else st.queue.push(path);
                  } catch (e) {}
                };
                var collect = function(text, base) {
                  var links = text.match(/[\w\/.\-]+\.(?:asp|html|htm|js)\b/gi) || [];
                  for (var l = 0; l < links.length; l++) {
                    if (!good.test(links[l])) continue;
                    enqueue(links[l], base);
                    enqueue(links[l], origin + '/');
                  }
                };
                for (var k0 = 0; k0 < hgKnown.length; k0++) enqueue(hgKnown[k0], origin + '/');
                for (var d = 0; d < docs.length; d++) {
                  var html = docs[d].documentElement ? docs[d].documentElement.innerHTML : '';
                  probe(html, docs[d].location.pathname);
                  collect(html, docs[d].location.href);
                }
                Object.keys(st.text).forEach(function(path) {
                  probe(st.text[path], path);
                  collect(st.text[path], origin + path);
                });
                while (st.busy < 2 && st.queue.length && Object.keys(st.seen).length < 80) {
                  (function(path) {
                    var r = new XMLHttpRequest();
                    st.busy++;
                    r.open('GET', path, true);
                    r.timeout = 6000;
                    r.onloadend = function() {
                      st.busy--;
                      if (r.status === 200) st.text[path] = r.responseText;
                    };
                    r.send();
                  })(st.queue.shift());
                }
                tried = Object.keys(st.text);
                // Open only the Connected Equipments page (Status first if it is not listed yet).
                var click = function(name) {
                  if (st.clicked[name]) return true;
                  for (var q = 0; q < docs.length; q++) {
                    var els = docs[q].querySelectorAll('a,span,td,li,div');
                    for (var k = 0; k < els.length; k++) {
                      var t = (els[k].textContent || '').replace(/\s+/g, ' ').trim();
                      if (t.length <= 32 && menu.indexOf(t) < 0 && menu.length < 40 && els[k].tagName === 'A') menu.push(t);
                      if (t.toLowerCase() !== name) continue;
                      var target = els[k].querySelector('a') || els[k];
                      try { target.click(); st.clicked[name] = 1; return true; } catch (e) {}
                    }
                  }
                  return false;
                };
                if (!click('connected equipments')) click('status');
              }
              var devices = Object.keys(found).map(function(m) { return { mac: m, ip: found[m], name: names[m] || '' }; });
              return JSON.stringify({ devices: devices, sources: Object.keys(sources), tried: tried.join(' '), info: info.slice(0, 6), pending: hgFast ? 0 : window.__hgScan.queue.length + window.__hgScan.busy });
            })();
        """.trimIndent()

        // Recursive frame-aware JS helpers tailored for Huawei HG531 V1 (Vodafone Egypt).
        // NOTE: Keep free of bare '$' characters because Kotlin raw strings interpolate '$'.
        private val JS_HELPERS = """
            function hgDocs() {
              var out = [];
              var seen = [];
              function walk(w) {
                if (!w || seen.indexOf(w) !== -1) return;
                seen.push(w);
                try {
                  if (w.document) out.push(w.document);
                } catch (e) { return; }
                try {
                  var fs = w.frames;
                  for (var i = 0; i < fs.length; i++) walk(fs[i]);
                } catch (e) {}
                try {
                  var ifr = w.document.querySelectorAll('iframe,frame');
                  for (var j = 0; j < ifr.length; j++) {
                    if (ifr[j].contentWindow) walk(ifr[j].contentWindow);
                  }
                } catch (e) {}
              }
              walk(window);
              return out;
            }

            function hgIsVisible(el) {
              if (!el) return false;
              try {
                var st = (el.ownerDocument.defaultView || window).getComputedStyle(el);
                if (st && (st.display === 'none' || st.visibility === 'hidden')) return false;
                if (el.disabled) return false;
              } catch (e) {}
              return true;
            }

            function hgElText(el) {
              if (!el) return '';
              return ((el.innerText || el.textContent || '') + ' ' + (el.value || '') + ' ' + (el.title || '') + ' ' + (el.getAttribute('alt') || ''))
                .replace(/\s+/g, ' ').trim().toLowerCase();
            }

            function hgIsForbidden(s) {
              s = (s || '').toLowerCase();
              return /restore|factory|default|resetdefault|reset_default|btnrestore|btnfactory|erase|wipe|upgrade|firmware|backup|upload|download|logout|log out|sign out|cancel|ضبط المصنع|الافتراضي/.test(s);
            }

            function hgSetValue(el, val) {
              el.focus();
              el.value = val;
              try { el.dispatchEvent(new Event('input', { bubbles: true })); } catch (e) {}
              try { el.dispatchEvent(new Event('change', { bubbles: true })); } catch (e) {}
            }

            function hgFindPasswordInput(d) {
              // Only the real login page. Other pages (e.g. WLAN) have password fields
              // that must never be filled or submitted.
              if (!d.getElementById('btnLogin')) return null;
              var direct = d.getElementById('txt_Password') || d.getElementById('Password');
              if (direct && direct.type === 'password' && hgIsVisible(direct)) return direct;
              var pws = d.querySelectorAll('input[type=password]');
              for (var i = 0; i < pws.length; i++) {
                if (hgIsVisible(pws[i])) return pws[i];
              }
              return pws.length ? pws[0] : null;
            }

            function hgFindUsernameInput(d, pw) {
              var direct = d.getElementById('txt_Username') || d.getElementById('Username') || d.getElementById('txt_username');
              if (direct && hgIsVisible(direct)) return direct;
              var inputs = [].slice.call(d.querySelectorAll('input'));
              for (var i = 0; i < inputs.length; i++) {
                var x = inputs[i];
                if (x === pw || x.type === 'hidden' || x.type === 'password' || x.type === 'submit' || x.type === 'button' || x.type === 'checkbox') continue;
                var meta = ((x.name || '') + ' ' + (x.id || '') + ' ' + (x.placeholder || '')).toLowerCase();
                if (/user|login|account|name/.test(meta)) return x;
              }
              for (var j = 0; j < inputs.length; j++) {
                var y = inputs[j];
                if (y.type === 'text' || y.type === 'email' || !y.type) return y;
              }
              return null;
            }

            function hgIsExactRebootLabel(s) {
              s = (s || '').replace(/\s+/g, ' ').trim().toLowerCase();
              return s === 'reboot' || s === 'reboot router' || s === 'restart' || s === 'restart router' ||
                s === 'device reboot' || s === 'system reboot' || s === 'إعادة التشغيل';
            }

            function hgFindRebootButton(d) {
              var els = [].slice.call(d.querySelectorAll('button,input[type=button],input[type=submit],a'));
              // Pass 1: Strict exact label match on visible action control
              for (var i = 0; i < els.length; i++) {
                var el = els[i];
                var href = (el.getAttribute('href') || '').toLowerCase();
                var onclick = (el.getAttribute('onclick') || '').toLowerCase();
                var meta = ((el.id || '') + ' ' + (el.name || '') + ' ' + onclick + ' ' + href).toLowerCase();
                var t1 = (el.innerText || el.textContent || '');
                var t2 = (el.value || '');
                var t3 = (el.title || '');
                if (hgIsForbidden(t1 + ' ' + t2 + ' ' + t3) || hgIsForbidden(meta)) continue;
                if (hgIsExactRebootLabel(t1) || hgIsExactRebootLabel(t2) || hgIsExactRebootLabel(t3)) {
                  if (el.tagName === 'BUTTON' || el.tagName === 'INPUT') return el;
                  // Anchor tag: skip plain page-navigation links (.asp/.html/.htm) so menu navigation opens the page first!
                  if (/\.(asp|html|htm)(\?|$|#)/.test(href) && !onclick) continue;
                  if (href.indexOf('javascript:') === 0 || /reboot|restart/.test(onclick)) return el;
                }
              }
              // Pass 2: Explicit reboot id / name / onclick handler
              for (var j = 0; j < els.length; j++) {
                var e2 = els[j];
                var href2 = (e2.getAttribute('href') || '').toLowerCase();
                var clk2 = (e2.getAttribute('onclick') || '').toLowerCase();
                var idn = ((e2.id || '') + ' ' + (e2.name || '')).toLowerCase();
                var lbl = hgElText(e2);
                if (hgIsForbidden(lbl) || hgIsForbidden(idn) || hgIsForbidden(clk2) || hgIsForbidden(href2)) continue;
                if (e2.tagName === 'A' && /\.(asp|html|htm)(\?|$|#)/.test(href2) && !clk2) continue;
                if (/\b(btn_?reboot|reboot_?btn|restart_?button|btn_?restart|restart_?btn)\b/.test(idn)) return e2;
                if (/\b(do_?reboot|rebootdevice|rebootrouter|submitreboot|reboot\s*\()/.test(clk2 + ' ' + href2)) return e2;
              }
              return null;
            }

            function hgFindMenuTarget(d) {
              var clicked = window.__hgClicked || {};
              var els = [].slice.call(d.querySelectorAll('a,li,div,span,td'));
              var best = null;
              for (var i = 0; i < els.length; i++) {
                var el = els[i];
                if (el.children && el.children.length > 2) continue;
                var txt = ((el.innerText || el.textContent || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                if (!txt || txt.length > 32) continue;
                if (hgIsForbidden(txt)) continue;
                var idc = ((el.id || '') + ' ' + (el.className || '') + ' ' + (el.getAttribute('href') || '') + ' ' + (el.getAttribute('onclick') || '')).toLowerCase();
                if (hgIsForbidden(idc)) continue;

                var score = 0;
                if (txt === 'reboot' || txt === 'restart' || txt === 'device reboot' || txt === 'system reboot') score = 100;
                else if (txt === 'reset' || txt === 'reboot/reset' || txt === 'system reset') score = 85;
                else if (txt === 'device' || txt === 'device management' || txt === 'device info') score = 75;
                else if (txt === 'maintenance' || txt === 'maintain' || txt === 'management' || txt === 'system tools' || txt === 'administration') score = 60;
                else if (txt === 'system' || txt === 'tools' || txt === 'advanced') score = 40;
                else continue;

                var key = (d.location ? d.location.pathname : '') + '|' + txt + '|' + (el.id || '') + '|' + (el.tagName || '');
                if (clicked[key]) continue;
                if (!best || score > best.score) {
                  best = { el: el, score: score, key: key, text: txt };
                }
              }
              return best;
            }
        """.trimIndent() + "\n"
    }
}
