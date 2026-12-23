package com.xperia.iphonecam.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.xperia.iphonecam.camera.XperiaCameraController
import com.xperia.iphonecam.gl.GlPipeline
import kotlinx.coroutines.launch

class CameraActivity : ComponentActivity() {

    private lateinit var controller: XperiaCameraController
    private lateinit var gl: GlPipeline
    private lateinit var recording: RecordingHolder
    private val sessionEpoch = mutableIntStateOf(0)
    private val permissionsGranted = mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            permissionsGranted.value = hasCameraPermission()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        controller = XperiaCameraController(this)
        gl = GlPipeline(this)
        recording = RecordingHolder(this, gl)

        permissionsGranted.value = hasCameraPermission()
        if (!permissionsGranted.value) requestPermissions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                if (permissionsGranted.value) {
                    CameraScreen(controller, gl, recording, sessionEpoch.intValue)
                } else {
                    Column(
                        Modifier.fillMaxSize().background(Color.Black).padding(32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("Нужен доступ к камере и микрофону", color = Color.White)
                        Button(onClick = { requestPermissions() }, modifier = Modifier.padding(top = 16.dp)) {
                            Text("Разрешить")
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        sessionEpoch.intValue++            // перезапуск сессии после возврата в приложение
    }

    override fun onStop() {
        super.onStop()
        lifecycleScope.launch {
            if (recording.isRecording) recording.stop()
            runCatching { controller.stop() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.close()
        gl.release()
    }

    private fun hasCameraPermission() =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissions() {
        permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }
}
