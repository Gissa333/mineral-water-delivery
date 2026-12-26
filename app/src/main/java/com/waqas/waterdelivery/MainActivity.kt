package com.waqas.waterdelivery

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.waqas.waterdelivery.data.ReportLogic
import com.waqas.waterdelivery.data.WaterDriver
import com.waqas.waterdelivery.data.WaterRemittance
import com.waqas.waterdelivery.data.WaterLogic
import com.waqas.waterdelivery.data.WaterOrder
import com.waqas.waterdelivery.net.FirebaseClient
import com.waqas.waterdelivery.net.FirebaseException
import com.waqas.waterdelivery.notify.LocationShareService
import com.waqas.waterdelivery.notify.OrderAlerts
import com.waqas.waterdelivery.notify.ReadyWatchService
import com.waqas.waterdelivery.ui.LocationHelper
import com.waqas.waterdelivery.ui.ProfileImage
import com.waqas.waterdelivery.ui.Palette
import com.waqas.waterdelivery.ui.addFull
import com.waqas.waterdelivery.ui.addWeighted
import com.waqas.waterdelivery.ui.card
import com.waqas.waterdelivery.ui.column
import com.waqas.waterdelivery.ui.dp
import com.waqas.waterdelivery.ui.input
import com.waqas.waterdelivery.ui.primaryButton
import com.waqas.waterdelivery.ui.row
import com.waqas.waterdelivery.ui.scrollOf
import com.waqas.waterdelivery.ui.softButton
import com.waqas.waterdelivery.ui.space
import com.waqas.waterdelivery.ui.text
import com.waqas.waterdelivery.ui.toast
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// © 2026 وقاص عباس جاويش التوم — جميع الحقوق محفوظة.

/**
 * تطبيق توصيل مياه وقاص لموظف التوصيل: استلام الطلبات الجاهزة،
 * بروتوكول استلام من المتجر بمراجعة الأصناف وصورة إثبات، مشاركة
 * الموقع الحي أثناء التوصيل، وبروتوكول تسليم برمز تأكيد العميل
 * وتحصيل المبلغ وصورة إثبات، على نفس خادم المتجر والتحكم.
 */
class MainActivity : Activity() {

    private lateinit var client: FirebaseClient
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    private var tab = TAB_READY
    private var state = STATE_LOADING
    private var profile: WaterDriver? = null
    private var readyOrders: List<WaterOrder> = emptyList()
    private var myOrders: List<WaterOrder> = emptyList()
    private var remittances: List<WaterRemittance> = emptyList()
    private var remittancesError = false
    private var storeLat = 0.0
    private var storeLng = 0.0
    private var loadError: String? = null
    private var showSplash = true
    private var stateCheckToken = 0
    private var selectedOrderId: String? = null

    // حالة خانات ثابتة لا يمسحها التحديث الدوري أثناء الكتابة
    private var authRegistering = false
    private var authName = ""
    private var authPhone = ""
    private var authEmail = ""
    private var authPassword = ""
    private var confirmCodeInput = ""
    private var collectedInput = ""
    private val currentInputs = mutableListOf<Pair<EditText, (String) -> Unit>>()
    private val checkedItems = mutableSetOf<String>()
    private var pickupPhotoBase64: String? = null
    private var deliveryPhotoBase64: String? = null
    private var pendingPhotoField: String? = null
    private var pendingPhotoOrderId: String? = null
    private var broadcastStatusView: TextView? = null
    private var profileName = ""
    private var profilePhone = ""
    private var profileEmail = ""
    private var profileNationalId = ""
    private var profilePhoto = ""
    private var profileLoaded = false
    private var profileStatus: String? = null
    private var showProfileWhileWaiting = false

    // نبض حضور كل 30 ثانية ما دام مفتاح الاتصال مفتوحًا ومعتمدًا؛
    // انقطاعه 90 ثانية يجعل الأدمن يراه غير متصل ويختفي من الإسناد
    private val presenceTicker = object : Runnable {
        override fun run() {
            if (state == STATE_APPROVED && isOnlineSwitchOn()) {
                executor.execute {
                    try { client.heartbeatPresence() } catch (e: Exception) {}
                }
            }
            handler.postDelayed(this, 30_000L)
        }
    }
    private var broadcastOrder: WaterOrder? = null

