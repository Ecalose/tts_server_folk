package com.github.jing332.tts_server_android.service.dubbing

import android.app.AlertDialog
import android.app.Dialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.IBinder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.github.jing332.common.utils.startForegroundCompat
import com.github.jing332.common.utils.toast
import com.github.jing332.database.dbm
import com.github.jing332.database.entities.systts.TtsConfigurationDTO
import com.github.jing332.tts_server_android.R
import com.github.jing332.tts_server_android.compose.MainActivity
import com.github.jing332.tts_server_android.conf.AppConfig
import com.github.jing332.tts_server_android.constant.AppConst
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 配音悬浮窗前台服务。
 *
 * 悬浮工具条按屏幕比例自适应：宽=屏宽，高=屏高*0.135（两行按钮）；
 * 折叠后为 屏宽*0.16 的小圆钮，可拖动。
 */
class DubbingFloatingService : Service() {
    companion object {
        const val NOTIFICATION_CHAN_ID = "dubbing_float"
        const val NOTIFICATION_ID = 231207

        /** 编辑器合成完成后发本地广播，刷新编号显示 */
        const val ACTION_REFRESH = "dubbing.float.refresh"

        /**
         * 长按标签编辑完成（保存/取消）后，由 MainActivity 发出，
         * 通知本服务把隐藏的悬浮窗重新显示出来。
         */
        const val ACTION_RESTORE_FLOAT = "dubbing.float.restore"

        var isRunning = false
            private set

        fun canDrawOverlays(context: Context): Boolean =
            Settings.canDrawOverlays(context)

        fun requestOverlayPermission(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }

        fun start(context: Context) {
            if (!canDrawOverlays(context)) {
                context.toast("请先授予悬浮窗权限")
                requestOverlayPermission(context)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                context.startForegroundService(Intent(context, DubbingFloatingService::class.java))
            else
                context.startService(Intent(context, DubbingFloatingService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DubbingFloatingService::class.java))
        }
    }

    private val windowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }

    // 记录悬浮窗最后停留位置，下次打开恢复
    private val floatPosPrefs by lazy {
        getSharedPreferences("dubbing_float_pos", Context.MODE_PRIVATE)
    }

    private fun saveBarPos(y: Int) =
        floatPosPrefs.edit().putInt("bar_y", y).apply()

    private fun loadBarPosY(): Int {
        // 默认贴顶（全宽工具条无法左右偏移，右上角即 y=0）
        val def = 0
        return floatPosPrefs.getInt("bar_y", def)
            .coerceIn(0, (screenH - barHeight).coerceAtLeast(0))
    }

    private fun saveBallPos(x: Int, y: Int) =
        floatPosPrefs.edit().putInt("ball_x", x).putInt("ball_y", y).apply()

    private fun loadBallPos(): Pair<Int, Int> {
        // 默认右上角：贴右(x=screenW-ballSize) + 贴顶(y=0)
        val defX = screenW - ballSize
        val defY = 0
        val x = floatPosPrefs.getInt("ball_x", defX)
            .coerceIn(0, (screenW - ballSize).coerceAtLeast(0))
        val y = floatPosPrefs.getInt("ball_y", defY)
            .coerceIn(0, (screenH - ballSize).coerceAtLeast(0))
        return x to y
    }

    private var barView: View? = null
    private var ballView: View? = null
    private var numberButton: TextView? = null
    private var copyButton: TextView? = null

    private var currentNumber = 999
    private var mediaPlayer: MediaPlayer? = null

    // 台词编辑器（悬浮弹窗）相关
    private val editorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var editorDialog: Dialog? = null
    // 台词编辑器内的行容器（供编辑发音人弹窗关闭后刷新按钮显示）
    private var rowsContainer: LinearLayout? = null
    // 进入 APP 编辑前是否正开着台词编辑器，以及当时是新建还是修改模式（用于恢复时自动重弹）
    private var editorWasOpen = false
    private var lastEditorBlank = false
    // 关闭编辑器前临时保存的草稿（每行 标签+文本），恢复重弹时还原，避免丢失未合成的输入
    private var editorDraft: List<RowData>? = null
    private var editorDraftBlank = false

    // 屏幕尺寸与比例尺寸
    private var screenW = 0
    private var screenH = 0
    private var barHeight = 0
    private var ballSize = 0
    private var btnTextPx = 14f

