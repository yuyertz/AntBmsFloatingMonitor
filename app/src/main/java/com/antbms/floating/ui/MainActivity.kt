package com.antbms.floating.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.antbms.floating.R
import com.antbms.floating.ble.AntBmsManager
import com.antbms.floating.databinding.ActivityMainBinding
import com.antbms.floating.model.BmsData
import com.antbms.floating.model.ConnectionState
import com.antbms.floating.model.ScannedDevice
import com.antbms.floating.service.FloatingBmsService
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var bmsManager: AntBmsManager
    private lateinit var deviceAdapter: DeviceAdapter

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            bmsManager.startScan(binding.switchShowAll.isChecked)
        } else {
            Toast.makeText(this, "请授予蓝牙与定位权限以扫描保护板", Toast.LENGTH_LONG).show()
        }
        refreshPermissionStatus()
    }

    private val overlayLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshPermissionStatus()
        if (Settings.canDrawOverlays(this)) {
            FloatingBmsService.start(this)
            updateFloatingButtonState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        bmsManager = AntBmsManager.getInstance(this)
        setupUi()
        observeFlows()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        updateFloatingButtonState()
    }

    private fun setupUi() {
        deviceAdapter = DeviceAdapter { device ->
            bmsManager.connect(device.address, device.name, device.isClassicSpp)
        }
        binding.recyclerDevices.layoutManager = LinearLayoutManager(this)
        binding.recyclerDevices.adapter = deviceAdapter

        binding.switchInvertCurrent.isChecked = bmsManager.invertCurrent
        binding.switchInvertCurrent.setOnCheckedChangeListener { _, isChecked ->
            bmsManager.invertCurrent = isChecked
        }

        binding.btnScan.setOnClickListener {
            if (hasBlePermissions()) {
                bmsManager.startScan(binding.switchShowAll.isChecked)
            } else {
                requestBlePermissions()
            }
        }

        binding.btnDemoMode.setOnClickListener {
            bmsManager.startDemoMode()
            ensureOverlayAndStartService()
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (FloatingBmsService.isRunning) {
                FloatingBmsService.stop(this)
                binding.btnToggleOverlay.postDelayed({ updateFloatingButtonState() }, 200)
            } else {
                ensureOverlayAndStartService()
            }
        }

        binding.btnGrantOverlay.setOnClickListener {
            requestOverlayPermission()
        }

        binding.btnDisconnect.setOnClickListener {
            bmsManager.disconnect()
        }

        bmsManager.getLastDevice()?.let { (_, name, _) ->
            binding.btnReconnectLast.visibility = View.VISIBLE
            binding.btnReconnectLast.text = "重连上次: $name"
            binding.btnReconnectLast.setOnClickListener {
                if (hasBlePermissions()) {
                    bmsManager.reconnectLast()
                } else {
                    requestBlePermissions()
                }
            }
        }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            bmsManager.connectionState.collectLatest { state ->
                binding.tvConnState.text = when (state) {
                    ConnectionState.Disconnected -> "状态: 未连接"
                    is ConnectionState.Scanning -> "状态: ${state.message}"
                    is ConnectionState.Connecting -> "状态: 正在连接 ${state.deviceName}..."
                    is ConnectionState.Connected -> "状态: 已连接 ${state.deviceName}"
                    is ConnectionState.Error -> "状态: ${state.message}"
                }
            }
        }

        lifecycleScope.launch {
            bmsManager.scannedDevices.collectLatest { devices ->
                deviceAdapter.submitList(devices)
            }
        }

        lifecycleScope.launch {
            bmsManager.bmsData.collectLatest { data ->
                if (data != null) {
                    renderDashboard(data)
                }
            }
        }
    }

    private fun renderDashboard(d: BmsData) {
        binding.tvLiveSummary.text = String.format(
            "电量: %d%%  |  总压: %.2fV  |  电流: %+.1fA  |  功率: %dW\n" +
                "压差: %dmV (高#%d %.3fV / 低#%d %.3fV)\n" +
                "最高温: %d°C  |  MOS: %d°C  |  充电MOS:%s  放电MOS:%s  [%s]",
            d.soc, d.totalVoltage, d.current, d.powerWatts,
            d.deltaMv, d.maxCellIndex, d.maxCellMv / 1000.0, d.minCellIndex, d.minCellMv / 1000.0,
            d.maxCellTempC, d.mosTempC,
            if (d.chargeMosOn) "开" else "关",
            if (d.dischargeMosOn) "开" else "关",
            d.protocolName
        )
    }

    private fun ensureOverlayAndStartService() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先允许“显示在其他应用上层”悬浮窗权限", Toast.LENGTH_LONG).show()
            requestOverlayPermission()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        FloatingBmsService.start(this)
        binding.btnToggleOverlay.postDelayed({ updateFloatingButtonState() }, 200)
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayLauncher.launch(intent)
    }

    private fun hasBlePermissions(): Boolean {
        val required = requiredBlePermissions()
        return required.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestBlePermissions() {
        permissionLauncher.launch(requiredBlePermissions())
    }

    private fun requiredBlePermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(Manifest.permission.BLUETOOTH_SCAN)
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun refreshPermissionStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        binding.btnGrantOverlay.visibility = if (overlayOk) View.GONE else View.VISIBLE
        binding.tvPermHint.text = if (overlayOk) {
            "悬浮窗权限已就绪，可直接开启驾驶悬浮窗"
        } else {
            "需要开启悬浮窗权限才能在导航界面上方显示电池状态"
        }
    }

    private fun updateFloatingButtonState() {
        binding.btnToggleOverlay.text = if (FloatingBmsService.isRunning) {
            "关闭驾驶悬浮窗"
        } else {
            "开启驾驶悬浮窗"
        }
    }

    private class DeviceAdapter(
        private val onClick: (ScannedDevice) -> Unit
    ) : RecyclerView.Adapter<DeviceAdapter.Holder>() {

        private val items = mutableListOf<ScannedDevice>()

        fun submitList(newItems: List<ScannedDevice>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context)
                .inflate(android.R.layout.simple_list_item_2, parent, false)
            return Holder(v)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.title.text = item.name
            holder.title.setTextColor(0xFFE6EDF3.toInt())
            holder.subtitle.text = "${item.address}   信号: ${item.rssi} dBm"
            holder.subtitle.setTextColor(0xFF9BA3B0.toInt())
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val title: TextView = v.findViewById(android.R.id.text1)
            val subtitle: TextView = v.findViewById(android.R.id.text2)
        }
    }
}
