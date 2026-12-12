package com.offgrid.mesh

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.offgrid.mesh.ui.AppRoot
import com.offgrid.mesh.ui.MainViewModel
import com.offgrid.mesh.ui.OgmTheme
import com.offgrid.mesh.ui.Screen

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private var granted by mutableStateOf(false)
    private var screen by mutableStateOf<Screen>(Screen.Home)

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onPermissionResult() }

    private fun corePermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_ADVERTISE); add(Manifest.permission.BLUETOOTH_CONNECT)
        } else add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
        else add(Manifest.permission.ACCESS_FINE_LOCATION)
    }.distinct()

    private fun hasCore() = corePermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPerms() {
        val all = corePermissions() + if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        permLauncher.launch(all.toTypedArray())
    }

    private fun onPermissionResult() {
        granted = hasCore()
        if (granted) {
            ContextCompat.startForegroundService(this, Intent(this, MeshService::class.java))
            vm.c.start()
            vm.c.restartDiscovery()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // منع لقطات الشاشة وإظهار المحتوى في قائمة التطبيقات الأخيرة
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()

        granted = hasCore()
        vm.c.start()  // الشبكة المحلية (LAN) لا تحتاج أذونات خطرة
        if (granted) ContextCompat.startForegroundService(this, Intent(this, MeshService::class.java))
        else requestPerms()

        setContent {
            OgmTheme {
                BackHandler(enabled = screen != Screen.Home) { screen = Screen.Home }
                AppRoot(vm, granted, ::requestPerms, screen) { screen = it }
            }
        }
    }
}