    // مؤشر بث حي يتجدد كل ثانية دون إعادة رسم الشاشة أو مس الخانات
    private val broadcastTicker = object : Runnable {
        override fun run() {
            val view = broadcastStatusView
            val order = broadcastOrder
            if (view != null && order != null) {
                val (text, color) = broadcastStatus(order)
                view.text = text
                view.setTextColor(color)
            }
            handler.postDelayed(this, 1_000L)
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            if (state == STATE_APPROVED && selectedOrderId == null) {
                refresh(silent = true)
            }
            handler.postDelayed(this, 8_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadDraft()
        if (savedInstanceState != null) {
            authRegistering = savedInstanceState.getBoolean("authRegistering")
            authName = savedInstanceState.getString("authName") ?: ""
            authPhone = savedInstanceState.getString("authPhone") ?: ""
            authEmail = savedInstanceState.getString("authEmail") ?: ""
            selectedOrderId = savedInstanceState.getString("selectedOrderId")
        }
        client = FirebaseClient(this)
        OrderAlerts.createChannels(this)
        if (intent?.getBooleanExtra(OrderAlerts.EXTRA_OPEN_ORDERS, false) == true) {
            tab = TAB_READY
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        render()
        checkState()
        // انتهاء شاشة البداية رسمٌ أمامي حتمي لا يلغيه حارس النماذج:
        // كان render(background = true) يُلغى لأن حالة غير المسجل تُعد
        // نموذجًا مفتوحًا، فبقيت صفحة التصميم وحدها دون خانات دخول.
        handler.postDelayed({
            showSplash = false
            render()
        }, 1_500L)
        handler.postDelayed(poller, 8_000L)
        handler.postDelayed(broadcastTicker, 1_000L)
        handler.postDelayed(presenceTicker, 5_000L)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(OrderAlerts.EXTRA_OPEN_ORDERS, false) == true &&
            selectedOrderId == null
        ) {
            tab = TAB_READY
            render()
            if (state == STATE_APPROVED) refresh(silent = true)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(poller)
        handler.removeCallbacks(broadcastTicker)
        handler.removeCallbacks(presenceTicker)
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("authRegistering", authRegistering)
        outState.putString("authName", authName)
        outState.putString("authPhone", authPhone)
        outState.putString("authEmail", authEmail)
        outState.putString("selectedOrderId", selectedOrderId)
        persistDraft()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 21) {
            if (LocationHelper.hasFinePermission(this)) {
                toast("مُنح إذن الموقع الدقيق؛ اضغط خرج للتوصيل لبدء البث الحي.")
                val order = myOrders.firstOrNull { it.id == selectedOrderId }
                if (order != null &&
                    (order.status == WaterOrder.STATUS_ON_THE_WAY ||
                        order.status == WaterOrder.STATUS_ARRIVED)
                ) {
                    LocationShareService.start(this, order.id)
                }
            } else {
                toast("البث متوقف: إذن الموقع الدقيق لازم ليراك العميل والأدمن.")
            }
        }
        render()
    }

    @Deprecated("deprecated")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PROFILE_GALLERY && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri != null) {
                executor.execute {
                    val encoded = ProfileImage.encodeUri(this, uri)
                    runOnUiThread {
                        if (encoded != null) onProfilePhotoChosen(encoded)
                        else {
                            profileStatus = "تعذر قراءة الصورة المختارة؛ جرّب صورة أخرى."
                            toast(profileStatus!!)
                            render()
                        }
                    }
                }
            }
            return
        }
        if (requestCode == REQUEST_PHOTO && resultCode == RESULT_OK) {
            @Suppress("DEPRECATION")
            val bitmap = data?.extras?.get("data") as? Bitmap
            if (bitmap != null && pendingPhotoField == "profilePhoto") {
                onProfilePhotoChosen(ProfileImage.encodeBitmap(bitmap))
                pendingPhotoField = null
                return
            } else if (bitmap != null) {
                val encoded = encodePhoto(bitmap)
                if (pendingPhotoField == "pickupPhoto") {
                    pickupPhotoBase64 = encoded
                    toast("أُرفقت صورة الاستلام.")
                } else {
                    deliveryPhotoBase64 = encoded
                    toast("أُرفقت صورة التسليم.")
                }
            }
        }
        pendingPhotoField = null
        render()
    }

    private fun encodePhoto(bitmap: Bitmap): String {
        val scaled = Bitmap.createScaledBitmap(bitmap, 480, 480, true)
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 55, stream)
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    private fun takePhoto(field: String, orderId: String) {
        pendingPhotoField = field
        pendingPhotoOrderId = orderId
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(MediaStore.ACTION_IMAGE_CAPTURE), REQUEST_PHOTO
            )
        } catch (e: Exception) {
            toast("الكاميرا غير متاحة في هذا الهاتف.")
        }
    }

    // ---------- مسودة الخانات ----------

    private fun persistDraft() {
        getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE).edit()
            .putBoolean("authRegistering", authRegistering)
            .putString("authName", authName)
            .putString("authPhone", authPhone)
            .putString("authEmail", authEmail)
            .apply()
    }

    private fun loadDraft() {
        val prefs = getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE)
        authRegistering = prefs.getBoolean("authRegistering", false)
        authName = prefs.getString("authName", "") ?: ""
        authPhone = prefs.getString("authPhone", "") ?: ""
        authEmail = prefs.getString("authEmail", "") ?: ""
    }

    private fun bindInput(field: EditText, value: String, save: (String) -> Unit): EditText {
        field.setText(value)
        field.setSelection(field.text.length)
        currentInputs.add(field to save)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                save(s?.toString() ?: "")
                persistDraft()
            }
        })
        return field
    }

    private fun harvestInputs() {
        currentInputs.forEach { (field, save) -> save(field.text?.toString() ?: "") }
        currentInputs.clear()
    }

    private fun formOpen(): Boolean =
        state == STATE_SIGNED_OUT || state == STATE_NO_PROFILE ||
            state == STATE_WAITING || selectedOrderId != null ||
            (state == STATE_APPROVED && tab == TAB_PROFILE)

    // ---------- الحالة والبيانات ----------

    private fun checkState() {
        if (!client.isSignedIn) {
            state = STATE_SIGNED_OUT
            render()
            return
        }
        state = STATE_LOADING
        loadError = null
        render()
        // مهلة قصوى لفحص الجلسة: لا تبقى شاشة انتظار صامتة أبدًا
        val checkToken = ++stateCheckToken
        handler.postDelayed({
            if (checkToken == stateCheckToken && state == STATE_LOADING) {
                loadError = "تعذر الاتصال بالخادم. تحقق من الإنترنت ثم أعد المحاولة."
                render()
            }
        }, 12_000L)
        executor.execute {
            try {
                val fetched = client.fetchMyDriverProfile()
                runOnUiThread {
                    profile = fetched
                    state = when {
                        fetched == null -> STATE_NO_PROFILE
                        fetched.approved -> STATE_APPROVED
                        else -> STATE_WAITING
                    }
                    render()
                    if (state == STATE_APPROVED) {
                        if (ReadyWatchService.isEnabled(this@MainActivity)) {
                            ReadyWatchService.start(this@MainActivity)
                        }
                        refresh(silent = false)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    loadError = e.message
                        ?: "تعذر الاتصال بالخادم. تحقق من الإنترنت ثم أعد المحاولة."
                    state = STATE_SIGNED_OUT
                    render()
                }
            }
        }
    }

    private fun refresh(silent: Boolean) {
        executor.execute {
            try {
                val ready = client.fetchReadyOrders()
                val mine = client.fetchDriverOrders(client.uid)
                var remitFailed = false
                val fetchedRemittances = try { client.fetchMyRemittances() }
                    catch (e: Exception) { remitFailed = true; emptyList() }
                val store = try { client.fetchStoreLocation() }
                    catch (e: Exception) { null }
                val fetchedProfile = client.fetchMyDriverProfile()
                runOnUiThread {
                    readyOrders = ready
                    myOrders = mine
                    remittances = fetchedRemittances
                    remittancesError = remitFailed
                    if (fetchedProfile != null) profile = fetchedProfile
                    if (store != null) {
                        storeLat = store.first; storeLng = store.second
                    }
                    loadError = null
                    if (silent) render(background = true) else render()
                }
            } catch (e: FirebaseException) {
                runOnUiThread {
                    if (!silent) {
                        loadError = e.message
                        render(background = true)
                    }
                }
            }
        }
    }

    private fun runTask(action: () -> String, onSuccess: () -> Unit = { refresh(false) }) {
        executor.execute {
            try {
                val message = action()
                runOnUiThread {
                    toast(message)
                    onSuccess()
                }
            } catch (e: FirebaseException) {
                runOnUiThread { toast(e.message ?: "تعذر إتمام العملية.") }
            }
        }
    }

    private fun signOut() {
        ReadyWatchService.stop(this)
        LocationShareService.stop(this)
        setOnlineSwitch(false)
        executor.execute {
            try { client.setPresence(false) } catch (e: Exception) {}
            runOnUiThread { finishSignOut() }
        }
    }

    private fun finishSignOut() {
        client.signOut()
        profile = null
        readyOrders = emptyList()
        myOrders = emptyList()
        selectedOrderId = null
        checkState()
    }

    // ---------- الرسم ----------

    private fun render(background: Boolean = false) {
        if (background && formOpen() && !showSplash) return
        harvestInputs()
        if (showSplash) {
            val frame = FrameLayout(this)
            frame.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.design)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            setContentView(frame)
            return
        }
        val root = column(0)
        root.setBackgroundColor(Palette.BG)
        root.addView(ImageView(this).apply {
            setImageResource(R.drawable.design)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150)
            )
        })
        val titleBar = row().apply {
            setBackgroundColor(Palette.DEEP)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        titleBar.addWeighted(
            text("🚚 توصيل مياه وقاص", 19f, android.graphics.Color.WHITE, bold = true)
        )
        if (state == STATE_APPROVED) {
            titleBar.addView(
                text(
                    "جاهزة: ${readyOrders.size}", 15f,
                    android.graphics.Color.WHITE, bold = true
                )
            )
        }
        root.addView(titleBar)
        val content = column()
        when (state) {
            STATE_LOADING -> {
                content.addFull(
                    text("جارٍ التحقق من الحساب…", 16f, Palette.MUTED, gravity = Gravity.CENTER)
                )
                if (loadError != null) {
                    content.addFull(
                        text(loadError!!, 15f, Palette.RED, gravity = Gravity.CENTER), 12
                    )
                    content.addFull(primaryButton("إعادة المحاولة") { checkState() }, 14)
                    content.addFull(softButton("تسجيل الخروج", Palette.RED) { signOut() }, 10)
                }
            }
            STATE_SIGNED_OUT -> renderAuth(content)
            STATE_NO_PROFILE -> renderCompleteProfile(content)
            STATE_WAITING -> if (showProfileWhileWaiting) renderProfile(content)
                else renderWaiting(content)
            else -> {
                val selected = (readyOrders + myOrders)
                    .firstOrNull { it.id == selectedOrderId }
                if (selected != null) {
                    renderOrderDetail(content, selected)
                } else {
                    val tabs = row().apply {
                        setBackgroundColor(android.graphics.Color.WHITE)
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                    }
                    listOf(
                        TAB_READY to "جاهزة (${readyOrders.size})",
                        TAB_MINE to "طلباتي (${myOrders.count { it.status != WaterOrder.STATUS_DELIVERED && it.status != WaterOrder.STATUS_CANCELLED }})",
                        TAB_REPORTS to "مالي",
                        TAB_PROFILE to "ملفي الشخصي",
                        TAB_ACCOUNT to "حسابي"
                    ).forEach { (id, label) ->
                        val button = if (tab == id) primaryButton(label) {
                            tab = id; render()
                        } else softButton(label) { tab = id; render() }
                        tabs.addWeighted(button)
                    }
                    root.addView(tabs)
                    when (tab) {
                        TAB_READY -> renderOrderList(content, readyOrders, ready = true)
                        TAB_MINE -> renderOrderList(content, myOrders, ready = false)
                        TAB_REPORTS -> renderReports(content)
                        TAB_PROFILE -> renderProfile(content)
                        else -> renderAccount(content)
                    }
                }
            }
        }
        root.addView(
            scrollOf(content), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        setContentView(root)
    }

    private fun renderAuth(content: LinearLayout) {
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(150), dp(150)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        })
        content.addFull(space(8))
        if (loadError != null) {
            content.addFull(text(loadError!!, 15f, Palette.RED, gravity = Gravity.CENTER))
        }
        val form = column(0)
        fun drawForm() {
            harvestInputs()
            form.removeAllViews()
            form.addFull(
                text(
                    if (authRegistering) "تسجيل موظف توصيل جديد"
                    else "دخول موظف التوصيل",
                    20f, Palette.DEEP, bold = true, gravity = Gravity.CENTER
                )
            )
            val nameInput = bindInput(input("الاسم الكامل"), authName) { authName = it }
            val phoneInput = bindInput(
                input("رقم الجوال", numeric = true), authPhone
            ) { authPhone = it }
            val emailInput = bindInput(
                input("البريد الإلكتروني"), authEmail
            ) { authEmail = it }
            val passwordInput = bindInput(
                input("كلمة المرور", password = true), authPassword
            ) { authPassword = it }
            if (authRegistering) {
                form.addFull(nameInput, 12)
                form.addFull(phoneInput, 8)
            }
            form.addFull(emailInput, 8)
            form.addFull(passwordInput, 8)
            form.addFull(primaryButton(if (authRegistering) "إنشاء الحساب" else "دخول") {
                val email = emailInput.text.toString().trim()
                val password = passwordInput.text.toString()
                if (email.isBlank() || password.isBlank()) {
                    toast("أدخل البريد وكلمة المرور.")
                    return@primaryButton
                }
                if (authRegistering &&
                    (nameInput.text.isBlank() || phoneInput.text.isBlank())
                ) {
                    toast("أكمل الاسم ورقم الجوال.")
                    return@primaryButton
                }
                runTask(action = {
                    if (authRegistering) {
                        client.signUp(email, password)
                        client.saveDriverProfile(
                            nameInput.text.toString().trim(),
                            phoneInput.text.toString().trim()
                        )
                        "أُنشئ حسابك، وبانتظار اعتماد التحكم."
                    } else {
                        client.signIn(email, password)
                        "مرحبًا بعودتك."
                    }
                }, onSuccess = { authPassword = ""; checkState() })
            }, 14)
            form.addFull(softButton(
                if (authRegistering) "لدي حساب، تسجيل الدخول"
                else "موظف جديد؟ إنشاء حساب توصيل"
            ) {
                authRegistering = !authRegistering
                persistDraft()
                drawForm()
            }, 10)
        }
        drawForm()
        content.addView(form)
    }

    private fun renderCompleteProfile(content: LinearLayout) {
        if (!profileLoaded) {
            profileName = authName
            profilePhone = authPhone
            profileEmail = authEmail.ifBlank { client.email }
            profileLoaded = true
        }
        content.addFull(
            text("ملفي الشخصي", 20f, Palette.DEEP, bold = true)
        )
        content.addFull(text(
            "أدخل صورتك واسمك ورقم هويتك وهاتفك وبريدك، ثم احفظ لطلب الاعتماد.",
            15f, Palette.MUTED), 6)
        renderProfilePhotoEditor(content)
        renderProfileFields(content)
        if (profileStatus != null) content.addFull(
            text(profileStatus!!, 15f, Palette.BLUE, bold = true,
                gravity = Gravity.CENTER), 10)
        content.addFull(primaryButton("💾 حفظ الملف الشخصي وطلب الاعتماد") {
            harvestInputs()
            val error = com.waqas.waterdelivery.data.ProfileLogic.validate(
                profileName, profilePhone, profileEmail, profileNationalId)
            if (error != null) {
                profileStatus = error; toast(error); render()
                return@primaryButton
            }
            runTask(action = {
                client.saveDriverProfile(
                    profileName.trim(), profilePhone.trim(),
                    profileEmail.trim(), profileNationalId.trim(), profilePhoto
                )
                "حُفظ ملفك الشخصي كاملًا، وبانتظار اعتماد التحكم."
            }, onSuccess = { profileLoaded = false; checkState() })
        }, 14)
        content.addFull(softButton("تسجيل الخروج", Palette.RED) { signOut() }, 10)
    }

    private fun renderWaiting(content: LinearLayout) {
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = LinearLayout.LayoutParams(dp(150), dp(150)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        })
        content.addFull(space(8))
        content.addFull(
            text(
                "حسابك بانتظار اعتماد التحكم", 20f, Palette.ORANGE,
                bold = true, gravity = Gravity.CENTER
            )
        )
        content.addFull(
            text(
                "أهلًا ${profile?.name ?: ""}. بعد اعتمادك من تطبيق التحكم " +
                    "ستصلك الطلبات الجاهزة هنا مع نغمة قوية، وتستطيع " +
                    "استلامها وتوصيلها بمشاركة موقعك الحي.",
                16f, Palette.INK, gravity = Gravity.CENTER
            ), 10
        )
        content.addFull(primaryButton("👤 ملفي الشخصي: الصورة والهوية والهاتف") {
            showProfileWhileWaiting = true; render()
        }, 16)
        content.addFull(softButton("تحقق من الاعتماد الآن") { checkState() }, 10)
        content.addFull(softButton("تسجيل الخروج", Palette.RED) { signOut() }, 10)
    }

    private fun renderOrderList(
        content: LinearLayout, orders: List<WaterOrder>, ready: Boolean
    ) {
        if (loadError != null) {
            content.addFull(text(loadError!!, 15f, Palette.RED, gravity = Gravity.CENTER))
        }
        if (orders.isEmpty()) {
            content.addFull(
                text(
                    if (ready) "لا توجد طلبات جاهزة للتوصيل الآن. " +
                        "عند تجهيز طلب ستصلك نغمة قوية ويظهر هنا."
                    else "لا توجد طلبات مسندة إليك بعد.",
                    16f, Palette.MUTED, gravity = Gravity.CENTER
                )
            )
            return
        }
        orders.forEach { order -> content.addView(orderCard(order, ready)) }
    }

    private fun orderCard(order: WaterOrder, ready: Boolean): View {
        val card = card()
        val top = row()
        top.addWeighted(text(order.customerName, 18f, Palette.INK, bold = true))
        top.addView(
            text(
                WaterLogic.statusLabel(order.status), 15f,
                statusColor(order.status), bold = true
            )
        )
        card.addView(top)
        card.addFull(text(order.itemsText, 15f, Palette.INK), 8)
        card.addFull(
            text(
                "الإجمالي عند الاستلام: ${WaterLogic.formatPrice(order.total)}",
                16f, Palette.DEEP, bold = true
            ), 6
        )
        card.addFull(text("العنوان: ${order.customerAddress}", 14f, Palette.MUTED), 4)
        if (order.hasCustomerLocation) {
            card.addFull(
                text(
                    "📍 موقع العميل: ${order.customerLat}, ${order.customerLng}",
                    14f, Palette.BLUE
                ), 4
            )
        }
        card.addFull(
            text(formatDate(order.createdAt), 13f, Palette.MUTED), 4
        )
        card.addFull(primaryButton(
            if (ready) "عرض الطلب واستلامه" else "فتح بروتوكول التوصيل"
        ) {
            selectedOrderId = order.id
            checkedItems.clear()
            pickupPhotoBase64 = null
            deliveryPhotoBase64 = null
            confirmCodeInput = ""
            collectedInput = ""
            render()
        }, 10)
        return card
    }

    // ---------- بروتوكول الاستلام والتسليم ----------

    private fun renderOrderDetail(content: LinearLayout, order: WaterOrder) {
        content.addFull(softButton("← رجوع إلى الطلبات") {
            selectedOrderId = null
            render()
            refresh(silent = true)
        })
        content.addFull(space(10))
        val card = card()
        val top = row()
        top.addWeighted(text(order.customerName, 19f, Palette.INK, bold = true))
        top.addView(
            text(
                WaterLogic.statusLabel(order.status), 16f,
                statusColor(order.status), bold = true
            )
        )
        card.addView(top)
        card.addFull(text("الجوال: ${order.customerPhone}", 15f, Palette.BLUE), 6)
        card.addFull(text("العنوان: ${order.customerAddress}", 15f, Palette.INK), 4)
        if (order.notes.isNotBlank()) {
            card.addFull(text("ملاحظات: ${order.notes}", 14f, Palette.MUTED), 4)
        }
        card.addFull(text(order.itemsText, 15f, Palette.INK), 8)
        card.addFull(
            text(
                "الإجمالي عند الاستلام: ${WaterLogic.formatPrice(order.total)}",
                17f, Palette.DEEP, bold = true
            ), 6
        )
        if (order.eventsText.isNotBlank()) {
            card.addFull(text(formatEvents(order.eventsText), 13f, Palette.MUTED), 8)
        }
        content.addView(card)

        when (order.status) {
            WaterOrder.STATUS_READY -> renderAcceptStep(content, order)
            WaterOrder.STATUS_ASSIGNED -> renderPickupStep(content, order)
            WaterOrder.STATUS_PICKED_UP -> renderDepartStep(content, order)
            WaterOrder.STATUS_ON_THE_WAY -> renderArriveStep(content, order)
            WaterOrder.STATUS_ARRIVED -> renderDeliverStep(content, order)
            WaterOrder.STATUS_DELIVERED -> {
                LocationShareService.stop(this)
                content.addFull(
                text(
                    "✅ سُلّم هذا الطلب، وتوقفت مشاركة الموقع.",
                    17f, Palette.GREEN, bold = true, gravity = Gravity.CENTER
                ))
            }
            WaterOrder.STATUS_CANCELLED -> {
                LocationShareService.stop(this)
                content.addFull(
                    text("هذا الطلب ملغي، وتوقف بث الموقع.", 17f, Palette.RED, gravity = Gravity.CENTER)
                )
            }
            else -> content.addFull(
                text(
                    "الطلب ما زال ${WaterLogic.statusLabel(order.status)} " +
                        "عند التحكم، وسيظهر جاهزًا بعد تجهيزه.",
                    16f, Palette.MUTED, gravity = Gravity.CENTER
                )
            )
        }
    }

    private fun stepTitle(content: LinearLayout, title: String, body: String) {
        content.addFull(space(6))
        content.addFull(text(title, 19f, Palette.DEEP, bold = true))
        content.addFull(text(body, 15f, Palette.INK), 6)
        content.addFull(space(8))
    }

    private fun renderAcceptStep(content: LinearLayout, order: WaterOrder) {
        stepTitle(
            content, "الخطوة 1: قبول الطلب",
            "بقبولك يُسند الطلب إليك باسمك ولا يستطيع موظف آخر أخذه."
        )
        if (!isOnlineSwitchOn()) {
            content.addFull(
                text(
                    "⚪ أنت غير متصل؛ فعّل مفتاح الاتصال لقبول الطلبات الجاهزة.",
                    16f, Palette.RED, bold = true, gravity = Gravity.CENTER
                )
            )
            content.addFull(onlineSwitch(), 8)
            content.addFull(space(8))
        }
        if (order.hasCustomerLocation) {
            content.addFull(softButton("🗺️ معاينة موقع العميل على الخريطة الداخلية") {
                startActivity(
                    Intent(this, TrackingActivity::class.java)
                        .putExtra(TrackingActivity.EXTRA_ORDER_ID, order.id)
                )
            })
            content.addFull(space(8))
        }
        content.addFull(primaryButton("✅ قبول الطلب وإسناده إليّ") {
            if (!isOnlineSwitchOn()) {
                toast("فعّل مفتاح «متصل» أولًا لقبول الطلبات الجاهزة.")
                return@primaryButton
            }
            val me = profile
            if (me == null) {
                toast("تعذر جلب ملفك، حدّث الصفحة.")
                return@primaryButton
            }
            runTask(action = {
                client.patchOrder(
                    order.id,
                    mapOf(
                        "deliveryUid" to client.uid,
                        "deliveryName" to me.name,
                        "deliveryPhone" to me.phone,
                        "status" to WaterOrder.STATUS_ASSIGNED,
                        "eventsText" to WaterLogic.appendEvent(
                            order.eventsText, "قبل ${me.name} الطلب",
                            System.currentTimeMillis()
                        )
                    )
                )
                "أُسند الطلب إليك. توجّه إلى المتجر للاستلام."
            }, onSuccess = { tab = TAB_MINE; refresh(false) })
        })
    }

    private fun renderPickupStep(content: LinearLayout, order: WaterOrder) {
        stepTitle(
            content, "الخطوة 2: الاستلام من المتجر",
            "توجّه إلى المتجر/المخزن، راجع كل صنف وكميته وعلّم عليه، " +
                "ثم صوّر الاستلام وأكّد."
        )
        if (storeLat != 0.0 || storeLng != 0.0) {
            content.addFull(primaryButton("🗺️ موقع المتجر / المخزن على الخريطة الداخلية") {
                startActivity(
                    Intent(this, TrackingActivity::class.java)
                        .putExtra(TrackingActivity.EXTRA_ORDER_ID, order.id)
                        .putExtra(TrackingActivity.EXTRA_TARGET_LAT, storeLat)
                        .putExtra(TrackingActivity.EXTRA_TARGET_LNG, storeLng)
                        .putExtra(TrackingActivity.EXTRA_TARGET_LABEL, "متجر مياه وقاص")
                )
            })
            content.addFull(space(8))
        } else {
            content.addFull(
                text(
                    "موقع المتجر غير مضبوط في التحكم بعد؛ توجّه بمعرفتك.",
                    14f, Palette.MUTED
                )
            )
            content.addFull(space(8))
        }
        val lines = order.itemsText.lines().filter { it.isNotBlank() }
        lines.forEach { line ->
            val check = CheckBox(this).apply {
                text = line
                textSize = 16f
                isChecked = line in checkedItems
                setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) checkedItems.add(line)
                    else checkedItems.remove(line)
                }
            }
            content.addFull(check, 4)
        }
        content.addFull(space(8))
        content.addFull(softButton(
            if (pickupPhotoBase64 == null) "📷 تصوير استلام الأصناف"
            else "📷 إعادة تصوير الاستلام (أُرفقت صورة)"
        ) { takePhoto("pickupPhoto", order.id) })
        content.addFull(space(10))
        content.addFull(primaryButton("تأكيد استلام الأصناف من المتجر") {
            if (checkedItems.size < lines.size) {
                toast("علّم على كل صنف بعد مراجعة كميته أولًا.")
                return@primaryButton
            }
            if (pickupPhotoBase64 == null) {
                toast("صوّر استلام الأصناف أولًا إثباتًا للاستلام.")
                return@primaryButton
            }
            val photo = pickupPhotoBase64 ?: ""
            runTask(action = {
                client.saveProofPhoto(order.id, "pickupPhoto", photo)
                client.patchOrder(
                    order.id,
                    mapOf(
                        "status" to WaterOrder.STATUS_PICKED_UP,
                        "eventsText" to WaterLogic.appendEvent(
                            order.eventsText,
                            "استلم ${profile?.name ?: "الموظف"} الأصناف من المتجر",
                            System.currentTimeMillis()
                        )
                    )
                )
                "تم الاستلام. اضغط خرج للتوصيل لبدء التتبع الحي."
            }, onSuccess = { refresh(false) })
        })
    }

    private fun renderDepartStep(content: LinearLayout, order: WaterOrder) {
        stepTitle(
            content, "الخطوة 3: الخروج للتوصيل",
            "عند الضغط تبدأ مشاركة موقعك الحي، ويراك العميل والتحكم " +
                "على الخريطة مباشرة حتى التسليم."
        )
        content.addFull(primaryButton("🚚 خرج للتوصيل – بدء البث الحي") {
            if (!LocationHelper.hasFinePermission(this)) {
                AlertDialog.Builder(this)
                    .setTitle("إذن الموقع الدقيق")
                    .setMessage(
                        "ليبث التطبيق موقعك في الوقت الفعلي ويرى العميل " +
                            "والأدمن حركتك على الخريطة الداخلية أثناء " +
                            "التوصيل فقط، اسمح بالموقع الدقيق عند الطلب."
                    )
                    .setPositiveButton("السماح بالموقع الدقيق") { _, _ ->
                        LocationHelper.requestPermission(this)
                    }
                    .setNegativeButton("إعدادات التطبيق") { _, _ ->
                        LocationHelper.openAppSettings(this)
                    }
                    .show()
                return@primaryButton
            }
            if (!LocationHelper.isGpsEnabled(this)) {
                AlertDialog.Builder(this)
                    .setTitle("خدمة الموقع GPS مطفأة")
                    .setMessage(
                        "البث الحي متوقف حتى تفعّل خدمة الموقع GPS " +
                            "في الهاتف، فلن يرى العميل والأدمن حركتك."
                    )
                    .setPositiveButton("فتح إعدادات الموقع") { _, _ ->
                        LocationHelper.openLocationSettings(this)
                    }
                    .setNegativeButton("إلغاء", null)
                    .show()
                return@primaryButton
            }
            runTask(action = {
                client.patchOrder(
                    order.id,
                    mapOf(
                        "status" to WaterOrder.STATUS_ON_THE_WAY,
                        "eventsText" to WaterLogic.appendEvent(
                            order.eventsText, "خرج موظف التوصيل إلى العميل",
                            System.currentTimeMillis()
                        )
                    )
                )
                "بدأ التتبع الحي. توجّه إلى العميل."
            }, onSuccess = {
                LocationShareService.start(this, order.id)
                refresh(false)
            })
        })
    }


    /** بطاقة مؤشر البث الحي ووقت آخر إرسال ناجح، بصدق عند التوقف. */
    private fun renderBroadcastStatus(content: LinearLayout, order: WaterOrder) {
        if (LocationHelper.hasFinePermission(this)) {
            // استئناف تلقائي عند إعادة فتح خطوة التوصيل
            LocationShareService.start(this, order.id)
        }
        val (statusText, statusColor) = broadcastStatus(order)
        val view = text(statusText, 16f, statusColor, bold = true)
        broadcastStatusView = view
        broadcastOrder = order
        val statusCard = card()
        statusCard.addFull(view)
        if (!LocationHelper.hasFinePermission(this)) {
            statusCard.addFull(primaryButton("السماح بالموقع الدقيق") {
                LocationHelper.requestPermission(this)
            }, 8)
            statusCard.addFull(softButton("إعدادات التطبيق") {
                LocationHelper.openAppSettings(this)
            }, 8)
        } else if (!LocationHelper.isGpsEnabled(this)) {
            statusCard.addFull(primaryButton("فتح إعدادات الموقع GPS") {
                LocationHelper.openLocationSettings(this)
            }, 8)
        }
        content.addView(statusCard)
        content.addFull(space(8))
    }

    private fun broadcastStatus(order: WaterOrder): Pair<String, Int> {
        val timeFormat = SimpleDateFormat("h:mm:ss a", Locale("ar"))
        val serviceLast = if (
            LocationShareService.activeOrderId(this) == order.id
        ) LocationShareService.lastSuccessAt(this) else 0L
        val last = maxOf(serviceLast, order.deliveryLocationAt)
        val lastText = if (last > 0L) {
            "\nآخر إرسال ناجح: ${timeFormat.format(Date(last))}"
        } else ""
        return when {
            !LocationHelper.hasFinePermission(this) ->
                "⚠️ بث موقعك متوقف: إذن الموقع الدقيق غير ممنوح، " +
                    "فلن يرى العميل والأدمن حركتك.$lastText" to Palette.RED
            !LocationHelper.isGpsEnabled(this) ->
                "⚠️ بث موقعك متوقف: خدمة الموقع GPS مطفأة، " +
                    "فلن يرى العميل والأدمن حركتك.$lastText" to Palette.RED
            LocationShareService.status(this) ==
                LocationShareService.STATUS_SEND_FAILED &&
                LocationShareService.activeOrderId(this) == order.id ->
                "⚠️ تعذر إرسال موقعك الآن، يعاد تلقائيًا كل 3 ثوانٍ.$lastText" to Palette.ORANGE
            last > 0L && System.currentTimeMillis() - last <= 15_000L ->
                "🔴 موقعك يُبث الآن LIVE للعميل والأدمن، وتظهر حركتك " +
                    "في الوقت الفعلي.$lastText" to Palette.GREEN
            else ->
                "📍 جارٍ بدء بث موقعك الحي للعميل والأدمن…$lastText" to Palette.ORANGE
        }
    }

    private fun renderArriveStep(content: LinearLayout, order: WaterOrder) {
        stepTitle(
            content, "الخطوة 4: في الطريق إلى العميل",
            "تنقّل إلى موقع العميل، وعند وصولك أكّد الوصول."
        )
        renderBroadcastStatus(content, order)
        if (order.hasCustomerLocation) {
            content.addFull(primaryButton("🗺️ موقع العميل على الخريطة الداخلية LIVE") {
                startActivity(
                    Intent(this, TrackingActivity::class.java)
                        .putExtra(TrackingActivity.EXTRA_ORDER_ID, order.id)
                )
            })
            content.addFull(space(8))
            content.addFull(softButton("🗺️ خريطة التتبع") {
                startActivity(
                    Intent(this, TrackingActivity::class.java)
                        .putExtra(TrackingActivity.EXTRA_ORDER_ID, order.id)
                )
            })
            content.addFull(space(8))
        }
        content.addFull(primaryButton("📍 وصلت إلى العميل") {
            runTask(action = {
                client.patchOrder(
                    order.id,
                    mapOf(
                        "status" to WaterOrder.STATUS_ARRIVED,
                        "eventsText" to WaterLogic.appendEvent(
                            order.eventsText, "وصل موظف التوصيل إلى العميل",
                            System.currentTimeMillis()
                        )
                    )
                )
                "سُجّل وصولك. أكمل التسليم برمز العميل."
            }, onSuccess = { refresh(false) })
        })
    }

    private fun renderDeliverStep(content: LinearLayout, order: WaterOrder) {
        stepTitle(
            content, "الخطوة 5: التسليم والتحصيل",
            "سلّم الأصناف، اطلب رمز تأكيد التسليم الظاهر في تطبيق " +
                "العميل، حصّل المبلغ عند الاستلام، وصوّر التسليم إن أمكن."
        )
        renderBroadcastStatus(content, order)
        val codeInput = bindInput(
            input("رمز تأكيد التسليم من العميل", numeric = true), confirmCodeInput
        ) { confirmCodeInput = it }
        val collected = bindInput(
            input("المبلغ المحصّل بالريال", numeric = true), collectedInput
        ) { collectedInput = it }
        content.addFull(codeInput)
        content.addFull(collected, 8)
        content.addFull(space(8))
        content.addFull(softButton(
            if (deliveryPhotoBase64 == null) "📷 تصوير إثبات التسليم (اختياري)"
            else "📷 إعادة تصوير التسليم (أُرفقت صورة)"
        ) { takePhoto("deliveryPhoto", order.id) })
        content.addFull(space(10))
        content.addFull(primaryButton("✅ تم التسليم") {
            val code = codeInput.text.toString().trim()
            if (order.confirmationCode.isNotBlank() &&
                code != order.confirmationCode
            ) {
                toast("رمز التأكيد غير صحيح؛ اطلبه من العميل كما يظهر في تطبيقه.")
                return@primaryButton
            }
            val amount = collected.text.toString().trim().toDoubleOrNull()
                ?: order.total
            val photo = deliveryPhotoBase64
            runTask(action = {
                if (photo != null) {
                    client.saveProofPhoto(order.id, "deliveryPhoto", photo)
                }
                client.patchOrder(
                    order.id,
                    mapOf(
                        "status" to WaterOrder.STATUS_DELIVERED,
                        "collectedAmount" to amount,
                        "eventsText" to WaterLogic.appendEvent(
                            order.eventsText,
                            "سُلّم الطلب وحُصّل ${WaterLogic.formatPrice(amount)}",
                            System.currentTimeMillis()
                        )
                    )
                )
                "تم التسليم، وتوقفت مشاركة موقعك."
            }, onSuccess = {
                LocationShareService.stop(this)
                selectedOrderId = null
                tab = TAB_MINE
                refresh(false)
            })
        })
    }


    // ---------- حسابي المالي ----------

    private fun renderReports(content: LinearLayout) {
        content.addFull(text("حسابي المالي", 20f, Palette.DEEP, bold = true))
        if (remittancesError) {
            val warn = card()
            warn.addFull(text(
                "⚠️ سجل توريداتك غير متاح بعد: يحتاج نشر قواعد " +
                    "Firestore الجديدة من المتصفح. ما حصّلته أدناه " +
                    "محسوب من طلباتك المسلّمة، ويظهر ما ورّدته " +
                    "وعجزك الدقيق فور نشر القواعد وتسجيل الإدارة " +
                    "توريداتك.",
                14f, Palette.RED))
            content.addView(warn)
        }
        val today = ReportLogic.compute(
            myOrders, remittances, false, System.currentTimeMillis())
        val month = ReportLogic.compute(
            myOrders, remittances, true, System.currentTimeMillis())
        val balance = ReportLogic.driverBalance(
            myOrders, remittances, client.uid)
        fun summaryCard(title: String, r: com.waqas.waterdelivery.data.PeriodReport) {
            val c = card()
            c.addFull(text(title, 17f, Palette.DEEP, bold = true))
            c.addFull(text(
                "سلّمت: ${r.deliveredOrders.size} طلبًا • حصّلت: " +
                    WaterLogic.formatPrice(r.collected) + " • ورّدت: " +
                    WaterLogic.formatPrice(r.remitted),
                15f, Palette.INK), 6)
            c.addFull(text(
                "رصيد الفترة/العجز: " + WaterLogic.formatPrice(r.unremitted),
                15f, if (r.unremitted > 0.001) Palette.RED
                else Palette.GREEN, bold = true), 4)
            content.addView(c)
        }
        summaryCard("اليوم – " + ReportLogic.label(
            false, System.currentTimeMillis()), today)
        summaryCard("الشهر – " + ReportLogic.label(
            true, System.currentTimeMillis()), month)
        val total = card()
        total.addFull(text("رصيدي التراكمي الكلي", 17f,
            Palette.DEEP, bold = true))
        total.addFull(text(
            "كل ما حصّلته ناقص كل ما ورّدته للإدارة: " +
                WaterLogic.formatPrice(balance),
            16f, if (balance > 0.001) Palette.RED else Palette.GREEN,
            bold = true), 6)
        if (balance > 0.001) {
            total.addFull(text(
                "هذا المبلغ بعهدتك؛ ورّده للإدارة ليُسجَّل وينقص عجزك.",
                14f, Palette.MUTED), 4)
        }
        content.addView(total)
        val logCard = card()
        logCard.addFull(text("سجل توريداتي", 17f, Palette.DEEP, bold = true))
        if (remittances.isEmpty()) {
            logCard.addFull(text("لا توريدات مسجلة بعد.",
                15f, Palette.MUTED), 6)
        }
        remittances.take(30).forEach { r ->
            logCard.addFull(text(
                "• ${formatDate(r.createdAt)}: " +
                    WaterLogic.formatPrice(r.amount) +
                    if (r.note.isNotBlank()) " (${r.note})" else "",
                14f, Palette.INK), 4)
        }
        content.addView(logCard)
    }


    // ---------- الملف الشخصي وحالة الاتصال ----------

    private fun isOnlineSwitchOn(): Boolean =
        getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE)
            .getBoolean("driver_online", false)

    private fun setOnlineSwitch(on: Boolean) {
        getSharedPreferences(PREFS_DRAFT, MODE_PRIVATE).edit()
            .putBoolean("driver_online", on).apply()
    }

    private fun onlineSwitch(): Switch = Switch(this).apply {
        text = if (isOnlineSwitchOn()) "🟢 متصل الآن – تظهر للأدمن وفي الإسناد"
            else "⚪ غير متصل – لا تظهر في الإسناد"
        textSize = 17f
        isChecked = isOnlineSwitchOn()
        setOnCheckedChangeListener { _, checked ->
            setOnlineSwitch(checked)
            runTask(action = {
                client.setPresence(checked)
                if (checked) "صرت متصلًا؛ يراك الأدمن وتظهر في الإسناد."
                else "صرت غير متصل؛ اختفيت من قائمة الإسناد."
            }, onSuccess = { refresh(false) })
        }
    }

    /** اختيار صورة البروفايل من المعرض أو الكاميرا. */
    private fun chooseProfilePhoto() {
        AlertDialog.Builder(this)
            .setTitle("صورة البروفايل")
            .setItems(arrayOf("🖼️ اختيار من المعرض", "📷 تصوير بالكاميرا")) { _, which ->
                if (which == 0) {
                    try {
                        @Suppress("DEPRECATION")
                        startActivityForResult(
                            Intent(Intent.ACTION_GET_CONTENT).apply {
                                type = "image/*"
                                addCategory(Intent.CATEGORY_OPENABLE)
                            },
                            REQUEST_PROFILE_GALLERY
                        )
                    } catch (e: Exception) {
                        profileStatus = "المعرض غير متاح في هذا الهاتف."
                        toast(profileStatus!!); render()
                    }
                } else takePhoto("profilePhoto", "")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    /** صورة مختارة: معاينة فورية وحفظ فوري إن وجد ملف المندوب. */
    private fun onProfilePhotoChosen(encoded: String) {
        harvestInputs()
        profilePhoto = encoded
        if (profile == null) {
            profileStatus = "أُرفقت الصورة؛ اضغط حفظ الملف الشخصي لتثبيتها."
            toast(profileStatus!!); render(); return
        }
        saveProfileNow("حُفظت صورة البروفايل وتظهر الآن عند الأدمن.")
    }

    private fun saveProfileNow(successMessage: String) {
        harvestInputs()
        val error = com.waqas.waterdelivery.data.ProfileLogic.validate(
            profileName, profilePhone, profileEmail, profileNationalId)
        if (error != null) {
            profileStatus = error; toast(error); render(); return
        }
        profileStatus = "جارٍ حفظ الملف الشخصي…"; render()
        executor.execute {
            try {
                client.updateMyProfile(
                    profileName.trim(), profilePhone.trim(),
                    profileEmail.trim(), profileNationalId.trim(), profilePhoto
                )
                val fetched = client.fetchMyDriverProfile()
                runOnUiThread {
                    if (fetched != null) profile = fetched
                    profileLoaded = false
                    profileStatus = "✅ $successMessage"
                    toast(successMessage); render()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    profileStatus = "تعذر الحفظ: " +
                        (e.message ?: "تحقق من الإنترنت ثم أعد المحاولة.")
                    toast(profileStatus!!); render()
                }
            }
        }
    }

    private fun renderProfilePhotoEditor(content: LinearLayout) {
        content.addFull(space(8))
        val photoView = ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(170), dp(170)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            isClickable = true
            contentDescription = "صورة البروفايل، اضغط لتغييرها"
            setOnClickListener { chooseProfilePhoto() }
        }
        if (profilePhoto.isNotBlank()) ProfileImage.loadInto(profilePhoto, photoView)
        content.addView(photoView)
        content.addFull(text(
            "اضغط على الصورة نفسها لتغييرها", 14f, Palette.MUTED,
            gravity = Gravity.CENTER), 6)
        content.addFull(primaryButton("📷 تغيير صورة البروفايل") {
            chooseProfilePhoto()
        }, 8)
        if (profilePhoto.isNotBlank()) {
            content.addFull(softButton("إزالة صورة البروفايل", Palette.RED) {
                harvestInputs(); profilePhoto = ""
                if (profile == null) {
                    profileStatus = "أُزيلت الصورة؛ اضغط حفظ الملف الشخصي."
                    render()
                } else saveProfileNow("أُزيلت صورة البروفايل وحُفظ التغيير.")
            }, 8)
        }
    }

    private fun labeledField(
        content: LinearLayout, label: String, field: EditText
    ) {
        content.addFull(text(label, 15f, Palette.DEEP, bold = true), 10)
        content.addFull(field, 4)
    }

    private fun renderProfileFields(content: LinearLayout) {
        labeledField(content, "الاسم الكامل",
            bindInput(input("اكتب اسمك الكامل"), profileName) { profileName = it })
        labeledField(content, "رقم الهوية",
            bindInput(input("اكتب رقم الهوية", numeric = true),
                profileNationalId) { profileNationalId = it })
        labeledField(content, "رقم الهاتف",
            bindInput(input("اكتب رقم الهاتف", numeric = true),
                profilePhone) { profilePhone = it })
        labeledField(content, "البريد الإلكتروني",
            bindInput(input("اكتب البريد الإلكتروني"),
                profileEmail) { profileEmail = it })
        content.addFull(text(
            "رقم الهوية وصورتك لا يظهران إلا لك وللأدمن.",
            14f, Palette.MUTED, gravity = Gravity.CENTER), 8)
    }

    private fun renderProfile(content: LinearLayout) {
        val me = profile
        if (!profileLoaded && me != null) {
            profileName = me.name
            profilePhone = me.phone
            profileEmail = me.email.ifBlank { client.email }
            profileNationalId = me.nationalId
            profilePhoto = me.photo
            profileLoaded = true
        }
        if (state == STATE_WAITING) {
            content.addFull(softButton("← رجوع") {
                showProfileWhileWaiting = false; render()
            })
        }
        content.addFull(text("ملفي الشخصي", 20f, Palette.DEEP, bold = true), 8)
        renderProfilePhotoEditor(content)
        content.addFull(space(10))
        content.addFull(onlineSwitch())
        content.addFull(
            text(
                if (isOnlineSwitchOn() && me?.isOnlineNow() == true)
                    "🟢 حالتك عند الأدمن: متصل الآن."
                else "⚪ حالتك عند الأدمن: غير متصل؛ فعّل المفتاح لتظهر في الإسناد.",
                15f,
                if (isOnlineSwitchOn()) Palette.GREEN else Palette.MUTED
            ), 6
        )
        renderProfileFields(content)
        if (profileStatus != null) content.addFull(
            text(profileStatus!!, 15f, Palette.BLUE, bold = true,
                gravity = Gravity.CENTER), 10)
        content.addFull(primaryButton("💾 حفظ الملف الشخصي") {
            saveProfileNow("حُفظ ملفك الشخصي كاملًا.")
        }, 12)
        content.addFull(space(24))
    }

    private fun renderAccount(content: LinearLayout) {
        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher)
            profile?.photo?.takeIf { it.isNotBlank() }?.let {
                ProfileImage.loadInto(it, this)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(150), dp(150)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            isClickable = true
            contentDescription = "صورة البروفايل، اضغط لتعديلها"
            setOnClickListener { tab = TAB_PROFILE; render() }
        })
        content.addFull(space(8))
        content.addFull(primaryButton("👤 تعديل ملفي الشخصي والصورة") {
            tab = TAB_PROFILE; render()
        })
        content.addFull(
            text(
                profile?.name ?: "موظف التوصيل", 20f, Palette.DEEP,
                bold = true, gravity = Gravity.CENTER
            )
        )
        content.addFull(
            text(
                "${profile?.phone ?: ""} • ${client.email}",
                15f, Palette.MUTED, gravity = Gravity.CENTER
            )
        )
        content.addFull(
            text(
                "معتمد من التحكم • طلبات نشطة: " +
                    myOrders.count {
                        it.status != WaterOrder.STATUS_DELIVERED &&
                            it.status != WaterOrder.STATUS_CANCELLED
                    } +
                    " • سُلّم: " +
                    myOrders.count { it.status == WaterOrder.STATUS_DELIVERED },
                15f, Palette.INK, gravity = Gravity.CENTER
            ), 10
        )
        val watchSwitch = Switch(this).apply {
            text = "رصد الطلبات الجاهزة ونغمة قوية عند طلب جديد"
            textSize = 16f
            isChecked = ReadyWatchService.isEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                ReadyWatchService.setEnabled(this@MainActivity, checked)
                toast(
                    if (checked) "يعمل رصد الطلبات الجاهزة في الخلفية."
                    else "توقف رصد الطلبات الجاهزة."
                )
                render()
            }
        }
        content.addFull(onlineSwitch(), 16)
        content.addFull(watchSwitch, 10)
        content.addFull(
            text(
                "موقعك الحي يُشارك أثناء التوصيل فقط من لحظة «خرج " +
                    "للتوصيل» حتى التسليم، ويراه العميل والتحكم على الخريطة.",
                14f, Palette.MUTED, gravity = Gravity.CENTER
            ), 6
        )
        if (!LocationHelper.hasPermission(this)) {
            content.addFull(softButton("السماح بإذن الموقع") {
                LocationHelper.requestPermission(this)
            }, 10)
        }
        content.addFull(primaryButton("تحديث الآن") { refresh(false) }, 16)
        content.addFull(softButton("تسجيل الخروج", Palette.RED) { signOut() }, 10)
    }

    // ---------- مساعدات ----------

    private fun statusColor(status: String): Int = when (status) {
        WaterOrder.STATUS_READY -> Palette.ORANGE
        WaterOrder.STATUS_ASSIGNED -> Palette.BLUE
        WaterOrder.STATUS_PICKED_UP -> Palette.SKY
        WaterOrder.STATUS_ON_THE_WAY -> Palette.SKY
        WaterOrder.STATUS_ARRIVED -> Palette.GREEN
        WaterOrder.STATUS_DELIVERED -> Palette.GREEN
        WaterOrder.STATUS_CANCELLED -> Palette.RED
        else -> Palette.BLUE
    }

    private fun formatEvents(eventsText: String): String =
        eventsText.lines().filter { it.isNotBlank() }.joinToString("\n") { line ->
            val time = line.substringBefore("|").toLongOrNull() ?: 0L
            val label = line.substringAfter("|", line)
            "• $label" + if (time > 0L) " – ${formatDate(time)}" else ""
        }

    private fun formatDate(millis: Long): String =
        if (millis <= 0L) "" else SimpleDateFormat("d/M/yyyy – h:mm a", Locale("ar"))
            .format(Date(millis))

    companion object {
        private const val TAB_READY = 0
        private const val TAB_MINE = 1
        private const val TAB_ACCOUNT = 2
        private const val TAB_REPORTS = 3
        private const val TAB_PROFILE = 4
        private const val STATE_LOADING = 0
        private const val STATE_SIGNED_OUT = 1
        private const val STATE_NO_PROFILE = 2
        private const val STATE_WAITING = 3
        private const val STATE_APPROVED = 4
        private const val PREFS_DRAFT = "form_draft"
        private const val REQUEST_PHOTO = 31
        private const val REQUEST_PROFILE_GALLERY = 32
    }
}
