package com.logoremover.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    private var treeUri: Uri? = null
    private var job: Job? = null
    private var processor: Processor? = null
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
                tvLogo.text = "Logo saved (${logoFile.length() / 1024} KB)"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvFolder = findViewById(R.id.tvFolder)
        tvLogo = findViewById(R.id.tvLogo)
        tvLog = findViewById(R.id.tvLog)
        tvThreshold = findViewById(R.id.tvThreshold)
        scroll = findViewById(R.id.scroll)
        seek = findViewById(R.id.seekThreshold)

        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(this, "OpenCV failed to load", Toast.LENGTH_LONG).show()
        }

        getSharedPreferences("prefs", MODE_PRIVATE).getString("tree", null)?.let {
            treeUri = Uri.parse(it)
            tvFolder.text = treeUri?.lastPathSegment ?: it
        }
        if (logoFile.exists()) tvLogo.text = "Logo saved (${logoFile.length() / 1024} KB)"

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                tvThreshold.text = "Detection strictness: ${30 + p}%"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnFolder).setOnClickListener { pickFolder.launch(null) }
        findViewById<Button>(R.id.btnLogo).setOnClickListener { pickLogo.launch(arrayOf("image/*")) }
        findViewById<Button>(R.id.btnStart).setOnClickListener { start() }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            processor?.cancel()
            log("Stopping...")
        }
    }

    private fun start() {
        val uri = treeUri
        if (uri == null) { toast("Select the main folder first"); return }
        if (!logoFile.exists()) { toast("Select the logo image first"); return }
        if (job?.isActive == true) { toast("Already running"); return }

        val threshold = (30 + seek.progress) / 100.0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tvLog.text = ""
        val p = Processor(this) { msg -> log(msg) }
        processor = p
        job = lifecycleScope.launch(Dispatchers.IO) {
            try {
                p.run(uri, logoFile, threshold)
            } catch (e: Exception) {
                log("ERROR: ${e.message}")
            } finally {
                runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
        }
    }

    private fun log(msg: String) = runOnUiThread {
        tvLog.append(msg + "\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
