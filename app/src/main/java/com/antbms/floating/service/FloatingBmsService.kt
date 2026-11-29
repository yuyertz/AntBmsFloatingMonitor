package com.antbms.floating.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.antbms.floating.R
import com.antbms.floating.ble.AntBmsManager
import com.antbms.floating.model.BmsData
import com.antbms.floating.model.ConnectionState
import com.antbms.floating.ui.MainActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 驾驶悬浮窗前台服务
 * 在高德/百度地图等导航界面上方常驻显示蚂蚁保护板实时数据
 */
class FloatingBmsService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.antbms.floating.action.START"
        const val ACTION_STOP = "com.antbms.floating.action.STOP"
        private const val CHANNEL_ID = "ant_bms_hud_channel"
        private const val NOTIF_ID = 1001
        private const val PREFS_HUD = "ant_bms_hud_pos"
        private const val KEY_X = "hud_x"
        private const val KEY_Y = "hud_y"

        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, FloatingBmsService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingBmsService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var bmsManager: AntBmsManager
    private var hudView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var isExpanded = false
    private var isLocked = false

    // HUD 控件引用
    private var tvSoc: TextView? = null
    private var progressSoc: ProgressBar? = null
    private var tvVoltage: TextView? = null
    private var tvCurrent: TextView? = null
    private var tvPower: TextView? = null
    private var tvTemp: TextView? = null
    private var tvDelta: TextView? = null
    private var tvChgMos: TextView? = null
    private var tvDsgMos: TextView? = null
    private var tvBalMos: TextView? = null
    private var tvStatusDot: TextView? = null
    private var layoutDetails: LinearLayout? = null
    private var tvCellExtremes: TextView? = null
    private var tvCapacityInfo: TextView? = null
    private var tvMosTemps: TextView? = null
    private var btnLock: ImageButton? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        bmsManager = AntBmsManager.getInstance(this)
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("正在等待保护板数据..."))

        if (Settings.canDrawOverlays(this)) {
            setupFloatingHud()
        }

        observeBmsState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        hudView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        hudView = null
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun setupFloatingHud() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.layout_floating_hud, null)
        hudView = view

        val prefs = getSharedPreferences(PREFS_HUD, Context.MODE_PRIVATE)
        val savedX = prefs.getInt(KEY_X, 24)
        val savedY = prefs.getInt(KEY_Y, 160)

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX
            y = savedY
        }
        layoutParams = params

        // 绑定视图
        tvSoc = view.findViewById(R.id.tvHudSoc)
        progressSoc = view.findViewById(R.id.progressHudSoc)
        tvVoltage = view.findViewById(R.id.tvHudVoltage)
        tvCurrent = view.findViewById(R.id.tvHudCurrent)
        tvPower = view.findViewById(R.id.tvHudPower)
        tvTemp = view.findViewById(R.id.tvHudTemp)
        tvDelta = view.findViewById(R.id.tvHudDelta)
        tvChgMos = view.findViewById(R.id.tvHudChgMos)
        tvDsgMos = view.findViewById(R.id.tvHudDsgMos)
        tvBalMos = view.findViewById(R.id.tvHudBalMos)
        tvStatusDot = view.findViewById(R.id.tvHudConnStatus)
        layoutDetails = view.findViewById(R.id.layoutHudDetails)
        tvCellExtremes = view.findViewById(R.id.tvHudCellExtremes)
        tvCapacityInfo = view.findViewById(R.id.tvHudCapacity)
        tvMosTemps = view.findViewById(R.id.tvHudMosTemp)
        btnLock = view.findViewById(R.id.btnHudLock)

        val btnClose = view.findViewById<ImageButton>(R.id.btnHudClose)
        val btnReconnect = view.findViewById<TextView>(R.id.btnHudReconnect)
        val btnOpenApp = view.findViewById<TextView>(R.id.btnHudOpenApp)

        btnClose.setOnClickListener {
            stopSelf()
        }

        btnLock?.setOnClickListener {
            isLocked = !isLocked
            btnLock?.alpha = if (isLocked) 1.0f else 0.55f
            btnLock?.setColorFilter(
                if (isLocked) Color.parseColor("#FFB300") else Color.parseColor("#9BA3B0")
            )
        }

        btnReconnect.setOnClickListener {
            bmsManager.reconnectLast()
        }

        btnOpenApp.setOnClickListener {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(intent)
        }

        // 支持拖动 + 轻触展开/收起详情
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isClick = true

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isClick = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        isClick = false
                        if (!isLocked) {
                            params.x = initialX + dx
                            params.y = initialY + dy
                            windowManager.updateViewLayout(view, params)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isClick) {
                        isExpanded = !isExpanded
                        layoutDetails?.visibility = if (isExpanded) View.VISIBLE else View.GONE
                    } else if (!isLocked) {
                        prefs.edit()
                            .putInt(KEY_X, params.x)
                            .putInt(KEY_Y, params.y)
                            .apply()
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(view, params)
    }

    private fun observeBmsState() {
        lifecycleScope.launch {
            bmsManager.connectionState.collectLatest { state ->
                when (state) {
                    is ConnectionState.Connected -> {
                        tvStatusDot?.text = if (state.isDemo) "● 模拟" else "● 已连"
                        tvStatusDot?.setTextColor(Color.parseColor("#00E676"))
                    }
                    is ConnectionState.Connecting -> {
                        tvStatusDot?.text = "● 连接中"
                        tvStatusDot?.setTextColor(Color.parseColor("#FFB300"))
                    }
                    is ConnectionState.Scanning -> {
                        tvStatusDot?.text = "● 扫描中"
                        tvStatusDot?.setTextColor(Color.parseColor("#40C4FF"))
                    }
                    is ConnectionState.Error -> {
                        tvStatusDot?.text = "● 重连中"
                        tvStatusDot?.setTextColor(Color.parseColor("#FF5252"))
                    }
                    ConnectionState.Disconnected -> {
                        tvStatusDot?.text = "● 未连接"
                        tvStatusDot?.setTextColor(Color.parseColor("#9BA3B0"))
                    }
                }
            }
        }

        lifecycleScope.launch {
            bmsManager.bmsData.collectLatest { data ->
                if (data != null) {
                    updateHud(data)
                    val summary = String.format(
                        "电量 %d%% | %.2fV | %+.1fA (%dW)",
                        data.soc, data.totalVoltage, data.current, data.powerWatts
                    )
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(summary))
                }
            }
        }
    }

    private fun updateHud(d: BmsData) {
        tvSoc?.text = "${d.soc}%"
        progressSoc?.progress = d.soc

        val socColor = when {
            d.soc <= 20 -> Color.parseColor("#FF5252")
            d.soc <= 40 -> Color.parseColor("#FFB300")
            else -> Color.parseColor("#00E676")
        }
        tvSoc?.setTextColor(socColor)

        tvVoltage?.text = String.format("%.2fV", d.totalVoltage)
        tvCurrent?.text = String.format("%+.1fA", d.current)
        val curColor = when {
            d.current > 0.3 -> Color.parseColor("#00E676")  // 充电/回收
            d.current < -0.3 -> Color.parseColor("#40C4FF") // 放电行驶
            else -> Color.parseColor("#E6EDF3")
        }
        tvCurrent?.setTextColor(curColor)

        tvPower?.text = "${d.powerWatts}W"
        tvTemp?.text = "${d.maxCellTempC}°C"
        tvTemp?.setTextColor(
            if (d.isHighTempAlert) Color.parseColor("#FF5252") else Color.parseColor("#E6EDF3")
        )

        tvDelta?.text = "Δ${d.deltaMv}mV"
        tvDelta?.setTextColor(
            if (d.isHighDeltaAlert) Color.parseColor("#FFB300") else Color.parseColor("#9BA3B0")
        )

        tvChgMos?.setBackgroundResource(
            if (d.chargeMosOn) R.drawable.bg_pill_ok else R.drawable.bg_pill_off
        )
        tvDsgMos?.setBackgroundResource(
            if (d.dischargeMosOn) R.drawable.bg_pill_ok else R.drawable.bg_pill_off
        )
        tvBalMos?.setBackgroundResource(
            if (d.balancerStatus > 0) R.drawable.bg_pill_warn else R.drawable.bg_pill_off
        )

        tvCellExtremes?.text = String.format(
            "高: #%-2d %.3fV   低: #%-2d %.3fV   均: %.3fV",
            d.maxCellIndex, d.maxCellMv / 1000.0,
            d.minCellIndex, d.minCellMv / 1000.0,
            d.avgCellMv / 1000.0
        )
        tvCapacityInfo?.text = String.format(
            "余量: %.1f / %.1f Ah   循环: %.0f Ah",
            d.remainingCapacityAh, d.totalCapacityAh, d.cycleCapacityAh
        )
        tvMosTemps?.text = "MOS: ${d.mosTempC}°C   均衡板: ${d.balancerTempC}°C   ${d.cellCount}串"
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "蚂蚁保护板驾驶悬浮窗",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持后台蓝牙连接并在导航上方显示电池数据"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingBmsService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("蚂蚁保护板驾驶监控运行中")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "关闭悬浮窗", stopIntent)
            .build()
    }
}