    private val refreshReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateNumberDisplay()
        }
    }

    // 编辑完成后把 APP 移到后台，由 MainActivity 广播通知恢复悬浮窗
    private val restoreReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            restoreFloatAfterEdit()
        }
    }

    // 编辑前悬浮窗是折叠小球还是工具条，恢复时据此还原
    private var floatWasCollapsed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        startForeground()
        AppConst.localBroadcast.registerReceiver(refreshReceiver, IntentFilter(ACTION_REFRESH))
        AppConst.localBroadcast.registerReceiver(restoreReceiver, IntentFilter(ACTION_RESTORE_FLOAT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!canDrawOverlays(this)) {
            toast("无悬浮窗权限")
            stopSelf()
            return START_NOT_STICKY
        }
        DubbingStore.ensureDirs()
        computeSizes()
        currentNumber = DubbingStore.scanCurrentNumber()
        if (barView == null && ballView == null) showBar()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        releasePlayer()
        editorScope.cancel()
        editorDialog?.dismiss()
        removeBar()
        removeBall()
        runCatching { AppConst.localBroadcast.unregisterReceiver(refreshReceiver) }
        runCatching { AppConst.localBroadcast.unregisterReceiver(restoreReceiver) }
        stopForeground(true)
        super.onDestroy()
    }

    // ---------------- 尺寸 ----------------

    private fun computeSizes() {
        val dm = resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        // 与旧脚本一致的比例：工具条高 = 屏高*0.135，折叠钮 = 屏宽*0.16
        barHeight = (screenH * 0.135f).roundToInt()
        ballSize = (screenW * 0.16f).roundToInt()
        // 按钮文字大小随工具条高度缩放，并限制上下限避免过大/过小
        btnTextPx = (barHeight * 0.135f).coerceIn(dm.density * 11f, dm.density * 22f)
    }

    // ---------------- 悬浮工具条 ----------------

    private fun newLayoutParams(w: Int, h: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = screenH / 4
        }

    private fun buttonBg(color: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = barHeight * 0.06f
    }

    private fun makeButton(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            background = buttonBg(0xE8FFFFFF.toInt())
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun showBar() {
        removeBall()
        if (barView != null) return

        val gap = (screenW * 0.006f).roundToInt().coerceAtLeast(2)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0x70000000)
            setPadding(gap, gap, gap, gap)
        }

        // 左侧拖动条（上下拖动整个工具条）
        val dragHandle = TextView(this).apply {
            text = "⋮"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx * 1.2f)
            setBackgroundColor(0x40FFFFFF)
        }
        root.addView(
            dragHandle,
            LinearLayout.LayoutParams((screenW * 0.035f).roundToInt(), LinearLayout.LayoutParams.MATCH_PARENT)
        )

        fun column(top: TextView, bottom: TextView, weight: Float = 1f) {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val lpBtn = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { setMargins(gap, gap, gap, gap) }
            col.addView(top, lpBtn)
            col.addView(bottom, LinearLayout.LayoutParams(lpBtn))
            root.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight))
        }

        numberButton = makeButton(numberText()) { playCurrent() }
        copyButton = makeButton(copyText()) { toggleAutoCopy() }

        column(
            makeButton("隐藏") { collapse() },
            makeButton("其他") { showOtherMenu() }
        )
        column(
            makeButton("←") { changeNumber(+1) },
            makeButton("退出") { exitService() }
        )
        column(
            makeButton("跳转") { showJumpDialog() },
            makeButton("切割") { showSplitDialog() }
        )
        column(numberButton!!, copyButton!!, 1.2f)
        column(
            makeButton("→") { changeNumber(-1) },
            makeButton("新建") { openEditor(blank = true, silent = true) }
        )
        var prefixBtn: TextView? = null
        prefixBtn =
            makeButton(DubbingStore.folderPrefix) { showPrefixDialog(prefixBtn!!) }
        column(
            prefixBtn,
            makeButton("修改") { openEditor(blank = false, silent = false) }
        )

        val params = newLayoutParams(WindowManager.LayoutParams.MATCH_PARENT, barHeight)
        params.y = loadBarPosY()
        attachVerticalDrag(dragHandle, params) { root }
        runCatching {
            windowManager.addView(root, params)
            barView = root
        }.onFailure { toast("悬浮窗创建失败: ${it.message}") }
    }

    private fun removeBar() {
        barView?.let { runCatching { windowManager.removeView(it) } }
        barView = null
        numberButton = null
        copyButton = null
    }

    /** 拖动条只上下移动工具条，且不超出屏幕 */
    private fun attachVerticalDrag(
        handle: View,
        params: WindowManager.LayoutParams,
        viewProvider: () -> View,
    ) {
        var downY = 0f
        var startY = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = e.rawY
                    startY = params.y
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    params.y = (startY + (e.rawY - downY)).roundToInt()
                        .coerceIn(0, (screenH - barHeight).coerceAtLeast(0))
                    runCatching { windowManager.updateViewLayout(viewProvider(), params) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    saveBarPos(params.y)
                    true
                }

                else -> true
            }
        }
    }

    // ---------------- 折叠小球 ----------------

    private fun collapse() {
        removeBar()
        if (ballView != null) return

        val ball = TextView(this).apply {
            text = "配\n$currentNumberStr"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_PX, ballSize * 0.22f)
            background = GradientDrawable().apply {
                setColor(0xD0FFFFFF.toInt())
                cornerRadius = ballSize / 2f
                setStroke(2, 0x70000000)
            }
        }

        val (bx, by) = loadBallPos()
        val params = newLayoutParams(ballSize, ballSize).apply {
            x = bx
            y = by
        }

        // 可自由拖动；位移很小视为点击 → 展开
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        ball.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    params.x = (startX + dx).roundToInt().coerceIn(0, screenW - ballSize)
                    params.y = (startY + dy).roundToInt().coerceIn(0, screenH - ballSize)
                    runCatching { windowManager.updateViewLayout(ball, params) }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) showBar() else saveBallPos(params.x, params.y)
                    true
                }

                else -> true
            }
        }

        runCatching {
            windowManager.addView(ball, params)
            ballView = ball
        }
    }

    private fun removeBall() {
        ballView?.let { runCatching { windowManager.removeView(it) } }
        ballView = null
    }

    // ---------------- 功能 ----------------

    private val currentNumberStr: String get() = DubbingStore.formatNumber(currentNumber)

    private fun numberText() = "📢$currentNumberStr"
    private fun copyText() = if (AppConfig.isDubbingAutoCopyEnabled.value) "复制:开" else "复制:关"

    private fun updateNumberDisplay() {
        numberButton?.text = numberText()
        (ballView as? TextView)?.text = "配\n$currentNumberStr"
    }

    private fun toggleAutoCopy() {
        AppConfig.isDubbingAutoCopyEnabled.value = !AppConfig.isDubbingAutoCopyEnabled.value
        copyButton?.text = copyText()
    }

    private fun changeNumber(delta: Int) {
        currentNumber = (currentNumber + delta).coerceIn(0, 999)
        updateNumberDisplay()
        playCurrent()
    }

    private fun playCurrent() {
        val file = DubbingStore.audioFile(currentNumber)
        if (file == null) {
            toast("$currentNumberStr 无音频")
            return
        }
        playFile(file)
    }

    private fun releasePlayer() {
        mediaPlayer?.let { runCatching { it.release() } }
        mediaPlayer = null
    }

    // 试听进行中标记，避免连点并发合成互相干扰
    private var isAuditioning = false

    // 单行合成进行中标记
    private var isRowSynthesizing = false

    // 编辑器每行稳定 id（单调递增，避免增删行导致缓存错位），用于缓存目录命名
    private var nextRowId = 0

    /** 试听某个配置：用传入的文本（当前输入框里的台词）合成并播放 */
    private fun playAudition(configId: Long, text: String) {
        if (isAuditioning) {
            toast("试听中…")
            return
        }
        // 优先用当前输入框里的文本；为空时回退到 APP 内部试听文本，避免合成空文本
        val useText = text.ifBlank { AppConfig.testSampleText.value }
        isAuditioning = true
        val outFile = File(cacheDir, "dubbing_audition_tmp.wav")
        editorScope.launch(Dispatchers.IO) {
            val err = DubbingSynthesizer.auditionToFile(configId, text, outFile)
            withContext(Dispatchers.Main) {
                isAuditioning = false
                if (err != null) {
                    toast(err)
                    return@withContext
                }
                playFile(outFile)
            }
        }
    }

    /** 播放任意 wav 文件（释放上一个播放器） */
    private fun playFile(file: File) {
        releasePlayer()
        runCatching {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener { it.start() }
                setOnCompletionListener { releasePlayer() }
                setOnErrorListener { _, _, _ -> releasePlayer(); true }
                prepareAsync()
            }
        }.onFailure {
            releasePlayer()
            toast("播放失败: ${it.message}")
        }
    }

    /** 合成单行到缓存（追加新版本），完成后回调新版本号（失败回调 null） */
    private fun synthRowToCache(rowId: Int, tag: String?, text: String, onDone: (Int?) -> Unit) {
        val tmp = File(cacheDir, "dubbing_row_tmp_$rowId.wav")
        editorScope.launch(Dispatchers.IO) {
            val err = DubbingSynthesizer.synthesizeLine(DubbingStore.Line(tag, text), tmp)
            withContext(Dispatchers.Main) {
                if (err != null) {
                    toast(err)
                    onDone(null)
                    return@withContext
                }
                val v = DubbingStore.addLineCacheVersion(currentNumber, rowId, tmp)
                onDone(v)
            }
        }
    }

    /**
     * 长按合成按钮：弹出该行的历史合成版本。
     * 点条目文字 = 选定该版本（回调）并关闭弹窗；点右侧「播放」= 仅试听，不选定不关闭。
     */
    private fun showHistoryDialog(versions: List<Int>, rowId: Int, onPick: (Int) -> Unit) {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val dp = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (4 * dp).toInt())
        }
        val dialog = dialogBuilder()
            .setTitle("选择合成历史")
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton("取消", null)
            .create()
        versions.forEach { v ->
            val f = DubbingStore.lineCacheFile(currentNumber, rowId, v)
            val time = if (f.exists()) fmt.format(Date(f.lastModified())) else ""
            val itemRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val label = TextView(this).apply {
                text = "第 ${v + 1} 次" + if (time.isNotEmpty()) "  ($time)" else ""
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(Color.BLACK)
                setPadding((4 * dp).toInt(), (12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    onPick(v)
                }
            }
            val playBtn = TextView(this).apply {
                text = "▶ 播放"
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF1565C0.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                setOnClickListener {
                    if (f.exists()) playFile(f) else toast("缓存不存在")
                }
            }
            itemRow.addView(
                label,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            itemRow.addView(
                playBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            container.addView(itemRow)
        }
        dialog.showAsOverlay()
    }

    private fun openEditor(blank: Boolean, silent: Boolean = false) {
        // 弹出编辑器弹窗的同时，播放当前编号对应的 wav（新建常无音频则静默跳过）
        if (silent) {
            DubbingStore.audioFile(currentNumber)?.let { playFile(it) }
        } else {
            playCurrent()
        }
        showEditor(blank)
    }

    /**
     * 台词编辑器：以 TYPE_APPLICATION_OVERLAY 悬浮弹窗呈现（非独立界面），
     * 叠在视频编辑器之上，不会切换前台应用。每行 = [发音人按钮] + [文本框]，可增删。
     */
    private fun showEditor(blank: Boolean) {
        lastEditorBlank = blank
        if (editorDialog?.isShowing == true) return
        editorScope.launch(Dispatchers.IO) {
            // 加载可用发音人：仅显示已启用的配置（避免重复/未启用项）
            // tag = 真正的标签 speechRule.tag（稳定身份，用于合成定位）；name = 展示用 "标签 (名字)"
            // 按 tag 去重，重复时保留第一个。
            val voices = mutableListOf(VoiceItem("", "默认", null, ""))
            val seenTags = mutableSetOf<String>()
            runCatching {
                dbm.systemTtsV2.getAllGroupWithTts().forEach { group ->
                    group.list.forEach { tts ->
                        if (tts.isEnabled && tts.config is TtsConfigurationDTO) {
                            val realTag = tts.ttsConfig.speechRule.tag
                            val dn = if (tts.displayName.isBlank()) "未命名" else tts.displayName
                            // 标签优先；无标签配置退化为用 displayName 作为 key
                            val key = if (realTag.isBlank()) dn else realTag
                            if (seenTags.add(key)) {
                                val name = if (realTag.isBlank()) dn else "$realTag ($dn)"
                                voices.add(VoiceItem(key, name, tts.id, dn))
                            }
                        }
                    }
                }
            }
            // 载入已有台词（修改模式）。若是从长按配置编辑返回、且关闭前暂存了草稿，
            // 且模式一致（同为新建/同为修改），则优先用草稿还原用户未保存的输入。
            val existing = if (editorDraft != null && editorDraftBlank == blank &&
                editorDraft!!.any { it.text.isNotBlank() }
            ) {
                val draft = editorDraft!!
                editorDraft = null
                draft.map { DubbingStore.Line(it.tag, it.text) }
            } else {
                editorDraft = null
                if (blank) emptyList() else DubbingStore.loadLines(currentNumber)
            }
            // 已启用配置按标签自然排序（数字从小到大），"默认"始终置顶
            val ordered = mutableListOf(voices.first())
            ordered.addAll(voices.drop(1).sortedWith(voiceTagComparator))
            val inheritedTag = computeInheritedTag(currentNumber, ordered)
            withContext(Dispatchers.Main) {
                // 最近标签的搜索改到「选标签」弹窗内部异步进行，避免弹窗前卡顿
                buildEditorDialog(ordered, currentNumber, existing, inheritedTag)
            }
        }
    }

    /**
     * 计算该编号台词编辑器的默认发音人标签（用于无标签的行 / 空编辑器）。
     *
     * 逻辑：向「数字更大」（已配音、更早配过）方向最多找 40 个 txt，
     * 取最近一个有标签的作为默认发音人（一个人连续讲话时自动沿用之前的发音人）；
     * 连续 40 个都无标签才回退到「旁白/默认」（返回 null，UI 上即显示「默认」）。
     * 找到的标签若已不在启用发音人列表中则忽略，继续回退到旁白。
     */
    private fun computeInheritedTag(
        number: Int,
        voices: List<VoiceItem>,
    ): String? {
        return DubbingStore.findForwardTag(DubbingStore.folderPrefix, number, 40)
            ?.takeIf { t -> voices.any { it.tag == t } }
    }

    private data class VoiceItem(
        val tag: String,
        val name: String,
        // 对应 SystemTtsV2.id，用于试听；"默认"项为 null
        val configId: Long? = null,
        // 纯显示名（不含标签前缀），用于按钮第二行
        val displayName: String = "",
    )

    /** 编辑器每一行的状态：发音人标签、选定的历史版本、稳定 id、对应的文本框 */
    private data class RowState(
        var tag: String?,
        var version: Int?,
        val id: Int,
        val editText: EditText,
        // 行内"发音人按钮"引用，供快速设置最近标签时刷新显示
        var voiceBtn: LinearLayout? = null,
    )

    /** 保存前在主线程收集的行数据（避免在工作线程读取 View） */
    private data class RowData(
        val tag: String?,
        val text: String,
        val id: Int,
        val version: Int?,
    )

    // 标签自然排序比较器：先按非数字前缀（性别+年龄段），再按末尾数字从小到大
    private val voiceTagComparator = compareBy<VoiceItem>(
        { it.tag.replace(Regex("\\d+$"), "") },
        { it.tag.takeLastWhile { c -> c.isDigit() }.toIntOrNull() ?: Int.MAX_VALUE },
        { it.tag }
    )

    // 选标签弹窗的预设搜索关键词（性别 + 年龄段）
    private val presetVoiceKeywords = listOf(
        "男童", "少年", "男青年", "男中年", "男老年",
        "女童", "少女", "女青年", "女中年", "女老年"
    )

    /**
     * 选标签弹窗：顶部搜索框 + 预设关键词芯片 + 列表。
     * 立即显示已启用配置；最近标签（相邻序号 txt 提取）在弹窗内异步加载后插到最前。
     * 始终保留"默认"项；其余按 标签/名字 模糊匹配（不区分大小写）。
     */
    private fun showVoicePicker(
        baseVoices: List<VoiceItem>,
        currentTag: String?,
        currentNumber: Int,
        getAuditionText: () -> String,
        onPick: (VoiceItem) -> Unit,
    ) {
        val ctx = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Light_Dialog)
        val dialog = Dialog(ctx)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val dp = resources.displayMetrics.density

        // 关键：每次打开编辑器都把行 id 计数器归零，并按"行序号"分配（0,1,2…）。
        // 这样同一个序号 NNN 每次打开都映射到相同的 row0/row1/row2 缓存目录，
        // 之前合成的音频才不会被当成"新的行"而查不到。新增行接着往后排（3,4…）。
        nextRowId = 0

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
        }

        root.addView(TextView(this).apply {
            text = "选择发音人"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.BLACK)
            setPadding(0, 0, 0, (6 * dp).toInt())
        })

        val searchEt = EditText(this).apply {
            hint = "搜索标签 / 名字"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.BLACK)
            setSingleLine(true)
            setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
        }
        root.addView(searchEt)

        // 列表 + 适配器（需在 applyFilter 之前定义）
        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (screenH * 0.55f).roundToInt()
            )
        }
        root.addView(listView)

        // 实际展示用的完整列表（含后续异步插入的最近标签）
        val fullList = baseVoices.toMutableList()

        val adapter = object : ArrayAdapter<VoiceItem>(
            this, 0, mutableListOf()
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val item = getItem(position) ?: return TextView(this@DubbingFloatingService)
                val row = LinearLayout(this@DubbingFloatingService).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        (4 * dp).toInt(), (6 * dp).toInt(),
                        (4 * dp).toInt(), (6 * dp).toInt()
                    )
                }
                // 名称（点击=选择该发音人）
                val nameTv = TextView(this@DubbingFloatingService).apply {
                    text = item.name
                    setTextColor(Color.BLACK)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                    setOnClickListener {
                        onPick(item)
                        dialog.dismiss()
                    }
                }
                row.addView(nameTv)
                // 右侧试听按钮（仅真实配置有，默认项无）
                val cid = item.configId
                if (cid != null) {
                    val audBtn = TextView(this@DubbingFloatingService).apply {
                        text = "试听"
                        setTextColor(Color.WHITE)
                        setBackgroundColor(0xFF3F7DFF.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setPadding(
                            (12 * dp).toInt(), (4 * dp).toInt(),
                            (12 * dp).toInt(), (4 * dp).toInt()
                        )
                        val lp = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        lp.setMargins((8 * dp).toInt(), 0, 0, 0)
                        layoutParams = lp
                        setOnClickListener { playAudition(cid, getAuditionText()) }
                    }
                    row.addView(audBtn)
                }
                return row
            }
        }
        listView.adapter = adapter

        // 过滤：始终保留"默认"(tag="")，其余按 标签/名字 模糊匹配
        fun applyFilter(q: String) {
            val query = q.trim().lowercase()
            val filtered = fullList.filter {
                it.tag == "" || query.isBlank() ||
                    it.tag.lowercase().contains(query) ||
                    it.name.lowercase().contains(query)
            }
            adapter.clear()
            adapter.addAll(filtered)
            adapter.notifyDataSetChanged()
        }

        // 预设关键词（横向滚动），点按即筛选
        val chipsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chipsScroll = HorizontalScrollView(this).apply {
            addView(chipsRow)
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        presetVoiceKeywords.forEach { kw ->
            val chip = TextView(this).apply {
                text = kw
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF3F7DFF.toInt())
                setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 0, (6 * dp).toInt(), 0)
                layoutParams = lp
                setOnClickListener {
                    searchEt.setText(kw)
                    searchEt.setSelection(kw.length)
                    applyFilter(kw)
                }
            }
            chipsRow.addView(chip)
        }
        root.addView(chipsScroll)

        searchEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {
                applyFilter(s?.toString() ?: "")
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        applyFilter("")
        // 始终从最上面开始显示，不跳转到当前已选标签的位置
        listView.setSelection(0)

        // 弹窗已显示；在弹窗内异步搜索相邻序号 txt 的最近标签，加载完成后插到最前
        editorScope.launch(Dispatchers.IO) {
            val recent = DubbingStore.loadRecentTags(currentNumber, 10)
                .mapNotNull { tag -> baseVoices.firstOrNull { it.tag == tag } }
                .sortedWith(voiceTagComparator)
            if (recent.isNotEmpty()) {
                val combined = mutableListOf<VoiceItem>().apply {
                    addAll(baseVoices.take(1)) // "默认" 始终置顶
                    addAll(recent)              // 最近使用过的标签（按标签排序）
                    addAll(baseVoices.drop(1).filter { v -> recent.none { it.tag == v.tag } })
                }
                withContext(Dispatchers.Main) {
                    if (!dialog.isShowing) return@withContext
                    fullList.clear()
                    fullList.addAll(combined)
                    applyFilter(searchEt.text?.toString() ?: "")
                }
            }
        }

        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            // 与编辑器弹窗对齐：贴顶 + 下移 2% 屏高，弹出时起始位置一致，不突兀
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            setLayout(
                (screenW * 0.94f).roundToInt(),
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            attributes = attributes.apply { y = (screenH * 0.02f).roundToInt() }
            setType(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            )
        }
        dialog.show()
    }

    /**
     * 构建台词编辑器弹窗。
     *
     * 注意：这里刻意**不再**用参数遮蔽字段 [currentNumber]，而是直接读写字段。
     * 因为「删除」按钮支持在弹窗不关闭的情况下连续切换到上一个编号，
     * 编辑器内的合成/缓存/保存都必须跟着当前编号走；
     * 且 showHistoryDialog、synthRowToCache 等成员函数本来就读字段，两者必须一致。
     */
    private fun buildEditorDialog(
        voices: List<VoiceItem>,
        initialNumber: Int,
        existing: List<DubbingStore.Line>,
        // 本序号无预设标签时，从更大序号 txt 继承来的默认发音人标签（可为 null）
        inheritedTag: String? = null,
    ) {
        currentNumber = initialNumber
        val ctx = ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Light_Dialog)
        val dialog = Dialog(ctx)
        editorDialog = dialog
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val dp = resources.displayMetrics.density

        // 关键：每次打开编辑器都把行 id 计数器归零，并按"行序号"分配（0,1,2…）。
        // 这样同一个序号 NNN 每次打开都映射到相同的 row0/row1/row2 缓存目录，
        // 之前合成的音频才不会被当成"新的行"而查不到。新增行接着往后排（3,4…）。
        nextRowId = 0

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFFAFAFA.toInt())
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
        }

        // 标题栏（可拖动）
        val titleBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFE0E0E0.toInt())
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        }
        val titleText = TextView(this).apply {
            text = "配音 $currentNumberStr"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.BLACK)
        }

        // 行容器
        val rowsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        this@DubbingFloatingService.rowsContainer = rowsContainer
        // 台词区用 weight 占据剩余空间：输入法弹出把窗口压缩时，
        // 优先压缩台词区，底部"保存并合成"按钮始终可见
        val scroll = ScrollView(this).apply {
            addView(rowsContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        fun newRow(voiceTag: String?, text: String) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            }
            val et = EditText(this).apply {
                setText(text)
                hint = "第 ${rowsContainer.childCount + 1} 行台词"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(Color.BLACK)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setSingleLine(false)
                maxLines = 4
                setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
            }
            val rowId = nextRowId++
            val state = RowState(voiceTag, null, rowId, et)
            // 每行超出宽度不换行、直接裁掉（不显示省略号，省出省略号占的那一格）。
            // 内边距压到 2dp，最大化文字可用宽度、减少两侧空白。
            val voiceBtn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(0xFFEEEEEE.toInt())
                setPadding((2 * dp).toInt(), (2 * dp).toInt(), (2 * dp).toInt(), (2 * dp).toInt())
            }
            val tvTag = TextView(this).apply {
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = null
                gravity = Gravity.CENTER
            }
            val tvName = TextView(this).apply {
                setTextColor(Color.DKGRAY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = null
                gravity = Gravity.CENTER
            }
            voiceBtn.addView(tvTag)
            voiceBtn.addView(tvName)
            state.voiceBtn = voiceBtn
            fun applyVoiceLabel(item: VoiceItem?) {
                tvTag.text = item?.tag?.takeIf { it.isNotBlank() } ?: "默认"
                tvName.text = item?.displayName ?: ""
            }
            applyVoiceLabel(voices.firstOrNull { it.tag == voiceTag })
            voiceBtn.setOnClickListener {
                val cur = state.tag
                showVoicePicker(voices, cur, currentNumber, { et.text.toString() }) { picked ->
                    state.tag = picked.tag
                    // 换了发音人，历史缓存对应的是旧发音人，重置选定版本
                    state.version = null
                    applyVoiceLabel(picked)
                }
            }
            // 长按「选择标签」按钮：先把整个悬浮窗（工具条 + 折叠小球）隐藏，
            // 再把 APP 提到前台打开该标签对应发音人配置（SystemTtsV2）的编辑界面。
            // 编辑保存/取消后由 MainActivity 把 APP 移回后台，并广播通知本服务恢复悬浮窗。
            // 无对应配置（如默认项）则不响应。
            voiceBtn.setOnLongClickListener {
                val cur = state.tag
                val item = voices.firstOrNull { it.tag == cur }
                val cid = item?.configId
                if (cid == null) {
                    toast("该标签没有可编辑的发音人配置")
                    return@setOnLongClickListener true
                }
                // 记录编辑前的显示状态，恢复时还原（bar 或 ball）
                hideFloatForEdit()
                val intent = Intent(this@DubbingFloatingService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_TTS_EDIT_ID, cid)
                }
                runCatching { startActivity(intent) }.onFailure {
                    toast("无法打开编辑界面: ${it.message}")
                    restoreFloatAfterEdit()
                }
                true
            }
            // 合成按钮：短按=合成当前文本并缓存+朗读（重按重合成）；长按=选择历史版本
            val synthBtn = TextView(this).apply {
                this.text = "合成"
                setTextColor(Color.WHITE)
                setBackgroundColor(0xFF33691E.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
                setOnClickListener {
                    val txt = et.text.toString().trim()
                    if (txt.isEmpty()) {
                        toast("请输入文本")
                        return@setOnClickListener
                    }
                    if (isRowSynthesizing) {
                        toast("合成中…")
                        return@setOnClickListener
                    }
                    isRowSynthesizing = true
                    isEnabled = false
                    this.text = "合成中"
                    synthRowToCache(rowId, state.tag, txt) { v ->
                        isRowSynthesizing = false
                        isEnabled = true
                        this.text = "合成"
                        if (v != null) {
                            state.version = v
                            val f = DubbingStore.lineCacheFileByVersion(currentNumber, rowId, v)
                            if (f != null) playFile(f)
                        }
                    }
                }
                setOnLongClickListener {
                    val versions = DubbingStore.lineCacheVersions(currentNumber, rowId)
                    if (versions.isEmpty()) {
                        toast("暂无合成历史")
                        return@setOnLongClickListener true
                    }
                    showHistoryDialog(versions, rowId) { chosen ->
                        state.version = chosen
                        val f = DubbingStore.lineCacheFileByVersion(currentNumber, rowId, chosen)
                        if (f != null) playFile(f)
                    }
                    true
                }
            }
            row.tag = state
            val del = TextView(this).apply {
                setText("✕")
                setTextColor(Color.RED)
                gravity = Gravity.CENTER
                setPadding((10 * dp).toInt(), 0, (6 * dp).toInt(), 0)
                setOnClickListener {
                    rowsContainer.removeView(row)
                    if (rowsContainer.childCount == 0) newRow(null, "")
                }
            }
            row.addView(
                voiceBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(
                synthBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
            )
            row.addView(
                et,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2.2f)
            )
            row.addView(
                del,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            rowsContainer.addView(row)
        }

        /**
         * 弹窗不关闭，原地切换到当前 [currentNumber] 的台词（用于删除后加载下一个、
         * 或标题栏箭头切换序号）。必须定义在 [fillRows] 之后、[makeTitleArrow] 之前，
         * 因为 Kotlin 局部函数按源码顺序可见，互相引用需满足依赖顺序。
         */

        /** 按 [lines] 重建所有行；行 id 重新从 0 排，与该编号的缓存目录 row0/row1… 对应 */
        fun fillRows(lines: List<DubbingStore.Line>, inherit: String?) {
            rowsContainer.removeAllViews()
            nextRowId = 0
            if (lines.isEmpty()) newRow(inherit, "")
            else lines.forEach {
                newRow(it.tag?.takeIf { t -> t.isNotBlank() } ?: inherit, it.text)
            }
        }

        /** 给指定行设置发音人标签并刷新其发音人按钮显示（用于"最近标签"快捷按钮） */
        fun applyTagToRow(row: LinearLayout, tag: String?) {
            val st = row.tag as? RowState ?: return
            st.tag = tag
            // 换了发音人，历史缓存对应的是旧发音人，重置选定版本
            st.version = null
            val item = voices.firstOrNull { it.tag == tag }
            val vb = st.voiceBtn
            val tvTag = vb?.getChildAt(0) as? TextView
            val tvName = vb?.getChildAt(1) as? TextView
            tvTag?.text = item?.tag?.takeIf { it.isNotBlank() } ?: "默认"
            tvName?.text = item?.displayName ?: ""
        }

        /**
         * 弹窗不关闭，原地切换到当前 [currentNumber] 的台词（用于删除后加载下一个、
         * 或标题栏箭头切换序号）。定义在 [fillRows] 之后、[makeTitleArrow] 之前，
         * 以满足 Kotlin 局部函数源码顺序可见的约束。
         */
        fun reloadCurrentNumber(playIfHasAudio: Boolean = false) {
            // 在主线程捕获编号，连点删除时才能靠它判断结果是否已过期
            val n = currentNumber
            titleText.text = "配音 $currentNumberStr（载入中…）"
            editorScope.launch(Dispatchers.IO) {
                val lines = DubbingStore.loadLines(n)
                val inherit = computeInheritedTag(n, voices)
                withContext(Dispatchers.Main) {
                    // 载入期间用户可能又点了删除，编号已变则放弃这次结果
                    if (n != currentNumber) return@withContext
                    fillRows(lines, inherit)
                    titleText.text = "配音 $currentNumberStr"
                    // 载入完成后，若要求且当前序号有音频则后台播放（无音频时 playCurrent 内部会提示）
                    if (playIfHasAudio) playCurrent()
                }
            }
        }

        // 序号左右切换：← = 序号+1（数字更大 / 已配过的），→ = 序号-1（下一个待配），
        // 与悬浮工具条一致。点击后原地载入新序号的台词，弹窗不关闭。
        fun makeTitleArrow(glyph: String, delta: Int) = TextView(this).apply {
            text = glyph
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
            setOnClickListener {
                val n = (currentNumber + delta).coerceIn(0, 999)
                if (n != currentNumber) {
                    currentNumber = n
                    updateNumberDisplay()
                    reloadCurrentNumber(playIfHasAudio = true)
                }
            }
        }
        val prevNumBtn = makeTitleArrow("←", +1)
        val nextNumBtn = makeTitleArrow("→", -1)
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
            setOnClickListener { dialog.dismiss() }
        }
        titleBar.addView(
            titleText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleBar.addView(prevNumBtn)
        titleBar.addView(nextNumBtn)
        titleBar.addView(closeBtn)

        // 行的默认标签：本行有标签用本行的，否则用继承的（一个人连续讲话时自动沿用之前的发音人）
        fillRows(existing, inheritedTag)

        val addBtn = TextView(this).apply {
            text = "+ 添加一行"
            setTextColor(Color.BLUE)
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
            setOnClickListener {
                val prevTag = if (rowsContainer.childCount > 0) {
                    val r = rowsContainer.getChildAt(rowsContainer.childCount - 1) as LinearLayout
                    (r.tag as RowState).tag
                } else null
                newRow(prevTag, "")
            }
        }

        // ===== 最近标签快捷区：弹窗下方直接展示最近使用过的标签按钮（3 个一排，共 3 排），
        // 不点"选择标签"即可快速给某行指定常用发音人。标签异步加载，晚一点刷新出来也可以。 =====
        val recentTagsRef = mutableListOf<String>()
        var isRecentSynthesizing = false
        val recentTitle = TextView(this).apply {
            text = "最近标签"
            setTextColor(Color.DKGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        }
        val recentGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        /** 用 [tags] 重建最近标签按钮（3 列布局） */
        fun rebuildRecentButtons(tags: List<String>) {
            recentGrid.removeAllViews()
            if (tags.isEmpty()) {
                recentTitle.visibility = View.GONE
                return
            }
            recentTitle.visibility = View.VISIBLE
            tags.forEachIndexed { index, tag ->
                // 每 3 个换一排
                val rowIndex = index / 3
                var rowLayout = recentGrid.getChildAt(rowIndex) as? LinearLayout
                if (rowLayout == null) {
                    rowLayout = LinearLayout(this@DubbingFloatingService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, (1 * dp).toInt(), 0, 0)
                    }
                    recentGrid.addView(rowLayout)
                }
                val item = voices.firstOrNull { it.tag == tag }
                val label = item?.name ?: tag
                val btn = TextView(this@DubbingFloatingService).apply {
                    text = label
                    setTextColor(Color.BLACK)
                    setBackgroundColor(0xFFECEFF1.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    gravity = Gravity.CENTER
                    setPadding((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (2 * dp).toInt())
                    setOnClickListener {
                        // 最近标签始终作用于当前最后一行（目标行），由"+"按钮负责新增行，
                        // 避免只有一行且已填文本时误新建第二行导致第一行无法被修改。
                        val last = if (rowsContainer.childCount > 0)
                            rowsContainer.getChildAt(rowsContainer.childCount - 1) as LinearLayout
                        else null
                        if (last != null) {
                            applyTagToRow(last, tag)
                        } else {
                            newRow(tag, "")
                        }
                    }
                    setOnLongClickListener {
                        // 长按 = 用该标签合成并试听最后一行输入框里的文本
                        if (isRecentSynthesizing) {
                            toast("合成中…")
                            return@setOnLongClickListener true
                        }
                        val last = if (rowsContainer.childCount > 0)
                            rowsContainer.getChildAt(rowsContainer.childCount - 1) as? LinearLayout
                        else null
                        val st = last?.tag as? RowState
                        val txt = st?.editText?.text.toString().trim()
                        if (txt.isEmpty()) {
                            toast("请输入文本")
                            return@setOnLongClickListener true
                        }
                        isRecentSynthesizing = true
                        val rid = st!!.id
                        synthRowToCache(rid, tag, txt) { v ->
                            isRecentSynthesizing = false
                            if (v != null) {
                                val f = DubbingStore.lineCacheFileByVersion(currentNumber, rid, v)
                                if (f != null) playFile(f)
                                toast("合成完成并试听")
                            }
                        }
                        true
                    }
                }
                rowLayout.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { setMargins((2 * dp).toInt(), 0, (2 * dp).toInt(), 0) }
                )
            }
        }
        // 先放标题 + 空网格（占位），异步加载完成后重建
        recentGrid.addView(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL })
        // 异步搜索最近标签（最多取 9 个用于显示），加载完再刷新按钮
        editorScope.launch(Dispatchers.IO) {
            val tags = DubbingStore.loadRecentTags(currentNumber, 10)
                .filter { t -> voices.any { it.tag == t } }  // 只保留仍在启用列表中的标签
                .take(9)
            withContext(Dispatchers.Main) {
                recentTagsRef.clear()
                recentTagsRef.addAll(tags)
                rebuildRecentButtons(tags)
            }
        }

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        // 勾选框：勾选后"删除"只删 wav/mp3（保留 txt，方便重新合成），不勾则删除全部产物
        val onlyWavChk = CheckBox(this).apply {
            text = "只删wav"
            setTextColor(Color.DKGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isChecked = true
        }
        // 删除：清掉当前编号的 txt + wav/mp3 + 行缓存，然后不关弹窗、直接载入下一个编号。
        // 配音是倒序进行的（999→998→…），所以"下一个"是编号减 1，便于连续清理无用片段。
        // 注意：下一个编号即使没有文件（空号）也要照常加载一个空编辑器，绝不能"遇空跳过"，
        // 否则连续空号会让序号错位、与文件对不上。当前实现固定减 1、无条件 reloadCurrentNumber 已保证这一点。
        val deleteBtn = TextView(this).apply {
            text = "删除"
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0xFFB71C1C.toInt())
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
            setOnClickListener {
                val n = currentNumber
                val label = DubbingStore.formatNumber(n)
                // 要删的 wav 可能正在播放，先释放播放器，否则文件句柄占用会导致删除失败
                releasePlayer()
                val removed = if (onlyWavChk.isChecked) {
                    DubbingStore.deleteWavOnly(n)
                } else {
                    DubbingStore.deleteNumber(n)
                }
                currentNumber = (n - 1).coerceAtLeast(0)
                updateNumberDisplay()
                AppConst.localBroadcast.sendBroadcast(Intent(ACTION_REFRESH))
                toast(
                    if (removed)
                        if (onlyWavChk.isChecked) "已删除 $label 音频 → 载入 $currentNumberStr"
                        else "已删除 $label → 载入 $currentNumberStr"
                    else "$label 无文件 → 载入 $currentNumberStr"
                )
                reloadCurrentNumber(playIfHasAudio = true)
            }
        }
        val saveBtn = TextView(this).apply {
            text = "保存并合成"
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0xFF33691E.toInt())
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
        }
        val resynthBtn = TextView(this).apply {
            text = "重新合成"
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(0xFFE65100.toInt())
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
        }

        /**
         * 保存并输出 NNN.wav。
         * [forceResynth] = false：优先用选定版本/最新缓存拼接，缺缓存的行才现场合成；
         * [forceResynth] = true：无视缓存，每行都重新合成（结果也写入历史缓存）。
         */
        fun doSaveAndSynth(forceResynth: Boolean) {
            // 主线程先收集每行文本与选定版本（避免在工作线程读 View）
            val rowsData = mutableListOf<RowData>()
            for (i in 0 until rowsContainer.childCount) {
                val r = rowsContainer.getChildAt(i) as LinearLayout
                val st = r.tag as RowState
                val t = st.editText.text.toString().trim()
                if (t.isNotEmpty())
                    rowsData.add(
                        RowData(
                            st.tag?.takeIf { it.isNotBlank() },
                            t,
                            st.id,
                            st.version
                        )
                    )
            }
            if (rowsData.isEmpty()) {
                toast("请输入台词")
                return
            }
            saveBtn.isEnabled = false
            resynthBtn.isEnabled = false
            if (forceResynth) resynthBtn.text = "合成中…" else saveBtn.text = "合成中…"
            editorScope.launch(Dispatchers.IO) {
                val audioFiles = mutableListOf<File>()
                var firstError: String? = null
                for (rd in rowsData) {
                    var file: File? = null
                    if (!forceResynth) {
                        // 长按选过历史 → 用选定版本；否则用最新缓存
                        val selectedVersion = rd.version
                            ?: DubbingStore.lineLatestVersion(currentNumber, rd.id)
                        file = selectedVersion?.let { v ->
                            DubbingStore.lineCacheFileByVersion(currentNumber, rd.id, v)
                        }
                    }
                    if (file == null) {
                        // 重新合成 / 缺少缓存 → 现场合成并写入缓存
                        val tmp = File(cacheDir, "dubbing_save_tmp.wav")
                        val err = DubbingSynthesizer.synthesizeLine(
                            DubbingStore.Line(rd.tag, rd.text), tmp
                        )
                        if (err != null) {
                            firstError = err
                            break
                        }
                        val v = DubbingStore.addLineCacheVersion(currentNumber, rd.id, tmp)
                        file = DubbingStore.lineCacheFileByVersion(currentNumber, rd.id, v)
                    }
                    if (file != null) audioFiles.add(file)
                }
                val lines = rowsData.map { DubbingStore.Line(it.tag, it.text) }
                val err = if (firstError != null) firstError
                else if (audioFiles.isEmpty()) "无音频"
                else DubbingSynthesizer.concatenateWavs(
                    audioFiles, DubbingStore.wavFile(currentNumber)
                )
                withContext(Dispatchers.Main) {
                    if (err == null) {
                        DubbingStore.saveLines(currentNumber, lines)
                        if (AppConfig.isDubbingAutoCopyEnabled.value) {
                            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(
                                ClipData.newPlainText(
                                    "dubbing",
                                    lines.joinToString("\n") { it.text }
                                )
                            )
                        }
                        AppConst.localBroadcast.sendBroadcast(Intent(ACTION_REFRESH))
                        toast("已合成 $currentNumberStr.wav")
                        dialog.dismiss()
                        // 退出界面的同时自动播放刚合成好的音频
                        playCurrent()
                    } else {
                        toast(err)
                        saveBtn.isEnabled = true
                        resynthBtn.isEnabled = true
                        saveBtn.text = "保存并合成"
                        resynthBtn.text = "重新合成"
                    }
                }
            }
        }

        saveBtn.setOnClickListener { doSaveAndSynth(false) }
        resynthBtn.setOnClickListener { doSaveAndSynth(true) }

        bottom.addView(deleteBtn)
        bottom.addView(
            saveBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins((10 * dp).toInt(), 0, 0, 0) }
        )
        bottom.addView(
            resynthBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins((10 * dp).toInt(), 0, 0, 0) }
        )

        root.addView(titleBar)
        root.addView(scroll)
        root.addView(addBtn)
        // 最近标签快捷区：弹窗下方直接展示，方便快速指定常用发音人
        root.addView(recentTitle)
        root.addView(recentGrid)
        // 勾选框放在底部按钮区上方单独一行（左对齐），避免和删除按钮争同一行的横向空间
        root.addView(
            onlyWavChk,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((12 * dp).toInt(), (6 * dp).toInt(), 0, (2 * dp).toInt())
            }
        )
        root.addView(bottom)

        dialog.setContentView(root)
        dialog.setOnDismissListener { editorDialog = null }
        dialog.window?.apply {
            setType(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            )
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            // 固定像素高度的窗口不会被 ADJUST_RESIZE 压缩，
            // 所以改成：弹窗贴顶 + 高度只占半屏，输入法（约占底部 40%）永远盖不到底部按钮
            setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            setLayout(
                (screenW * 0.96f).roundToInt(),
                (screenH * 0.5f).roundToInt()
            )
            attributes = attributes.apply { y = (screenH * 0.02f).roundToInt() }
        }

        // 标题栏拖动
        var downX = 0f
        var downY = 0f
        var sx = 0
        var sy = 0
        titleBar.setOnTouchListener { _, e ->
            val wlp = dialog.window?.attributes
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    sx = wlp?.x ?: 0
                    sy = wlp?.y ?: 0
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    wlp?.x = (sx + (e.rawX - downX)).toInt()
                    wlp?.y = (sy + (e.rawY - downY)).toInt()
                    if (wlp != null) dialog.window?.attributes = wlp
                    true
                }

                else -> true
            }
        }

        dialog.show()
    }

    private fun importWav() {
        if (DubbingStore.importLatestWav(currentNumber)) {
            toast("已导入为 $currentNumberStr.wav")
            // 与旧脚本一致：导入后编号前移
            currentNumber = (currentNumber - 1).coerceAtLeast(0)
            updateNumberDisplay()
        } else {
            toast("未找到可导入的 wav 文件")
        }
    }

    /**
     * 修改配音输出文件夹前缀（默认 00）：切换后保存路径变为
     * {prefix}zimu / {prefix}mp3 / {prefix}mp3linshi，便于在 00 系列装满后另开一套。
     * @param btn 显示当前前缀的按钮，切换成功后同步更新其文字
     */
    private fun showPrefixDialog(btn: TextView) {
        val input = EditText(this).apply {
            setText(DubbingStore.folderPrefix)
            hint = "如 01"
        }
        val container = FrameLayout(this).apply {
            val p = (16 * resources.displayMetrics.density).roundToInt()
            setPadding(p, p / 2, p, 0)
            addView(input)
        }
        dialogBuilder()
            .setTitle("设置文件夹前缀（如 00 / 01）")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val newVal = input.text.toString().trim()
                if (newVal.isEmpty()) {
                    toast("前缀不能为空")
                    return@setPositiveButton
                }
                DubbingStore.folderPrefix = newVal
                DubbingStore.ensureDirs()
                btn.text = DubbingStore.folderPrefix
                currentNumber = DubbingStore.scanCurrentNumber()
                updateNumberDisplay()
                toast(
                    "已切换到 ${DubbingStore.folderPrefix} 系列：" +
                            "${DubbingStore.folderPrefix}zimu / " +
                            "${DubbingStore.folderPrefix}mp3 / " +
                            "${DubbingStore.folderPrefix}mp3linshi"
                )
            }
            .create()
            .showAsOverlay()
    }

    private fun exitService() {
        AppConfig.isDubbingFloatEnabled.value = false
        stopSelf()
    }

    // ---------------- 编辑时隐藏/恢复悬浮窗 ----------------

    /**
     * 长按标签进入 APP 编辑界面前：记录当前悬浮窗形态（工具条/小球），
     * 然后把整个悬浮窗（工具条 + 折叠小球）全部移除，只保留前台服务与前台通知。
     */
    private fun hideFloatForEdit() {
        floatWasCollapsed = ballView != null
        // 记录是否正开着台词编辑器（修改/新建），关闭它后再进 APP 编辑，回来可自动重弹
        editorWasOpen = editorDialog?.isShowing == true
        // 关闭前先把编辑器里的草稿（每行 标签+文本）记下来，恢复重弹时还原
        if (editorWasOpen) {
            editorDraft = collectCurrentRows()
            editorDraftBlank = lastEditorBlank
        }
        // 关闭可能正打开的台词编辑器弹窗（修改/新建），避免它仍浮在最前挡住编辑界面
        editorDialog?.dismiss()
        removeBar()
        removeBall()
    }

    /** 从当前编辑器行容器收集每行的 标签+文本（含行 id/版本），供关闭前暂存草稿 */
    private fun collectCurrentRows(): List<RowData> {
        val rows = mutableListOf<RowData>()
        val c = rowsContainer ?: return rows
        for (i in 0 until c.childCount) {
            val r = c.getChildAt(i) as? LinearLayout ?: continue
            val st = r.tag as? RowState ?: continue
            rows.add(
                RowData(
                    st.tag?.takeIf { it.isNotBlank() },
                    st.editText.text.toString(),
                    st.id,
                    st.version
                )
            )
        }
        return rows
    }

    /**
     * 编辑完成（保存/取消）后由 MainActivity 广播触发：把隐藏的悬浮窗重新显示出来，
     * 还原为编辑前的形态（工具条或折叠小球），并刷新行内「选择标签」按钮的展示。
     * 若进入编辑前正开着台词编辑器（修改/新建），则自动把它重新弹出来（重新载入当前编号）。
     */
    private fun restoreFloatAfterEdit() {
        if (!isRunning) return
        if (barView == null && ballView == null) {
            if (floatWasCollapsed) collapse() else showBar()
        }
        refreshVoiceButtons()
        // 恢复之前打开的台词编辑器弹窗（内容重新从当前编号载入）
        if (editorWasOpen) {
            editorWasOpen = false
            openEditor(lastEditorBlank, silent = true)
        }
    }

    /** 编辑弹窗关闭后，刷新所有行「选择标签」按钮的展示（名字可能已改） */
    private fun refreshVoiceButtons() {
        runCatching {
            val container = rowsContainer ?: return
            // 从数据库重建 tag -> 展示名 映射（与编辑器列表一致）
            val tagToName = mutableMapOf<String, String>()
            dbm.systemTtsV2.getAllGroupWithTts().forEach { group ->
                group.list.forEach { tts ->
                    if (tts.isEnabled && tts.config is TtsConfigurationDTO) {
                        val realTag = tts.ttsConfig.speechRule.tag
                        val dn = if (tts.displayName.isBlank()) "未命名" else tts.displayName
                        val key = if (realTag.isBlank()) dn else realTag
                        if (key.isNotBlank()) tagToName.putIfAbsent(key, dn)
                    }
                }
            }
            for (i in 0 until container.childCount) {
                val row = container.getChildAt(i) as? LinearLayout ?: continue
                val st = row.tag as? RowState ?: continue
                val name = st.tag?.let { tagToName[it] } ?: ""
                val tvTag = st.voiceBtn?.getChildAt(0) as? TextView
                val tvName = st.voiceBtn?.getChildAt(1) as? TextView
                tvTag?.text = st.tag?.takeIf { it.isNotBlank() } ?: "默认"
                tvName?.text = name
            }
        }
    }

    private fun dialogBuilder(): AlertDialog.Builder =
        AlertDialog.Builder(
            ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
        )

    private fun AlertDialog.showAsOverlay() {
        window?.setType(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        )
        show()
    }

    private fun makeNumberInput(defaultValue: String): EditText =
        EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(defaultValue)
            setSelection(text.length)
        }

    private fun showJumpDialog() {
        val dp = resources.displayMetrics.density
        // 列表范围：当前序号前 100、当前序号、后 100，共 201 条（越界部分截断到 0~999）
        val start = (currentNumber - 100).coerceAtLeast(0)
        val end = (currentNumber + 100).coerceAtMost(999)
        val items = mutableListOf<Pair<Int, String>>()
        // 倒序：从 end 递减到 start，最新的编号排在最上面
        for (n in end downTo start) {
            val numStr = DubbingStore.formatNumber(n)
            val f = DubbingStore.subtitleFile(n)
            // 完整文本内容（含标签，即文件里 "标签|文本" 的原始内容）
            val content = if (f.exists()) f.readText().replace("\n", " ").trim() else ""
            val label = if (content.isNotEmpty()) "$numStr  $content" else numStr
            items.add(n to label)
        }

        val input = makeNumberInput(currentNumberStr)
        // 倒序后当前序号在列表中的位置（end - currentNumber），默认定位到当前序号
        val currentPos = (end - currentNumber).coerceIn(0, items.lastIndex)
        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (screenH * 0.66f).roundToInt()
            )
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * dp).roundToInt()
            setPadding(p, p / 2, p, 0)
            addView(input)
            addView(TextView(this@DubbingFloatingService).apply {
                text = "或点击下方条目直接跳转（共 ${items.size} 条）："
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.GRAY)
                setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
            })
            addView(listView)
        }
        // 每条只显示一行，超出直接截断（不加省略号，避免占用额外宽度），保持一屏看到更多
        val adapter = object : ArrayAdapter<String>(
            this, 0, items.map { it.second }
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = (convertView as? TextView) ?: TextView(this@DubbingFloatingService)
                tv.text = getItem(position)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                tv.setSingleLine(true)
                tv.ellipsize = null
                tv.setPadding(
                    (8 * dp).toInt(),
                    (10 * dp).toInt(),
                    (8 * dp).toInt(),
                    (10 * dp).toInt()
                )
                if (position == currentPos) {
                    // 当前序号条目：高亮背景（浅蓝），文字加深，加左边框以区分
                    tv.setTextColor(0xFF0D47A1.toInt())
                    tv.typeface = Typeface.DEFAULT_BOLD
                    tv.background = GradientDrawable().apply {
                        setColor(0xFFBBDEFB.toInt())
                        setStroke((3 * dp).toInt(), 0xFF1976D2.toInt())
                    }
                } else {
                    tv.setTextColor(Color.BLACK)
                    tv.typeface = Typeface.DEFAULT
                    tv.background = null
                }
                return tv
            }
        }
        listView.adapter = adapter

        val dialog = dialogBuilder()
            .setTitle("跳转到编号")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                input.text.toString().toIntOrNull()?.let {
                    currentNumber = it.coerceIn(0, 999)
                    updateNumberDisplay()
                } ?: toast("无效编号")
            }
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val n = items[position].first
            currentNumber = n
            updateNumberDisplay()
            dialog.dismiss()
        }

        dialog.showAsOverlay()
        // 弹窗显示、ListView 已 attach 到窗口并布局完成后，再定位到当前序号
        // （倒序后位置为 end - currentNumber）。用 setSelectionFromTop 让当前项贴顶，
        // 并延迟一帧再补一次，避免首帧布局未完成导致定位失效。
        listView.post {
            listView.setSelectionFromTop(currentPos, 0)
            listView.post { listView.setSelectionFromTop(currentPos, 0) }
        }
    }

    private fun alignModeText() =
        if (AppConfig.isDubbingSrtSpeedAlign.value) "调速对齐" else "自然溢出"

    private fun showOtherMenu() {
        val items = arrayOf(
            "合成字幕",
            "对齐方式: ${alignModeText()}",
            "导出字幕",
            "删除字幕缓存",
            "删除所有音频",
            "重新扫描编号"
        )
        dialogBuilder()
            .setTitle("其他")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showSrtMixDialog()

                    1 -> {
                        AppConfig.isDubbingSrtSpeedAlign.value =
                            !AppConfig.isDubbingSrtSpeedAlign.value
                        toast(
                            if (AppConfig.isDubbingSrtSpeedAlign.value)
                                "已切换为「调速对齐」：配音超出字幕时长时压缩语速（最多2倍速，音高不变）"
                            else
                                "已切换为「自然溢出」：配音超长就直接溢出，重叠处混音"
                        )
                    }

                    2 -> runCatching {
                        val f = DubbingStore.exportSubtitles()
                        toast("已导出: ${f.absolutePath}")
                    }.onFailure { toast("导出失败: ${it.message}") }

                    3 -> confirm("确定删除 ${DubbingStore.folderPrefix}zimu 下所有字幕缓存？") {
                        DubbingStore.clearSubtitles()
                        toast("字幕缓存已清空")
                    }

                    4 -> confirm("确定删除 ${DubbingStore.folderPrefix}mp3 下所有音频？") {
                        DubbingStore.clearAudio()
                        currentNumber = DubbingStore.scanCurrentNumber()
                        updateNumberDisplay()
                        toast("音频已清空")
                    }

                    5 -> {
                        currentNumber = DubbingStore.scanCurrentNumber()
                        updateNumberDisplay()
                        toast("当前编号: $currentNumberStr")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .showAsOverlay()
    }

    // ---------------- 合成字幕 ----------------

    /** 合成字幕任务进行中标记，避免重复触发 */
    private var isSrtMixing = false

    /** 选择字幕记录文件 → 确认 → 按时间轴合成整条字幕配音 */
    private fun showSrtMixDialog() {
        if (isSrtMixing) {
            toast("字幕合成进行中…")
            return
        }
        val maps = DubbingStore.listSrtMaps()
        if (maps.isEmpty()) {
            toast("${DubbingStore.txtDir.absolutePath} 下没有字幕记录文件\n请先用「切割」处理一个 srt")
            return
        }
        dialogBuilder()
            .setTitle("选择字幕记录文件")
            .setItems(maps.map { it.name }.toTypedArray()) { _, which ->
                val map = DubbingStore.loadSrtMap(maps[which])
                if (map == null) {
                    toast("记录文件解析失败")
                } else {
                    val total = map.entries.count { it.numbers.isNotEmpty() }
                    confirm(
                        "字幕: ${map.srtName}\n" +
                                "前缀: ${map.folderPrefix}（台词 ${map.zimuDir.name} / 音频 ${map.mp3Dir.name}）\n" +
                                "段数: $total\n" +
                                "对齐: ${alignModeText()}\n" +
                                "输出: ${DubbingStore.srtDubDir.absolutePath}\n\n" +
                                "缺 wav 的编号会现场合成，出错则跳过继续。开始？"
                    ) { startSrtMix(map) }
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .showAsOverlay()
    }

    private fun startSrtMix(map: DubbingStore.SrtMap) {
        isSrtMixing = true
        var cancelled = false

        val progressText = TextView(this).apply {
            val p = (20 * resources.displayMetrics.density).roundToInt()
            setPadding(p, p, p, p)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.BLACK)
            text = "准备中…"
        }
        val dialog = dialogBuilder()
            .setTitle("合成字幕配音")
            .setView(progressText)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> cancelled = true }
            .create()
        dialog.showAsOverlay()

        val speedAlign = AppConfig.isDubbingSrtSpeedAlign.value
        editorScope.launch(Dispatchers.IO) {
            val result = DubbingSrtMixer.mix(
                map = map,
                speedAlign = speedAlign,
                onProgress = { p ->
                    editorScope.launch(Dispatchers.Main) {
                        progressText.text = "${p.message}\n${p.done}/${p.total}"
                    }
                },
                isCancelled = { cancelled }
            )
            withContext(Dispatchers.Main) {
                isSrtMixing = false
                runCatching { dialog.dismiss() }
                if (result.error != null) {
                    toast("合成字幕失败: ${result.error}")
                    return@withContext
                }
                val out = result.outFile
                toast(
                    "已生成: ${out?.name}\n" +
                            "写入 ${result.used} 段 / 跳过 ${result.skipped} 段 / " +
                            "补合成 ${result.synthesized} / 失败 ${result.failed}" +
                            if (result.stretched > 0) " / 调速 ${result.stretched}" else ""
                )
                if (out != null) playFile(out)
            }
        }
    }

    private fun confirm(message: String, onOk: () -> Unit) {
        dialogBuilder()
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ -> onOk() }
            .create()
            .showAsOverlay()
    }

    private fun showSplitDialog() {
        val files = DubbingStore.listSourceFiles()
        if (files.isEmpty()) {
            toast("${DubbingStore.txtDir.absolutePath} 下没有 txt / srt 文件")
            return
        }
        dialogBuilder()
            .setTitle("选择源文件（txt=切割 / srt/ass=提取文本）")
            .setItems(files.map { it.name }.toTypedArray()) { _, which ->
                val f = files[which]
                if (f.extension.equals("srt", true) || f.extension.equals("ass", true) || f.extension.equals("ssa", true)) {
                    // srt/ass：先把文本提取成同目录 txt，再询问是否顺便切割
                    val extract = runCatching { DubbingStore.extractSrtToTxtWithMap(f) }
                        .onFailure { toast("提取失败: ${it.message}") }
                        .getOrNull()
                    if (extract == null) {
                        toast("未提取到文本")
                    } else {
                        confirm(
                            "已提取 ${extract.lineSegIndex.size} 行文本 → ${extract.txtFile.name}\n\n" +
                                    "是否立即切割成 ${DubbingStore.folderPrefix}zimu/NNN.txt？\n" +
                                    "（切割会同时生成字幕记录文件，供之后「合成字幕」使用）"
                        ) {
                            askSplitStartNumber(extract.txtFile, f, extract)
                        }
                    }
                } else {
                    askSplitStartNumber(f, null, null)
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .showAsOverlay()
    }

    /**
     * 询问起始编号并切割。
     * 当来源是 srt（[srtFile] / [extract] 非空）时，切割完还会写一份字幕记录文件到 0txt，
     * 记录每段字幕对应哪些编号，并记下当前文件夹前缀。
     */
    private fun askSplitStartNumber(
        file: java.io.File,
        srtFile: java.io.File?,
        extract: DubbingStore.SrtExtractResult?,
    ) {
        val input = makeNumberInput(currentNumberStr)
        val container = FrameLayout(this).apply {
            val p = (16 * resources.displayMetrics.density).roundToInt()
            setPadding(p, p / 2, p, 0)
            addView(input)
        }
        dialogBuilder()
            .setTitle("从哪个编号开始（递减）")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                val start = input.text.toString().toIntOrNull()
                if (start == null) {
                    toast("无效编号")
                } else {
                    runCatching {
                        val begin = start.coerceIn(0, 999)
                        val numbers = DubbingStore.splitTxtToSubtitlesMapped(file, begin)
                        currentNumber = begin
                        updateNumberDisplay()
                        if (srtFile != null && extract != null) {
                            val mapFile = DubbingStore.buildAndSaveSrtMap(
                                srtFile = srtFile,
                                extract = extract,
                                lineNumbers = numbers,
                                startNumber = begin
                            )
                            toast("已切割 ${numbers.size} 行，记录: ${mapFile.name}")
                        } else {
                            toast("已切割 ${numbers.size} 行")
                        }
                    }.onFailure { toast("切割失败: ${it.message}") }
                }
            }
            .create()
            .showAsOverlay()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------------- 前台通知 ----------------

    private fun startForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val chan = NotificationChannel(
                NOTIFICATION_CHAN_ID, "配音悬浮窗", NotificationManager.IMPORTANCE_MIN
            )
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(chan)
        }

        val pendingIntentFlags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), pendingIntentFlags
        )

        val builder = Notification.Builder(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) builder.setChannelId(NOTIFICATION_CHAN_ID)
        val notification = builder
            .setSmallIcon(R.mipmap.ic_app_notification)
            .setContentTitle("配音悬浮窗运行中")
            .setContentIntent(pi)
            .build()

        startForegroundCompat(NOTIFICATION_ID, notification)
    }
}
