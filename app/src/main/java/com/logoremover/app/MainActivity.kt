package com.logoremover.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.opencv.android.OpenCVLoader
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvFolder: TextView
    private lateinit var tvLogo: TextView
    private lateinit var tvLog: TextView
    private lateinit var tvThreshold: TextView
    private lateinit var scroll: ScrollView
    private lateinit var seek: SeekBar
    private lateinit var cbFast: CheckBox
    private lateinit var btnStart: Button
    private lateinit var etText: EditText
    private lateinit var etLead: EditText
    private lateinit var etTail: EditText

    private var treeUri: Uri? = null
    private val logoFile get() = File(filesDir, "logo.png")

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                treeUri = uri
                getSharedPreferences("prefs", MODE_PRIVATE).edit()
                    .putString("tree", uri.toString()).apply()
                tvFolder.text = uri.lastPathSegment ?: uri.toString()
            }
        }

    private val pickLogo =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                contentResolver.openInputStream(uri)?.use { input ->
                    logoFile.outputStream().use { input.copyTo(it) }
                }
                showLogoStatus()
            }
        }

    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { launchService() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvFolder = findViewById(R.id.tvFolder)
        tvLogo = findViewById(R.id.tvLogo)
        tvLog = findViewById(R.id.tvLog)
        tvThreshold = findViewById(R.id.tvThreshold)
        scroll = findViewById(R.id.scroll)
        seek = findViewById(R.id.seekThreshold)
        cbFast = findViewById(R.id.cbFast)
        btnStart = findViewById(R.id.btnStart)
        etText = findViewById(R.id.etText)
        etLead = findViewById(R.id.etLead)
        etTail = findViewById(R.id.etTail)

        getSharedPreferences("prefs", MODE_PRIVATE).let {
            etText.setText(it.getString("text", ""))
            etLead.setText(it.getString("lead", "500"))
            etTail.setText(it.getString("tail", "300"))
        }

        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(this, "OpenCV failed to load", Toast.LENGTH_LONG).show()
        }

        getSharedPreferences("prefs", MODE_PRIVATE).getString("tree", null)?.let {
            treeUri = Uri.parse(it)
            tvFolder.text = treeUri?.lastPathSegment ?: it
        }
        showLogoStatus()

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                tvThreshold.text = "Detection strictness: ${30 + p}%"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnFolder).setOnClickListener { pickFolder.launch(null) }
        findViewById<Button>(R.id.btnLogo).setOnClickListener { pickLogo.launch(arrayOf("image/*")) }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { allowBackground() }
        btnStart.setOnClickListener { start() }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, ProcessingService::class.java).setAction(ProcessingService.ACTION_STOP))
        }

        // Show the shared log; reconnects automatically if the service kept running in the background.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LogBus.text.collect {
                        tvLog.text = it
                        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
                    }
                }
                launch { LogBus.running.collect { btnStart.isEnabled = !it } }
            }
        }
    }

    private fun allowBackground() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Background running already allowed")
        } else {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun start() {
        if (treeUri == null) { toast("Select the main folder first"); return }
        if (!logoFile.exists() && Logos.builtinNames(this).isEmpty() && etText.text.toString().trim().length < 3) {
            toast("Add a logo image (built-in or picked) and/or type the logo text (3+ characters)")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchService()
        }
    }

    private fun launchService() {
        val uri = treeUri ?: return
        val i = Intent(this, ProcessingService::class.java)
            .setAction(ProcessingService.ACTION_START)
            .putExtra(ProcessingService.EXTRA_TREE, uri.toString())
            .putExtra(ProcessingService.EXTRA_THRESHOLD, (30 + seek.progress) / 100.0)
            .putExtra(ProcessingService.EXTRA_FAST, cbFast.isChecked)
            .putExtra(ProcessingService.EXTRA_TEXT, etText.text.toString().trim())
            .putExtra(ProcessingService.EXTRA_LEAD_MS, etLead.text.toString().toIntOrNull() ?: 500)
            .putExtra(ProcessingService.EXTRA_TAIL_MS, etTail.text.toString().toIntOrNull() ?: 300)
        getSharedPreferences("prefs", MODE_PRIVATE).edit()
            .putString("text", etText.text.toString().trim())
            .putString("lead", etLead.text.toString())
            .putString("tail", etTail.text.toString())
            .apply()
        ContextCompat.startForegroundService(this, i)
    }

    private fun showLogoStatus() {
        val builtin = Logos.builtinNames(this).size
        val extra = if (logoFile.exists()) " + 1 extra picked (${logoFile.length() / 1024} KB)" else ""
        tvLogo.text = "Built-in logos: $builtin$extra"
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
